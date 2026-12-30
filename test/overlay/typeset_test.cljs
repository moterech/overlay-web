(ns overlay.typeset-test
  (:require [cljs.test :refer [deftest is testing]]
            [clojure.string :as str]
            [overlay.typeset :as ts]
            [overlay.state :as st]))

(defn lines
  ([text cap] (lines text cap :strong))
  ([text cap level] (first (ts/break-paragraph (ts/clusters text) cap level))))

(deftest clusters
  (is (= [2 3 1] [(count (ts/clusters "か\u3099き")) (count (ts/clusters "a\uD83D\uDE00b")) (count (ts/clusters "e\u0301"))])))

(deftest widths
  (is (= [1.0 0.5 1.0 0.5] [(ts/width "あ" nil) (ts/width "A" nil) (ts/width "「" nil) (ts/width "「" "。")])))

(deftest kinsoku
  (testing "no closing punctuation or small kana at a line start"
    (is (not-any? #(#{"。" "っ"} (subs % 0 1))
                  (concat (lines "あいうえおかきくけ。さしすせそ" 9) (lines "あいうえおかきくけっさしすせ" 9)))))
  (testing "no opening bracket at a line end (oidashi)"
    (let [ls (lines "あいうえおかきく「けこ」さしすせそ" 9)]
      (is (= ["く" "「"] [(subs (first ls) (dec (count (first ls)))) (subs (second ls) 0 1)]))))
  (testing "level none allows the break"
    (is (= "。" (subs (second (lines "あいうえおかきくけ。さしすせそ" 9 :none)) 0 1)))))

(deftest latin-and-phrases
  (is (= ["The quick" "brown fox" "jumps over" "the lazy dog"] (lines "The quick brown fox jumps over the lazy dog" 6)))
  (is (= ["今日は、" "晴れています。" "外出する際は" "日焼け止めを"] (lines "今日は、晴れています。外出する際は日焼け止めを" 10)))
  (is (= "「ああああ" (first (lines "「ああああああああああああ" 5)))))

(deftest pages-and-breaks
  (is (= [["一行目" "二行目"] ["三行目"] ["次のページ"]]
         (first (ts/layout "一行目\n二行目\n三行目\n\n次のページ" 10 2 :strong))))
  (let [[d w] (ts/durations [10 30] 12.0 1.0)]
    (is (= ["3.50" "8.50"] (map #(.toFixed % 2) d)))
    (is (= [] w)))
  (let [[d w] (ts/durations [5 5 5] 2.0 1.0)]
    (is (= ["0.667" "0.667" "0.667"] (map #(.toFixed % 3) d)))
    (is (= :W-DURATION-COMPRESSED (ffirst w))))
  (let [props {:text "あいうえおかきくけこ\n\nさしすせそ" :size.w 200 :size.h 20 :fontsize 40
               :maxlines 2 :kinsoku :strong :mindur 1.0 :maxcps 3.0}
        [pages warn] (ts/pages props 5.0)]
    (is (= [2 0 "0.60" 1.0 #{:W-BOX-HEIGHT :W-CPS} 2 1]
           [(count pages) (:start (first pages)) (.toFixed (:end (first pages)) 2) (:end (peek pages))
            (set (map first warn)) (:index (ts/page-at pages 0.99)) (:index (ts/page-at pages 0.2))]))))

(defn- in! [w f]
  (st/begin! w :run :script "test")
  (try (f) (st/commit! w) (catch :default e (st/rollback! w) (throw e))))

(deftest paged-overlay
  (let [w (atom (st/new-world))]
    (in! w #(st/overlay-create w :n {:type :text :paging true :size [400 120] :fontsize 40 :maxlines 2
                                     :text "一ページ目の文章です。\n\n二ページ目の文章です。"}))
    (is (= 2 (count (st/overlay-pages w :n))))
    (is (= "一ページ目の\n文章です。" (:text (st/effective @w :n 0.0))))
    (is (= "二ページ目の\n文章です。" (:text (st/effective @w :n 1.0))))
    (in! w #(do (st/overlay-create w :a {:type :text :text "長い\n\nテキスト"}) (st/overlay-create w :r {:type :rect})))
    (is (= [] (st/overlay-pages w :a)))
    (is (= "長い\n\nテキスト" (:text (st/effective @w :a 0.5))))
    (is (= [:overlay :type :r] (try (st/overlay-pages w :r) (catch :default e (st/error-code e)))))))
