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
