(ns overlay.host.preview
  "The preview canvas: draws the current frame and overlays, picks and drags
  overlays, captures regions for the assistant, and renders the assistant's
  preview images through the same renderer as the export."
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [overlay.state :as st]
            [overlay.host.engine :as eng]
            [overlay.host.render :as render]
            [overlay.host.video :as video]))

(defonce pv (atom {:canvas nil :geoms [] :drag nil :capture nil :raf nil :s 1 :dpr 1}))
(defonce capture-ui (r/atom nil))   ; {:mode :select} or {:region .. :b64 ..}

(defn- doc-size [] (let [d (:doc @eng/world)] [(:width d) (:height d)]))

(defn draw! []
  (swap! pv assoc :raf nil)
  (when-let [c (:canvas @pv)]
    (let [[W H] (doc-size)
          dpr (or js/window.devicePixelRatio 1)
          css-w (max 320 (.-clientWidth (.-parentNode c)))
          css-w (min css-w (* 1.0 css-w))
          css-h (* css-w (/ H W))
          pw (js/Math.round (* css-w dpr)) ph (js/Math.round (* css-h dpr))]
      (when (or (not= (.-width c) pw) (not= (.-height c) ph))
        (set! (.-width c) pw) (set! (.-height c) ph)
        (set! (.. c -style -height) (str css-h "px")))
      (let [g (.getContext c "2d")
            s (/ pw W)
            world @eng/world
            f (:playhead @eng/app)
            src (video/background world)]
        (when-not (:playing @eng/app) (video/seek! f))
        (.clearRect g 0 0 pw ph)
        (let [geoms (render/draw-frame! g {:source src :world world :frame f :width pw :height ph :s s})]
          (swap! pv assoc :geoms geoms :s s :dpr dpr)
          (doseq [id (:selection world)]
            (render/outline! g (some #(when (= id (first %)) (second %)) geoms) "#f2cc60"))
          (when-let [{:keys [x0 y0 x1 y1]} (:capture @pv)]
            (.save g)
            (set! (.-strokeStyle g) "#58a6ff") (set! (.-lineWidth g) 2)
            (.setLineDash g #js [6 4])
            (.strokeRect g (min x0 x1) (min y0 y1) (js/Math.abs (- x1 x0)) (js/Math.abs (- y1 y0)))
            (.restore g)))))))

(defn redraw! []
  (when-not (:raf @pv)
    (swap! pv assoc :raf (js/requestAnimationFrame draw!))))

;; --- pointer ------------------------------------------------------------------------

(defn- point [e]
  (let [c (:canvas @pv)
        r (.getBoundingClientRect c)
        k (/ (.-width c) (.-width r))]
    [(* k (- (.-clientX e) (.-left r))) (* k (- (.-clientY e) (.-top r)))]))

(defn- project-point [[x y]] (let [s (:s @pv)] [(js/Math.round (/ x s)) (js/Math.round (/ y s))]))

(defn on-down [e]
  (let [[x y :as pt] (point e)
        [px py] (project-point pt)]
    (.setPointerCapture (.-target e) (.-pointerId e))
    (if (= :select (:mode @capture-ui))
      (swap! pv assoc :capture {:x0 x :y0 y :x1 x :y1 y})
      (let [id (render/hit (:geoms @pv) x y)]
        (eng/fire-event! :preview-click id px py)
        (swap! pv assoc :drag nil)
        (when-not (st/in-txn? eng/world)
          (if-not id
            (eng/select! [])
            (do (st/overlay-select eng/world [id])
                (st/begin! eng/world :host :label (str "Move " (name id)))
                (swap! pv assoc :drag {:id id :x x :y y :pos (st/overlay-get eng/world id :position) :moved false})
                (eng/changed!))))))
    (redraw!)))

(defn on-move [e]
  (let [[x y] (point e)]
    (cond
      (:capture @pv) (do (swap! pv update :capture assoc :x1 x :y1 y) (redraw!))
      (:drag @pv)
      (let [{:keys [id pos] x0 :x y0 :y} (:drag @pv)
            s (:s @pv)
            dx (/ (- x x0) s) dy (/ (- y y0) s)]
        (try (st/overlay-configure eng/world id {:position [(js/Math.round (+ (first pos) dx)) (js/Math.round (+ (second pos) dy))]})
             (swap! pv assoc-in [:drag :moved] true)
             (eng/fire-event! :preview-drag id (js/Math.round dx) (js/Math.round dy) :move)
             (catch :default _ nil))
        (eng/changed!)))))

(declare capture-done!)

(defn on-up [_]
  (cond
    (:capture @pv) (let [{:keys [x0 y0 x1 y1]} (:capture @pv)]
                     (swap! pv assoc :capture nil)
                     (capture-done! (min x0 x1) (min y0 y1) (max x0 x1) (max y0 y1)))
    (:drag @pv)
    (let [{:keys [id]} (:drag @pv)
          [x y] (st/overlay-get eng/world id :position)]
      (st/txn-set! eng/world :label (str "Move " (name id) " to (" x "," y ")"))
      (eng/commit-host!)
      (swap! pv assoc :drag nil)
      (eng/fire-event! :preview-drag id 0 0 :end))))

;; --- images for the assistant and captures -----------------------------------------------

(defn- canvas [w h]
  (let [c (js/document.createElement "canvas")] (set! (.-width c) w) (set! (.-height c) h) c))

(defn- png-b64 [c] (subs (.toDataURL c "image/png") (count "data:image/png;base64,")))

(defn render-region
  "Promise of [base64 info] for frame f: region [x0 y0 x1 y1] in project
  pixels (nil = whole frame), out-w pixels wide."
  [f region out-w]
  (-> (video/with-background @eng/world f
        (fn [src]
               (let [world @eng/world
                     [W H] (doc-size)
                     full (canvas W H)
                     geoms (render/draw-frame! (.getContext full "2d") {:source src :world world :frame f :width W :height H :s 1})
                     [x0 y0 x1 y1] (or region [0 0 W H])
                     rw (max 1 (- x1 x0)) rh (max 1 (- y1 y0))
                     out-w (js/Math.round out-w)
                     out-h (max 1 (js/Math.round (* out-w (/ rh rw))))
                     out (canvas out-w out-h)
                     g (.getContext out "2d")]
                 (set! (.-imageSmoothingQuality g) "high")
                 (.drawImage g full x0 y0 rw rh 0 0 out-w out-h)
                 {:b64 (png-b64 out) :geoms geoms
                  :info (str (if region
                          (str "frame " f ", region (" x0 "," y0 ")-(" x1 "," y1 ") of the " W "x" H " frame, zoom "
                               (.toFixed (/ out-w rw) 1) "x")
                          (str "frame " f ", the whole " W "x" H " frame at " out-w " px wide"))
                          (when (= :frame (st/mode world))
                            (str " (Single-Frame Mode: the picture is held frame " (st/held-frame world) ")")))})))))

(defn preview-images
  "For the assistant: promise of [[base64 info] ...]: the whole frame at 1024
  px and, when the given overlays cover a small area, a close-up of them."
  [frame ids]
  (let [n (st/frames @eng/world)
        f (if (and (integer? frame) (>= frame 0)) (min frame (dec n)) (:playhead @eng/app))
        [W H] (doc-size)]
    (-> (render-region f nil 1024)
        (.then (fn [{:keys [b64 info geoms]}]
                 (let [full [b64 info]
                       bb (when (seq ids) (render/bbox geoms ids))]
                   (if-not bb
                     [full]
                     (let [[x0 y0 x1 y1] bb
                           pad 24
                           x0 (max 0 (- x0 pad)) y0 (max 0 (- y0 pad)) x1 (min W (+ x1 pad)) y1 (min H (+ y1 pad))
                           area (/ (* (- x1 x0) (- y1 y0)) (* W H))]
                       (if (> area 0.35)
                         [full]
                         (.then (render-region f (mapv js/Math.round [x0 y0 x1 y1]) (min 1024 (max 256 (* 2 (- x1 x0)))))
                                (fn [{:keys [b64 info]}] [full [b64 (str "close-up: " info)]])))))))))))

(defn contact-sheet
  "For the assistant: promise of [base64 info], one image of n numbered
  thumbnails of the video's own frames (no overlays, whatever the mode),
  evenly spread from frame `from` to frame `to`."
  [from to n]
  (let [world @eng/world
        last-frame (dec (st/frames world))
        from (max 0 (min last-frame from))
        to (max from (min last-frame to))
        n (max 1 (min 24 n (inc (- to from))))
        frames (vec (distinct (for [i (range n)]
                                (js/Math.round (+ from (if (= n 1) 0 (* i (/ (- to from) (dec n)))))))))
        [W H] (doc-size)
        cols (min 4 (count frames))
        rows (js/Math.ceil (/ (count frames) cols))
        tw 320 th (js/Math.round (* tw (/ H W)))
        sheet (canvas (* cols tw) (* rows th))
        g (.getContext sheet "2d")
        fps (st/fps-value world)]
    (set! (.-fillStyle g) "#000") (.fillRect g 0 0 (.-width sheet) (.-height sheet))
    (-> (reduce (fn [p [i f]]
                  (.then p (fn [_]
                             (video/with-frame f
                               (fn [src]
                                 (let [x (* (mod i cols) tw) y (* (quot i cols) th)]
                                   (if src
                                     (.drawImage g src x y tw th)
                                     (do (.save g) (.translate g x y) (render/draw-placeholder! g tw th) (.restore g)))
                                   (set! (.-font g) "bold 18px Helvetica, sans-serif")
                                   (let [label (str "#" (inc i) " f" f " " (.toFixed (/ f fps) 1) "s")
                                         lw (+ 10 (.-width (.measureText g label)))]
                                     (set! (.-fillStyle g) "rgba(0,0,0,0.7)") (.fillRect g x y lw 26)
                                     (set! (.-fillStyle g) "#fff") (.fillText g label (+ x 5) (+ y 19)))))))))
                (js/Promise.resolve nil) (map-indexed vector frames))
        (.then (fn [_]
                 [(png-b64 sheet)
                  (str "contact sheet of the video's own frames (no overlays), " (count frames) " thumbnails, "
                       cols " per row, left to right then down: frames " (str/join ", " frames))])))))

(defn capture-begin! [] (reset! capture-ui {:mode :select}))

(defn capture-done! [x0 y0 x1 y1]
  (let [s (:s @pv)
        [W H] (doc-size)
        tiny (or (< (- x1 x0) 6) (< (- y1 y0) 6))
        region (when-not tiny (mapv #(js/Math.round (/ % s)) [x0 y0 x1 y1]))
        region (when region [(max 0 (region 0)) (max 0 (region 1)) (min W (region 2)) (min H (region 3))])
        f (:playhead @eng/app)
        out-w (if region (min 1024 (max 256 (* 2 (- (region 2) (region 0))))) 1024)]
    (reset! capture-ui {:mode :busy})
    (-> (render-region f region out-w)
        (.then (fn [{:keys [b64 info]}] (reset! capture-ui {:mode :done :b64 b64 :info info})))
        (.catch (fn [e] (eng/log! :error (str "capture: " (ex-message e))) (reset! capture-ui nil))))))
