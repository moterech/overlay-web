(ns overlay.project-file-test
  (:require [cljs.test :refer [deftest is testing]]
            [clojure.string :as str]
            [overlay.state :as st]
            [overlay.project-file :as pf]))

(defn- in! [w f]
  (st/begin! w :run :script "test")
  (try (let [r (f)] (st/commit! w) r)
       (catch :default e (st/rollback! w) (throw e))))

(defn- sample []
  (let [w (atom (st/new-world))]
    (in! w #(st/overlay-create w :title {:type :text :text "こんにちは\n\"quoted\" \\ text" :position [960 420]
                                         :anchor :center :shadow.color "#00000080" :paging true}))
    (in! w #(st/overlay-create w :logo {:type :image :resource :img_logo :opacity 0.5 :crop.left 0.1}))
    (in! w #(st/animation-create w :title :intro {:type :keyframe :property :opacity
                                                  :keys [[0 0] [0.05 1] [1 1]] :easing :ease-out}))
    (in! w #(st/overlay-create w :tmp {:type :rect}))
    (st/undo! w)
    (array-map :format pf/format-id
               :state (select-keys @w [:doc :extra :undo :redo])
               :project {:scripts {"title_tool" {:kind :gui :order 1 :vorder ["ab12"]
                                                 :versions {"ab12" {:text "(editor/create :t {})" :origin :ai
                                                                    :created 1767225600000}}}}
                         :history [{:time 1767225600123 :script "title_tool" :version "ab12" :kind :run
                                    :result :error :counters {:creations 0 :deletions 0 :writes 0}
                                    :approval :none :error {:message "boom" :line 3 :code [:overlay :exists :t]}}]
                         :images {:img_a {:name "a.png" :width 2 :height 2 :url "data:image/png;base64,iVBORw0KGgo="}}
                         :video {:name "clip.mp4" :info {:name "clip.mp4" :width 1920 :height 1080 :fps [30000 1001]
                                                         :frames 90 :seconds 3.003 :audio true}}
                         :settings {:thresholds {} :version-keep 10 :history-max 500 :undo-limit 500}})))

(deftest round-trip
  (let [d (sample)
        text (pf/encode d)]
    (is (str/starts-with? text ";; overlay-web project\n{:format "))
    (is (= 3 (count (str/split-lines (subs text (inc (str/index-of text "\n")))))) "one top-level key per line")
    (is (= d (pf/decode text)))
    (is (seq (get-in (pf/decode text) [:state :redo])) "undo and redo stacks are kept")))

(deftest refuses-unreadable-values
  (is (thrown-with-msg? js/Error #"can't be saved as EDN"
        (pf/encode {:format pf/format-id :state {:doc {:bad (keyword "has space")}}}))))

(deftest rejects-other-files
  (testing "the old transit JSON format"
    (is (thrown-with-msg? js/Error #"not an overlay-web project"
          (pf/decode "[\"^ \",\"~:format\",\"overlay-web-project/1\",\"~:state\",[\"^ \"]]"))))
  (testing "EDN that isn't a project"
    (is (thrown-with-msg? js/Error #"not an overlay-web project" (pf/decode "{:format \"something-else\"}")))
    (is (thrown-with-msg? js/Error #"not an overlay-web project" (pf/decode "(js/alert 1)"))))
  (testing "no code evaluation or unknown tags"
    (is (thrown-with-msg? js/Error #"not an EDN file" (pf/decode "#=(js/alert 1)")))
    (is (thrown-with-msg? js/Error #"not an EDN file" (pf/decode "#js {:a 1}"))))
  (testing "garbage"
    (is (thrown-with-msg? js/Error #"not an EDN file" (pf/decode "{:format")))))
