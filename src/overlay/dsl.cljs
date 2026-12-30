(ns overlay.dsl
  "The script engine: runs DSL scripts (Clojure, interpreted by SCI) against
  a local copy of the world and records every state-changing call.

  It runs inside the worker. The host is the only source of truth: it
  replays the recorded calls through the same state functions inside a real
  transaction, which decides approval and undo. Scripts reach nothing but the
  functions registered here: no JS interop, no network, no DOM."
  (:refer-clojure :exclude [run!])
  (:require [clojure.string :as str]
            [sci.core :as sci]
            [overlay.state :as st]
            [overlay.api :as api]))

(def limits {:timers 200 :subs 200 :editors 50 :script-bytes 262144})

(defn- err-info
  "{:message :code :line :column} for an exception from a script."
  [e]
  (let [d (ex-data e)
        root (loop [x e] (if-let [c (ex-cause x)] (recur c) x))
        rd (ex-data root)]
    {:message (or (ex-message root) (str root))
     :code (or (:code rd) (:code d) [:script :error])
     :line (or (:line d) (:line rd))
     :column (or (:column d) (:column rd))}))

;; ---------------------------------------------------------------------------
;; Environment

(defn new-env
  "post: fn called with messages for the host (callback ops, UI, logs)."
  [post]
  (let [env (atom {:world (atom (st/new-world))
                   :host {:preview {} :playhead 0}
                   :rec nil          ; volatile vector while recording
                   :out nil          ; volatile vector of log lines
                   :sid nil          ; script whose code is running
                   :editors {}       ; editor name -> {:sid :title :visible :panels}
                   :subs {}          ; event -> [[sid f] ...]
                   :cmds {}          ; cmd id -> {:sid :f}
                   :timers {}        ; sid -> #{timeout ids}
                   :seq 0
                   :post post
                   :ctx nil})]
    env))

(defn- world [env] (:world @env))
(defn- record! [env x] (when-let [r (:rec @env)] (vswap! r conj x)))
(defn- current [env] (or (:sid @env) (throw (ex-info "must be called from a script" {:code [:usage]}))))

(defn- call-op [env op args]
  (let [[f mode] (api/ops op)
        args (vec args)]
    (case mode
      :read (apply f (world env) args)
      (:mut :select) (let [r (apply f (world env) args)] (record! env [op args]) r)
      :host (case op
              :preview/info (assoc (get-in @env [:host :preview]) :playhead (get-in @env [:host :playhead]))
              :preview/playhead (get-in @env [:host :playhead]))
      :effect (do (when (= op :preview/seek)
                    (let [f (first args)]
                      (when-not (and (integer? f) (>= f 0))
                        (st/fail [:preview :frame] (str "frame must be an integer >= 0, got " (pr-str f))))
                      (swap! env assoc-in [:host :playhead] f)))
                  (record! env [op args])
                  nil))))

(defn- log! [env & parts]
  (let [s (str/join " " parts)]
    (if-let [o (:out @env)] (vswap! o conj s) ((:post @env) {:type :log :sid (:sid @env) :text s}))
    nil))

;; --- editor (GUI tools) -------------------------------------------------------

(defn- editor-get [env nm]
  (or (get-in @env [:editors (st/->id nm "editor")])
      (st/fail [:editor :notfound nm] (str "no such editor " nm))))

(defn- editor-create [env nm & [opts]]
  (let [sid (current env) nm (st/->id nm "editor")]
    (when (get-in @env [:editors nm]) (st/fail [:editor :exists nm] (str "editor " nm " already exists")))
    (when (>= (count (:editors @env)) (:editors limits))
      (st/fail [:editor :limit] (str "editor limit (" (:editors limits) ") reached")))
    (swap! env assoc-in [:editors nm] {:sid sid :title (or (:title opts) (name nm)) :visible false
                                       :panels (array-map)})
    nm))

(defn- editor-panel [env nm panel & [opts]]
  (editor-get env nm)
  (let [nm (st/->id nm "editor") panel (st/->id panel "panel")]
    (swap! env assoc-in [:editors nm :panels panel]
           {:title (or (:title opts) "") :element (some-> (:element opts) st/->id) :controls []})
    panel))

(defn- panel-get [env nm panel]
  (or (get-in (editor-get env nm) [:panels (st/->id panel "panel")])
      (st/fail [:editor :panel panel] (str "no panel " panel " in editor " nm))))

(defn- editor-control [env nm panel kind & [opts]]
  (let [p (panel-get env nm panel)
        kind (st/->id kind "control kind")
        _ (when-not (some #{kind} api/editor-controls)
            (st/fail [:editor :kind kind] (str "unknown control kind " kind " (expected: " (str/join " " (map str api/editor-controls)) ")")))
        bind (or (:bind opts) (case kind :position :position :size :size nil))
        bind (cond (nil? bind) nil
                   (:element p) (if (sequential? bind) (st/fail [:editor :bind bind] "this panel has an :element: give :bind as a property keyword, e.g. :opacity")
                                    (keyword (name bind)))
                   (and (sequential? bind) (= 2 (count bind))) [(st/->id (first bind)) (keyword (name (second bind)))]
                   :else (st/fail [:editor :bind bind] ":bind must be [:id :prop] in a panel without :element"))
        cmd (when-let [f (:command opts)]
              (when-not (fn? f) (st/fail [:editor :command] ":command must be a function, e.g. (fn [] ...)"))
              (let [id (:seq (swap! env update :seq inc))]
                (swap! env assoc-in [:cmds id] {:sid (current env) :f f})
                id))
        ctl (cond-> {:kind kind :label (str (or (:label opts) ""))}
              bind (assoc :bind bind)
              (:min opts) (assoc :min (:min opts))
              (:max opts) (assoc :max (:max opts))
              (:step opts) (assoc :step (:step opts))
              (:values opts) (assoc :values (vec (:values opts)))
              cmd (assoc :cmd cmd))]
    (swap! env update-in [:editors (st/->id nm "editor") :panels (st/->id panel "panel") :controls] conj ctl)
    nil))

(defn- editor-properties [env nm panel element]
  (panel-get env nm panel)
  (let [id (st/->id element)
        e (st/el @(world env) id)
        nm (st/->id nm "editor") panel (st/->id panel "panel")]
    (swap! env assoc-in [:editors nm :panels panel :element] id)
    (doseq [[leaf [kind a b]] (some #(when (= (first %) (:type e)) (second %)) (st/schema))]
      (editor-control env nm panel
                      (case kind
                        :double (if (<= (- b a) 10000) :slider :number)
                        :int :number :bool :check :color :color (:enum :font) :combo :text)
                      (cond-> {:label (name leaf) :bind leaf}
                        (#{:double :int} kind) (assoc :min a :max b)
                        (= kind :enum) (assoc :values a)
                        (= kind :font) (assoc :values st/fonts))))
    nil))

(defn- editor-rebind [env nm panel element]
  (panel-get env nm panel)
  (swap! env assoc-in [:editors (st/->id nm "editor") :panels (st/->id panel "panel") :element] (some-> element st/->id))
  nil)

(defn- editor-vis [env nm v]
  (editor-get env nm)
  (swap! env assoc-in [:editors (st/->id nm "editor") :visible] v)
  nil)

(defn- editor-destroy [env nm]
  (editor-get env nm)
  (swap! env update :editors dissoc (st/->id nm "editor"))
  nil)

;; --- events and timers ------------------------------------------------------

(declare invoke!)

(defn- on-event [env event f]
  (let [sid (current env) ev (st/->id event "event")]
    (when-not (some #{ev} api/events)
      (st/fail [:usage event] (str "unknown event " event " (expected: " (str/join " " (map str api/events)) ")")))
    (when-not (fn? f) (st/fail [:usage] "on: the handler must be a function"))
    (when (>= (count (filter #(= sid (first %)) (get-in @env [:subs ev]))) (:subs limits))
      (st/fail [:script :limit] (str "subscription limit reached for " sid)))
    (swap! env update-in [:subs ev] (fnil conj []) [sid f])
    nil))

(defn- after-timer [env ms f]
  (let [sid (current env)]
    (when-not (and (number? ms) (>= ms 0) (fn? f))
      (st/fail [:usage] "usage: (after ms (fn [] ...))"))
    (when (>= (count (get-in @env [:timers sid])) (:timers limits))
      (st/fail [:script :limit] (str "timer limit (" (:timers limits) ") reached for " sid)))
    (let [id (volatile! nil)]
      (vreset! id (js/setTimeout (fn []
                                   (swap! env update-in [:timers sid] disj @id)
                                   (invoke! env sid f []))
                                 ms))
      (swap! env update-in [:timers sid] (fnil conj #{}) @id)
      @id)))

;; ---------------------------------------------------------------------------
;; SCI context

(defn- ctx [env]
  (or (:ctx @env)
      (let [by-ns (group-by namespace (keys api/ops))
            nss (into {} (for [[n ks] by-ns]
                           [(symbol n) (into {} (for [k ks] [(symbol (name k)) (fn [& args] (call-op env k args))]))]))
            ed {'create (fn [& a] (apply editor-create env a))
                'panel (fn [& a] (apply editor-panel env a))
                'control (fn [& a] (apply editor-control env a))
                'properties (fn [& a] (apply editor-properties env a))
                'rebind (fn [& a] (apply editor-rebind env a))
                'show (fn [nm] (editor-vis env nm true))
                'hide (fn [nm] (editor-vis env nm false))
                'destroy (fn [nm] (editor-destroy env nm))}
            api-ns {'version (fn [] st/api-version) 'reference (fn [] (api/reference))}
            c (sci/init {:namespaces (merge nss
                                            {'editor ed 'api api-ns
                                             'clojure.core {'on (fn [ev f] (on-event env ev f))
                                                            'after (fn [ms f] (after-timer env ms f))
                                                            'println (fn [& xs] (apply log! env (map str xs)))
                                                            'print (fn [& xs] (apply log! env (map str xs)))
                                                            'prn (fn [& xs] (apply log! env (map pr-str xs)))}})
                         :classes {}
                         ;; Reflection on JS objects is no use to a script and
                         ;; could reach constructors; the worker's CSP (no eval,
                         ;; no network) is the boundary behind this.
                         :deny '[aget aset js-obj js-keys js-delete unchecked-get unchecked-set
                                 js-invoke type js->clj clj->js array make-array object-array
                                 into-array aclone instance? specify specify! this-as js* new
                                 set! goog.object/get]})]
        (swap! env assoc :ctx c)
        c)))

(defn- script-ns [sid] (symbol (str "script." sid)))

(defn- eval-in [env sid nsym code]
  (sci/eval-string+ (ctx env) code {:ns (sci/create-ns nsym nil)}))

(defn- drop-ns [env nsym]
  (swap! (:env (ctx env)) update :namespaces dissoc nsym))

;; ---------------------------------------------------------------------------
;; Jobs

(defn sync!
  "New world data from the host: {:doc :extra :selection :resources :preview :playhead}."
  [env {:keys [doc extra selection resources preview playhead]}]
  (swap! (world env) assoc :doc doc :extra extra :selection selection :resources resources :txn nil)
  (swap! env assoc :host {:preview preview :playhead playhead}))

(defn- ui-of [env sid]
  (into {} (for [[nm e] (:editors @env) :when (= sid (:sid e))] [nm (dissoc e :sid)])))

(defn- with-recording
  "Run f with a local transaction of kind and a fresh recorder. Returns
  {:status :ok|:error :ops :value :out :error}."
  [env sid kind readonly f]
  (let [w (world env)
        rec (volatile! [])
        out (volatile! [])
        prev (select-keys @env [:sid :rec :out])
        ui-before (ui-of env sid)]
    (when (st/in-txn? w) (st/rollback! w))
    (st/begin! w kind :script sid :readonly readonly)
    (swap! env assoc :sid sid :rec rec :out out)
    (let [r (try {:status :ok :value (f)}
                 (catch :default e {:status :error :error (err-info e)}))]
      (st/rollback! w)          ; the host decides; it sends the new state back
      (swap! env merge prev)
      (cond-> (assoc r :ops @rec :out @out)
        (not= ui-before (ui-of env sid)) (assoc :ui (ui-of env sid))))))

(defn unload! [env sid]
  (let [{:keys [timers cmds]} @env]
    (doseq [t (get timers sid)] (js/clearTimeout t))
    (swap! env (fn [e]
                 (-> e
                     (update :timers dissoc sid)
                     (update :editors #(into {} (remove (fn [[_ v]] (= sid (:sid v))) %)))
                     (update :subs #(into {} (for [[ev l] %] [ev (filterv (fn [[s]] (not= s sid)) l)])))
                     (assoc :cmds (into {} (remove (fn [[_ v]] (= sid (:sid v))) cmds))))))
    (drop-ns env (script-ns sid))))

(defn- printable [v]
  (cond (nil? v) ""
        (fn? v) ""
        :else (let [s (pr-str v)] (if (> (count s) 2000) (str (subs s 0 2000) "…") s))))

(defn run!
  "Run a macro once in a temporary namespace. Returns a job result."
  [env sid code]
  (if (> (count code) (:script-bytes limits))
    {:status :error :ops [] :error {:message "script exceeds the size limit" :code [:script :size]}}
    (let [nsym (symbol (str "run." sid))
          r (with-recording env sid :run false #(:val (eval-in env sid nsym code)))]
      (drop-ns env nsym)
      (update r :value printable))))

(defn load!
  "Load a GUI tool: its top-level code runs read-only and builds its UI."
  [env sid code]
  (unload! env sid)
  (if (> (count code) (:script-bytes limits))
    {:status :error :ops [] :error {:message "script exceeds the size limit" :code [:script :size]}}
    (let [r (with-recording env sid :load true #(do (eval-in env sid (script-ns sid) code) nil))]
      (if (= :error (:status r))
        (do (unload! env sid) (assoc r :ui {}))
        (assoc r :ui (ui-of env sid))))))

(defn invoke!
  "Run a callback (button, event handler, timer). Ops, UI changes and errors
  go to the host through post."
  [env sid f args]
  (let [r (with-recording env sid :callback false #(apply f args))
        post (:post @env)]
    (doseq [l (:out r)] (post {:type :log :sid sid :text l}))
    (when (:ui r) (post {:type :ui :sid sid :editors (:ui r)}))
    (if (= :error (:status r))
      (post {:type :cb-error :sid sid :error (:error r)})
      (when (seq (:ops r)) (post {:type :ops :sid sid :ops (:ops r)})))
    r))

(defn invoke-cmd! [env cmd args]
  (when-let [{:keys [sid f]} (get-in @env [:cmds cmd])]
    (invoke! env sid f args)))

(defn fire! [env event args]
  (doseq [[sid f] (get-in @env [:subs event])]
    (invoke! env sid f args)))
