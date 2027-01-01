(ns overlay.host.ui
  "The main window: toolbar, preview and transport, layers, the chat pane,
  GUI tool windows, the Scripts window and the approval dialog."
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [overlay.state :as st]
            [overlay.examples :as ex]
            [overlay.host.engine :as eng]
            [overlay.host.chat :as chat]
            [overlay.host.preview :as preview]
            [overlay.host.project :as project]
            [overlay.host.video :as video]))

(defonce ui (r/atom {:scripts-open false :script-sel nil :version-sel nil :draft nil
                     :windows {} :log-open false :export nil :chat-input ""}))

(defn- file-button [label accept on-file & [id]]
  (let [input (atom nil)]
    (fn [label accept on-file]
      [:<>
       [:input {:type "file" :accept accept :style {:display "none"} :id id
                :ref #(reset! input %)
                :on-change (fn [e] (when-let [f (aget (.. e -target -files) 0)] (on-file f)) (set! (.. e -target -value) ""))}]
       [:button {:on-click #(.click @input)} label]])))

;; ---------------------------------------------------------------------------
;; Export

(defn export! [& [{:keys [max-frames]}]]
  (swap! ui assoc :export {:pct 0})
  (eng/log! :info "export started")
  (-> (video/export! {:max-frames max-frames
                      :on-progress #(swap! ui assoc-in [:export :pct] (js/Math.round (* 100 %)))})
      (.then (fn [buf]
               (swap! ui assoc :export nil :last-export buf)
               (eng/log! :info (str "export finished: " (js/Math.round (/ (.-byteLength buf) 1024)) " KB"))
               (eng/fire-event! :render :ok)
               (when-not (:selftest @eng/app)
                 (video/download! buf (str (project/project-name) "-overlay.mp4")))
               buf))
      (.catch (fn [e]
                (swap! ui assoc :export nil)
                (eng/log! :error (str "export failed: " (ex-message e)))
                (eng/fire-event! :render :error)
                nil))))

;; ---------------------------------------------------------------------------
;; Toolbar and transport

(defn- change-fps! []
  (when-let [r (js/prompt "Project frame rate (e.g. 30, 25, 30000/1001):" (st/fps-string @eng/world))]
    (let [old (st/fps-string @eng/world)
          f (:playhead @eng/app)
          res (atom nil)]
      (when (eng/host-edit! (str "Frame rate " old " -> " r) #(reset! res (st/convert-fps! eng/world r)))
        (let [[n d] @res] (eng/set-playhead! (js/Math.round (/ (* f n) d))))
        (eng/fire-event! :framerate (st/fps-string @eng/world))
        (eng/log! :info (str "frame rate changed: " old " -> " (st/fps-string @eng/world) " (undoable)"))))))

(defn- toggle-mode! []
  (let [w @eng/world]
    (if (= :frame (st/mode w))
      (when (eng/host-edit! "Switch to Video Mode" #(st/video-mode eng/world))
        (eng/log! :info "Video Mode: the clip's moving picture is back (undoable)"))
      (let [f (:playhead @eng/app)]
        (when (eng/host-edit! (str "Switch to Single-Frame Mode (frame " f ")") #(st/hold-frame eng/world f))
          (eng/log! :info (str "Single-Frame Mode: holding frame " f " for the whole clip; the audio is unchanged (undoable)")))))))

(defn toolbar []
  (let [w @eng/world
        busy (:busy @eng/app)]
    [:div.toolbar
     [:button {:on-click #(when (or (not (project/unsaved?)) (js/confirm "Discard unsaved changes?")) (project/new!))} "New"]
     [file-button "Open Project…" ".edn,application/edn" project/open!]
     [:button {:on-click project/save!} "Save Project"]
     [:span.sep]
     [file-button "Open Video…" "video/*,.mp4,.mov,.webm,.mkv" project/open-video! "open-video"]
     [file-button "Import Image…" "image/*" project/import-image! "import-image"]
     [:span.sep]
     [:button {:on-click eng/undo! :disabled (empty? (:undo w)) :title "Undo (⌘Z)"} "Undo"]
     [:button {:on-click eng/redo! :disabled (empty? (:redo w)) :title "Redo (⇧⌘Z)"} "Redo"]
     [:button {:on-click #(swap! ui assoc :scripts-open true)} "Scripts"]
     [:button {:on-click change-fps! :title "Change the project frame rate"} (str (st/fps-string w) " fps")]
     (if (= :frame (st/mode w))
       [:button.mode-on {:on-click toggle-mode! :title "Show the clip's moving picture again"} "Switch to Video Mode"]
       [:button {:on-click toggle-mode! :title "Hold the frame under the playhead as the picture for the whole clip. The audio and length don't change."}
        "Switch to Single-Frame Mode"])
     [:span.sep]
     (if-let [{:keys [pct]} (:export @ui)]
       [:<> [:span.status (str "Exporting… " pct "%")] [:button {:on-click video/cancel-export!} "Cancel"]]
       [:button {:on-click #(export!) :title "Render an MP4 with the overlays burnt in"} "Export MP4"])
     [:span.grow]
     (when busy [:span.status busy])
     [:span.status (str (count (get-in w [:doc :order])) " overlays")]]))

(defn transport []
  (let [{:keys [playhead playing]} @eng/app
        w @eng/world
        n (st/frames w)]
    [:div.transport
     [:button.play {:on-click #(if playing (video/pause!) (video/play!))} (if playing "❚❚" "▶")]
     [:input.scrub {:type "range" :min 0 :max (dec n) :step 1 :value playhead
                    :on-change (fn [e] (video/pause!) (eng/set-playhead! (js/parseInt (.. e -target -value))) (eng/changed!))}]
     [:span.frameinfo (str "frame " playhead " / " n " · " (.toFixed (* 100 (st/progress w playhead)) 1) "% · "
                           (st/fps-string w) " fps")]
     (when (= :frame (st/mode w))
       [:span.mode-badge {:title "Single-Frame Mode: this frame is the picture for the whole clip"}
        (str "holding frame " (st/held-frame w))])
     [:button {:on-click preview/capture-begin! :title "Drag a region of the preview (or click for the whole frame) to show it to the assistant"}
      "Capture…"]]))

(defn preview-pane []
  (r/create-class
   {:display-name "preview"
    :component-did-mount (fn [_] (preview/redraw!))
    :reagent-render
    (fn []
      (let [cap @preview/capture-ui]
        [:div.preview {:class (when (= :select (:mode cap)) "capturing")}
         [:canvas {:ref #(swap! preview/pv assoc :canvas %)
                   :on-pointer-down preview/on-down :on-pointer-move preview/on-move :on-pointer-up preview/on-up
                   :on-double-click #(swap! ui assoc :focus-tool true)}]
         (when (= :select (:mode cap))
           [:div.hint "Drag a region, or click for the whole frame. Esc cancels."])]))}))

;; ---------------------------------------------------------------------------
;; Layers

(defn layers []
  (let [w @eng/world
        sel (set (:selection w))
        doc (:doc w)]
    [:div.layers
     [:div.panel-title "Layers" [:span.grow]
      [:button.small {:disabled (empty? sel) :title "Delete the selection (Delete)"
                      :on-click #(eng/host-edit! (str "Delete " (str/join ", " (map name (:selection w))))
                                                 (fn [] (apply st/overlay-delete eng/world (:selection w))))}
       "Delete"]]
     [:ul
      (for [id (reverse (:order doc))
            :let [e (get-in doc [:elements id])
                  depth (count (take-while some? (iterate #(get-in doc [:elements % :parent]) (:parent e))))]]
        ^{:key id}
        [:li {:class (when (sel id) "sel") :style {:padding-left (+ 6 (* 14 depth))}
              :on-click #(eng/select! [id])}
         [:span.id (name id)] [:span.type (name (:type e))]
         (when-not (get-in e [:props :visible]) [:span.type "hidden"])])]]))

;; ---------------------------------------------------------------------------
;; GUI tool windows

(defn- coerce [world id prop raw]
  (let [info (st/property-info (atom world) id prop)]
    (case (:type info)
      :double (let [v (js/parseFloat raw)] (if (js/isNaN v) raw v))
      :int (let [v (js/parseFloat raw)] (if (and (not (js/isNaN v)) (integer? v)) v raw))
      :bool (boolean raw)
      :enum (keyword raw)
      raw)))

(defn- bound-path [panel {:keys [bind]}]
  (cond (nil? bind) nil
        (:element panel) [(:element panel) bind]
        :else bind))

(defn- current [world [id prop]]
  (try [true (st/overlay-get (atom world) id prop)] (catch :default _ [false nil])))

(defn- commit-input [sid path world]
  (fn [e]
    (let [[id prop] path
          raw (.. e -target -value)]
      (when-let [err (eng/bind-set! sid path (coerce world id prop raw))]
        (eng/log! :warning err)
        (swap! ui update :rev (fnil inc 0))))))

(defn- number-input [sid path world v ok attrs]
  [:input (merge {:type "number" :key (str v (:rev @ui)) :default-value (if (number? v) (js/Number (.toFixed v 3)) v) :disabled (not ok)
                  :on-blur (commit-input sid path world)
                  :on-key-down #(when (= "Enter" (.-key %)) (.blur (.-target %)))}
                 attrs)])

(defn- hexish [c] (if (re-matches #"#[0-9a-f]{6}([0-9a-f]{2})?" (str c)) (subs c 0 7) "#ffffff"))

(defn control [sid panel {:keys [kind label min max step values cmd] :as ctl}]
  (let [world @eng/world
        path (bound-path panel ctl)
        [ok v] (if path (current world path) [true nil])]
    [:div.ctl
     (when-not (#{:button :layerlist} kind) [:label label])
     (case kind
       :slider [:span.slider
                [:input {:type "range" :min (or min 0) :max (or max 100) :step (or step "any") :value (if (number? v) v 0)
                         :disabled (not ok)
                         :on-pointer-down #(eng/gesture-begin! sid)
                         :on-pointer-up #(eng/gesture-end! sid)
                         :on-change (fn [e] (eng/bind-set! sid path (js/parseFloat (.. e -target -value))))}]
                [:span.val (if (number? v) (chat/fmtnum v) "")]]
       :number (number-input sid path world v ok {:step (or step "any") :min min :max max})
       :text [:input {:type "text" :key (str v (:rev @ui)) :default-value (str v) :disabled (not ok)
                      :on-blur (commit-input sid path world)
                      :on-key-down #(when (= "Enter" (.-key %)) (.blur (.-target %)))}]
       :color [:span.color
               [:input {:type "text" :key (str v) :default-value (str v) :disabled (not ok) :size 10
                        :on-blur (commit-input sid path world)
                        :on-key-down #(when (= "Enter" (.-key %)) (.blur (.-target %)))}]
               [:input {:type "color" :value (hexish v) :disabled (not ok)
                        :on-change #(eng/bind-set! sid path (.. % -target -value))}]]
       :check [:input {:type "checkbox" :checked (boolean v) :disabled (not ok)
                       :on-change #(eng/bind-set! sid path (.. % -target -checked))}]
       :combo [:select {:value (if (keyword? v) (name v) (str v)) :disabled (not ok)
                        :on-change #(let [x (.. % -target -value)]
                                      (eng/bind-set! sid path (if (keyword? (first values)) (keyword x) x)))}
               (for [x values] ^{:key (str x)} [:option {:value (if (keyword? x) (name x) (str x))} (if (keyword? x) (name x) (str x))])]
       (:position :size)
       (let [[a b] (if (= kind :position) [:x :y] [:w :h])
             [id prop] path
             base (name prop)]
         [:span.pair
          (for [sub [a b]
                :let [p [id (keyword (str base "." (name sub)))]
                      [ok2 v2] (current world p)]]
            ^{:key sub} [:span (name sub) " " (number-input sid p world v2 ok2 {:step 1})])])
       :button [:button {:on-click #(eng/send! {:type :invoke :cmd cmd :args []})} label]
       :layerlist [:ul.layerlist
                   (for [id (reverse (get-in world [:doc :order]))]
                     ^{:key id} [:li {:class (when (some #{id} (:selection world)) "sel") :on-click #(eng/select! [id])}
                                 (name id) " (" (name (get-in world [:doc :elements id :type])) ")"])]
       :label [:span.note (str/join " " values)]
       [:span (str "unknown control " kind)])]))

(defonce ^:private window-seq (atom 0))

(defn- new-window-pos []
  ;; Cascade new tool windows from the right edge of the preview.
  (let [i (mod (swap! window-seq inc) 8)
        right (- js/window.innerWidth 560)]
    [(max 20 (- right 380 (* 28 i))) (+ 70 (* 28 i))]))

(defn tool-window [sid nm {:keys [title panels]}]
  (let [k [sid nm]
        pos (or (get-in @ui [:windows k]) (let [p (new-window-pos)] (swap! ui assoc-in [:windows k] p) p))
        collapsed (get-in @ui [:collapsed k])
        start-drag (fn [e]
                     (let [x0 (.-clientX e) y0 (.-clientY e) [px py] pos
                           move (fn [ev] (swap! ui assoc-in [:windows k] [(+ px (- (.-clientX ev) x0)) (+ py (- (.-clientY ev) y0))]))
                           up (fn up [_] (.removeEventListener js/window "pointermove" move) (.removeEventListener js/window "pointerup" up))]
                       (.addEventListener js/window "pointermove" move)
                       (.addEventListener js/window "pointerup" up)))]
    [:div.toolwin {:style {:left (first pos) :top (second pos)}
                   :on-pointer-down #(swap! ui assoc :front k)
                   :class (when (= k (:front @ui)) "front")}
     [:div.toolwin-title {:on-pointer-down start-drag}
      [:span title] [:span.grow] [:span.sid sid]
      [:button.small {:title (if collapsed "Expand" "Collapse") :on-pointer-down #(.stopPropagation %)
                      :on-click #(swap! ui update-in [:collapsed k] not)} (if collapsed "▸" "▾")]
      [:button.small {:title "Close (the tool stays active)" :on-pointer-down #(.stopPropagation %)
                      :on-click #(swap! eng/app assoc-in [:editors sid nm :visible] false)} "×"]]
     (for [[pid p] (when-not collapsed panels)]
       ^{:key pid}
       [:fieldset [:legend (:title p) (when (:element p) [:span.el (str " · " (name (:element p)))])]
        (for [[i ctl] (map-indexed vector (:controls p))]
          ^{:key i} [control sid p ctl])])]))

(defn tool-windows []
  [:<>
   (for [[sid eds] (:editors @eng/app)
         [nm e] eds
         :when (:visible e)]
     ^{:key (str sid nm)} [tool-window sid nm e])])

;; ---------------------------------------------------------------------------
;; Chat

(defn- thumb [b64] [:img.thumb {:src (str "data:image/png;base64," b64)}])

(defn chat-item [{:keys [kind data]}]
  (case kind
    :user [:div.msg.user [:b "You"] [:div data]]
    :user-images [:div.msg.user (for [[i b] (map-indexed vector data)] ^{:key i} [thumb b])]
    :bot [:div.msg.bot data]
    :nudge [:div.msg.nudge [:b "Suggestion: "] data]
    :tool (let [[nm input] data]
            [:details.msg.tool [:summary (str "⚙ " nm (when-let [n (get input "name")] (str " " n))
                                              (when-let [l (get input "label")] (str " — " l))
                                              (when (true? (get input "exact")) " (exact)"))]
             [:pre (or (get input "code") (js/JSON.stringify (clj->js input) nil 1))]])
    :result (let [[err? text images] data]
              [:div.msg {:class (if err? "error" "result")}
               [:pre text]
               (for [[i b] (map-indexed vector images)] ^{:key i} [thumb b])])
    :error [:div.msg.error data]
    :note [:div.msg.note data]
    [:div.msg (str data)]))

(defn chat-pane []
  (let [{:keys [items busy attachments key suggest auto-tune since]} @chat/ui
        send #(when (chat/send! (:chat-input @ui)) (swap! ui assoc :chat-input ""))]
    [:div.chat
     [:div.panel-title "Assistant" [:span.grow]
      [:label.small [:input {:type "checkbox" :checked suggest :on-change #(swap! chat/ui update :suggest not)}] "Suggestions"]
      [:label.small {:title "After an edit that is not exact, the assistant leaves a GUI tool for fine-tuning"}
       [:input {:type "checkbox" :checked auto-tune :on-change #(swap! chat/ui update :auto-tune not)}] "Tuning panels"]
      [:button.small {:on-click chat/clear!} "Clear"]]
     [:div.transcript {:ref #(when % (set! (.-scrollTop %) (.-scrollHeight %)))}
      (case key
        nil [:div.msg.note "Checking the server…"]
        false [:div.msg.note "The server has no ANTHROPIC_API_KEY, so the assistant is off. Restart it with ANTHROPIC_API_KEY set, then reload."]
        (when (empty? items)
          [:div.msg.note "Ask for an edit, e.g. \"add a lower-third title that fades in\". The assistant also sees what you do in the editor. Your project state and GUI activity are sent to Anthropic with each message."]))
      (for [[i it] (map-indexed vector items)] ^{:key i} [chat-item it])]
     (when (seq attachments)
       [:div.attachments
        (for [[i [b64 caption]] (map-indexed vector attachments)]
          ^{:key i} [:span.att {:title caption} [thumb b64] [:button.small {:on-click #(chat/detach! i)} "×"]])])
     [:textarea {:rows 3 :value (:chat-input @ui) :placeholder "Message the assistant (Enter sends, Shift-Enter for a new line)"
                 :on-change #(swap! ui assoc :chat-input (.. % -target -value))
                 :on-key-down #(when (and (= "Enter" (.-key %)) (not (.-shiftKey %)) (not (.-isComposing %)))
                                 (.preventDefault %) (send))}]
     [:div.chat-buttons
      [:button {:on-click send :disabled busy} "Send"]
      [:button {:on-click chat/stop! :disabled (not busy)} "Stop"]
      [:button {:on-click #(-> (preview/preview-images -1 []) (.then (fn [[[b64 info]]] (chat/attach! b64 info))))}
       "Attach Preview"]
      (when busy [:span.status (str "Waiting " (js/Math.round (/ (- (js/Date.now) (or since 0)) 1000)) " s…")])]]))

;; ---------------------------------------------------------------------------
;; Dialogs

(defn approval-modal []
  (when-let [{:keys [title text]} (:approval @eng/app)]
    [:div.modal-bg
     [:div.modal
      [:h3 title]
      [:pre text]
      [:div.buttons
       [:button {:on-click #(eng/decide! :reject)} "Reject"]
       [:button.primary {:on-click #(eng/decide! :approve)} "Approve"]]]]))

(defn capture-popup []
  (let [cap @preview/capture-ui
        q (r/atom "")]
    (when (= :done (:mode cap))
      [:div.modal-bg
       [:div.modal
        [:h3 "Capture"]
        [:img.capture {:src (str "data:image/png;base64," (:b64 cap))}]
        [:div.note (:info cap)]
        [:textarea {:rows 2 :placeholder "Ask about this capture (optional)" :on-change #(reset! q (.. % -target -value))}]
        [:div.buttons
         [:button {:on-click #(reset! preview/capture-ui nil)} "Cancel"]
         [:button {:on-click #(do (chat/attach! (:b64 cap) (:info cap)) (reset! preview/capture-ui nil))} "Attach to Chat"]
         [:button.primary {:on-click #(do (chat/attach! (:b64 cap) (:info cap)) (reset! preview/capture-ui nil)
                                          (chat/send! @q))} "Ask Claude"]]]])))

(defn- script-row [sid {:keys [kind]}]
  (let [act (eng/active sid)]
    [:li {:class (when (= sid (:script-sel @ui)) "sel")
          :on-click #(swap! ui assoc :script-sel sid :version-sel (or act (last (eng/versions sid))) :draft nil)}
     [:span.id sid] [:span.type (name kind)] (when-not act [:span.type "inactive"])]))

(defn scripts-modal []
  (when (:scripts-open @ui)
    (let [{:keys [script-sel version-sel draft]} @ui
          scripts (:scripts @eng/project)
          v (when (and script-sel version-sel) (eng/version script-sel version-sel))
          text (or draft (:text v) "")]
      [:div.modal-bg
       [:div.modal.wide
        [:h3 "Scripts" [:span.grow] [:button.small {:on-click #(swap! ui assoc :scripts-open false)} "Close"]]
        [:div.scripts
         [:div.col
          [:ul.list (for [[sid s] (sort-by (comp :order val) scripts)] ^{:key sid} [script-row sid s])]
          [:div.buttons
           [:button {:on-click #(when-let [n (js/prompt "New script name ([A-Za-z_][A-Za-z0-9_]*):")]
                                  (let [gui (js/confirm "Is it a GUI tool? (OK = GUI tool, Cancel = macro)")]
                                    (try (eng/add-script! n (if gui :gui :macro))
                                         (let [h (eng/add-version! n (str ";; kind: " (if gui "gui" "macro") "\n") :human)]
                                           (swap! ui assoc :script-sel n :version-sel h :draft nil))
                                         (catch :default e (js/alert (ex-message e))))))} "New…"]
           [:select {:value "" :on-change (fn [e]
                                            (let [k (.. e -target -value)
                                                  [kind code] (get ex/all k)]
                                              (when kind
                                                (try (when-not (eng/script-exists? k) (eng/add-script! k kind))
                                                     (let [h (eng/add-version! k code :human)]
                                                       (swap! ui assoc :script-sel k :version-sel h :draft nil))
                                                     (catch :default e (js/alert (ex-message e)))))))}
            [:option {:value ""} "Add example…"]
            (for [k (keys ex/all)] ^{:key k} [:option {:value k} k])]]]
         [:div.col.grow
          (if-not script-sel
            [:div.note "Select a script. Macros run once as one undoable transaction; GUI tools stay loaded while active."]
            [:<>
             [:div.row
              [:select {:value (or version-sel "") :on-change #(swap! ui assoc :version-sel (.. % -target -value) :draft nil)}
               (for [h (reverse (eng/versions script-sel))
                     :let [vv (eng/version script-sel h)]]
                 ^{:key h} [:option {:value h}
                            (str (subs h 0 8) " · " (name (:origin vv)) " · " (.toLocaleString (js/Date. (:created vv)))
                                 (when (= h (eng/active script-sel)) " · active"))])]]
             [:textarea.code {:value text :spell-check false :on-change #(swap! ui assoc :draft (.. % -target -value))}]
             [:div.buttons
              [:button {:disabled (nil? draft)
                        :on-click #(let [h (eng/add-version! script-sel draft :human)]
                                     (swap! ui assoc :version-sel h :draft nil))} "Save as New Version"]
              [:button {:disabled (or (nil? version-sel) (some? draft))
                        :on-click #(eng/activate! script-sel version-sel)} "Activate"]
              (when (= :macro (eng/script-kind script-sel))
                [:button {:disabled (or (nil? version-sel) (some? draft))
                          :on-click #(do (when (not= version-sel (eng/active script-sel)) (eng/activate! script-sel version-sel))
                                         (eng/run-macro! script-sel))} "Run"])
              (when (= :gui (eng/script-kind script-sel))
                [:button {:disabled (nil? (eng/active script-sel))
                          :on-click #(eng/host-edit! (str "Deactivate " script-sel)
                                                     (fn [] (swap! eng/world update-in [:extra :active] dissoc script-sel)))}
                 "Deactivate"])]
             [:div.history
              (for [[i rec] (map-indexed vector (take 8 (reverse (filter #(= script-sel (:script %)) (:history @eng/project)))))]
                ^{:key i} [:div (str (.toLocaleTimeString (js/Date. (:time rec))) " " (name (:kind rec)) " " (name (:result rec))
                                     (when-let [e (:error rec)] (str ": " (:message e))))])]])]]]])))

(defn log-pane []
  (let [log (:log @eng/app)
        open (:log-open @ui)
        last (peek log)]
    [:div.log {:class (when open "open")}
     [:div.log-bar {:on-click #(swap! ui update :log-open not)}
      [:span (if open "▾ Log" "▸ Log")]
      (when last [:span {:class (str "lvl-" (name (:level last)))} (str " " (:msg last))])]
     (when open
       [:div.log-lines {:ref #(when % (set! (.-scrollTop %) (.-scrollHeight %)))}
        (for [[i {:keys [t level msg]}] (map-indexed vector log)]
          ^{:key i} [:div {:class (str "lvl-" (name level))} (str (.toLocaleTimeString (js/Date. t)) " " (name level) " " msg)])])]))

(defn root []
  [:div.app
   [toolbar]
   [:div.main
    [:div.left [preview-pane] [transport]]
    [:div.right [layers] [chat-pane]]]
   [log-pane]
   [tool-windows]
   [scripts-modal]
   [capture-popup]
   [approval-modal]])
