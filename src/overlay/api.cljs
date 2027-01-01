(ns overlay.api
  "The script-facing command surface, shared by the worker (which
  executes scripts) and the host (which replays the recorded calls).

  Modes:
    :read    reads the world; not recorded
    :mut     changes the document inside the transaction; recorded and replayed
    :select  changes the selection (not undoable); recorded and replayed
    :effect  asks the host to do something (seek, play, render); recorded,
             performed by the host after the transaction commits
    :host    answered from host data sent with each sync (preview info)"
  (:require [overlay.state :as st]))

(def ops
  (array-map
   :overlay/create    [st/overlay-create :mut "(overlay/create :id {:type :text :text \"Hi\" :position [x y] ...})"]
   :overlay/configure [st/overlay-configure :mut "(overlay/configure :id {:opacity 0.5 ...})"]
   :overlay/get       [st/overlay-get :read "(overlay/get :id :position) ; also :type :parent"]
   :overlay/delete    [st/overlay-delete :mut "(overlay/delete :id ...)"]
   :overlay/exists?   [st/overlay-exists :read "(overlay/exists? :id)"]
   :overlay/list      [st/overlay-list :read "(overlay/list) or (overlay/list {:type :text :parent :g})"]
   :overlay/children  [st/overlay-children :read "(overlay/children :group-id)"]
   :overlay/select    [st/overlay-select :select "(overlay/select :id ...)"]
   :overlay/selection [st/overlay-selection :read "(overlay/selection)"]
   :overlay/show      [st/overlay-show :mut "(overlay/show :id)"]
   :overlay/hide      [st/overlay-hide :mut "(overlay/hide :id)"]
   :overlay/raise     [st/overlay-raise :mut "(overlay/raise :id)"]
   :overlay/lower     [st/overlay-lower :mut "(overlay/lower :id)"]
   :overlay/pages     [st/overlay-pages :read "(overlay/pages :id) -> [{:index :start :end :lines :chars :seconds :cps :warnings} ...]"]
   :animation/create    [st/animation-create :mut "(animation/create :id :name {:type :fade ...})"]
   :animation/configure [st/animation-configure :mut "(animation/configure :id :name {...})"]
   :animation/delete    [st/animation-delete :mut "(animation/delete :id :name)"]
   :animation/list      [st/animation-list :read "(animation/list :id)"]
   :animation/info      [st/animation-info :read "(animation/info :id :name)"]
   :layout/align [st/layout-align :mut "(layout/align :id {:to :frame :anchor :s :margin [top right bottom left]})"]
   :layout/move  [st/layout-move :mut "(layout/move :id dx dy)"]
   :layout/size  [st/layout-size :mut "(layout/size :id w h)"]
   :property/get  [st/overlay-get :read "(property/get :id :prop)"]
   :property/set  [st/property-set :mut "(property/set :id :prop value)"]
   :property/info [st/property-info :read "(property/info :id :prop)"]
   :property/list [st/property-list :read "(property/list :id)"]
   :resource/list [st/resource-list :read "(resource/list) or (resource/list {:type :image})"]
   :resource/info [st/resource-info :read "(resource/info :id)"]
   :project/mode       [st/project-mode :read "(project/mode) -> :video or :frame"]
   :project/held-frame [st/project-held-frame :read "(project/held-frame) -> the frame held in Single-Frame Mode (kept after switching back), or nil"]
   :project/hold-frame [st/hold-frame :mut "(project/hold-frame n) ; Single-Frame Mode holding frame n, or change the held frame; switching modes always asks the user"]
   :project/video-mode [st/video-mode :mut "(project/video-mode) ; back to Video Mode; switching modes always asks the user"]
   :preview/info     [nil :host "(preview/info) -> {:width :height :fps :frames :playhead :seconds :video}"]
   :preview/playhead [nil :host "(preview/playhead)"]
   :preview/seek     [nil :effect "(preview/seek frame)"]
   :preview/play     [nil :effect "(preview/play)"]
   :preview/pause    [nil :effect "(preview/pause)"]
   :preview/render   [nil :effect "(preview/render) ; exports an MP4; always asks the user first"]))

(def events [:selection :playhead :framerate :preview-click :preview-drag :state :render])
(def editor-controls [:slider :number :text :check :combo :color :position :size :button :layerlist :label])

(defn replay!
  "Apply one recorded call to the world atom w (host side)."
  [w [op args]]
  (let [[f mode] (get ops op)]
    (when-not (#{:mut :select} mode)
      (throw (ex-info (str "cannot replay " op) {:code [:proto :replay op]})))
    (apply f w args)))

(def conventions
  (array-map
   :syntax "scripts are Clojure (SCI): ids, names, types and enum values are keywords (:title, :text, :center, :ease-out); colours are strings (\"#ffd33d\", \"#000000c0\", \"white\"); options are maps"
   :time "there is no timeline: every overlay exists for the whole video, and every animation runs from its first frame to its last (no :start/:duration); keyframe :keys are [[progress value] ...] with progress 0..1, first key at 0 and last at 1; at most one animation per property path per overlay; preview frames are integers, the frame rate is rational (preview/info)"
   :paged-text "text overlays with :paging true are typeset into pages shown in turn over the whole video: line length size.w/fontsize em (full-width 1, half-width 0.5), :maxlines per page, :kinsoku :strong|:weak|:none, newline = line break, blank line = page break; pages get time in proportion to their characters with at least :mindur seconds; :maxcps warns about reading speed; (overlay/pages :id) lists the pages"
   :video "the preview shows the project's real video (one continuous shot); preview images and the MP4 export come from the same canvas renderer, so what you see is what is exported"
   :modes "Video Mode shows the clip's moving picture; Single-Frame Mode holds one frame of the clip as the picture for the whole clip while the clip's audio plays unchanged and keeps its length, so overlays, animations and paged text behave exactly as in Video Mode; a transaction that changes the mode (either direction) always needs the user's approval, changing the held frame within Single-Frame Mode does not"
   :coordinates "project pixels, origin top-left, y down; composite properties take vectors: :position [x y], :size [w h], :shadow.offset [x y], :crop [left top right bottom]; leaves are :position.x, :size.w, :shadow.color, :crop.left ..."
   :rotation "degrees, clockwise on screen, about the anchor point; a :triangle shape points up at 0, so 90 points right, 180 down, -90 left; an :ellipse or :triangle fills its size box"
   :ids "global keywords matching [A-Za-z_][A-Za-z0-9_-]*"
   :errors "errors carry ex-data {:code [:domain :code ...]}; a script error rolls the whole run back"
   :gui-tools "a GUI tool's top-level code only builds its windows and is read-only; state changes happen in callbacks (button :command fns, (on :selection f), (after ms f)), each one undo step"
   :animation-types "fade (opacity multiplier :from 0 :to 1), opacity, move (offset :from [dx dy] :to [dx dy]), scale, rotate (added degrees), keyframe (:property and :keys); :easing :linear :ease-in :ease-out :ease-in-out"))

(defn reference []
  {:version st/api-version
   :commands (into (array-map) (for [[k [_ _ usage]] ops] [k usage]))
   :also {'on "(on :selection (fn [ids] ...)) -- events: :selection :playhead :framerate :preview-click :preview-drag :state :render"
          'after "(after ms (fn [] ...)) -- a timer in a GUI tool"
          'println "log output, shown in the app log"
          'editor/create "(editor/create :tool {:title \"Title\"})"
          'editor/panel "(editor/panel :tool :panel {:title \"Text\" :element :title}) -- with :element, control :bind paths are relative and follow editor/rebind"
          'editor/control "(editor/control :tool :panel :slider {:label \"Opacity\" :bind :opacity :min 0 :max 1}); kinds: slider number text check combo color position size button layerlist label; button takes :command (fn [] ...); combo takes :values; without a panel :element, :bind is [:id :prop]"
          'editor/properties "(editor/properties :tool :panel :id) -- one control per property"
          'editor/rebind "(editor/rebind :tool :panel :id)"
          'editor/show "(editor/show :tool) / editor/hide / editor/destroy"}
   :schema (into (array-map) (for [[t ls] (st/schema)]
                               [t (into (array-map) (for [[l [kind a b d]] ls]
                                                      [l (cond-> {:kind kind :default d}
                                                           (#{:double :int} kind) (assoc :min a :max b)
                                                           (= kind :enum) (assoc :values a)
                                                           (= kind :font) (assoc :values st/fonts))]))]))
   :conventions conventions})
