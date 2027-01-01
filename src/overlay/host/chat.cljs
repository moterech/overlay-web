(ns overlay.host.chat
  "The editing assistant (Claude). It edits by writing DSL scripts (tools
  run_macro and install_gui_tool) that run in the worker under the normal
  transaction and approval rules; results and errors go back to it.
  It also listens to GUI operations: commits, selection, undo/redo,
  approvals and script errors become events, a digest of which goes into each
  request, and a few patterns trigger a short, throttled suggestion.

  After an edit it always leaves a GUI tool for fine-tuning, unless it marked
  the edit exact; if it installs none, the host generates a generic panel."
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [overlay.state :as st]
            [overlay.api :as api]
            [overlay.examples :as ex]
            [overlay.host.engine :as eng]))

(def model "claude-opus-5-5")
(def max-tokens 16000)
(def effort "medium")
(def max-rounds 6)

(defonce ui (r/atom {:items [] :busy false :attachments [] :key nil :suggest true :auto-tune true :since nil}))

(defonce c (atom {:history [] :turn-start 0 :mode :user :rounds 0 :final false :gen 0
                  :events [] :seq 0 :sent-seq 0 :bot-scripts #{}
                  :turn-tune [] :turn-tune-name nil :turn-gui false :turn-attachments []
                  :last-nudge 0 :nudge-timer nil :pending-reason [] :repeats [] :seen-types #{}
                  :abort nil :last-body nil}))

(defonce deps (atom {:transport nil     ; (fn [body-str cb]) cb: [status http text]
                     :snapshot nil}))   ; (fn [frame ids]) -> promise of [[base64 info] ...]

(defn show! [kind data] (swap! ui update :items conj {:kind kind :data data :t (js/Date.now)}))

(defn- now [] (js/Date.now))
(defn clip [s n]
  (let [s (str/replace (str s) "\n" " ")]
    (if (> (count s) n) (str (subs s 0 (- n 2)) "…") s)))

(defn fmtnum [v]
  (if (number? v)
    (let [s (.toFixed v 2)] (str/replace (str/replace s #"0+$" "") #"\.$" ""))
    (str v)))

(defn- idstr [id] (if (keyword? id) (str id) (str id)))

;; ---------------------------------------------------------------------------
;; GUI events

(defn add-event! [kind key text]
  (swap! c (fn [{:keys [events seq] :as s}]
             (let [t (now) last (peek events)]
               (if (and last (= kind (:kind last)) (= key (:key last)) (#{:commit :select} kind)
                        (< (- t (:time last)) 10000))
                 (assoc s :seq (inc seq)
                        :events (conj (pop events) (assoc last :text text :time t :seq (inc seq) :count (inc (:count last)))))
                 (let [ev (conj events {:seq (inc seq) :time t :kind kind :key key :text text :count 1})]
                   (assoc s :seq (inc seq) :events (if (> (count ev) 100) (subvec ev (- (count ev) 100)) ev))))))))

(defn describe [created deleted changed]
  (let [parts (cond-> []
                (seq created) (conj (str "created " (str/join ", " (map idstr created))))
                (seq deleted) (conj (str "deleted " (str/join ", " (map idstr deleted)))))
        parts (if (seq changed)
                (let [d (into {} (map (fn [[id k v]] [[id k] v]) changed))
                      partner-of (fn [k] (when-let [[_ base axis] (re-matches #"^(.*)\.(y|h)$" (name k))]
                                                           (keyword (str base "." (if (= axis "y") "x" "w")))))
                      [shown _] (reduce (fn [[shown done] [id k v]]
                                          (if (or (done [id k])
                                                  ;; y/h is shown with its x/w partner
                                                  (some->> (partner-of k) (vector id) (contains? d)))
                                            [shown done]
                                            (let [[_ base axis] (re-matches #"^(.*)\.(x|w)$" (name k))
                                                  other (when base (keyword (str base "." (if (= axis "x") "y" "h"))))]
                                              (if (and other (contains? d [id other]))
                                                [(conj shown (str (idstr id) "." base "=(" (fmtnum v) "," (fmtnum (d [id other])) ")"))
                                                 (conj done [id other])]
                                                [(conj shown (str (idstr id) "." (name k) "=" (clip (fmtnum v) 40))) done]))))
                                        [[] #{}] changed)
                      more (- (count shown) 4)]
                  (conj parts (str "set " (str/join ", " (take 4 shown)) (when (pos? more) (str " (+" more " more)")))))
                parts)]
    (str/join "; " parts)))

(declare maybe-nudge!)

(defn- track-repeat! [shape target]
  (let [t (now)
        reps (conj (filterv #(< (- t (first %)) 60000) (:repeats @c)) [t shape target])
        targets (distinct (keep (fn [[_ s tg]] (when (= s shape) tg)) reps))]
    (if (>= (count targets) 3)
      (do (swap! c assoc :repeats (filterv #(not= shape (second %)) reps))
          (maybe-nudge! (str "the user made the same kind of change by hand to " (str/join ", " targets))))
      (swap! c assoc :repeats reps))))

(defn on-commit [{:keys [kind script label before after]}]
  (when-not (= kind :load)
    (let [[created deleted changed] (st/changes (first before) (first after))
          what (let [w (describe created deleted changed)] (if (= w "") "no element changes" w))
          text (case kind
                 :callback (str "edit in tool " script ": " what)
                 :gesture (str "drag in tool " script ": " what)
                 :run (str "macro " script " ran: " what)
                 (str label ": " what))]
      (add-event! :commit label text)
      (when (and (#{:host :gesture :callback} kind) (not ((:bot-scripts @c) script)) (seq changed))
        (track-repeat! (str (name kind) " " (str/join "," (sort (distinct (map (comp name second) changed)))))
                       (str/join "," (sort (distinct (map (comp idstr first) changed)))))))))

(defn on-select [ids]
  (if (empty? ids)
    (add-event! :select :select "cleared the selection")
    (let [w @eng/world
          desc (for [id ids] (if-let [e (get-in w [:doc :elements id])] (str (idstr id) " (" (name (:type e)) ")") (idstr id)))]
      (add-event! :select :select (str "selected " (str/join ", " desc)))
      (doseq [id ids
              :let [t (get-in w [:doc :elements id :type])]
              :when (and t (not ((:seen-types @c) t)))]
        (swap! c update :seen-types conj t)
        (when (> (count (:seen-types @c)) 1)
          (maybe-nudge! (str "first selection of a " (name t) " overlay (" (idstr id) ")")))))))

(defn on-undo [which label]
  (when label (add-event! which which (str (name which) ": " label))))

(defn on-approval [what sid decision]
  (add-event! :approval :approval (str what (when sid (str " from " sid)) ": user chose " (name decision)))
  (when-not (= decision :approve) (maybe-nudge! (str "the user rejected a " what (when sid (str " from " sid))))))

(defn on-script-error [sid phase msg line]
  (let [where (when line (str " line " line))]
    (add-event! :error sid (str "script error in " sid " (" (name phase) where "): " (clip msg 160)))
    (maybe-nudge! (str "script " sid " failed (" (name phase) where "): " (clip msg 160)))))

(defn digest []
  (let [{:keys [events sent-seq]} @c]
    (for [e events :when (> (:seq e) sent-seq)]
      (str (.toLocaleTimeString (js/Date. (:time e)) "en-GB") " " (:text e)
           (when (> (:count e) 1) (str " (×" (:count e) ")"))))))

;; ---------------------------------------------------------------------------
;; Context and system prompt

(defn default-context []
  (let [w @eng/world
        doc (:doc w)
        ids (:order doc)
        lines (concat
               ["[Editor context]"
                (str "Project: " (:width doc) "x" (:height doc) ", " (st/fps-string w) " fps, video "
                     (st/frames w) " frames (" (.toFixed (st/video-seconds w) 1) " s)"
                     (when-let [v (:video @eng/project)] (str " from " (:name v)))
                     ", playhead at frame " (:playhead @eng/app))
                (str "Selection: " (if (seq (:selection w)) (str/join ", " (map idstr (:selection w))) "(none)"))
                (str "Overlays (" (count ids) "), bottom to top:")]
               (for [[n id] (map-indexed vector (take 61 ids))]
                 (if (= n 60)
                   (str "  … " (- (count ids) 60) " more (use get_state)")
                   (let [e (get-in doc [:elements id]) p (:props e)]
                     (str "  " (idstr id) " (" (name (:type e)) (when (:parent e) (str ", in " (idstr (:parent e)))) ")"
                          " at (" (fmtnum (:position.x p)) "," (fmtnum (:position.y p)) ")"
                          " size " (fmtnum (:size.w p)) "x" (fmtnum (:size.h p))
                          (when (contains? p :text) (str " text \"" (clip (:text p) 40) "\""))
                          (when (not= 1 (:opacity p)) (str " opacity " (fmtnum (:opacity p))))
                          (when-not (:visible p) " hidden")
                          (when (and (= :text (:type e)) (:paging p))
                            (let [np (count (first (st/text-layout w id p)))
                                  nw (count (st/text-warnings w id))]
                              (str " paged: " np " page(s)" (when (pos? nw) (str ", " nw " typesetting warning(s)")))))))))
               (let [s (for [[sid v] (:scripts @eng/project)]
                         (str sid " (" (name (:kind v)) (when-not (eng/active sid) ", inactive") ")"))]
                 (when (seq s) [(str "Scripts: " (str/join ", " s))])))]
    (str/join "\n" lines)))

(defn context []
  (let [d (digest)]
    (str (default-context) "\nRecent GUI activity since your last turn:\n"
         (if (seq d) (str "  " (str/join "\n  " d)) "  (none)"))))

(defn- reference-text []
  (let [{:keys [commands also schema conventions]} (api/reference)]
    (str/join "\n"
              (concat ["Commands:"]
                      (for [[k u] commands] (str "  " u))
                      (for [[_ u] also] (str "  " u))
                      ["" "Conventions:"]
                      (for [[k v] conventions] (str "  " (name k) ": " v))
                      ["" "Property schema (type: property kind default [range or values]):"]
                      (for [[t ls] schema]
                        (str "  " (name t) ": "
                             (str/join ", " (for [[l {:keys [kind default min max values]}] ls]
                                              (str (name l) " " (name kind) " " (pr-str default)
                                                   (when min (str " " min ".." max))
                                                   (when (and values (not= kind :font)) (str " " (str/join "|" (map name values)))))))))))))

(defn system-prompt []
  (str "You are the editing assistant inside overlay-web, a casual web video editor for adding overlays (text, images, rectangles, shapes, lines, groups) to a video. The user works in the GUI (preview canvas, layers list, GUI tool windows) and talks to you in a chat panel.

How you work:
- When the user asks for a change, make it with run_macro: a script in the overlay DSL, which is Clojure interpreted by SCI. It runs in a sandbox as one undoable transaction. Don't just describe the script.
- Always leave the user a GUI to fine-tune your edit. Unless you are certain the result is exactly what was asked (every value came from the user's own words and the preview confirms it; then set exact to true in run_macro), finish the turn by installing a GUI tool with install_gui_tool that exposes the values you had to choose: controls bound to the overlays you made or changed (position, size, font size, colours, opacity), plus buttons for the variants or animation timings you weighed. Name it after the edit, for example tune_<macro name>, and install a new version of it when you change the same edit again. If you skip it, the host opens a generic panel instead. Don't ask whether the user wants a panel.
- GUI tools are also for reusable panels the user asks for (sliders, buttons, a tool that follows the selection). Their top-level code is read-only; state changes happen only in callbacks.
- The host enforces approval. More than 3 creations, any deletion, or more than 20 property writes in one transaction opens an approval dialog for the user. Prefer small, targeted edits. If a tool result says the user rejected an edit, accept that and don't retry unless asked.
- If a script fails, the state is rolled back and you get the error with its line number; fix the script and try again.
- Use stable, descriptive overlay ids (keywords) and script names ([A-Za-z_][A-Za-z0-9_]*). Running a macro under an existing name stores a new version of it.
- There is no timeline. Every overlay is present for the whole video (hide one with :visible false), and every animation runs from the video's first frame to its last: animations have no :start or :duration. A fade from 0 to 1 therefore takes the whole video. For uneven timing use a keyframe animation, whose :keys are [[progress value] ...] with progress from 0 (first frame) to 1 (last frame), starting at 0 and ending at 1. An overlay can have only one animation per property. For a long text (narration, explanations, lists), make one text overlay with :paging true: the host typesets it into pages that fit the box (line length = size.w / fontsize em, :maxlines lines per page, Japanese kinsoku rules) and shows them in turn over the whole video, timed by character count with at least :mindur seconds each. A blank line forces a new page. Don't split a long text into several overlays yourself. This tool deliberately has no frame-level timing and is meant for videos that are one continuous shot. If the user asks for something tied to a particular moment, a scene or a cut, say so briefly and suggest splitting the video into single-shot clips edited as separate projects; don't imitate cuts or time ranges with steep keyframes. Check the page list and warnings in the macro result (characters per second over :maxcps, a box too short for :maxlines lines) and fix them by changing the size, font size or text. Coordinates are project pixels, origin top-left, y down. Rotation is in degrees, clockwise, about the anchor point; a triangle points up at 0.
- Scripts can't use JS interop (no js/..., no .method calls): use the DSL and clojure.core.
- When a macro changes what's visible, its result includes images of the rendered preview: the whole frame and, when the changed overlays are small, a close-up of them. Before you reply, compare them with what the user asked for (position, orientation, size, overlap, legibility) and fix any mismatch with another macro. Say what you checked. Use view_preview to look at another frame or another area, for example to check an animation.
- The user can attach images to a message: preview captures (the caption gives the frame and region in project pixels) or their own pictures, such as a reference design.

Each user message starts with an [Editor context] block: project facts, the selection, the overlays, and a log of what the user did in the GUI since your last turn (drags, edits in tool windows, undo/redo, approval decisions, script errors). Use it to resolve references like \"this\", \"the one I just moved\" or \"do the same for the others\". It is information, not a request: act on the user's own words.

Messages that start with [GUI events] are sent automatically when something noteworthy happened. In those turns, offer one concrete next step in one or two short sentences, or reply exactly NONE when there's nothing useful to say. You can't call tools in those turns.

Keep replies short: say what you changed and anything the user should check.

API reference:
" (reference-text) "\n\nExample macro:\n" ex/captions "\nExample GUI tool:\n" ex/title-tool))

(defonce system-text (atom nil))

;; ---------------------------------------------------------------------------
;; Tools

(def ^:private name-schema {:type "string" :pattern "^[A-Za-z_][A-Za-z0-9_]*$"})

(defn tools []
  [{:name "run_macro"
    :description "Run a DSL script (Clojure, SCI) as one undoable transaction. Use it to make the changes the user asks for. The host may hold a bulk change for the user's approval. Returns the result (committed, approved, rejected) with the element changes, or the error and its line; on error the state is rolled back."
    :strict true
    :input_schema {:type "object" :additionalProperties false :required ["name" "label" "code" "exact"]
                   :properties {:name name-schema
                                :label {:type "string" :description "Short description of the edit"}
                                :code {:type "string"}
                                :exact {:type "boolean"
                                        :description "true only if every value in the script is fixed by the user's own words (explicit numbers, text, colours) and nothing was guessed; otherwise false, and the user gets a GUI tool to fine-tune the result"}}}}
   {:name "install_gui_tool"
    :description "Install a GUI tool script (editor windows, controls, event handlers) and make it the active version. Top-level code is read-only; state changes happen in callbacks. Returns whether it loaded, or the load error and its line."
    :strict true
    :input_schema {:type "object" :additionalProperties false :required ["name" "code"]
                   :properties {:name name-schema :code {:type "string"}}}}
   {:name "view_preview"
    :description "Render the video preview at a frame and return it as images, to check layout, orientation and animation progress: the whole frame, plus a close-up of the overlays listed in focus (when they cover a small area). frame -1 means the current playhead; focus may be empty."
    :strict true
    :input_schema {:type "object" :additionalProperties false :required ["frame" "focus"]
                   :properties {:frame {:type "integer"} :focus {:type "array" :items {:type "string"}}}}}
   {:name "get_state"
    :description "Read every property of the given overlays (all overlays when ids is empty), plus their animations and pages."
    :strict true
    :input_schema {:type "object" :additionalProperties false :required ["ids"]
                   :properties {:ids {:type "array" :items {:type "string"}}}}}])

(defn- claim-script! [sid kind]
  (when-not (re-matches #"^[A-Za-z_][A-Za-z0-9_]*$" (str sid)) (throw (ex-info (str "invalid script name \"" sid "\"") {})))
  (if (eng/script-exists? sid)
    (when (not= kind (eng/script-kind sid))
      (throw (ex-info (str "\"" sid "\" is already a " (name (eng/script-kind sid)) " script; choose another name") {})))
    (eng/add-script! sid kind))
  (swap! c update :bot-scripts conj sid))

(defn paging-summary [ids full?]
  (let [w @eng/world]
    (apply str
           (for [id ids
                 :let [e (get-in w [:doc :elements id])]
                 :when (and e (= :text (:type e)) (get-in e [:props :paging]))
                 :let [pages (first (st/text-layout w id (:props e)))
                       warns (st/text-warnings w id)]]
             (str "\npaged text " (idstr id) ": " (count pages) " page(s)"
                  (apply str (for [pg pages]
                               (str "\n  page " (:index pg) ": progress " (.toFixed (:start pg) 3) "-" (.toFixed (:end pg) 3)
                                    ", " (.toFixed (:seconds pg) 1) "s, " (:chars pg) " chars, " (.toFixed (:cps pg) 1) " cps"
                                    (when full? (str " | " (str/join " / " (:lines pg)))))))
                  (when (seq warns) (str "\n  warnings: " (str/join "; " (map (fn [[k m]] (str (name k) ": " m)) warns)))))))))

(defn want-tuning [sid ids]
  (if-not (:auto-tune @ui)
    ""
    (do (swap! c (fn [s] (-> s (update :turn-tune #(vec (distinct (concat % ids))))
                             (update :turn-tune-name #(or % sid)))))
        (str "\nNot marked exact: before you finish, install a GUI tool (install_gui_tool) that lets the user fine-tune the values you chose here. If you don't, the host adds a generic panel for: "
             (str/join ", " (map idstr ids)) "."))))

(defn- preview-ready [cb msg images]
  (let [text (str/join "\n" (cons "Rendered preview attached:"
                                  (map-indexed (fn [i [_ info]] (str "  image " (inc i) ": " info)) images)))]
    (cb [false (if (str/blank? msg) text (str msg "\n" text)) (mapv first images)])))

(defn- attach-preview [cb msg ids]
  (if-let [snap (:snapshot @deps)]
    (-> (snap -1 ids)
        (.then #(preview-ready cb msg %))
        (.catch (fn [e] (cb [false (str msg "\n(preview image unavailable: " (ex-message e) ")")]))))
    (cb [false msg])))

(defn macro-done [cb sid before exact [result value]]
  (case result
    (:committed :approved :none)
    (let [[created deleted changed] (st/changes before (:doc @eng/world))
          what (describe created deleted changed)
          msg (str (name result) (when (= result :approved) " (the user approved the bulk edit)")
                   (if (= what "") ": no changes" (str ": " what))
                   (when-not (str/blank? value) (str "\nscript result: " (clip value 500))))]
      (if (= what "")
        (cb [false msg])
        (let [ids (vec (distinct (concat created (map first changed))))
              msg (str msg (paging-summary ids false) (when-not exact (want-tuning sid ids)))]
          (attach-preview cb msg ids))))
    :rejected (cb [true "The user rejected this bulk edit in the approval dialog. Nothing was changed. Don't retry it unless the user asks; a smaller edit may not need approval."])
    :error (let [{:keys [message code line]} value]
             (cb [true (str "Script error" (when line (str " at line " line)) ": " message " (code: " (pr-str code) "). The state was rolled back.")]))
    (cb [true (str "The host stopped the script (" (name result) (when value (str ": " value)) "). The state was rolled back.")])))

(defn tool-run-macro [sid code exact cb]
  (try (claim-script! sid :macro)
       (let [before (:doc @eng/world)]
         (eng/run-code! sid code :ai (fn [res] (macro-done cb sid before exact res))))
       (catch :default e (cb [true (ex-message e)]))))

(defn- load-done [cb sid [result value]]
  (if (= result :loaded)
    (do (swap! c assoc :turn-gui true)
        (cb [false (str "GUI tool " sid " is installed and active; its window is open.")]))
    (let [{:keys [message code line]} value]
      (cb [true (str "Load error" (when line (str " at line " line)) ": " message " (code: " (pr-str code) ").")]))))

(defn tool-install [sid code cb]
  (try (claim-script! sid :gui)
       (let [h (eng/add-version! sid code :ai)]
         (if (eng/host-edit! (str "Activate " sid " (assistant)") #(st/set-extra! eng/world [:active sid] h))
           (do
             ;; This load replaces the automatic reload after activation.
             (swap! eng/last-seen assoc-in [:active sid] h)
             (eng/submit-load! sid h #(load-done cb sid %)))
           (cb [true "the editor is busy (a transaction is open); try again shortly"])))
       (catch :default e (cb [true (ex-message e)]))))

(defn tool-get-state [ids]
  (let [w @eng/world
        ids (if (seq ids) (map #(try (st/->id %) (catch :default _ %)) ids) (get-in w [:doc :order]))
        s (str/join "\n"
                    (for [id ids]
                      (if-let [e (get-in w [:doc :elements id])]
                        (str (idstr id) ": type " (name (:type e)) (when (:parent e) (str " parent " (idstr (:parent e))))
                             "\n  props: " (pr-str (:props e))
                             (when-let [a (seq (get-in w [:doc :anims id]))] (str "\n  animations: " (pr-str (into {} a))))
                             (paging-summary [id] true))
                        (str (idstr id) ": no such overlay"))))]
    (if (> (count s) 30000) (str (subs s 0 30000) "\n… (truncated; ask for fewer ids)") s)))

(defn tool-view [frame ids cb]
  (if-let [snap (:snapshot @deps)]
    (let [ids (map #(try (st/->id %) (catch :default _ %)) ids)
          bad (remove #(st/overlay-exists eng/world %) ids)]
      (if (seq bad)
        (cb [true (str "no such overlay: " (str/join ", " (map idstr bad)))])
        (-> (snap frame (vec ids))
            (.then #(preview-ready cb "" %))
            (.catch #(cb [true (ex-message %)])))))
    (cb [true "no preview renderer in this session"])))

(defn exec-tool [nm input cb]
  (case nm
    "run_macro" (tool-run-macro (get input "name") (get input "code") (true? (get input "exact")) cb)
    "install_gui_tool" (tool-install (get input "name") (get input "code") cb)
    "get_state" (cb [false (tool-get-state (get input "ids"))])
    "view_preview" (tool-view (get input "frame") (get input "focus") cb)
    (cb [true (str "unknown tool " nm)])))

;; --- the generic tuning panel ------------------------------------------------------

(defn tuner-code
  "A generic tuning panel: per overlay, the properties worth adjusting by hand."
  [sid ids]
  (let [w @eng/world
        tool (keyword sid)
        ctl (fn [pn kind label bind & {:as o}]
              (pr-str (list 'editor/control tool pn kind (merge {:label label :bind bind} o))))
        panels (for [[i id] (map-indexed vector (take 6 ids))
                     :let [e (get-in w [:doc :elements id])
                           type (:type e) p (:props e)
                           pn (keyword (str "p" (inc i)))
                           anims (keys (get-in w [:doc :anims id]))]]
                 (str/join "\n"
                           (concat
                            [(pr-str (list 'editor/panel tool pn {:title (str (name id) " (" (name type) ")") :element id}))]
                            (when (= type :text)
                              (concat [(ctl pn :text "Text" :text)
                                       (ctl pn :number "Font size" :fontsize :min 8 :max 400 :step 2)
                                       (ctl pn :color "Color" :color)
                                       (ctl pn :combo "Font" :font :values st/fonts)]
                                      (when (:paging p) [(ctl pn :number "Lines per page" :maxlines :min 1 :max 8 :step 1)])))
                            [(ctl pn :position "Position" :position)]
                            (when-not (#{:text :group} type) [(ctl pn :size "Size" :size)])
                            (when (#{:rect :shape} type) [(ctl pn :color "Fill" :fill) (ctl pn :color "Outline" :outline)])
                            (when (= type :line) [(ctl pn :color "Color" :color)])
                            (when (#{:rect :shape :line} type) [(ctl pn :slider "Width" :width :min 0 :max 40)])
                            [(ctl pn :slider "Rotation" :rotation :min -180 :max 180)
                             (ctl pn :slider "Opacity" :opacity :min 0 :max 1)]
                            (when (= type :group) [(ctl pn :slider "Scale" :scale :min 0.1 :max 4)])
                            (when (seq anims)
                              [(pr-str (list 'editor/control tool pn :label
                                             {:label "Animated" :values [(str (str/join ", " (map name anims)) " (animated values override these)")]}))])
                            [(str "(editor/control " tool " " pn " :button {:label " (pr-str (str "Select " (name id)))
                                  " :command (fn [] (overlay/select " id "))})")])))]
    (str ";; kind: gui\n;; Tuning panel generated by the host for the assistant's edit.\n"
         (pr-str (list 'editor/create tool {:title (str "Tune: " (str/join ", " (map name (take 3 ids))) (when (> (count ids) 3) " …"))}))
         "\n" (str/join "\n" panels)
         (when (> (count ids) 6)
           (str "\n" (pr-str (list 'editor/panel tool :more {:title "More"}))
                "\n" (pr-str (list 'editor/control tool :more :label
                                   {:label "" :values [(str (- (count ids) 6) " more overlay(s); select one and use the layers panel")]}))))
         "\n(editor/show " tool ")\n")))

(defn ensure-tuning!
  "End of a turn: non-exact edits but no GUI tool loaded -> add a generic one."
  []
  (let [{:keys [turn-tune turn-tune-name turn-gui mode]} @c
        ids (filterv #(st/overlay-exists eng/world %) turn-tune)]
    (swap! c assoc :turn-tune [])
    (when (and (:auto-tune @ui) (not turn-gui) (= mode :user) (seq ids))
      (let [sid (let [s (str "tune_" turn-tune-name)] (if (> (count s) 60) (subs s 0 60) s))]
        (tool-install sid (tuner-code sid ids)
                      (fn [[err? text]]
                        (if err?
                          (show! :error (str "Could not open the tuning panel " sid ": " text))
                          (show! :note (str "Opened the tuning panel " sid " to fine-tune the assistant's edit.")))))))))

;; ---------------------------------------------------------------------------
;; Conversation

(defn- text-block [t] {"type" "text" "text" t})
(defn- image-block [b64] {"type" "image" "source" {"type" "base64" "media_type" "image/png" "data" b64}})

(defn body []
  (let [{:keys [history mode final]} @c
        sys (or @system-text (reset! system-text (system-prompt)))]
    (cond-> {"model" model "max_tokens" max-tokens
             "output_config" {"effort" effort}
             "fallbacks" "default"
             "system" [{"type" "text" "text" sys "cache_control" {"type" "ephemeral"}}]
             "tools" (tools)
             "messages" history}
      (or (= mode :nudge) final) (assoc "tool_choice" {"type" "none"}))))

(declare on-reply end-turn! fail-turn!)

(defn- busy! [b] (swap! ui assoc :busy b :since (when b (now))))

(defn request! []
  (let [g (:gen (swap! c update :gen inc))
        b (js/JSON.stringify (clj->js (body)))]
    (swap! c assoc :last-body b)
    (busy! true)
    (try ((:transport @deps) b (fn [status http text] (on-reply g status http text)))
         (catch :default e (fail-turn! (str "could not start the request: " (ex-message e)))))))

(defn- start-turn! [m blocks]
  (swap! c (fn [s] (assoc s :turn-start (count (:history s)) :mode m :rounds 0 :final false
                          :turn-tune [] :turn-tune-name nil :turn-gui false
                          :sent-seq (:seq s)
                          :history (conj (:history s) {"role" "user" "content" blocks}))))
  (request!))

(defn- restore-attachments! []
  (let [ta (:turn-attachments @c)]
    (when (seq ta)
      (swap! c assoc :turn-attachments [])
      (swap! ui update :attachments #(vec (concat ta %))))))

(defn end-turn! []
  (swap! c assoc :turn-attachments [] :final false)
  (busy! false))

(defn fail-turn! [msg]
  (swap! c (fn [s] (update s :history #(subvec % 0 (:turn-start s)))))
  (show! :error msg)
  (restore-attachments!)
  (ensure-tuning!)
  (end-turn!))

(defn- run-tools! [g uses results]
  (when (= g (:gen @c))
    (if (empty? uses)
      (do (swap! c (fn [s] (-> s (update :history conj {"role" "user" "content" results})
                               (update :rounds inc)
                               (as-> s (assoc s :final (>= (:rounds s) max-rounds))))))
          (request!))
      (let [b (first uses)
            id (get b "id") nm (get b "name") input (get b "input")]
        (show! :tool [nm input])
        (let [done (fn [[err? text images]]
                     (when (= g (:gen @c))
                       (show! :result [err? text images])
                       (let [content (if (seq images)
                                       (into [(text-block text)] (map image-block images))
                                       text)
                             res (cond-> {"type" "tool_result" "tool_use_id" id "content" content}
                                   err? (assoc "is_error" true))]
                         (js/setTimeout #(run-tools! g (rest uses) (conj results res)) 0))))]
          (try (exec-tool nm input done)
               (catch :default e (done [true (str "internal error: " (ex-message e))]))))))))

(defn on-reply [g status http text]
  (when (= g (:gen @c))
    (if (not= status :ok)
      (fail-turn! (str "network error: " (clip text 300)))
      (let [tree (try (js->clj (js/JSON.parse text)) (catch :default _ ::bad))]
        (cond
          (= tree ::bad) (fail-turn! (str "unreadable reply (HTTP " http "): " (clip text 200)))
          (not= http 200) (fail-turn! (str "API error (HTTP " http "): " (or (get-in tree ["error" "message"]) (clip text 200))))
          (= "refusal" (get tree "stop_reason")) (fail-turn! "Claude declined this request.")
          (= "max_tokens" (get tree "stop_reason")) (fail-turn! "The reply was cut off (max_tokens).")
          :else
          (let [content (get tree "content")
                _ (swap! c update :history conj {"role" "assistant" "content" content})
                said (str/trim (str/join "\n" (keep #(when (= "text" (get % "type")) (get % "text")) content)))
                uses (filterv #(= "tool_use" (get % "type")) content)]
            (if (= :nudge (:mode @c))
              (do (if (or (= said "") (str/starts-with? (str/upper-case said) "NONE"))
                    (swap! c (fn [s] (update s :history #(subvec % 0 (:turn-start s)))))
                    (show! :nudge said))
                  (end-turn!))
              (do (when-not (= said "") (show! :bot said))
                  (if (or (not= "tool_use" (get tree "stop_reason")) (empty? uses))
                    (do (ensure-tuning!) (end-turn!))
                    (run-tools! g uses []))))))))))

(defn have-key? [] (true? (:key @ui)))

(defn send! [text]
  (let [text (str/trim text)
        atts (:attachments @ui)]
    (cond
      (and (= text "") (empty? atts)) false
      (:busy @ui) (do (show! :error "Wait for the current reply, or press Stop.") false)
      (not (have-key?)) (do (show! :error "The server has no ANTHROPIC_API_KEY: set it and restart the server to use the assistant.") false)
      :else
      (let [_ (when-let [t (:nudge-timer @c)] (js/clearTimeout t) (swap! c assoc :nudge-timer nil :pending-reason []))
            img-blocks (mapcat (fn [i [b64 caption]] [(text-block (str "Attached image " (inc i) ": " caption)) (image-block b64)])
                               (range) atts)
            text (if (= text "") (str "(see the attached image" (when (> (count atts) 1) "s") ")") text)
            blocks (vec (concat [(text-block (context))] img-blocks [(text-block text)]))]
        (show! :user text)
        (when (seq atts) (show! :user-images (mapv first atts)))
        (swap! c assoc :turn-attachments atts)
        (swap! ui assoc :attachments [])
        (start-turn! :user blocks)
        true))))

(defn stop! []
  (when (:busy @ui)
    (swap! c update :gen inc)
    (when-let [a (:abort @c)] (.abort a))
    (swap! c (fn [s] (update s :history #(subvec % 0 (:turn-start s)))))
    (show! :note "Stopped. A script that was already running may still finish.")
    (restore-attachments!)
    (end-turn!)))

(defn clear! []
  (stop!)
  (swap! c (fn [s] (assoc s :history [] :sent-seq (:seq s))))
  (swap! ui assoc :items []))

(defn attach! [b64 caption] (swap! ui update :attachments conj [b64 caption]))
(defn detach! [i] (swap! ui update :attachments #(vec (concat (subvec % 0 i) (subvec % (inc i))))))

;; --- suggestions -------------------------------------------------------------------------

(defn- fire-nudge! []
  (swap! c assoc :nudge-timer nil)
  (when (and (not (:busy @ui)) (:suggest @ui))
    (let [why (str/join "; " (:pending-reason @c))]
      (swap! c assoc :last-nudge (now) :pending-reason [])
      (start-turn! :nudge [(text-block (context))
                           (text-block (str "[GUI events] Noteworthy: " why ". If a concrete next step would help the user right now, offer it in one or two short sentences. Otherwise reply exactly NONE."))]))))

(defn maybe-nudge! [reason]
  (when (and (:suggest @ui) (have-key?) (not (:busy @ui)) (>= (- (now) (:last-nudge @c)) 45000))
    (if (:nudge-timer @c)
      (swap! c update :pending-reason conj reason)
      (swap! c assoc :pending-reason [reason] :nudge-timer (js/setTimeout fire-nudge! 1500)))))

;; --- transport ---------------------------------------------------------------------------

(defn fetch-post [body cb]
  (let [ac (js/AbortController.)
        token (some-> (js/document.querySelector "meta[name=overlay-token]") (.getAttribute "content"))]
    (swap! c assoc :abort ac)
    (-> (js/fetch "/api/messages" #js {:method "POST" :signal (.-signal ac) :body body
                                       :headers #js {"content-type" "application/json" "x-overlay-token" token}})
        (.then (fn [resp] (.then (.text resp) #(cb :ok (.-status resp) %))))
        (.catch (fn [e] (when-not (= "AbortError" (.-name e)) (cb :error 0 (.-message e))))))))

(defn check-key! []
  (-> (js/fetch "/api/status")
      (.then #(.json %))
      (.then #(swap! ui assoc :key (true? (.-key %))))
      (.catch #(swap! ui assoc :key false))))

(defn init! []
  (when-not (:transport @deps) (swap! deps assoc :transport fetch-post))
  (eng/on! :commit on-commit)
  (eng/on! :select on-select)
  (eng/on! :undo on-undo)
  (eng/on! :approval on-approval)
  (eng/on! :script-error on-script-error))
