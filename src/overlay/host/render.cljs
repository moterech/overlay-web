(ns overlay.host.render
  "The canvas renderer. The preview, the assistant's preview images and the
  MP4 export all draw through draw-overlays!, so what the user and the
  assistant see is what gets exported (WYSIWYG)."
  (:require [clojure.string :as str]
            [overlay.state :as st]))

(def families
  {"Helvetica" "Helvetica, \"Hiragino Sans\", \"Hiragino Kaku Gothic ProN\", \"Noto Sans CJK JP\", sans-serif"
   "Times" "Times, \"Times New Roman\", \"Hiragino Mincho ProN\", \"Noto Serif CJK JP\", serif"
   "Courier" "Courier, \"Courier New\", \"Hiragino Sans\", monospace"
   "Menlo" "Menlo, Monaco, \"Hiragino Sans\", monospace"
   "Avenir" "Avenir, \"Avenir Next\", \"Hiragino Sans\", sans-serif"
   "Georgia" "Georgia, \"Hiragino Mincho ProN\", serif"})

(def line-height 1.25)

;; --- images -------------------------------------------------------------------

(defonce images (atom {}))     ; resource id -> HTMLImageElement / canvas
(defonce on-image-load (atom nil))

(defn- builtin-logo []
  (let [c (js/document.createElement "canvas")]
    (set! (.-width c) 240) (set! (.-height c) 96)
    (let [g (.getContext c "2d")]
      (set! (.-fillStyle g) "#1f6feb") (.fillRect g 0 0 240 96)
      (set! (.-fillStyle g) "#ffffff") (set! (.-font g) "bold 40px Helvetica, sans-serif")
      (set! (.-textAlign g) "center") (set! (.-textBaseline g) "middle")
      (.fillText g "LOGO" 120 50))
    c))

(defn register-image!
  "Make an image resource drawable: url is a data or blob URL."
  [id url]
  (let [img (js/Image.)]
    (set! (.-onload img) #(when-let [f @on-image-load] (f)))
    (set! (.-src img) url)
    (swap! images assoc id img)))

(defn- image-for [id]
  (or (get @images id)
      (when (= id :img_logo)
        (let [c (builtin-logo)] (swap! images assoc id c) c))))

(defn- ready? [img] (or (not (instance? js/HTMLImageElement img)) (and (.-complete img) (pos? (.-naturalWidth img)))))

;; --- drawing ------------------------------------------------------------------

(defn- rad [deg] (/ (* deg js/Math.PI) 180))

(defn- corners
  "Canvas points of a local box (0..w, 0..h) whose anchor point sits at x y,
  turned by rot degrees clockwise about it."
  [x y w h fx fy rot]
  (let [a (rad rot) c (js/Math.cos a) s (js/Math.sin a)]
    (for [[lx ly] [[0 0] [w 0] [w h] [0 h]]
          :let [dx (- lx (* fx w)) dy (- ly (* fy h))]]
      [(+ x (- (* dx c) (* dy s))) (+ y (* dx s) (* dy c))])))

(defn- with-xform [g x y rot f]
  (.save g)
  (.translate g x y)
  (when-not (zero? rot) (.rotate g (rad rot)))
  (f)
  (.restore g))

(defn- css-color [c] (if (str/blank? c) nil c))

(defn- draw-text! [g p x y s]
  (let [sc (:scale p)
        px (max 1 (* (:fontsize p) sc s))
        lines (str/split (str (:text p)) #"\n" -1)
        _ (set! (.-font g) (str px "px " (get families (:font p) "sans-serif")))
        widths (mapv #(.-width (.measureText g %)) lines)
        bw (reduce max 0 widths)
        lh (* px line-height)
        bh (* lh (count lines))
        [fx fy] (st/anchor-fracs (:anchor p))
        rot (:rotation p)
        ;; The line justification follows the anchor, so every line starts at
        ;; x 0 relative to the anchor point (left, centre or right edge).
        align (case fx 0 "left" 0.5 "center" "right")
        draw (fn [color]
               (set! (.-fillStyle g) color)
               (set! (.-textAlign g) align)
               (set! (.-textBaseline g) "middle")
               (doseq [[i l] (map-indexed vector lines)]
                 (.fillText g l 0 (+ (- (* fy bh)) (* (+ i 0.5) lh)))))]
    (when-let [sh (css-color (:shadow.color p))]
      (with-xform g (+ x (* (:shadow.offset.x p) s)) (+ y (* (:shadow.offset.y p) s)) rot #(draw sh)))
    (with-xform g x y rot #(draw (or (css-color (:color p)) "white")))
    (corners x y bw bh fx fy rot)))

(defn- draw-box! [g type p x y w h]
  (let [[fx fy] (st/anchor-fracs (:anchor p))
        rot (:rotation p)
        s1 (:stroke-scale p 1)]
    (with-xform g x y rot
      (fn []
        (let [ox (- (* fx w)) oy (- (* fy h))]
          (.beginPath g)
          (case type
            :rect (.rect g ox oy w h)
            :shape (if (= :ellipse (:kind p))
                     (.ellipse g (+ ox (/ w 2)) (+ oy (/ h 2)) (/ w 2) (/ h 2) 0 0 (* 2 js/Math.PI))
                     (do (.moveTo g (+ ox (/ w 2)) oy) (.lineTo g (+ ox w) (+ oy h)) (.lineTo g ox (+ oy h)) (.closePath g))))
          (when-let [f (css-color (:fill p))] (set! (.-fillStyle g) f) (.fill g))
          (when-let [o (css-color (:outline p))]
            (set! (.-strokeStyle g) o)
            (set! (.-lineWidth g) (max 1 (* (:width p) s1)))
            (.stroke g)))))
    (corners x y w h fx fy rot)))

(defn- draw-image! [g p x y w h]
  (let [[fx fy] (st/anchor-fracs (:anchor p))
        rot (:rotation p)
        img (some-> (:resource p) image-for)]
    (with-xform g x y rot
      (fn []
        (let [ox (- (* fx w)) oy (- (* fy h))]
          (if (and img (ready? img))
            (let [iw (or (.-naturalWidth img) (.-width img)) ih (or (.-naturalHeight img) (.-height img))
                  iw (if (pos? iw) iw (.-width img)) ih (if (pos? ih) ih (.-height img))
                  cl (:crop.left p) ct (:crop.top p)
                  sw (* iw (max 0.01 (- 1 cl (:crop.right p)))) sh (* ih (max 0.01 (- 1 ct (:crop.bottom p))))]
              (.drawImage g img (* cl iw) (* ct ih) sw sh ox oy w h))
            (do (set! (.-fillStyle g) "#2d333b") (.fillRect g ox oy w h)
                (set! (.-strokeStyle g) "#8b949e") (.strokeRect g ox oy w h)
                (set! (.-fillStyle g) "#c9d1d9") (set! (.-font g) "12px Menlo, monospace")
                (set! (.-textAlign g) "center") (set! (.-textBaseline g) "middle")
                (.fillText g (str "image: " (some-> (:resource p) name)) (+ ox (/ w 2)) (+ oy (/ h 2))))))))
    (corners x y w h fx fy rot)))

(defn- draw-line! [g p x y w h s]
  (let [lw (max 1 (* (:width p) s))]
    (.beginPath g) (.moveTo g x y) (.lineTo g (+ x w) (+ y h))
    (set! (.-strokeStyle g) (or (css-color (:color p)) "white"))
    (set! (.-lineWidth g) lw)
    (.stroke g)
    ;; A thin box along the line, for hit testing and the selection outline.
    (let [len (max 1 (js/Math.hypot w h)) nx (* (/ (- h) len) (max 4 lw)) ny (* (/ w len) (max 4 lw))]
      [[(+ x nx) (+ y ny)] [(+ x w nx) (+ y h ny)] [(- (+ x w) nx) (- (+ y h) ny)] [(- x nx) (- y ny)]])))

(defn draw-overlays!
  "Draw the overlays of world at progress p onto 2d context g, with project
  pixels scaled by s. Returns [[id points] ...] bottom to top."
  [g world p s]
  (vec (for [[id type props] (st/render-list world p)]
         (let [x (* (:position.x props) s) y (* (:position.y props) s)
               sc (:scale props)
               w (* (:size.w props) sc s) h (* (:size.h props) sc s)]
           (.save g)
           (set! (.-globalAlpha g) (:opacity props))
           (let [pts (case type
                       :text (draw-text! g props x y s)
                       (:rect :shape) (draw-box! g type (assoc props :stroke-scale s) x y w h)
                       :line (draw-line! g props x y w h s)
                       :image (draw-image! g props x y w h)
                       :group nil)]
             (.restore g)
             [id pts])))))

(defn draw-placeholder! [g width height]
  (set! (.-fillStyle g) "#161b22")
  (.fillRect g 0 0 width height)
  (dotimes [i 8]
    (set! (.-fillStyle g) (if (odd? i) "#202a38" "#1e2734"))
    (.fillRect g (* i (/ width 8)) (* height 0.62) (/ width 8) (* height 0.38))))

(defn draw-frame!
  "Video frame (or placeholder) plus overlays. source: a drawable or nil."
  [g {:keys [source world frame width height s]}]
  (if source
    (.drawImage g source 0 0 width height)
    (draw-placeholder! g width height))
  (draw-overlays! g world (st/progress world frame) s))

;; --- hit testing ----------------------------------------------------------------

(defn- inside? [[px py] pts]
  (let [v (vec pts) n (count v)]
    (loop [i 0 j (dec n) in false]
      (if (>= i n)
        in
        (let [[xi yi] (v i) [xj yj] (v j)]
          (recur (inc i) i (if (and (not= (> yi py) (> yj py))
                                    (< px (+ xi (/ (* (- xj xi) (- py yi)) (- yj yi)))))
                             (not in) in)))))))

(defn hit [geoms x y]
  (some (fn [[id pts]] (when (and (seq pts) (inside? [x y] pts)) id)) (rseq geoms)))

(defn outline! [g pts color]
  (when (seq pts)
    (.save g)
    (set! (.-strokeStyle g) color)
    (set! (.-lineWidth g) 1.5)
    (.setLineDash g #js [5 3])
    (.beginPath g)
    (let [[[x0 y0] & more] pts]
      (.moveTo g x0 y0)
      (doseq [[x y] more] (.lineTo g x y)))
    (.closePath g)
    (.stroke g)
    (.restore g)))

(defn bbox
  "[x0 y0 x1 y1] around the points of the given ids, or nil."
  [geoms ids]
  (let [ids (set ids)
        pts (mapcat second (filter #(ids (first %)) geoms))]
    (when (seq pts)
      [(reduce min (map first pts)) (reduce min (map second pts))
       (reduce max (map first pts)) (reduce max (map second pts))])))
