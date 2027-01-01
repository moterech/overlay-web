(ns overlay.host.selftest
  "In-page acceptance checks (open the app with ?selftest). The assistant
  runs against a fake Messages API; nothing leaves the machine. Results go to
  window.__selftest for the e2e runner."
  (:require [clojure.string :as str]
            [overlay.state :as st]
            [overlay.examples :as ex]
            [overlay.host.engine :as eng]
            [overlay.host.chat :as chat]
            [overlay.host.preview :as preview]
            [overlay.host.video :as video]
            [overlay.host.ui :as ui]
            [overlay.host.project :as project]
            [overlay.project-file :as pf]))

(defonce results (atom []))

(defn- publish! [done]
  (set! (.-__selftest js/window)
        (clj->js {:done done :passed (count (filter second @results)) :failed (count (remove second @results))
                  :results (mapv (fn [[n ok d]] [n ok (str d)]) @results)})))

(defn- check [name ok & [detail]]
  (swap! results conj [name (boolean ok) detail])
  (eng/log! (if ok :info :error) (str (if ok "PASS " "FAIL ") name (when (and (not ok) detail) (str " -- " detail))))
  (publish! false))

(defn- sleep [ms] (js/Promise. (fn [res _] (js/setTimeout res ms))))

(defn- until
  "Promise resolving when (pred) is true, or after timeout ms (resolves false)."
  [pred timeout]
  (let [t0 (js/Date.now)]
    (js/Promise. (fn [res _]
                   ((fn poll [] (cond (pred) (res true)
                                      (> (- (js/Date.now) t0) timeout) (res false)
                                      :else (js/setTimeout poll 25))))))))

(defn- run-code [sid code]
  (js/Promise. (fn [res _] (eng/run-code! sid code :human res))))

(defn- idle? [] (and (nil? (:job @eng/sb)) (empty? (:jobs @eng/sb)) (empty? (:pending @eng/sb)) (not (st/in-txn? eng/world))))

;; --- fake Messages API -----------------------------------------------------------------

(defonce llm (atom {:replies [] :bodies []}))

(defn- fake-post [body cb]
  (swap! llm update :bodies conj body)
  (let [r (first (:replies @llm))]
    (swap! llm update :replies #(vec (rest %)))
    (js/setTimeout #(if r
                      (cb :ok 200 (js/JSON.stringify (clj->js r)))
                      (cb :ok 500 "{\"type\":\"error\",\"error\":{\"message\":\"no canned reply\"}}"))
                   10)))

(defn- tool-reply [id nm input]
  {:stop_reason "tool_use" :content [{:type "tool_use" :id id :name nm :input input}]})

(defn- text-reply [t] {:stop_reason "end_turn" :content [{:type "text" :text t}]})

(defn- chat-turn [text replies]
  (swap! llm assoc :replies replies :bodies [])
  (chat/send! text)
  (-> (until #(not (:busy @chat/ui)) 20000)
      (.then #(until idle? 5000))
      (.then #(sleep 100))
      (.then (fn [_] (:bodies @llm)))))

(defn- last-results [body]
  (let [m (last (get (js->clj (js/JSON.parse body)) "messages"))]
    (get m "content")))

;; --- checks --------------------------------------------------------------------------------

(defn- core-checks []
  (-> (until #(:alive @eng/sb) 5000)
      (.then #(run-code "u1" "(overlay/create :u1 {:type :text :text \"Hello\" :position [100 100]})"))
      (.then (fn [[r]]
               (check "a macro run commits one undo step" (and (= r :committed) (st/overlay-exists eng/world :u1)))
               (eng/undo!)
               (check "undo removes it" (not (st/overlay-exists eng/world :u1)))
               (eng/redo!)
               (check "redo restores it" (st/overlay-exists eng/world :u1))
               (run-code "bad" "(overlay/create :b1 {:type :text})\n(overlay/configure :b1 {:fontsize 0})")))
      (.then (fn [[r v]]
               (check "a script error rolls the run back and reports its line"
                      (and (= r :error) (= 2 (:line v)) (not (st/overlay-exists eng/world :b1))) (pr-str v))
               (swap! eng/app assoc :auto-approve :reject)
               (run-code "demo" ex/setup-demo)))
      (.then (fn [[r]]
               (check "a bulk macro (5 creations) is held for approval; reject leaves nothing"
                      (and (= r :rejected) (not (st/overlay-exists eng/world :title))))
               (swap! eng/app assoc :auto-approve :approve)
               (run-code "demo" ex/setup-demo)))
      (.then (fn [[r]]
               (check "approving commits it" (and (= r :approved) (st/overlay-exists eng/world :lt_text)))
               (check "groups inherit position" (= 112 (:position.x (st/world-props @eng/world :lt_text 1.0))))
               (eng/add-script! "title_tool" :gui)
               (eng/activate! "title_tool" (eng/add-version! "title_tool" ex/title-tool :human))
               (until #(get-in @eng/app [:editors "title_tool" :title_tool :visible]) 5000)))
      (.then (fn [ok]
               (check "a GUI tool loads and opens its window" ok)
               (check "the tool window is rendered" (some? (js/document.querySelector ".toolwin")))
               (eng/bind-set! "title_tool" [:title :opacity] 0.5)
               (check "a bound control edits through a callback transaction"
                      (and (= 0.5 (st/overlay-get eng/world :title :opacity))
                           (= "Edit by title_tool" (:label (peek (:undo @eng/world))))))
               (eng/select! [:title])
               (let [cmd (some #(when (= "Add caption" (:label %)) (:cmd %))
                               (get-in @eng/app [:editors "title_tool" :title_tool :panels :actions :controls]))]
                 (eng/send! {:type :invoke :cmd cmd :args []}))
               (until #(st/overlay-exists eng/world :note_1) 3000)))
      (.then (fn [ok]
               (check "a button callback runs in the worker and the host replays it" ok)
               (check "the callback selected its new overlay" (= [:note_1] (:selection @eng/world)))
               (eng/add-script! "bad_gui" :gui)
               (eng/activate! "bad_gui" (eng/add-version! "bad_gui" "(overlay/create :x {:type :text})" :human))
               (until #(some (fn [l] (str/includes? (:msg l) "read-only")) (:log @eng/app)) 5000)))
      (.then (fn [ok]
               (check "a GUI tool's top-level code is read-only"
                      (and ok (not (st/overlay-exists eng/world :x))))
               (let [before (:doc @eng/world)
                     p (run-code "runaway" "(loop [] (recur))")]
                 (-> p (.then (fn [[r]]
                                (check "the watchdog kills a runaway script; no committed state is lost"
                                       (and (= r :killed) (= before (:doc @eng/world))))
                                (until #(get-in @eng/app [:editors "title_tool" :title_tool :visible]) 8000)))))))
      (.then (fn [ok] (check "after a restart, active GUI tools are reloaded" ok)))))

(defn- chat-checks []
  (swap! chat/deps assoc :transport fake-post)
  (swap! chat/ui assoc :key true :suggest false)
  (-> (chat-turn "add two overlays"
                 [(tool-reply "tu1" "run_macro" {:name "chat_two" :label "two overlays" :exact false
                                                 :code "(overlay/create :chat_a {:type :text :text \"A\" :position [100 100]})\n(overlay/create :chat_b {:type :rect :position [300 60] :size [40 30]})"})
                  (text-reply "Added chat_a and chat_b.")])
      (.then (fn [b]
               (check "chat: a requested edit runs as a macro and is committed"
                      (and (st/overlay-exists eng/world :chat_a) (st/overlay-exists eng/world :chat_b) (= 2 (count b))))
               (check "chat: the macro is stored as an AI version"
                      (= :ai (:origin (eng/version "chat_two" (last (eng/versions "chat_two"))))))
               (let [r (first (last-results (second b)))
                     content (get r "content")
                     text (get (first content) "text")]
                 (check "chat: the tool result reports the commit and asks for a tuning panel"
                        (and (str/includes? text "committed: created :chat_a, :chat_b") (str/includes? text "Not marked exact")) text)
                 (check "chat: a visible change returns the rendered preview (whole frame + close-up)"
                        (and (= 3 (count content)) (= "image/png" (get-in (second content) ["source" "media_type"]))
                             (str/includes? text "close-up")) text))
               (until #(get-in @eng/app [:editors "tune_chat_two" :tune_chat_two :visible]) 5000)))
      (.then (fn [ok]
               (check "chat: without its own panel, the host opens a generic tuning panel that loads" ok)
               (let [code (:text (eng/version "tune_chat_two" (last (eng/versions "tune_chat_two"))))]
                 (check "chat: the generic panel binds the edited overlays"
                        (and (str/includes? code ":element :chat_a") (str/includes? code ":bind :fontsize")
                             (str/includes? code ":element :chat_b") (str/includes? code ":bind :fill")) code))
               (chat-turn "label at 100,100 reading Hi"
                          [(tool-reply "tu2" "run_macro" {:name "chat_exact" :label "exact" :exact true
                                                          :code "(overlay/create :chat_x {:type :text :text \"Hi\" :position [100 100]})"})
                           (text-reply "Done.")])))
      (.then (fn [_]
               (check "chat: an exact edit gets no generic panel" (not (eng/script-exists? "tune_chat_exact")))
               (chat-turn "add a badge"
                          [(tool-reply "tu3" "run_macro" {:name "chat_badge" :label "badge" :exact false
                                                          :code "(overlay/create :chat_y {:type :rect :position [60 900]})"})
                           (tool-reply "tu4" "install_gui_tool" {:name "tune_badge"
                                                                 :code "(editor/create :tune_badge)\n(editor/panel :tune_badge :p {:element :chat_y})\n(editor/control :tune_badge :p :position {:label \"Position\"})\n(editor/show :tune_badge)"})
                           (text-reply "Added; tune it in the panel.")])))
      (.then (fn [_]
               (check "chat: the assistant's own panel replaces the generic one"
                      (and (not (eng/script-exists? "tune_chat_badge")) (some? (eng/active "tune_badge"))))
               (swap! eng/app assoc :auto-approve :reject)
               (chat-turn "add six captions"
                          [(tool-reply "tu5" "run_macro" {:name "chat_six" :label "six" :exact true
                                                          :code (str/join "\n" (for [i (range 6)] (str "(overlay/create :chat_c" i " {:type :text})")))})
                           (text-reply "OK.")])))
      (.then (fn [b]
               (swap! eng/app assoc :auto-approve :approve)
               (let [r (first (last-results (second b)))]
                 (check "chat: a bulk macro is held for approval; the rejection goes back as an error"
                        (and (not (st/overlay-exists eng/world :chat_c0)) (get r "is_error")
                             (str/starts-with? (get r "content") "The user rejected"))))
               (chat-turn "add a note"
                          [(tool-reply "tu6" "run_macro" {:name "chat_note" :label "note" :exact true
                                                          :code "(overlay/create :chat_n {:type :text})\n(throw (ex-info \"boom\" {}))"})
                           (tool-reply "tu7" "run_macro" {:name "chat_note" :label "note" :exact true
                                                          :code "(overlay/create :chat_n {:type :text :text \"fixed\"})"})
                           (text-reply "Fixed.")])))
      (.then (fn [b]
               (let [r (first (last-results (second b)))]
                 (check "chat: a script error goes back with its line, rolled back"
                        (and (get r "is_error") (str/includes? (get r "content") "line 2") (str/includes? (get r "content") "boom"))
                        (get r "content")))
               (check "chat: the corrected script runs in the next round"
                      (and (= 3 (count b)) (= "fixed" (st/overlay-get eng/world :chat_n :text))))
               (eng/select! [:chat_a])
               (eng/host-edit! "Move chat_a" #(st/overlay-configure eng/world :chat_a {:position [300 240]}))
               (-> (sleep 50) (.then #(chat-turn "what did I just do?" [(text-reply "You moved chat_a.")])))))
      (.then (fn [b]
               (let [ctx (get-in (first (last-results (first b))) ["text"])]
                 (check "chat: the context carries the GUI activity digest"
                        (and (str/includes? ctx "Move chat_a: set :chat_a.position=(300,240)") (str/includes? ctx "selected :chat_a"))
                        ctx))
               (let [body (js->clj (js/JSON.parse (first b)))]
                 (check "chat: request shape (model, effort, fallbacks, cached system, tools)"
                        (and (= "claude-opus-5-5" (get body "model")) (= "medium" (get-in body ["output_config" "effort"]))
                             (= "default" (get body "fallbacks"))
                             (= "ephemeral" (get-in body ["system" 0 "cache_control" "type"]))
                             (= ["run_macro" "install_gui_tool" "view_preview" "view_frames" "propose_frames" "get_state"] (map #(get % "name") (get body "tools")))
                             (= ["name" "label" "code" "exact"] (get-in body ["tools" 0 "input_schema" "required"])))))))))

(defn- video-checks []
  (let [have (some? (:el @video/v))]
    (check "video: a video was opened for the e2e run" have)
    (if-not have
      (js/Promise.resolve nil)
      (-> (until #(video/source) 5000)
          (.then (fn [_]
                   (let [info (:info @video/v) w @eng/world]
                     (check "video: probe gives size, rate and frames, and the project follows"
                            (and (= 640 (:width info)) (= [24 1] (:fps info)) (= 72 (:frames info))
                                 (= 640 (get-in w [:doc :width])) (= 72 (st/frames w))) (pr-str info)))
                   (preview/preview-images 36 [:chat_a])))
          (.then (fn [imgs]
                   (check "video: the assistant's preview of a frame includes the video and a close-up"
                          (and (= 2 (count imgs)) (str/includes? (second (first imgs)) "frame 36")) (pr-str (map second imgs)))
                   (eng/host-edit! "Narration" #(st/overlay-create eng/world :jp {:type :text :paging true :size [560 100] :fontsize 32
                                                                                  :position [40 300] :maxlines 2
                                                                                  :text "日本語の字幕を表示します。\n\n二ページ目です。"}))
                   (ui/export! {:max-frames 24})))
          (.then (fn [buf]
                   (let [b (when buf (js/Uint8Array. buf))
                         tag (when b (apply str (map char (array-seq (.subarray b 4 8)))))]
                     (check "export: WebCodecs writes an MP4 with the overlays burnt in"
                            (and buf (> (.-byteLength buf) 2000) (= "ftyp" tag)) (str (some-> buf .-byteLength) " bytes " tag)))))))))

(defn- pixels
  "Promise of a small fingerprint of what lies under the overlays at frame f."
  [f]
  (video/with-background @eng/world f
    (fn [src]
      (when src
        (let [c (js/document.createElement "canvas")]
          (set! (.-width c) 32) (set! (.-height c) 18)
          (let [g (.getContext c "2d")]
            (.drawImage g src 0 0 32 18)
            (.join (js/Array.from (.-data (.getImageData g 0 0 32 18))) ",")))))))

(defn- frame-mode-checks []
  (swap! eng/app assoc :auto-approve :reject)
  (-> (run-code "sfm_try" "(project/hold-frame 10)")
      (.then (fn [[r]]
               (swap! eng/app assoc :auto-approve :approve)
               (check "single frame: a script's mode switch asks first; rejecting it changes nothing"
                      (and (= r :rejected) (= :video (st/mode @eng/world))) (pr-str r))
               (run-code "sfm_hold" "(project/hold-frame 10)")))
      (.then (fn [[r]]
               (check "single frame: approving the switch holds the frame"
                      (and (= r :approved) (= [:frame 10] [(st/mode @eng/world) (st/held-frame @eng/world)])) (pr-str r))
               (run-code "sfm_move" "(project/hold-frame 20)")))
      (.then (fn [[r]]
               (check "single frame: changing the held frame within the mode doesn't ask"
                      (and (= r :committed) (= 20 (st/held-frame @eng/world))) (pr-str r))
               (until #(video/background @eng/world) 5000)))
      (.then (fn [ok]
               (check "single frame: the preview draws the held frame" ok)
               (js/Promise.all #js [(pixels 0) (pixels 60)])))
      (.then (fn [[a b]]
               (check "single frame: the picture is the same at every position in the clip" (and a (= a b)))
               (eng/host-edit! "Switch to Video Mode" #(st/video-mode eng/world))
               (js/Promise.all #js [(pixels 0) (pixels 60)])))
      (.then (fn [[a b]]
               (check "video mode: the picture moves again, and the held frame is remembered"
                      (and a b (not= a b) (= [:video 20] [(st/mode @eng/world) (st/held-frame @eng/world)])))
               (preview/contact-sheet 0 71 8)))
      (.then (fn [[b64 info]]
               (check "contact sheet: one image of numbered thumbnails of the video's own frames"
                      (and (> (count b64) 1000) (str/includes? info "8 thumbnails") (str/includes? info "frames 0, 10,")) info)
               (chat-turn "hold on the frame where the clock is at its second position"
                          [(tool-reply "tf1" "view_frames" {:from 0 :to 71 :count 6})
                           (tool-reply "tf2" "propose_frames" {:candidates [{:frame 30 :reason "clear and still"}
                                                                            {:frame 45 :reason "slightly later"}]})
                           (text-reply "I held frame 30; pick another in the panel if you prefer.")])))
      (.then (fn [b]
               (let [[r1] (last-results (nth b 1))
                     [r2] (last-results (nth b 2))
                     t2 (get-in r2 ["content" 0 "text"])]
                 (check "chat: view_frames returns a contact sheet image"
                        (and (= "image" (get-in r1 ["content" 1 "type"]))
                             (str/includes? (get-in r1 ["content" 0 "text"]) "6 thumbnails")) (pr-str (get-in r1 ["content" 0])))
                 (check "chat: propose_frames switches to the best candidate after approval and opens a picker"
                        (and (= [:frame 30] [(st/mode @eng/world) (st/held-frame @eng/world)])
                             (str/includes? t2 "approved the mode switch") (str/includes? t2 "holding frame 30")
                             (str/includes? t2 "pick_frame")) t2))
               (until #(get-in @eng/app [:editors "pick_frame" :pick_frame :visible]) 5000)))
      (.then (fn [ok]
               (check "chat: the frame picker opens with a button per candidate"
                      (and ok (= 2 (count (get-in @eng/app [:editors "pick_frame" :pick_frame :panels :candidates :controls])))))
               (chat-turn "hold at 0.5 s"
                          [(tool-reply "tf3" "run_macro" {:name "hold_half" :label "hold 0.5 s" :exact true :code "(project/hold-frame 12)"})
                           (text-reply "Holding frame 12 (0.5 s).")])))
      (.then (fn [b]
               (let [t (get-in (first (last-results (second b))) ["content" 0 "text"])]
                 (check "chat: a frame given in seconds is certain: held directly, no new picker"
                        (and (= 12 (st/held-frame @eng/world)) (str/includes? t "the held frame is now 12")
                             (not (str/includes? t "frame picker"))) t))
               (chat-turn "hold where the clock looks best"
                          [(tool-reply "tf4" "run_macro" {:name "hold_guess" :label "guess" :exact false :code "(project/hold-frame 14)"})
                           (text-reply "Held frame 14.")])))
      (.then (fn [_]
               (until #(str/includes? (str (:text (eng/version "pick_frame" (last (eng/versions "pick_frame"))))) "(project/hold-frame 14)") 5000)))
      (.then (fn [ok]
               (check "chat: a held frame chosen without exact gets the frame picker, not the generic panel"
                      (and ok (not (eng/script-exists? "tune_hold_guess"))))
               (ui/export! {:max-frames 24})))
      (.then (fn [buf]
               (-> (video/probe (js/File. #js [buf] "single-frame.mp4" #js {:type "video/mp4"}))
                   (.then (fn [info]
                            (check "export: Single-Frame Mode writes an MP4 that keeps the clip's audio"
                                   (and (:audio info) (= 640 (:width info))) (pr-str info)))))))
      (.then (fn [_] (eng/host-edit! "Switch to Video Mode" #(st/video-mode eng/world))))))

(defn- project-checks []
  (let [before-doc (:doc @eng/world)
        before-undo (count (:undo @eng/world))
        before-scripts (:scripts @eng/project)
        text (pf/encode (project/data))]
    (project/load-data! (pf/decode text))
    (check "project: saved as EDN and reopened with the same document, undo history and scripts"
           (and (= before-doc (:doc @eng/world)) (= before-undo (count (:undo @eng/world)))
                (= before-scripts (:scripts @eng/project)) (seq before-scripts))
           (str (count text) " chars"))
    (check "project: the undo history still works after reopening"
           (do (eng/undo!) (not= before-doc (:doc @eng/world))))))

(defn start! []
  (swap! eng/app assoc :selftest true :auto-approve :approve)
  (set! (.-overlaySelftest js/window)
        (fn []
          (-> (core-checks)
              (.then chat-checks)
              (.then video-checks)
              (.then frame-mode-checks)
              (.then project-checks)
              (.catch (fn [e] (check "selftest crashed" false (str (ex-message e) " " (.-stack e)))))
              (.finally (fn []
                          (publish! true)
                          (eng/log! :info (str "selftest: " (count (filter second @results)) " passed, "
                                               (count (remove second @results)) " failed")))))))
  (publish! false))
