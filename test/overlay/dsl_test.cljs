(ns overlay.dsl-test
  (:require [cljs.test :refer [deftest is testing]]
            [overlay.dsl :as dsl]
            [overlay.state :as st]
            [overlay.api :as api]))

(defn env [] (let [posts (atom [])] [(dsl/new-env #(swap! posts conj %)) posts]))

(defn replay
  "Apply a job's ops to a fresh host world, as the host does."
  [world kind ops]
  (let [w (atom world)]
    (st/begin! w kind :script "t")
    (doseq [op ops] (api/replay! w op))
    (st/commit! w)
    w))

(deftest macro-records-and-replays
  (let [[e] (env)
        r (dsl/run! e "m" "(doseq [[i t] (map-indexed vector [\"Intro\" \"Setup\"])]
                             (overlay/create (keyword (str \"cap_\" i)) {:type :text :text t :position [80 (+ 80 (* 56 i))]}))
                           (animation/create :cap_0 :fade-in {:type :keyframe :property :opacity :keys [[0 0] [0.1 1] [1 1]] :easing :ease-out})
                           (count (overlay/list))")]
    (is (= :ok (:status r)))
    (is (= "2" (:value r)) "reads see the script's own writes")
    (is (= 3 (count (:ops r))))
    (let [w (replay (st/new-world) :run (:ops r))]
      (is (= [:cap_0 :cap_1] (st/overlay-list w)))
      (is (= [80 136] (st/overlay-get w :cap_1 :position))))
    (is (= [] (st/overlay-list (:world @e))) "the worker keeps no state of its own")))

(deftest errors-have-lines
  (let [[e] (env)
        r (dsl/run! e "m" "(overlay/create :a {:type :text})\n(overlay/create :a {:type :text})\n")]
    (is (= :error (:status r)))
    (is (= [:overlay :exists :a] (get-in r [:error :code])))
    (is (= 2 (get-in r [:error :line])))
    (is (re-find #"already exists" (get-in r [:error :message]))))
  (let [[e] (env)
        r (dsl/run! e "m" "(animation/create :x :a {:type :fade :start 10})")]
    (is (= [:overlay :notfound :x] (get-in r [:error :code])))))

(deftest sandbox-surface
  (let [[e] (env)]
    (doseq [code ["(js/fetch \"http://example.com\")" "(.-location js/globalThis)" "(require '[clojure.java.io])"
                  "(set! (.-x js/globalThis) 1)"]]
      (is (= :error (:status (dsl/run! e "m" code))) code))
    (is (= :ok (:status (dsl/run! e "m" "(defn f [x] (* 2 x)) (reduce + (map f (range 10)))"))))
    (testing "no route to JS constructors (Function would compile code)"
      (doseq [code ["(aget \"\" \"constructor\")" "(type \"\")" "(.-constructor {})" "(.toFixed 1.5 2)"
                    "(clj->js {})" "(js/Function \"x\")" "(goog.object/get \"\" \"constructor\")"]]
        (is (= :error (:status (dsl/run! e "m" code))) code))
      (doseq [code ["(get \"\" \"constructor\")" "(get #js {} \"constructor\")" "(get (fn []) \"call\")"
                    "(:constructor \"\")" "(get-in #js {} [\"constructor\"])"]]
        (is (= "" (:value (dsl/run! e "m" code))) code)))))

(deftest gui-tool
  (let [[e posts] (env)
        code "(editor/create :tune {:title \"Tune\"})
              (editor/panel :tune :p {:title \"Title\" :element :title})
              (editor/control :tune :p :slider {:label \"Opacity\" :bind :opacity :min 0 :max 1})
              (editor/control :tune :p :button {:label \"Bigger\" :command (fn [] (overlay/configure :title {:fontsize 72}))})
              (def hits (atom 0))
              (on :selection (fn [ids] (swap! hits inc) (when (seq ids) (editor/rebind :tune :p (first ids)))))
              (editor/show :tune)"
        r (dsl/load! e "tool" code)]
    (is (= :ok (:status r)) (pr-str (:error r)))
    (is (= [] (:ops r)))
    (let [ed (get-in r [:ui :tune])]
      (is (= ["Tune" true :title [:slider :button]]
             [(:title ed) (:visible ed) (get-in ed [:panels :p :element]) (map :kind (get-in ed [:panels :p :controls]))])))
    (testing "top-level code is read-only"
      (let [r2 (dsl/load! e "bad" "(overlay/create :x {:type :text})")]
        (is (= [:state :readonly] (get-in r2 [:error :code])))))
    (testing "a button callback records ops for the host"
      (let [cmd (-> r :ui :tune :panels :p :controls second :cmd)
            w (replay (st/new-world) :host [[:overlay/create [:title {:type :text}]]])]
        (dsl/sync! e (assoc @w :preview {} :playhead 0))
        (reset! posts [])
        (dsl/invoke-cmd! e cmd [])
        (is (= [{:type :ops :sid "tool" :ops [[:overlay/configure [:title {:fontsize 72}]]]}] @posts))))
    (testing "events reach subscribers; UI changes are posted"
      (reset! posts [])
      (dsl/fire! e :selection [[:logo]])
      (is (= [:ui] (map :type @posts)))
      (is (= :logo (get-in (first @posts) [:editors :tune :panels :p :element]))))
    (testing "unload removes the tool's UI and handlers"
      (dsl/unload! e "tool")
      (reset! posts [])
      (dsl/fire! e :selection [[]])
      (is (= [] @posts))
      (is (= {} (:editors @e))))))

(deftest effects-and-output
  (let [[e] (env)
        r (dsl/run! e "m" "(println \"hello\" 1) (preview/seek 30) (preview/playhead)")]
    (is (= [:ok ["hello 1"] "30" [[:preview/seek [30]]]] [(:status r) (:out r) (:value r) (:ops r)]))))

(deftest project-mode-ops
  (let [[e] (env)
        world (assoc-in (st/new-world) [:resources :video_001 :frames] 90)]
    (dsl/sync! e (assoc world :preview {} :playhead 0))
    (let [r (dsl/run! e "m" "(project/hold-frame 42) [(project/mode) (project/held-frame)]")]
      (is (= :ok (:status r)) (pr-str (:error r)))
      (is (= "[:frame 42]" (:value r)) "reads see the script's own switch")
      (is (= [[:project/hold-frame [42]]] (:ops r)))
      (let [w (replay world :run (:ops r))]
        (is (= [:frame 42] [(st/mode @w) (st/held-frame @w)]))))
    (let [r (dsl/run! e "m" "(project/hold-frame 90)")]
      (is (= [:project :frame 90] (get-in r [:error :code]))))
    (let [r (dsl/run! e "m" "(project/video-mode)")]
      (is (= [[:project/video-mode []]] (:ops r))))))
