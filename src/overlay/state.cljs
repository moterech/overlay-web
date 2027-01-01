(ns overlay.state
  "The editing state: the single source of truth.

  A world is a map held in an atom:
    :doc        the document (elements, order, animations, fps, size, video)
    :extra      host-owned undoable data (active script versions)
    :selection  not undoable
    :txn        the open transaction, or nil
    :undo :redo linear stacks of {:label :before :after}
    :resources  video and image resources

  Every mutation happens inside a transaction, which counts the
  creations, deletions and writes used for approval. The same
  functions run in the host and in the script worker, so the worker can
  execute a script against its own copy and the host can replay the
  recorded calls exactly."
  (:require [clojure.string :as str]
            [overlay.typeset :as ts]))

(def api-version "0.2.0")
(def undo-limit 500)
(def limits {:overlays 500 :animations 2000})
(def fonts ["Helvetica" "Times" "Courier" "Menlo" "Avenir" "Georgia"])
(def builtin-resources
  {:video_001 {:type :video :width 1920 :height 1080 :fps [30 1] :frames 5400 :name "placeholder"}
   :img_logo  {:type :image :width 240 :height 96 :name "logo"}})

;; Property schema: leaf -> [kind a b default]
;;   :double/:int: a = min, b = max     :enum: a = values    :resource: a = type
(def common
  (array-map
   :position.x [:double -100000 100000 0.0]
   :position.y [:double -100000 100000 0.0]
   :size.w     [:double 0 100000 200.0]
   :size.h     [:double 0 100000 100.0]
   :anchor     [:enum [:nw :n :ne :w :center :e :sw :s :se] nil :nw]
   :opacity    [:double 0 1 1.0]
   :visible    [:bool nil nil true]
   :rotation   [:double -36000 36000 0.0]
   :scale      [:double 0.01 100 1.0]))

(def type-props
  {:text  (array-map
           :text            [:string nil nil "Text"]
           :fontsize        [:int 1 1000 48]
           :font            [:font nil nil "Helvetica"]
           :color           [:color nil nil "white"]
           :shadow.color    [:color nil nil ""]
           :shadow.offset.x [:double -1000 1000 3.0]
           :shadow.offset.y [:double -1000 1000 3.0]
           :paging          [:bool nil nil false]
           :maxlines        [:int 1 20 2]
           :kinsoku         [:enum [:strong :weak :none] nil :strong]
           :mindur          [:double 0 60 1.0]
           :maxcps          [:double 0 100 10.0])
   :image (array-map
           :resource    [:resource :image nil nil]
           :crop.left   [:double 0 0.99 0.0]
           :crop.top    [:double 0 0.99 0.0]
           :crop.right  [:double 0 0.99 0.0]
           :crop.bottom [:double 0 0.99 0.0])
   :rect  (array-map
           :fill    [:color nil nil "#3366cc"]
           :outline [:color nil nil ""]
           :width   [:double 0 100 0.0])
   :shape (array-map
           :kind    [:enum [:ellipse :triangle] nil :ellipse]
           :fill    [:color nil nil "#cc3366"]
           :outline [:color nil nil ""]
           :width   [:double 0 100 0.0])
   :line  (array-map
           :color [:color nil nil "white"]
           :width [:double 0 100 4.0])
   :group (array-map)})

;; animation type -> default property
(def anim-types (array-map :fade :opacity :opacity :opacity :move :position
                           :scale :scale :rotate :rotation :keyframe nil))
(def anim-defaults {:fade [0 1] :opacity [1 1] :scale [1 1] :rotate [0 0]})
(def easings [:linear :ease-in :ease-out :ease-in-out])

;; ---------------------------------------------------------------------------
;; Errors

(defn fail
  "Throw a domain error. code is a vector like [:overlay :notfound id]."
  [code msg]
  (throw (ex-info msg {:code code :overlay/error true})))

(defn error-code [e] (some-> e ex-data :code))

(defn- kw-name [x]
  (cond (keyword? x) (if (namespace x) (str (namespace x) "/" (name x)) (name x))
        (string? x) x
        :else (pr-str x)))

(def ^:private id-re #"^[A-Za-z_][A-Za-z0-9_-]*$")

(defn ->id
  "Normalise an overlay, animation, script or resource id to a keyword."
  ([x] (->id x "overlay"))
  ([x what]
   (let [s (cond (keyword? x) (kw-name x) (string? x) (str/replace x #"^:" "") :else nil)]
     (when-not (and s (re-matches id-re s))
       (fail [(keyword what) :id x] (str "invalid " what " id " (pr-str x)
                                         " (use a keyword like :title)")))
     (keyword s))))

(defn- ->kw [x] (cond (keyword? x) x (string? x) (keyword (str/replace x #"^:" "")) :else x))

;; ---------------------------------------------------------------------------
;; Worlds

(defn empty-doc []
  {:fps [30 1] :width 1920 :height 1080 :video :video_001
   :elements {} :order [] :anims {}})

(defn new-world []
  {:doc (empty-doc) :extra {:active {}} :selection [] :txn nil
   :undo [] :redo [] :resources builtin-resources})

(defn reset-world! [w] (reset! w (new-world)))

;; ---------------------------------------------------------------------------
;; Schema

(defn leaves [type]
  (let [t (->kw type)]
    (when-not (contains? type-props t)
      (fail [:overlay :type type] (str "unknown overlay type " (pr-str type)
                                       " (expected one of: " (str/join ", " (map str (keys type-props))) ")")))
    (merge common (type-props t))))

(defn- leaf-order [type] (concat (keys common) (keys (type-props type))))

(defn resolve-path
  "Leaves addressed by a property path: the leaf itself, or every leaf below a
  composite path such as :position or :shadow (hierarchical paths)."
  [type path]
  (let [all (leaves type)
        p (->kw path)]
    (if (contains? all p)
      [p]
      (let [pre (str (kw-name p) ".")
            out (filterv #(str/starts-with? (name %) pre) (leaf-order (->kw type)))]
        (when (empty? out)
          (fail [:property :unknown path]
                (str "unknown property " (pr-str path) " for type " (name (->kw type))
                     " (properties: " (str/join " " (map str (leaf-order (->kw type)))) ")")))
        out))))

(defn- finite? [v] (and (number? v) (js/isFinite v)))

(defn validate [world path [kind a b] value]
  (let [bad [:property :invalid path]]
    (case kind
      (:double :int)
      (do (when-not (and (finite? value) (or (= kind :double) (integer? value)))
            (fail bad (str "invalid value " (pr-str value) " for " path " (expected "
                           (if (= kind :int) "an integer" "a number") ")")))
          (when (or (< value a) (> value b))
            (fail [:property :range path] (str "value " value " for " path " is out of range [" a ", " b "]")))
          value)
      :bool
      (cond (boolean? value) value
            (= value 1) true
            (= value 0) false
            :else (fail bad (str "invalid value " (pr-str value) " for " path " (expected true or false)")))
      :enum
      (let [v (->kw value)]
        (when-not (some #{v} a)
          (fail bad (str "invalid value " (pr-str value) " for " path " (expected one of: "
                         (str/join " " (map str a)) ")")))
        v)
      :string
      (if (string? value) value
          (fail bad (str "invalid value " (pr-str value) " for " path " (expected a string)")))
      :font
      (if (some #{value} fonts) value
          (fail bad (str "unknown font " (pr-str value) " (available: " (str/join ", " fonts) ")")))
      :color
      (cond (or (nil? value) (= value "")) ""
            (not (string? value)) (fail bad (str "invalid color " (pr-str value) " for " path))
            (re-matches #"^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$" value) (str/lower-case value)
            (re-matches #"^[A-Za-z][A-Za-z0-9 ]*$" value) value
            :else (fail bad (str "invalid color " (pr-str value) " (use #rrggbb, #rrggbbaa or a name)")))
      :resource
      (if (or (nil? value) (= value ""))
        nil
        (let [id (->kw value)
              r (get-in world [:resources id])]
          (when-not (and r (= (:type r) a))
            (fail bad (str "unknown " (name a) " resource " (pr-str value))))
          id))
      (fail bad (str "unsupported property kind " kind)))))

(defn schema
  "type -> [[leaf spec] ...] in schema order."
  []
  (into (array-map) (for [t (keys type-props)]
                      [t (vec (for [l (leaf-order t)] [l ((leaves t) l)]))])))

;; ---------------------------------------------------------------------------
;; Elements

(defn el [world id]
  (let [id (->id id)]
    (or (get-in world [:doc :elements id])
        (fail [:overlay :notfound id] (str "no such overlay " id)))))

(defn descendants-of [world id]
  (let [els (get-in world [:doc :elements])]
    (vec (mapcat (fn [[k e]] (when (= (:parent e) id) (cons k (descendants-of world k)))) els))))

(defn- affected [world id] (inc (count (descendants-of world id))))

(defn apply-prop [world e path value]
  (let [type (:type e)
        all (leaves type)
        p (->kw path)
        ls (resolve-path type p)]
    (if (and (= 1 (count ls)) (= (first ls) p))
      (assoc-in e [:props p] (validate world p (all p) value))
      (do (when-not (and (sequential? value) (= (count value) (count ls)))
            (fail [:property :invalid p]
                  (str p " expects " (count ls) " values [" (str/join " " (map str ls)) "], got " (pr-str value))))
          (reduce (fn [e [l v]] (assoc-in e [:props l] (validate world l (all l) v)))
                  e (map vector ls value))))))

(defn get-prop [e path]
  (let [p (->kw path)
        ls (resolve-path (:type e) p)]
    (if (and (= 1 (count ls)) (= (first ls) p))
      (get-in e [:props p])
      (mapv #(get-in e [:props %]) ls))))

;; ---------------------------------------------------------------------------
;; Transactions, undo/redo

(defn- snapshot [world] [(:doc world) (:extra world)])

(defn- restore [world [doc extra]]
  (assoc world :doc doc :extra extra
         :selection (filterv #(contains? (:elements doc) %) (:selection world))))

(defn begin!
  "kind: :run :load :callback :gesture :host"
  [w kind & {:keys [script readonly label]}]
  (when (:txn @w) (fail [:state :txn] "a transaction is already open"))
  (swap! w assoc :txn {:kind kind :script script :readonly (boolean readonly) :label (or label "")
                       :gesture (= kind :gesture) :before (snapshot @w)
                       :creations 0 :deletions 0 :writes 0 :touched #{}}))

(defn in-txn? [w] (some? (:txn @w)))
(defn txn-get [w k] (get-in @w [:txn k]))
(defn txn-set! [w k v] (swap! w assoc-in [:txn k] v))
(defn counters [w] (select-keys (:txn @w) [:creations :deletions :writes]))

(defn commit!
  "Close the transaction. Returns the commit info, or nil if nothing changed."
  [w]
  (let [{:keys [txn] :as world} @w]
    (when-not txn (fail [:state :txn] "no open transaction"))
    (let [before (:before txn)
          after (snapshot world)
          label (if (str/blank? (:label txn)) (name (:kind txn)) (:label txn))
          info {:kind (:kind txn) :script (:script txn) :label label
                :counters (select-keys txn [:creations :deletions :writes]) :before before :after after}]
      (if (= before after)
        (do (swap! w assoc :txn nil) nil)
        (do (swap! w (fn [world]
                       (let [u (conj (:undo world) {:label label :before before :after after})]
                         (assoc world :txn nil :redo []   ; linear stack
                                :undo (if (> (count u) undo-limit) (subvec u (- (count u) undo-limit)) u)))))
            info)))))

(defn rollback! [w]
  (when-let [txn (:txn @w)]
    (swap! w #(-> (restore % (:before txn)) (assoc :txn nil)))))

(defn undo! [w]
  (when (:txn @w) (fail [:state :txn] "cannot undo while a transaction is open"))
  (when-let [e (peek (:undo @w))]
    (swap! w #(-> (restore % (:before e)) (update :undo pop) (update :redo conj e)))
    (:label e)))

(defn redo! [w]
  (when (:txn @w) (fail [:state :txn] "cannot redo while a transaction is open"))
  (when-let [e (peek (:redo @w))]
    (swap! w #(-> (restore % (:after e)) (update :redo pop) (update :undo conj e)))
    (:label e)))

(defn writable! [w]
  (let [txn (:txn @w)]
    (when-not txn (fail [:state :notxn] "state changes require a transaction"))
    (when (:readonly txn)
      (fail [:state :readonly] "state is read-only while a GUI tool's top-level code runs; change state in callbacks"))))

(defn- count! [w what n] (swap! w update-in [:txn what] + n))

(defn- count-write! [w id k]
  (let [txn (:txn @w)
        key [id k]]
    (when-not (and (:gesture txn) (contains? (:touched txn) key))
      ;; A coalesced drag counts one write per property per element.
      (when (:gesture txn) (swap! w update-in [:txn :touched] conj key))
      (count! w :writes (affected @w id)))))

(defn set-extra! [w ks v]
  (writable! w)
  (swap! w assoc-in (into [:extra] ks) v))

;; ---------------------------------------------------------------------------
;; Overlay API

(defn- opts-map [x usage]
  (cond (nil? x) {}
        (map? x) x
        :else (fail [:usage] (str "expected an options map, got " (pr-str x) "; usage: " usage))))

(defn overlay-create [w id opts]
  (writable! w)
  (let [id (->id id)
        o (opts-map opts "(overlay/create :id {:type :text ...})")
        world @w]
    (when (contains? (get-in world [:doc :elements]) id)
      (fail [:overlay :exists id] (str "overlay " id " already exists")))
    (when-not (:type o) (fail [:overlay :usage] "overlay/create: :type is required"))
    (let [type (->kw (:type o))
          all (leaves type)
          parent (some-> (:parent o) ->id)]
      (when parent
        (when (not= :group (:type (el world parent)))
          (fail [:overlay :parent parent] (str "parent " parent " is not a group"))))
      (when (>= (count (get-in world [:doc :elements])) (:overlays limits))
        (fail [:overlay :limit] (str "overlay limit (" (:overlays limits) ") reached")))
      (let [e0 {:type type :parent parent
                :props (into {} (map (fn [[k spec]] [k (nth spec 3)]) all))}
            e (reduce (fn [e [k v]] (apply-prop world e k v)) e0 (dissoc o :type :parent))]
        (swap! w #(-> % (assoc-in [:doc :elements id] e) (update-in [:doc :order] conj id)))
        ;; Initial values are part of the creation, not writes.
        (count! w :creations 1)
        id))))

(defn- check-parent [world id p]
  (when p
    (when (not= :group (:type (el world p)))
      (fail [:overlay :parent p] (str "parent " p " is not a group")))
    (when (or (= p id) (some #{p} (descendants-of world id)))
      (fail [:overlay :parent p] (str "cannot make " p " the parent of " id " (cycle)")))))

(defn overlay-configure [w id opts]
  (writable! w)
  (let [id (->id id)
        o (opts-map opts "(overlay/configure :id {:opacity 0.5 ...})")
        world @w
        e (el world id)
        ;; Validate everything first so a failing call changes nothing.
        e (reduce (fn [e [k v]]
                    (case k
                      :type (fail [:overlay :readonly] ":type cannot be changed")
                      :parent (let [p (some-> v ->id)] (check-parent world id p) (assoc e :parent p))
                      (apply-prop world e k v)))
                  e o)]
    (swap! w assoc-in [:doc :elements id] e)
    (doseq [k (keys o)] (count-write! w id k))
    nil))

(defn overlay-get [w id prop]
  (let [e (el @w id)]
    (case (->kw prop)
      :type (:type e)
      :parent (:parent e)
      (get-prop e prop))))

(defn overlay-delete [w & ids]
  (writable! w)
  (let [world @w
        all (distinct (mapcat (fn [id] (let [id (->id id)] (el world id) (cons id (descendants-of world id)))) ids))
        gone (set all)]
    (swap! w (fn [world]
               (-> world
                   (update-in [:doc :elements] #(apply dissoc % all))
                   (update-in [:doc :anims] #(apply dissoc % all))
                   (update-in [:doc :order] #(filterv (complement gone) %))
                   (update :selection #(filterv (complement gone) %)))))
    (count! w :deletions (count all))
    (count all)))

(defn overlay-exists [w id] (contains? (get-in @w [:doc :elements]) (->id id)))

(defn overlay-list
  ([w] (overlay-list w {}))
  ([w opts]
   (let [o (opts-map opts "(overlay/list {:type :text :parent :id})")
         world @w]
     (filterv (fn [id]
                (let [e (get-in world [:doc :elements id])]
                  (and (or (not (contains? o :type)) (= (:type e) (->kw (:type o))))
                       (or (not (contains? o :parent)) (= (:parent e) (some-> (:parent o) ->id))))))
              (get-in world [:doc :order])))))

(defn overlay-children [w id] (el @w id) (overlay-list w {:parent id}))

(defn overlay-select [w & ids]
  (let [ids (mapv ->id (if (and (= 1 (count ids)) (sequential? (first ids))) (first ids) ids))]
    (doseq [id ids] (el @w id))
    (swap! w assoc :selection ids)
    nil))

(defn overlay-selection [w] (:selection @w))
(defn overlay-show [w id] (overlay-configure w id {:visible true}))
(defn overlay-hide [w id] (overlay-configure w id {:visible false}))

(defn- reorder! [w id where]
  (writable! w)
  (let [id (->id id)]
    (el @w id)
    (swap! w update-in [:doc :order]
           (fn [o] (let [o (filterv #(not= % id) o)] (if (= where :top) (conj o id) (into [id] o)))))
    (count-write! w id :order)
    nil))

(defn overlay-raise [w id] (reorder! w id :top))
(defn overlay-lower [w id] (reorder! w id :bottom))

;; ---------------------------------------------------------------------------
;; Time model: no timeline. Every overlay exists for the whole video and
;; every animation runs from the first frame to the last; animations are
;; evaluated at progress p = frame / (N - 1).

(defn- gcd [a b] (if (zero? b) a (recur b (mod a b))))

(defn parse-rate [r]
  (let [[n d] (cond (vector? r) r
                    (number? r) [r 1]
                    (string? r) (if-let [[_ n d] (re-matches #"^([0-9]+)(?:/([0-9]+))?$" (str/trim r))]
                                  [(js/parseInt n 10) (if d (js/parseInt d 10) 1)]
                                  [nil nil])
                    :else [nil nil])]
    (when-not (and (integer? n) (integer? d) (pos? n) (pos? d))
      (fail [:project :fps r] (str "invalid frame rate " (pr-str r) " (use 30 or \"30000/1001\")")))
    (let [g (gcd n d)] [(quot n g) (quot d g)])))

(defn rate-string [[n d]] (if (= d 1) (str n) (str n "/" d)))
(defn fps-string [world] (rate-string (get-in world [:doc :fps])))
(defn fps-value [world] (let [[n d] (get-in world [:doc :fps])] (/ n d)))

(defn video [world]
  (or (get-in world [:resources (get-in world [:doc :video])])
      {:frames 1 :fps [30 1]}))

(defn- rescale [f n d] (js/Math.floor (/ (+ (* 2 f n) d) (* 2 d))))

(defn frames
  "Video length in project frames: the duration in seconds is fixed, so the
  project rate decides the frame count."
  [world]
  (let [v (video world)
        [vn vd] (parse-rate (:fps v))
        [n d] (get-in world [:doc :fps])]
    (max 1 (rescale (:frames v) (* vd n) (* vn d)))))

(defn progress [world frame]
  (let [n (frames world)]
    (if (<= n 1) 0.0 (min 1.0 (max 0.0 (/ frame (dec n)))))))

(defn video-seconds [world]
  (let [v (video world) [vn vd] (parse-rate (:fps v))]
    (/ (* (:frames v) vd) vn)))

(defn convert-fps!
  "Change the project frame rate. Returns [N D]: multiply a frame position
  (the playhead) by N/D to convert it."
  [w rate]
  (writable! w)
  (let [[n2 d2] (parse-rate rate)
        [n1 d1] (get-in @w [:doc :fps])]
    (swap! w assoc-in [:doc :fps] [n2 d2])
    ;; The held frame is a frame position too: keep it on the same picture.
    (when-let [h (get-in @w [:doc :held-frame])]
      (swap! w assoc-in [:doc :held-frame]
             (min (dec (frames @w)) (js/Math.round (/ (* h n2 d1) (* d2 n1))))))
    [(* n2 d1) (* d2 n1)]))

;; ---------------------------------------------------------------------------
;; Modes: Video Mode (the clip's moving picture) and Single-Frame Mode (one
;; frame of the clip held as the picture for the whole clip). The clip keeps
;; its length and audio in both modes, and overlays and animations behave the
;; same; only the picture under the overlays differs.

(defn mode [world] (get-in world [:doc :mode] :video))
(defn held-frame [world] (get-in world [:doc :held-frame]))

(defn project-mode [w] (mode @w))
(defn project-held-frame [w] (held-frame @w))

(defn mode-switch?
  "True when the mode differs between two docs: such a change always needs
  the user's approval when a script or the assistant makes it."
  [old-doc new-doc]
  (not= (get old-doc :mode :video) (get new-doc :mode :video)))

(defn hold-frame
  "Switch to Single-Frame Mode holding frame n, or change the held frame."
  [w n]
  (writable! w)
  (let [last-frame (dec (frames @w))]
    (when-not (and (integer? n) (<= 0 n last-frame))
      (fail [:project :frame n] (str "the held frame must be an integer from 0 to " last-frame ", got " (pr-str n))))
    (when-not (and (= :frame (mode @w)) (= n (held-frame @w)))
      (swap! w update :doc assoc :mode :frame :held-frame n)
      (count! w :writes 1))
    n))

(defn video-mode
  "Switch back to Video Mode. The held frame is kept for the next switch."
  [w]
  (writable! w)
  (when (= :frame (mode @w))
    (swap! w assoc-in [:doc :mode] :video)
    (count! w :writes 1))
  :video)

;; ---------------------------------------------------------------------------
;; Animation API

(defn- numlist [what v n]
  (let [v (if (and (= n 1) (number? v)) [v] v)]
    (when-not (and (sequential? v) (= (count v) n) (every? finite? v))
      (fail [:animation :value what] (str what " must be " (if (= n 1) "a number" (str "a vector of " n " numbers"))
                                          ", got " (pr-str v))))
    (vec v)))

(defn- norm-easing [x]
  (let [k (some-> x ->kw name (str/replace "_" "-") keyword)]
    (or (some #{k} easings)
        (fail [:animation :easing x] (str "unknown easing " (pr-str x) " (expected: " (str/join " " (map str easings)) ")")))))

(defn- key-pairs [keys]
  (cond (and (sequential? keys) (seq keys) (every? #(and (sequential? %) (= 2 (count %))) keys)) (vec keys)
        (and (sequential? keys) (even? (count keys)) (number? (first keys))) (mapv vec (partition 2 keys))
        :else (fail [:animation :keys] ":keys must be [[progress value] ...], e.g. [[0 0] [0.1 1] [1 1]]")))

(defn- anim-build [world id o]
  (doseq [k [:start :duration :end :delay :frames]]
    (when (contains? o k)
      (fail [:usage k] (str "animations have no " k ": every animation runs from the first frame of the video"
                            " to the last; for uneven timing use {:type :keyframe :keys [[progress value] ...]}"
                            " with progress 0..1"))))
  (when-let [bad (seq (remove #{:type :property :from :to :easing :keys} (keys o)))]
    (fail [:usage (first bad)] (str "unknown option " (first bad) ", expected one of: :type :property :from :to :easing :keys")))
  (let [e (el world id)
        type (->kw (:type o))]
    (when-not type (fail [:animation :usage] ":type is required"))
    (when-not (contains? anim-types type)
      (fail [:animation :type type] (str "unknown animation type " (pr-str (:type o)) " (expected: "
                                         (str/join " " (map str (keys anim-types))) ")")))
    (let [prop (->kw (or (:property o) (anim-types type)))]
      (when-not prop (fail [:animation :usage] "a keyframe animation requires :property"))
      (let [all (leaves (:type e))
            ls (resolve-path (:type e) prop)
            _ (doseq [l ls]
                (when-not (#{:double :int} (first (all l)))
                  (fail [:animation :property prop] (str "property " prop " is not numeric"))))
            n (count ls)
            easing (norm-easing (or (:easing o) :linear))
            a {:type type :property prop :easing easing}]
        (if (= type :keyframe)
          (do
            (when-not (contains? o :keys)
              (fail [:animation :usage] "a keyframe animation requires :keys [[progress value] ...]"))
            (let [pairs (key-pairs (:keys o))]
              (when (< (count pairs) 2) (fail [:animation :keys] ":keys needs at least two keys"))
              (let [norm (loop [[[p v] & more] pairs prev -1 out []]
                           (if (nil? p)
                             out
                             (do (when-not (and (finite? p) (<= 0 p 1))
                                   (fail [:animation :keys] (str "keyframe progress must be a number from 0 to 1, got " (pr-str p))))
                                 (when (<= p prev) (fail [:animation :keys] "keyframe progress values must be strictly increasing"))
                                 (let [v (numlist "keyframe value" v n)]
                                   (recur more p (conj out [p (if (= n 1) (first v) v)]))))))]
                (when-not (and (== 0 (ffirst norm)) (== 1 (first (peek norm))))
                  (fail [:animation :keys] "keyframes must start at progress 0 and end at progress 1 (animations always span the whole video)"))
                (assoc a :keys norm))))
          (let [[df dt] (if (= type :move) [(vec (repeat n 0)) (vec (repeat n 0))] (anim-defaults type))
                f (numlist "from" (if (contains? o :from) (:from o) df) n)
                t (numlist "to" (if (contains? o :to) (:to o) dt) n)]
            (assoc a :from (if (= n 1) (first f) f) :to (if (= n 1) (first t) t))))))))

(defn- paths-overlap [a b]
  (let [a (name a) b (name b)]
    (or (= a b) (str/starts-with? b (str a ".")) (str/starts-with? a (str b ".")))))

(defn- anims-of [world id] (get-in world [:doc :anims id] {}))

(defn- check-conflict [world id nm a]
  (when-let [other (some (fn [[n b]] (when (and (not= n nm) (paths-overlap (:property a) (:property b))) n))
                         (anims-of world id))]
    (fail [:animation :conflict other]
          (str "animation " nm " conflicts with " other " on " id " " (:property a)
               ": both span the whole video; an overlay can have one animation per property"))))

(defn animation-create [w id nm opts]
  (writable! w)
  (let [id (->id id) nm (->id nm "animation")
        world @w]
    (el world id)
    (when (contains? (anims-of world id) nm)
      (fail [:animation :exists nm] (str "animation " nm " already exists on " id)))
    (when (>= (reduce + (map count (vals (get-in world [:doc :anims])))) (:animations limits))
      (fail [:animation :limit] (str "animation limit (" (:animations limits) ") reached")))
    (let [a (anim-build world id (opts-map opts "(animation/create :id :name {:type :fade})"))]
      (check-conflict world id nm a)
      (swap! w assoc-in [:doc :anims id nm] a)
      (count-write! w id (keyword (str "anim." (name nm))))
      nm)))

(defn animation-info [w id nm]
  (let [id (->id id) nm (->id nm "animation")]
    (or (get (anims-of @w id) nm)
        (fail [:animation :notfound nm] (str "no animation " nm " on " id)))))

(defn animation-configure [w id nm opts]
  (writable! w)
  (let [id (->id id) nm (->id nm "animation")
        old (animation-info w id nm)
        base (cond-> (select-keys old [:type :property :easing])
               (= :keyframe (:type old)) (assoc :keys (:keys old))
               (not= :keyframe (:type old)) (assoc :from (:from old) :to (:to old)))
        o (opts-map opts "(animation/configure :id :name {...})")
        base (if (and (contains? o :type) (not= (->kw (:type o)) (:type old))) (dissoc base :from :to :keys) base)
        a (anim-build @w id (merge base o))]
    (check-conflict @w id nm a)
    (swap! w assoc-in [:doc :anims id nm] a)
    (count-write! w id (keyword (str "anim." (name nm))))
    nil))

(defn animation-delete [w id nm]
  (writable! w)
  (let [id (->id id) nm (->id nm "animation")]
    (animation-info w id nm)
    (swap! w update-in [:doc :anims id] dissoc nm)
    (count-write! w id (keyword (str "anim." (name nm))))
    nil))

(defn animation-list [w id]
  (let [id (->id id)] (el @w id) (vec (keys (anims-of @w id)))))

;; ---------------------------------------------------------------------------
;; Layout API

(def anchor-fracs {:nw [0 0] :n [0.5 0] :ne [1 0] :w [0 0.5] :center [0.5 0.5]
                   :e [1 0.5] :sw [0 1] :s [0.5 1] :se [1 1]})

(defn parent-origin [world id]
  (let [p (:parent (el world id))]
    (if-not p
      [0 0]
      (let [[x y] (parent-origin world p) pe (el world p)]
        [(+ x (get-in pe [:props :position.x])) (+ y (get-in pe [:props :position.y]))]))))

(defn layout-align
  ([w id] (layout-align w id {}))
  ([w id opts]
   (writable! w)
   (let [id (->id id)
         world @w
         e (el world id)
         o (merge {:to :frame :anchor :center :margin [0 0 0 0]}
                  (opts-map opts "(layout/align :id {:to :frame :anchor :s :margin [t r b l]})"))
         _ (when-let [bad (seq (remove #{:to :anchor :margin} (keys o)))]
             (fail [:usage (first bad)] (str "unknown option " (first bad) ", expected :to :anchor :margin")))
         anchor (validate world :anchor (:anchor common) (:anchor o))
         m (:margin o)
         _ (when-not (and (sequential? m) (= 4 (count m)) (every? finite? m))
             (fail [:layout :margin] ":margin must be [top right bottom left]"))
         [mt mr mb ml] m
         to (->kw (:to o))
         [bx by bw bh] (if (= to :frame)
                         [0 0 (get-in world [:doc :width]) (get-in world [:doc :height])]
                         (let [te (el world to)
                               [ox oy] (parent-origin world (->id to))
                               [tfx tfy] (anchor-fracs (get-in te [:props :anchor]))
                               tw (get-in te [:props :size.w]) th (get-in te [:props :size.h])]
                           [(- (+ ox (get-in te [:props :position.x])) (* tfx tw))
                            (- (+ oy (get-in te [:props :position.y])) (* tfy th)) tw th]))
         [fx fy] (anchor-fracs anchor)
         x (+ bx (* fx bw)) y (+ by (* fy bh))
         y (cond (= fy 0) (+ y mt) (= fy 1) (- y mb) :else y)
         x (cond (= fx 0) (+ x ml) (= fx 1) (- x mr) :else x)
         [ox oy] (parent-origin world id)]
     (overlay-configure w id {:position [(- x ox) (- y oy)] :anchor anchor}))))

(defn layout-move [w id dx dy]
  (let [e (el @w id)]
    (overlay-configure w id {:position [(+ (get-in e [:props :position.x]) dx)
                                        (+ (get-in e [:props :position.y]) dy)]})))

(defn layout-size [w id width height] (overlay-configure w id {:size [width height]}))

;; ---------------------------------------------------------------------------
;; Property API

(defn property-set [w id prop value] (overlay-configure w id {(->kw prop) value}))

(defn property-info [w id prop]
  (let [e (el @w id)
        p (->kw prop)
        ls (resolve-path (:type e) p)]
    (if (or (> (count ls) 1) (not= (first ls) p))
      {:type :composite :children ls}
      (let [[kind a b def] ((leaves (:type e)) p)]
        (cond-> {:type kind :default def}
          (#{:double :int} kind) (assoc :min a :max b)
          (= kind :enum) (assoc :values a)
          (= kind :font) (assoc :values fonts))))))

(defn property-list [w id] (:props (el @w id)))

;; ---------------------------------------------------------------------------
;; Resources

(defn resource-list
  ([w] (resource-list w {}))
  ([w opts]
   (let [o (opts-map opts "(resource/list {:type :image})")]
     (vec (for [[id r] (:resources @w)
                :when (or (not (:type o)) (= (:type r) (->kw (:type o))))]
            id)))))

(defn resource-info [w id]
  (or (get-in @w [:resources (->kw id)])
      (fail [:resource :notfound id] (str "no such resource " id))))

(defn resource-add! [w id info]
  (swap! w assoc-in [:resources (->id id "resource")] info))

;; ---------------------------------------------------------------------------
;; Evaluation

(defn ease [nm t]
  (case nm
    :ease-in (* t t)
    :ease-out (- 1 (* (- 1 t) (- 1 t)))
    :ease-in-out (if (< t 0.5) (* 2 t t) (- 1 (* 2 (- 1 t) (- 1 t))))
    t))

(defn- lerp [a b t]
  (if (number? a) (+ a (* (- b a) t)) (mapv #(+ %1 (* (- %2 %1) t)) a b)))

(defn anim-value [a p]
  (if (= :keyframe (:type a))
    (let [ks (:keys a)]
      (cond (<= p (ffirst ks)) (second (first ks))
            (>= p (first (peek ks))) (second (peek ks))
            :else (let [[[p0 v0] [p1 v1]] (first (filter (fn [[_ [p1]]] (< p p1)) (partition 2 1 ks)))]
                    (lerp v0 v1 (ease (:easing a) (/ (- p p0) (- p1 p0)))))))
    (lerp (:from a) (:to a) (ease (:easing a) (min 1.0 (max 0.0 p))))))

(defonce ^:private layout-cache (atom {}))

(defn text-layout [world id props]
  (let [secs (video-seconds world)
        k (into [secs] (map props [:text :size.w :size.h :fontsize :maxlines :kinsoku :mindur :maxcps]))
        hit (get @layout-cache id)]
    (if (= (first hit) k)
      (second hit)
      (let [r (ts/pages props secs)]
        (swap! layout-cache assoc id [k r])
        r))))

(defn effective
  "Local properties with animations applied at progress p."
  [world id p]
  (let [e (el world id)
        props (reduce
               (fn [props [_ a]]
                 (let [ls (resolve-path (:type e) (:property a))
                       v (anim-value a p)]
                   (case (:type a)
                     (:fade :opacity) (update props :opacity * v)
                     :scale (update props :scale * v)
                     :rotate (update props :rotation + v)
                     :move (reduce (fn [pr [l d]] (update pr l + d)) props (map vector ls (if (number? v) [v] v)))
                     :keyframe (reduce (fn [pr [l x]] (assoc pr l x)) props (map vector ls (if (number? v) [v] v))))))
               (:props e) (anims-of world id))
        props (update props :opacity #(min 1.0 (max 0.0 %)))]
    (if (and (= :text (:type e)) (:paging props))
      (let [pg (ts/page-at (first (text-layout world id props)) p)]
        (assoc props :text (if pg (str/join "\n" (:lines pg)) "")))
      props)))

(defn overlay-pages [w id]
  (let [world @w e (el world id)]
    (when (not= :text (:type e))
      (fail [:overlay :type id] (str id " is a " (name (:type e)) " overlay; only text overlays have pages")))
    (if (get-in e [:props :paging])
      (first (text-layout world (->id id) (:props e)))
      [])))

(defn text-warnings [world id]
  (let [e (el world id)]
    (if (and (= :text (:type e)) (get-in e [:props :paging]))
      (second (text-layout world id (:props e)))
      [])))

(defn world-props
  "Properties in project coordinates at progress p, with group inheritance."
  [world id p]
  (let [e (el world id)
        wp (effective world id p)]
    (if-let [parent (:parent e)]
      (let [pw (world-props world parent p)
            ps (:scale pw)]
        (assoc wp
               :position.x (+ (:position.x pw) (* (:position.x wp) ps))
               :position.y (+ (:position.y pw) (* (:position.y wp) ps))
               :opacity (* (:opacity wp) (:opacity pw))
               :scale (* (:scale wp) ps)
               :visible (and (:visible wp) (:visible pw))))
      wp)))

(defn render-list
  "[[id type props] ...] bottom to top, visible elements only, at progress p."
  [world p]
  (vec (for [id (get-in world [:doc :order])
             :let [wp (world-props world id p)]
             :when (and (:visible wp) (pos? (:opacity wp)))]
         [id (get-in world [:doc :elements id :type]) wp])))

;; ---------------------------------------------------------------------------
;; Change detection

(defn changes
  "[created deleted changed] between two docs; changed is [[id leaf value] ...]
  without the properties of created elements."
  [old new]
  (let [oe (:elements old) ne (:elements new)]
    [(filterv #(not (contains? oe %)) (:order new))
     (filterv #(not (contains? ne %)) (:order old))
     (vec (for [id (:order new)
                :let [o (get oe id) e (get ne id)]
                :when (and o (not= o e))
                [k v] (:props e)
                :when (not= v (get-in o [:props k]))]
            [id k v]))]))

(defn structural? [old new]
  (or (not= (:order old) (:order new))
      (not= (:anims old) (:anims new))
      (not= (:fps old) (:fps new))
      (some (fn [[id e]] (not= (:parent e) (get-in old [:elements id :parent]))) (:elements new))))
