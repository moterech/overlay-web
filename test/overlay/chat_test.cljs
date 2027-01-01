(ns overlay.chat-test
  (:require [cljs.test :refer [deftest is testing]]
            [clojure.string :as str]
            [overlay.state :as st]
            [overlay.dsl :as dsl]
            [overlay.host.engine :as eng]
            [overlay.host.chat :as chat]))

(defn- world-with [f]
  (reset! eng/world (st/new-world))
  (st/begin! eng/world :host)
  (f)
  (st/commit! eng/world))

(deftest describe-folds-pairs
  (is (= "set :t.position=(300,240), :t.opacity=0.5"
         (chat/describe [] [] [[:t :position.y 240] [:t :position.x 300] [:t :opacity 0.5]])))
  (is (= "created :a; set :b.size=(40,30)" (chat/describe [:a] [] [[:b :size.h 30] [:b :size.w 40]])))
  (is (str/ends-with? (chat/describe [] [] (for [i (range 6)] [(keyword (str "o" i)) :opacity 0.5])) "(+2 more)")))

(deftest generic-tuning-panel-loads-for-every-type
  (world-with #(do (st/overlay-create eng/world :g {:type :group})
                   (st/overlay-create eng/world :t {:type :text :paging true :text "long text"})
                   (st/overlay-create eng/world :r {:type :rect})
                   (st/overlay-create eng/world :s {:type :shape :kind :triangle})
                   (st/overlay-create eng/world :l {:type :line})
                   (st/overlay-create eng/world :i {:type :image :resource :img_logo})
                   (st/overlay-create eng/world :t2 {:type :text})
                   (st/animation-create eng/world :t :fade {:type :fade})))
  (let [code (chat/tuner-code "tune_x" [:g :t :r :s :l :i :t2])
        e (dsl/new-env (fn [_]))
        _ (dsl/sync! e (assoc @eng/world :preview {} :playhead 0))
        r (dsl/load! e "tune_x" code)
        panels (get-in r [:ui :tune_x :panels])]
    (is (= :ok (:status r)) (pr-str (:error r)))
    (is (= 7 (count panels)) "six overlays plus the 'more' note")
    (is (some #(= :maxlines (:bind %)) (get-in panels [:p2 :controls])) "paged text gets lines per page")
    (is (some #(and (= :label (:kind %)) (str/includes? (first (:values %)) "fade")) (get-in panels [:p2 :controls])))
    (is (= :fill (:bind (some #(when (= "Fill" (:label %)) %) (get-in panels [:p3 :controls])))))))

(deftest want-tuning-collects-per-turn
  (swap! chat/c assoc :turn-tune [] :turn-tune-name nil)
  (let [m (chat/want-tuning "m1" [:a :b])]
    (chat/want-tuning "m2" [:b :c])
    (is (str/includes? m "Not marked exact"))
    (is (= [[:a :b :c] "m1"] [(:turn-tune @chat/c) (:turn-tune-name @chat/c)]))))

(deftest frame-picker-loads-and-its-buttons-hold-frames
  (reset! eng/world (assoc-in (st/new-world) [:resources :video_001 :frames] 300))
  (world-with #(st/hold-frame eng/world 120))
  (let [code (chat/picker-code [[120 "dialog fully open, cursor away"] [95 "before the pop-up"]])
        posts (atom [])
        e (dsl/new-env #(swap! posts conj %))
        _ (dsl/sync! e (assoc @eng/world :preview {:frames 300} :playhead 0))
        r (dsl/load! e "pick_frame" code)
        panels (get-in r [:ui :pick_frame :panels])
        cmd (fn [pn label] (:cmd (some #(when (str/starts-with? (:label %) label) %) (get-in panels [pn :controls]))))
        ops-of (fn [pn label]
                 (reset! posts [])
                 (dsl/invoke-cmd! e (cmd pn label) [])
                 (some :ops @posts))]
    (is (= :ok (:status r)) (pr-str (:error r)))
    (is (= [:candidates :nudge :mode] (keys panels)))
    (is (str/includes? (:label (first (get-in panels [:candidates :controls]))) "frame 120 (4.0 s): dialog fully open"))
    (is (= [[:project/hold-frame [95]]] (ops-of :candidates "2.")))
    (is (= [[:project/hold-frame [110]]] (ops-of :nudge "−10")))
    (is (= [[:project/hold-frame [121]]] (ops-of :nudge "+1 ")))
    (is (= [[:project/video-mode []]] (ops-of :mode "Back")))))

(deftest frame-change-descriptions
  (reset! eng/world (st/new-world))
  (is (= "switched to Single-Frame Mode holding frame 60 (2.0 s)" (chat/frame-change {} {:mode :frame :held-frame 60})))
  (is (= "switched back to Video Mode" (chat/frame-change {:mode :frame :held-frame 60} {:mode :video :held-frame 60})))
  (is (= "the held frame is now 61 (2.0 s)" (chat/frame-change {:mode :frame :held-frame 60} {:mode :frame :held-frame 61})))
  (is (nil? (chat/frame-change {} {}))))
