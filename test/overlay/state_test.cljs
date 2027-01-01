(ns overlay.state-test
  (:require [cljs.test :refer [deftest is testing]]
            [overlay.state :as st]))

(defn fresh [] (atom (st/new-world)))

(defn in! [w f]
  (st/begin! w :run :script "test")
  (try (let [r (f)] (st/commit! w) r)
       (catch :default e (st/rollback! w) (throw e))))

(defn code-of [f]
  (try (f) :ok (catch :default e (or (st/error-code e) (ex-message e)))))

(deftest overlay-create
  (let [w (fresh)]
    (in! w #(st/overlay-create w :title {:type :text :text "Hi" :position [100 800] :fontsize 36}))
    (is (= [[100 800] 100 36 1.0]
           (map #(st/overlay-get w :title %) [:position :position.x :fontsize :opacity])))))

(deftest schema-defaults-valid
  (let [world (st/new-world)]
    (is (empty? (for [[type leaves] (st/schema) [leaf spec] leaves
                      :when (try (st/validate world leaf spec (nth spec 3)) false (catch :default _ true))]
                  [type leaf])))))

(deftest invalid-value-changes-nothing
  (let [w (fresh)]
    (in! w #(st/overlay-create w :t {:type :text}))
    (st/begin! w :run)
    (let [c (code-of #(st/overlay-configure w :t {:opacity 0.5 :fontsize 0}))]
      (st/rollback! w)
      (is (= [[:property :range :fontsize] 1.0] [c (st/overlay-get w :t :opacity)])))))

(deftest hierarchical-paths
  (let [w (fresh)]
    (in! w #(st/overlay-create w :t {:type :text :shadow.color "#000000C0"}))
    (is (= ["#000000c0" [3.0 3.0] :composite]
           [(st/overlay-get w :t :shadow.color) (st/overlay-get w :t :shadow.offset)
            (:type (st/property-info w :t :shadow))]))))

(deftest group-delete
  (let [w (fresh)]
    (in! w #(do (st/overlay-create w :g {:type :group})
                (st/overlay-create w :a {:type :text :parent :g})
                (st/overlay-create w :b {:type :rect :parent :g})
                (st/overlay-create w :c {:type :text})))
    (st/begin! w :run)
    (st/overlay-delete w :g)
    (let [c (st/counters w)]
      (st/commit! w)
      (is (= [[:c] 3] [(st/overlay-list w) (:deletions c)])))))

(deftest readonly
  (let [w (fresh)]
    (st/begin! w :load :readonly true)
    (is (= [:state :readonly] (code-of #(st/overlay-create w :x {:type :text}))))
    (st/rollback! w)))

(deftest counting
  (let [w (fresh)]
    (in! w #(do (st/overlay-create w :g {:type :group})
                (doseq [i (range 1 5)] (st/overlay-create w (keyword (str "t" i)) {:type :text :parent :g}))))
    (st/begin! w :callback)
    (st/overlay-configure w :g {:opacity 0.5})
    (is (= 5 (:writes (st/counters w))) "a group write counts its descendants")
    (st/commit! w))
  (let [w (fresh)]
    (st/begin! w :run)
    (doseq [i (range 1 4)] (st/overlay-create w (keyword (str "t" i)) {:type :text :text "x" :fontsize 20 :color "red"}))
    (doseq [i (range 1 8)] (st/overlay-configure w :t1 {:opacity (/ i 10)}))
    (is (= {:creations 3 :deletions 0 :writes 7} (st/counters w)) "creation options are not writes")
    (st/rollback! w))
  (let [w (fresh)]
    (in! w #(st/overlay-create w :t {:type :text}))
    (st/begin! w :gesture)
    (doseq [v [0.1 0.2 0.3 0.4]] (st/property-set w :t :opacity v))
    (let [c (st/counters w)]
      (st/commit! w)
      (is (= [1 0.4 2] [(:writes c) (st/overlay-get w :t :opacity) (count (:undo @w))])
          "a gesture coalesces writes per property per element"))))

(deftest undo-redo
  (let [w (fresh)]
    (in! w #(st/overlay-create w :a {:type :text}))
    (in! w #(st/overlay-create w :b {:type :text}))
    (st/undo! w)
    (let [r1 (st/overlay-list w)]
      (st/redo! w)
      (let [r2 (st/overlay-list w)]
        (st/undo! w)
        (in! w #(st/overlay-create w :c {:type :text}))
        (is (= [[:a] [:a :b] [:a :c] 0] [r1 r2 (st/overlay-list w) (count (:redo @w))])))))
  (let [w (fresh)]
    (is (= "overlay :a already exists"
           (try (in! w #(do (st/overlay-create w :a {:type :text}) (st/overlay-create w :a {:type :text})))
                (catch :default e (ex-message e)))))
    (is (= [[] 0] [(st/overlay-list w) (count (:undo @w))]))))

(deftest time-model
  (let [world (st/new-world)]
    (is (= [5400 0 1.0 "0.500" 1.0]
           [(st/frames world) (st/progress world 0) (st/progress world 5399)
            (.toFixed (st/progress world 2700) 3) (st/progress world 99999)]))))

(deftest animations
  (let [w (fresh)]
    (in! w #(st/overlay-create w :t {:type :text}))
    (in! w #(do (st/animation-create w :t :fade-in {:type :fade :from 0 :to 1})
                (st/animation-create w :t :slide {:type :move :from [-400 0] :to [0 0]})))
    (st/begin! w :run)
    (is (= [:animation :conflict :fade-in] (code-of #(st/animation-create w :t :blink {:type :opacity :from 1 :to 0}))))
    (st/rollback! w)
    (is (= [:fade-in :slide] (st/animation-list w :t))))
  (testing "path and sub-path conflict; other paths do not"
    (let [w (fresh)]
      (in! w #(st/overlay-create w :t {:type :text}))
      (in! w #(st/animation-create w :t :a {:type :move}))
      (st/begin! w :run)
      (is (= [:animation :conflict :a] (code-of #(st/animation-create w :t :b {:type :keyframe :property :position.x :keys [[0 0] [1 10]]}))))
      (is (= :ok (code-of #(st/animation-create w :t :c {:type :keyframe :property :size.w :keys [[0 0] [1 10]]}))))
      (st/commit! w)))
  (testing "whole-video span with easing"
    (let [w (fresh)]
      (in! w #(do (st/overlay-create w :t {:type :text :opacity 0.8})
                  (st/animation-create w :t :fi {:type :fade :from 0 :to 1 :easing :ease-in})))
      (is (= ["0.00" "0.20" "0.80"] (map #(.toFixed (:opacity (st/effective @w :t %)) 2) [0 0.5 1])))))
  (testing "no :start or :duration"
    (let [w (fresh)]
      (in! w #(st/overlay-create w :t {:type :text}))
      (st/begin! w :run)
      (is (= [[:usage :start] [:usage :duration]]
             [(code-of #(st/animation-create w :t :a {:type :fade :start 10}))
              (code-of #(st/animation-create w :t :b {:type :fade :duration 15}))]))
      (st/rollback! w)))
  (testing "keyframes use progress 0..1, first 0 and last 1"
    (let [w (fresh)]
      (in! w #(st/overlay-create w :t {:type :text}))
      (st/begin! w :run)
      (is (every? #(= [:animation :keys] (take 2 %))
                  (for [ks [[[0 0]] [[0.1 0] [1 10]] [[0 0] [1.5 10]] [[0 0] [0.6 5] [0.4 8] [1 10]] [[0 0] ["frame" 10]]]]
                    (code-of #(st/animation-create w :t :k {:type :keyframe :property :position.x :keys ks})))))
      (st/animation-create w :t :k {:type :keyframe :property :position.x :keys [[0 0] [0.25 100] [1 200]]})
      (st/commit! w)
      (is (= [0 50 100 150 200] (map #(:position.x (st/effective @w :t %)) [0 0.125 0.25 0.625 1])))
      (is (= :ok (code-of #(in! w (fn [] (st/animation-create w :t :o {:type :keyframe :property :opacity :keys [0 0 0.5 1 1 1]}))))))
      "flat key lists are accepted too")))

(deftest frame-rate
  (let [w (fresh)]
    (in! w #(do (st/overlay-create w :t {:type :text})
                (st/animation-create w :t :a {:type :fade})))
    (let [anims (get-in @w [:doc :anims])]
      (st/begin! w :host)
      (st/convert-fps! w "30000/1001")
      (let [n1 (st/frames @w)]
        (st/convert-fps! w 25)
        (st/commit! w)
        (is (= ["25" 5395 4500 true] [(st/fps-string @w) n1 (st/frames @w) (= anims (get-in @w [:doc :anims]))]))
        (st/undo! w)
        (is (= "30" (st/fps-string @w)))))))

(deftest layout-align
  (let [w (fresh)]
    (in! w #(do (st/overlay-create w :t {:type :text})
                (st/layout-align w :t {:to :frame :anchor :s :margin [0 0 80 0]})))
    (is (= [[960 1000] :s] [(st/overlay-get w :t :position) (st/overlay-get w :t :anchor)]))))

(deftest change-detection
  (let [w (fresh)]
    (in! w #(st/overlay-create w :t {:type :text}))
    (let [old (:doc @w)]
      (in! w #(st/overlay-configure w :t {:opacity 0.5}))
      (is (= [[] [] [[:t :opacity 0.5]]] (st/changes old (:doc @w))))
      (is (not (st/structural? old (:doc @w)))))))

(deftest ids
  (let [w (fresh)]
    (is (= [:overlay :id "1x"] (code-of #(in! w (fn [] (st/overlay-create w "1x" {:type :text}))))))
    (in! w #(st/overlay-create w "lower-third" {:type :text}))
    (is (= [:lower-third] (st/overlay-list w)) "string ids become keywords")))

(defn- with-video [w frames]
  (swap! w assoc-in [:resources :video_001] {:type :video :width 1920 :height 1080 :fps [30 1] :frames frames :name "v"}))

(deftest single-frame-mode
  (let [w (fresh)]
    (with-video w 300)
    (testing "starts in Video Mode with no held frame"
      (is (= [:video nil] [(st/mode @w) (st/held-frame @w)])))
    (testing "holding a frame switches the mode and counts one write"
      (st/begin! w :run)
      (st/hold-frame w 120)
      (is (= 1 (:writes (st/counters w))))
      (st/commit! w)
      (is (= [:frame 120] [(st/mode @w) (st/held-frame @w)])))
    (testing "a mode switch is detected in either direction; changing the held frame is not one"
      (let [before (:doc @w)]
        (in! w #(st/hold-frame w 121))
        (is (not (st/mode-switch? before (:doc @w))))
        (let [b2 (:doc @w)]
          (in! w #(st/video-mode w))
          (is (st/mode-switch? b2 (:doc @w)))
          (is (st/mode-switch? (:doc @w) b2)))))
    (testing "Video Mode keeps the held frame for the next switch"
      (is (= [:video 121] [(st/mode @w) (st/held-frame @w)])))
    (testing "undo restores the mode"
      (st/undo! w)
      (is (= :frame (st/mode @w))))
    (testing "the frame must exist"
      (st/begin! w :run)
      (is (= [:project :frame 300] (code-of #(st/hold-frame w 300))))
      (is (= [:project :frame -1] (code-of #(st/hold-frame w -1))))
      (is (= [:project :frame 1.5] (code-of #(st/hold-frame w 1.5))))
      (st/rollback! w))
    (testing "holding the same frame again changes nothing"
      (st/begin! w :run)
      (st/hold-frame w 121)
      (is (= 0 (:writes (st/counters w))))
      (is (nil? (st/commit! w))))
    (testing "changing the frame rate keeps the held frame on the same picture"
      (in! w #(st/convert-fps! w 60))
      (is (= 242 (st/held-frame @w))))
    (testing "the clip keeps its length: progress and frames don't depend on the mode"
      (is (= 600 (st/frames @w))))))
