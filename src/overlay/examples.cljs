(ns overlay.examples
  "Example scripts: shown to the assistant and offered in the Scripts window.")

(def captions
  ";; kind: macro
;; Routine editing task: a stack of captions built with a loop.
;; There is no timeline (D19): every overlay is shown for the whole video, and
;; every animation runs from the first frame to the last. Keyframe :keys use
;; progress 0..1 to shape the timing within that span.
;; Host count: 3 creations + 6 writes -> ordinary editing, no approval.

(doseq [[n label] (map-indexed vector [\"Intro\" \"Setup\" \"Results\"])]
  (let [id (keyword (str \"cap_\" (inc n)))
        p (* 0.05 (inc n))]
    (overlay/create id {:type :text :text label :position [80 (+ 80 (* 56 n))]
                        :fontsize 36 :color \"#ffd33d\"})
    ;; Fade in over 10% of the video, staggered, then stay.
    (animation/create id :fade-in {:type :keyframe :property :opacity
                                   :keys [[0 0] [p 0] [(+ p 0.1) 1] [1 1]] :easing :ease-out})
    ;; A slow drift that spans the whole video.
    (animation/create id :drift {:type :move :from [0 0] :to [24 0]})))
")

(def narration
  ";; kind: macro
;; A long text shown page by page over the whole video (D20).
;; The host typesets the text into the box: line length = size.w / fontsize em,
;; at most :maxlines lines per page, kinsoku rules. Pages are shown in turn,
;; each for a time proportional to its characters (at least :mindur seconds).
;; A blank line in the text forces a new page.

(overlay/create :narration
  {:type :text :paging true :maxlines 2
   :text \"AIが映像を分析した結果を画面に表示しています。処理はすべて自動で行われ、結果は数秒ごとに更新されます。

今日は、晴れています。外出する際は日焼け止めをお忘れなく。午後からは風が強くなる見込みです。\"
   :position [960 1000] :anchor :s :size [1200 130] :fontsize 48
   :color \"white\" :shadow.color \"#000000c0\" :mindur 2 :maxcps 8})

;; Each page: index, progress range, lines, characters, seconds, reading speed.
(doseq [{:keys [index start end seconds lines]} (overlay/pages :narration)]
  (println index start end seconds lines))
")

(def title-tool
  ";; kind: gui
;; A task-specific editor for text overlays. It follows the selection.
;; Top-level code only builds the GUI; it cannot change state (STM-09).
;; Edits happen in callbacks, each one transaction and one undo step.

(editor/create :title_tool {:title \"Title Tool\"})

(editor/panel :title_tool :props {:title \"Text properties\" :element :title})
(editor/control :title_tool :props :text {:label \"Text\" :bind :text})
(editor/control :title_tool :props :slider {:label \"Opacity\" :bind :opacity :min 0 :max 1})
(editor/control :title_tool :props :number {:label \"Font size\" :bind :fontsize :min 8 :max 300 :step 2})
(editor/control :title_tool :props :color {:label \"Color\" :bind :color})
(editor/control :title_tool :props :combo {:label \"Font\" :bind :font
                                           :values [\"Helvetica\" \"Times\" \"Courier\" \"Menlo\" \"Avenir\" \"Georgia\"]})
(editor/control :title_tool :props :position {:label \"Position\" :bind :position})

(editor/panel :title_tool :actions {:title \"Actions\"})
(editor/control :title_tool :actions :button
  {:label \"Align selection to bottom centre\"
   :command (fn [] (doseq [id (overlay/selection)]
                     (layout/align id {:to :frame :anchor :s :margin [0 0 120 0]})))})
(def counter (atom 0))
(editor/control :title_tool :actions :button
  {:label \"Add caption\"
   :command (fn []
              (let [id (loop [] (let [id (keyword (str \"note_\" (swap! counter inc)))]
                                  (if (overlay/exists? id) (recur) id)))]
                (overlay/create id {:type :text :text \"Subscribe!\" :position [1500 900]
                                    :fontsize 40 :color \"#ff7b72\"})
                (overlay/select id)))})

(editor/panel :title_tool :layers {:title \"Layers\"})
(editor/control :title_tool :layers :layerlist {})

(on :selection (fn [ids]
                 (let [id (first ids)]
                   (when (and (= 1 (count ids)) (= :text (overlay/get id :type)))
                     (editor/rebind :title_tool :props id)))))

(editor/show :title_tool)
")

(def setup-demo
  ";; kind: macro
;; A small demo composition: a title, a lower third (a group with two
;; children) and a logo. It creates 5 elements, so the host classifies the run
;; as bulk editing and asks for approval before committing (AI-04, D14).

(overlay/create :title {:type :text :text \"Hello World\" :position [960 420] :anchor :center
                        :fontsize 96 :color \"white\" :shadow.color \"#00000080\"})
(overlay/create :lower_third {:type :group :position [80 860]})
(overlay/create :lt_bar {:type :rect :parent :lower_third :size [720 120] :fill \"#1f6feb\" :opacity 0.85})
(overlay/create :lt_text {:type :text :parent :lower_third :text \"Jane Doe · Director\"
                          :position [32 30] :fontsize 44 :color \"white\"})
(overlay/create :logo {:type :image :resource :img_logo :position [1640 60] :size [240 96]})

(animation/create :title :intro {:type :keyframe :property :opacity :keys [[0 0] [0.05 1] [1 1]] :easing :ease-out})
(animation/create :title :pop {:type :keyframe :property :scale :keys [[0 0.8] [0.05 1] [1 1]] :easing :ease-out})
(animation/create :lower_third :slide-in {:type :keyframe :property :position.x
                                          :keys [[0 -720] [0.08 80] [1 80]] :easing :ease-out})
(animation/create :lower_third :fade-out {:type :keyframe :property :opacity :keys [[0 1] [0.92 1] [1 0]]})
(animation/create :logo :drift {:type :move :from [0 0] :to [-40 0]})
")

(def all
  (array-map "captions" [:macro captions]
             "narration" [:macro narration]
             "setup_demo" [:macro setup-demo]
             "title_tool" [:gui title-tool]))
