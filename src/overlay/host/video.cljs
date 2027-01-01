(ns overlay.host.video
  "The project's video: import and probing (mediabunny), the preview's video
  element, exact-frame snapshots, and the MP4 export through WebCodecs."
  (:require ["mediabunny" :as mb]
            [clojure.string :as str]
            [overlay.state :as st]
            [overlay.host.engine :as eng]
            [overlay.host.render :as render]))

(defonce v (atom {:file nil :url nil :el nil :snap nil :info nil}))

;; --- probing --------------------------------------------------------------------

(defn- snap-rate
  "A frame rate as [n d], snapping NTSC rates to their exact fractions."
  [r]
  (or (some (fn [[n d]] (when (< (js/Math.abs (- r (/ n d))) 0.01) [n d]))
            [[24000 1001] [30000 1001] [60000 1001] [48000 1001] [120000 1001]])
      (let [i (js/Math.round r)]
        (if (< (js/Math.abs (- r i)) 0.01) [i 1] [(js/Math.round (* r 1000)) 1000]))))

(defn probe
  "Promise of {:name :width :height :fps [n d] :frames :seconds :audio}."
  [file]
  (let [input (mb/Input. #js {:source (mb/BlobSource. file) :formats mb/ALL_FORMATS})]
    (-> (.getPrimaryVideoTrack input)
        (.then (fn [^js track]
                 (when-not track (throw (ex-info (str "not a video file: " (.-name file)) {})))
                 (js/Promise.all #js [track (.computePacketStats track) (.computeDuration input)
                                      (.getPrimaryAudioTrack input)])))
        (.then (fn [[^js track ^js stats secs audio]]
                 (let [fps (snap-rate (.-averagePacketRate stats))]
                   {:name (.-name file) :width (.-displayWidth track) :height (.-displayHeight track)
                    :fps fps :frames (max 1 (js/Math.round (* secs (/ (first fps) (second fps)))))
                    :seconds secs :audio (some? audio)}))))))

(defn resource [info]
  {:type :video :width (:width info) :height (:height info) :fps (:fps info) :frames (:frames info) :name (:name info)})

;; {:key [url frame] :bitmap ImageBitmap} for the frame held in Single-Frame Mode.
(defonce held (atom nil))

;; --- elements ---------------------------------------------------------------------

(defn- video-el [url]
  (let [el (js/document.createElement "video")]
    (set! (.-preload el) "auto")
    (set! (.-playsInline el) true)
    (set! (.-crossOrigin el) "anonymous")
    (set! (.-src el) url)
    el))

(defn attach!
  "Use file as the project's video (info from probe)."
  [file info]
  (when-let [u (:url @v)] (js/URL.revokeObjectURL u))
  (let [url (js/URL.createObjectURL file)
        el (video-el url)
        snap (video-el url)]
    (set! (.-muted snap) true)
    (reset! v {:file file :url url :el el :snap snap :info info})
    (.addEventListener el "seeked" #(eng/changed!))
    (.addEventListener el "loadeddata" #(eng/changed!))
    el))

(defn detach! []
  (when-let [u (:url @v)] (js/URL.revokeObjectURL u))
  (reset! held nil)
  (reset! v {:file nil :url nil :el nil :snap nil :info nil}))

(defn source
  "The preview's current frame as a drawable, or nil when there is none."
  []
  (let [el (:el @v)]
    (when (and el (>= (.-readyState el) 2)) el)))

(defn- frame-time [f]
  (let [world @eng/world
        fps (st/fps-value world)
        dur (or (:seconds (:info @v)) (st/video-seconds world))]
    (min (- dur 0.001) (/ (+ f 0.5) fps))))

(defn seek! [f]
  (when-let [el (:el @v)]
    (when (> (js/Math.abs (- (.-currentTime el) (frame-time f))) 0.0005)
      (set! (.-currentTime el) (frame-time f)))))

(defonce ^:private snap-queue (atom (js/Promise.resolve nil)))

(defn with-frame
  "Promise of (consume drawable) for frame f of the video (drawable nil
  without a video). It uses a second video element so the preview is not
  disturbed; calls are serialised, and consume runs while the element still
  shows frame f, so it must draw synchronously."
  [f consume]
  (if-let [el (:snap @v)]
    (let [run (fn []
                (js/Promise.
                 (fn [resolve reject]
                   (let [t (frame-time f)
                         done (fn [] (try (resolve (consume el)) (catch :default e (reject e))))]
                     (if (and (>= (.-readyState el) 2) (< (js/Math.abs (- (.-currentTime el) t)) 0.0005))
                       (done)
                       (do (.addEventListener el "seeked" done #js {:once true})
                           (set! (.-currentTime el) t)))))))
          p (.then @snap-queue run run)]
      (reset! snap-queue (.catch p (fn [_] nil)))
      p)
    (js/Promise.resolve (consume nil))))

;; --- Single-Frame Mode: the held frame -----------------------------------------------

(defonce ^:private held-pending (atom nil))

(defn- held-key [world] [(:url @v) (st/held-frame world)])

(defn ensure-held!
  "Promise of the held frame as an ImageBitmap (nil without a video or
  outside Single-Frame Mode). Cached; the preview redraws when it arrives."
  [world]
  (let [k (held-key world)]
    (cond
      (or (not= :frame (st/mode world)) (nil? (:snap @v))) (js/Promise.resolve nil)
      (= k (:key @held)) (js/Promise.resolve (:bitmap @held))
      (= k (first @held-pending)) (second @held-pending)
      :else
      (let [p (-> (with-frame (second k) (fn [el] (when el (js/createImageBitmap el))))
                  (.then (fn [bm]
                           (when (= k (first @held-pending)) (reset! held-pending nil))
                           (when (= k (held-key @eng/world))
                             (when-let [old (:bitmap @held)] (when (not= old bm) (.close old)))
                             (reset! held {:key k :bitmap bm})
                             (eng/changed!))
                           bm)))]
        (reset! held-pending [k p])
        p))))

(defn background
  "What the preview draws under the overlays: the held frame in Single-Frame
  Mode (nil until it is ready), otherwise the playing video."
  [world]
  (if (= :frame (st/mode world))
    (let [k (held-key world)]
      (if (= k (:key @held))
        (:bitmap @held)
        (do (ensure-held! world) nil)))
    (source)))

(defn with-background
  "Promise of (consume drawable) with what lies under the overlays at frame f:
  the held frame in Single-Frame Mode, otherwise video frame f."
  [world f consume]
  (if (= :frame (st/mode world))
    (.then (ensure-held! world) consume)
    (with-frame f consume)))

;; --- playback -----------------------------------------------------------------------

(defonce play-state (atom {:raf nil :t0 0 :f0 0}))

(defn- frame-of-time [t] (js/Math.floor (+ (* t (st/fps-value @eng/world)) 1e-6)))

(defn- tick-video [el]
  (fn step [_ meta]
    (when (:playing @eng/app)
      (eng/set-playhead! (frame-of-time (.-mediaTime meta)))
      (eng/changed!)
      (if (.-ended el)
        (swap! eng/app assoc :playing false)
        (.requestVideoFrameCallback el step)))))

(defn play! []
  (when-not (:playing @eng/app)
    (let [n (st/frames @eng/world)]
      (when (>= (:playhead @eng/app) (dec n)) (eng/set-playhead! 0) (seek! 0)))
    (swap! eng/app assoc :playing true)
    (eng/fire-event! :playhead (:playhead @eng/app))
    (if-let [el (:el @v)]
      (do (.requestVideoFrameCallback el (tick-video el))
          (.catch (.play el) (fn [e] (eng/log! :warning (str "play: " (.-message e))) (swap! eng/app assoc :playing false)))
          (.addEventListener el "ended" #(swap! eng/app assoc :playing false) #js {:once true}))
      ;; No video: play the placeholder by the wall clock.
      (let [t0 (js/performance.now) f0 (:playhead @eng/app)
            n (st/frames @eng/world)
            step (fn step []
                   (when (:playing @eng/app)
                     (let [f (+ f0 (frame-of-time (/ (- (js/performance.now) t0) 1000)))]
                       (if (>= f (dec n))
                         (do (eng/set-playhead! (dec n)) (swap! eng/app assoc :playing false))
                         (do (eng/set-playhead! f) (js/requestAnimationFrame step)))
                       (eng/changed!))))]
        (js/requestAnimationFrame step)))))

(defn pause! []
  (when (:playing @eng/app)
    (swap! eng/app assoc :playing false)
    (when-let [el (:el @v)]
      (.pause el)
      (eng/set-playhead! (frame-of-time (.-currentTime el)))
      (seek! (:playhead @eng/app)))
    (eng/fire-event! :playhead (:playhead @eng/app))
    (eng/changed!)))

;; --- export -----------------------------------------------------------------------------

(defonce export-job (atom nil))

(defn- canvas [w h]
  (if (exists? js/OffscreenCanvas)
    (js/OffscreenCanvas. w h)
    (let [c (js/document.createElement "canvas")] (set! (.-width c) w) (set! (.-height c) h) c)))

(defn- output []
  (mb/Output. #js {:format (mb/Mp4OutputFormat.) :target (mb/BufferTarget.)}))

(defn- export-with-video [world file on-progress max-frames still]
  (let [{:keys [width height]} (:doc world)
        fps (st/fps-value world)
        c (canvas width height)
        g (.getContext c "2d")
        input (mb/Input. #js {:source (mb/BlobSource. file) :formats mb/ALL_FORMATS})
        out (output)
        opts (cond-> {:input input :output out
                      :video {:frameRate fps :forceTranscode true :codec "avc" :quality mb/QUALITY_HIGH
                              :processedWidth width :processedHeight height
                              :process (fn [^js sample]
                                         (let [f (js/Math.round (* (.-timestamp sample) fps))]
                                           ;; Single-Frame Mode: the held frame replaces the picture;
                                           ;; the clip's audio is still copied unchanged.
                                           (.drawImage g (or still (.toCanvasImageSource sample)) 0 0 width height)
                                           (render/draw-overlays! g world (st/progress world f) 1)
                                           c))}}
               max-frames (assoc :trim {:start 0 :end (/ max-frames fps)}))]
    (-> (mb/Conversion.init (clj->js opts))
        (.then (fn [^js conv]
                 (when-not (.-isValid conv)
                   (throw (ex-info (str "cannot convert: " (str/join "; " (map #(.-reason %) (.-discardedTracks conv)))) {})))
                 (set! (.-onProgress conv) (fn [p] (on-progress p)))
                 (swap! export-job assoc :cancel #(.cancel conv))
                 (.execute conv)))
        (.then (fn [] (.-buffer (.-target out)))))))

(defn- export-placeholder [world on-progress max-frames]
  (let [{:keys [width height]} (:doc world)
        fps (st/fps-value world)
        n (cond-> (st/frames world) max-frames (min max-frames))
        c (canvas width height)
        g (.getContext c "2d")
        out (output)
        src (mb/CanvasSource. c #js {:codec "avc" :bitrate mb/QUALITY_HIGH})
        cancelled (atom false)]
    (.addVideoTrack out src #js {:frameRate fps})
    (swap! export-job assoc :cancel #(reset! cancelled true))
    (-> (.start out)
        (.then (fn []
                 (let [step (fn step [k]
                              (if (or (>= k n) @cancelled)
                                (js/Promise.resolve nil)
                                (do (render/draw-frame! g {:source nil :world world :frame k :width width :height height :s 1})
                                    (on-progress (/ k n))
                                    (.then (.add src (/ k fps) (/ 1 fps)) #(step (inc k))))))]
                   (step 0))))
        (.then (fn [] (if @cancelled (do (.cancel out) (throw (ex-info "cancelled" {}))) (.finalize out))))
        (.then (fn [] (.-buffer (.-target out)))))))

(defn export!
  "Render the video with the overlays burnt in. Promise of an ArrayBuffer."
  [{:keys [on-progress max-frames]}]
  (when @export-job (throw (ex-info "an export is already running" {})))
  (let [world @eng/world
        file (:file @v)
        t0 (js/Date.now)]
    (reset! export-job {:t0 t0})
    (-> (if file
          (.then (ensure-held! world) #(export-with-video world file on-progress max-frames %))
          (export-placeholder world on-progress max-frames))
        (.finally #(reset! export-job nil)))))

(defn cancel-export! []
  (when-let [c (:cancel @export-job)] (c)))

(defn download! [buf filename]
  (let [url (js/URL.createObjectURL (js/Blob. #js [buf] #js {:type "video/mp4"}))
        a (js/document.createElement "a")]
    (set! (.-href a) url)
    (set! (.-download a) filename)
    (.appendChild js/document.body a)
    (.click a)
    (.remove a)
    (js/setTimeout #(js/URL.revokeObjectURL url) 60000)))
