(ns overlay.typeset
  "Line breaking and paging for long text overlays (D20, TXT-*).

  The layout depends only on the text and the overlay's properties, so it is
  deterministic and independent of installed fonts (STM-08). Widths are
  counted in em: full-width characters are 1, half-width ones (ASCII, Latin,
  half-width katakana) 0.5. The line length is size.w / fontsize em (D21).

  Concepts follow the typesetreaming PoC (JLReq / JIS X 4051 basics):
  kinsoku shori with push-back (oidashi), yakumono compression, no breaks
  inside Latin words, ranked phrase boundaries in place of bunsetsu analysis,
  and pages timed by character count with a minimum display time."
  (:require [clojure.string :as str]))

(def head-strong
  (set (str/split "、 。 ， ． ・ ： ； ？ ！ ） 〕 ｝ 〉 》 」 』 】 〙 〗 〟 ゛ ゜ 々 〻 ー ぁ ぃ ぅ ぇ ぉ っ ゃ ゅ ょ ゎ ゕ ゖ ァ ィ ゥ ェ ォ ッ ャ ュ ョ ヮ ヵ ヶ ｡ ｣ ､ ･ ｧ ｨ ｩ ｪ ｫ ｬ ｭ ｮ ｯ ｰ ] ) } , . : ; ? ! % ’ ” ‰ °" #" ")))
(def head-weak-extra #{"—" "–" "…" "‥" "〜"})
(def tail-prohibited (set (str/split "（ 〔 [ ( ｛ { 〈 《 「 『 【 〘 〖 “ ‘ ｢" #" ")))
(def yakumono (set (str/split "（ ） 「 」 『 』 【 】 〔 〕 〈 〉 《 》 〘 〙 〖 〗 、 。 ， ． ・ ： ； ｢ ｣ ､ ｡" #" ")))
(def openers (set (str/split "（ 「 『 【 〔 〈 《 〘 〖 ｢" #" ")))
(def phrase-end (set (str/split "、 。 ， ． ！ ？ ! ? , . ; :" #" ")))
(def particles (set (str/split "は が を に で と の へ も や" #" ")))
(def max-backup 3)
(def phrase-range 4)
(def line-height 1.25)

;; --- characters ---------------------------------------------------------------

(defn clusters
  "Grapheme-ish clusters: surrogate pairs, combining marks, variation
  selectors and ZWJ sequences stay with their base character (F-201)."
  [s]
  (loop [i 0 cur "" join-next false out (transient [])]
    (if (>= i (count s))
      (persistent! (if (= cur "") out (conj! out cur)))
      (let [ch (.charAt s i)
            cp (.charCodeAt s i)
            extend (or (<= 0xDC00 cp 0xDFFF) (<= 0x0300 cp 0x036F) (= cp 0x3099) (= cp 0x309A)
                       (<= 0xFE00 cp 0xFE0F) (= cp 0x200D))]
        (if (and (not= cur "") (or extend join-next))
          (recur (inc i) (str cur ch) (= cp 0x200D) out)
          (recur (inc i) ch (= cp 0x200D) (if (= cur "") out (conj! out cur))))))))

(defn- cp [c] (if (seq c) (.charCodeAt c 0) 0))
(defn is-space [c] (contains? #{" " "\t" "\u3000"} c))

(defn is-word [c]
  (and (some? c) (not= c "")
       (let [v (cp c)]
         (or (<= 0x30 v 0x39) (<= 0x41 v 0x5A) (<= 0x61 v 0x7A) (<= 0xC0 v 0x24F)
             (contains? #{"'" "-" "_"} c)))))

(defn- is-hiragana [c] (and (some? c) (<= 0x3041 (cp c) 0x309F)))

(defn base-width [c]
  (let [v (cp c)]
    (cond (< v 0x20) 0.0
          (or (<= v 0x7E) (<= 0xA0 v 0x24F) (<= 0xFF61 v 0xFF9F)) 0.5
          :else 1.0)))

(defn width [c prev]
  (if (and (yakumono c) (yakumono prev)) 0.5 (base-width c)))

(defn- head-prohibited [c level]
  (case level
    :none false
    :weak (boolean (or (head-strong c) (head-weak-extra c)))
    (boolean (head-strong c))))

(defn- tail-prohibited? [c level] (and (not= level :none) (boolean (tail-prohibited c))))

(defn- break-ok [cs i level]
  (let [a (get cs (dec i)) b (get cs i)]
    (and (not (and (is-word a) (is-word b)))
         (not (head-prohibited b level))
         (not (tail-prohibited? a level)))))

(defn- phrase-rank [a b]
  (cond (or (phrase-end a) (is-space a) (is-space b)) 3
        (and (is-hiragana a) (not (is-hiragana b)) (== 1.0 (base-width b))) (if (particles a) 2 1)
        :else 0))

;; --- line breaking --------------------------------------------------------------

(defn- join-range [cs a b] (apply str (subvec cs a (min b (count cs)))))

(defn break-paragraph
  "Break one paragraph (vector of clusters) into lines of at most cap em.
  Returns [lines warnings]."
  [cs cap level]
  (let [n (count cs)]
    (loop [start 0 lines [] warn []]
      (let [start (loop [s start] (if (and (< s n) (is-space (cs s))) (recur (inc s)) s))]
        (if (>= start n)
          [lines warn]
          (let [c (if (openers (cs start)) (+ cap 0.5) cap)
                i (loop [i start w 0.0 prev nil]
                    (if (>= i n)
                      i
                      (let [cw (width (cs i) prev)]
                        (if (and (> i start) (> (+ w cw) c))
                          i
                          (recur (inc i) (+ w cw) (cs i))))))]
            (if (>= i n)
              [(conj lines (str/trimr (join-range cs start n))) warn]
              (let [[brk warn]
                    (if (and (is-word (cs (dec i))) (is-word (cs i)))
                      (let [j (loop [j i] (if (and (> j start) (is-word (cs (dec j)))) (recur (dec j)) j))]
                        (if (> j start)
                          [j warn]
                          [i (conj warn [:W-LONG-WORD (str "a word is longer than the line (" (join-range cs start (inc i)) "…)")])]))
                      [i warn])
                    ;; Kinsoku: push characters to the next line (oidashi).
                    brk (loop [b brk steps 0]
                          (if (and (> b (inc start)) (< steps max-backup) (not (break-ok cs b level)))
                            (recur (dec b) (inc steps))
                            b))
                    [brk warn]
                    (if-not (break-ok cs brk level)
                      [brk (if (or (not (is-word (cs (dec brk)))) (not (is-word (get cs brk))))
                             (conj warn [:W-KINSOKU (str "could not avoid a prohibited break near \""
                                                         (join-range cs (dec brk) (inc brk)) "\"")])
                             warn)]
                      ;; Prefer the best-ranked phrase boundary near the end of the line.
                      (let [rng (max phrase-range (int (/ cap 2)))]
                        (loop [j brk best brk best-rank 0]
                          (if (and (> j (inc start)) (>= j (- brk rng)))
                            (let [r (phrase-rank (cs (dec j)) (cs j))]
                              (if (and (> r best-rank) (break-ok cs j level))
                                (recur (dec j) j r)
                                (recur (dec j) best best-rank)))
                            [best warn]))))]
                (recur brk (conj lines (str/trimr (join-range cs start brk))) warn)))))))))

(defn layout
  "Lay text out into pages. A newline forces a line break, a blank line a
  page break. Returns [pages warnings]; each page is a vector of lines."
  [text cap maxlines level]
  (let [cap (max 1.0 cap)
        text (-> text (str/replace "\r\n" "\n") (str/replace "\r" "\n"))
        text (str/replace text #"^\n+|\n+$" "")
        blocks (str/split text #"\n[ \t\u3000]*\n+")]
    (reduce (fn [[pages warn] block]
              (let [[lines warn] (reduce (fn [[lines warn] para]
                                           (let [[ls w] (break-paragraph (clusters para) cap level)]
                                             [(into lines ls) (into warn w)]))
                                         [[] warn] (str/split block #"\n" -1))]
                [(into pages (map vec (partition-all maxlines lines))) warn]))
            [[] []] (if (= text "") [] blocks))))

(defn char-count [s]
  (count (remove #(or (is-space %) (= % "\n")) (clusters s))))

;; --- timing ---------------------------------------------------------------------

(defn durations
  "Split total seconds over pages in proportion to their character counts,
  reserving mindur for each (F-508). Returns [durations warnings]."
  [counts total mindur]
  (let [n (count counts) sum (reduce + counts) reserved (* n mindur)]
    (cond (zero? n) [[] []]
          (or (> reserved total) (zero? sum))
          [(vec (repeat n (/ total n)))
           (if (> reserved total)
             [[:W-DURATION-COMPRESSED (str "the video (" (.toFixed total 1) "s) is shorter than " n " pages × "
                                           (.toFixed mindur 1) "s minimum display time")]]
             [])]
          :else (let [rest (- total reserved)]
                  [(mapv #(+ mindur (/ (* rest %) sum)) counts) []]))))

(defn pages
  "Full layout of a paged text overlay. Returns [pages warnings]; each page:
  {:index :start :end :lines :chars :seconds :cps :warnings}. start/end are
  progress values; the first page starts at 0 and the last ends at 1."
  [props seconds]
  (let [fs (:fontsize props)
        cap (/ (:size.w props) fs)
        [pgs warn] (layout (:text props) cap (:maxlines props) (:kinsoku props))
        counts (mapv #(char-count (apply str %)) pgs)
        [durs w] (durations counts seconds (:mindur props))
        warn (into warn w)
        most (reduce max 0 (map count pgs))
        need-h (* most fs line-height)
        warn (if (and (pos? most) (< (+ (:size.h props) 0.5) need-h))
               (conj warn [:W-BOX-HEIGHT (str "size.h " (js/Math.round (:size.h props)) " is less than the "
                                              (js/Math.round need-h) " px a full page needs")])
               warn)
        n (count pgs)
        maxcps (:maxcps props) mindur (:mindur props)]
    (loop [i 0 t 0.0 out [] warn warn]
      (if (>= i n)
        [out warn]
        (let [d (durs i) c (counts i)
              cps (if (pos? d) (/ c d) 0.0)
              pw (cond-> []
                   (and (pos? maxcps) (> cps (+ maxcps 1e-9)))
                   (conj [:W-CPS (str "page " (inc i) ": " (.toFixed cps 1) " characters per second exceeds " (.toFixed maxcps 1))])
                   (< (+ d 1e-9) mindur)
                   (conj [:W-MIN-DUR (str "page " (inc i) ": shown " (.toFixed d 2) "s, less than the " (.toFixed mindur 1) "s minimum")]))
              s (if (pos? seconds) (/ t seconds) 0.0)
              t2 (+ t d)
              e (if (or (= i (dec n)) (<= seconds 0)) 1.0 (min 1.0 (/ t2 seconds)))]
          (recur (inc i) t2
                 (conj out {:index (inc i) :start s :end e :lines (pgs i) :chars c :seconds d :cps cps :warnings pw})
                 (into warn pw)))))))

(defn page-at [pgs p]
  (or (first (filter #(< p (:end %)) pgs)) (peek pgs)))
