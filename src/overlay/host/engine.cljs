(ns overlay.host.engine
  "The host: the editing state, script versions, transactions and approval,
  the script worker with its watchdog, and change propagation."
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [goog.crypt :as crypt]
            [goog.crypt.Sha256]
            [overlay.state :as st]
            [overlay.api :as api]
            [overlay.wire :as wire]))

;; ---------------------------------------------------------------------------
;; State

(defonce world (r/atom (st/new-world)))

(defonce app
  (r/atom {:playhead 0
           :playing false
           :log []
           :approval nil          ; {:title :text :cb}
           :editors {}            ; sid -> {editor-name ui}
           :status ""
           :busy nil}))

(def default-settings {:thresholds {} :version-keep 10 :history-max 500 :undo-limit 500})

(defonce project
  (r/atom {:scripts {}            ; sid -> {:kind :order :versions {h {:text :origin :created}} :vorder []}
           :history []
           :images {}             ; resource id -> {:name :width :height :url}
           :video nil             ; {:name :info}
           :settings default-settings}))

(def defaults {:creations 3 :deletions 0 :writes 20})        ; default approval thresholds
(def host-policy {:creations 10 :deletions 0 :writes 100})   ; mandatory caps

(defonce hooks (atom {:commit [] :select [] :undo [] :approval [] :script-error [] :changed []}))
(defn on! [k f] (swap! hooks update k conj f))
(defn- emit! [k & args] (doseq [f (get @hooks k)] (try (apply f args) (catch :default e (js/console.error e)))))

(defn log! [level msg]
  (when-not (= level :debug)
    (swap! app update :log #(let [l (conj % {:t (js/Date.now) :level level :msg msg})]
                              (if (> (count l) 300) (subvec l (- (count l) 300)) l))))
  (case level :error (js/console.error msg) :warning (js/console.warn msg) nil))

;; ---------------------------------------------------------------------------
;; Scripts and versions

(defn sha256 [s]
  (let [h (goog.crypt.Sha256.)]
    (.update h (crypt/stringToUtf8ByteArray s))
    (crypt/byteArrayToHex (.digest h))))

(defn script-exists? [sid] (contains? (:scripts @project) sid))
(defn script-kind [sid] (get-in @project [:scripts sid :kind]))
(defn version [sid h] (get-in @project [:scripts sid :versions h]))
(defn versions [sid] (get-in @project [:scripts sid :vorder]))
(defn active [sid] (get-in @world [:extra :active sid]))

(defn add-script! [sid kind]
  (when-not (re-matches #"^[A-Za-z_][A-Za-z0-9_]*$" sid) (throw (ex-info (str "invalid script name " sid) {})))
  (when-not (#{:gui :macro} kind) (throw (ex-info "script kind must be :gui or :macro" {})))
  (when (script-exists? sid) (throw (ex-info (str "script " sid " already exists") {})))
  (swap! project assoc-in [:scripts sid] {:kind kind :order (count (:scripts @project)) :versions {} :vorder []})
  sid)

(defn add-version! [sid text origin]
  (when-not (#{:ai :human} origin) (throw (ex-info "origin must be :ai or :human" {})))
  (let [h (sha256 text)]
    (when-not (version sid h)
      (swap! project #(-> %
                          (assoc-in [:scripts sid :versions h] {:text text :origin origin :created (js/Date.now)})
                          (update-in [:scripts sid :vorder] conj h))))
    h))

(defn gui-scripts []
  (->> (:scripts @project) (filter #(= :gui (:kind (val %)))) (sort-by #(:order (val %))) (map key)))

(defn record! [sid h kind result counters approval & [err]]
  (swap! project update :history
         #(let [l (conj % {:time (js/Date.now) :script sid :version h :kind kind :result result
                           :counters counters :approval approval :error err})
                m (get-in @project [:settings :history-max] 500)]
            (if (> (count l) m) (subvec l (- (count l) m)) l))))

(defn origin-of [sid h] (or (some-> (version sid h) :origin name) "?"))

(defn thresholds []
  (let [proj (get-in @project [:settings :thresholds])
        user (try (js->clj (js/JSON.parse (or (.getItem js/localStorage "overlay.thresholds") "{}")) :keywordize-keys true)
                  (catch :default _ {}))]
    (into {} (for [k [:creations :deletions :writes]]
               (let [v (or (get user k) (get proj k) (get defaults k))]
                 [k (min v (get host-policy k))])))))

(defn bulk? [c th]
  (or (> (:creations c) (:creations th)) (> (:deletions c) (:deletions th)) (> (:writes c) (:writes th))))

;; ---------------------------------------------------------------------------
;; Worker

(defonce sb (atom {:worker nil :alive false :last-seen 0 :ping 0 :job nil :jobs [] :pending []
                   :seq 0 :crashes [] :crash-loop false :implicit false}))

(declare on-worker-message changed! reload-gui-scripts! pump! died!)

(defn send! [m]
  (when-let [w (:worker @sb)]
    (.postMessage w (wire/encode m))))

(defn sync-payload []
  (let [wd @world]
    {:type :sync :doc (:doc wd) :extra (:extra wd) :selection (:selection wd) :resources (:resources wd)
     :playhead (:playhead @app)
     :preview {:width (get-in wd [:doc :width]) :height (get-in wd [:doc :height]) :fps (st/fps-string wd)
               :frames (st/frames wd) :seconds (st/video-seconds wd)
               :video (some-> (:video @project) :name)}}))

(defn start-worker! [reload?]
  (let [w (js/Worker. "/js/worker.js")]
    (set! (.-onmessage w) (fn [e] (on-worker-message (wire/decode (.-data e)))))
    (set! (.-onerror w) (fn [e] (log! :error (str "worker error: " (.-message e)))))
    (swap! sb assoc :worker w :alive true :last-seen (js/Date.now))
    (send! (sync-payload))
    (log! :info "script sandbox started (Web Worker)")
    (when reload? (reload-gui-scripts!))))

(defn kill! [reason]
  (when-let [w (:worker @sb)] (.terminate w))
  (died! reason))

(defn tick! []
  (let [{:keys [alive last-seen]} @sb
        idle (- (js/Date.now) last-seen)]
    (when alive
      (if (> idle 5000)
        (kill! (str "watchdog: no response for " idle " ms (execution time limit)"))
        (send! {:type :ping :n (:ping (swap! sb update :ping inc))})))))

;; ---------------------------------------------------------------------------
;; Transactions and approval

(defn ask-approval! [title text cb]
  (if (:approval @app)
    (js/setTimeout #(ask-approval! title text cb) 200)
    (do (log! :audit (str "approval requested: " title))
        (swap! app assoc :approval {:title title :text text :cb cb})
        (when-let [auto (:auto-approve @app)] (js/setTimeout #((:decide @app) auto) 50)))))

(defn decide! [decision]
  (when-let [{:keys [cb]} (:approval @app)]
    (swap! app assoc :approval nil)
    (log! :audit (str "approval decision: " (name decision)))
    (cb decision)))

(swap! app assoc :decide decide!)

(defn- fmt-counters [c]
  (str (:creations c) " creation(s), " (:deletions c) " deletion(s), " (:writes c) " write(s)"))

(defn- finish-commit! [info]
  (when info (emit! :commit info))
  (changed!))

(defn commit-or-approve!
  "Commit the open transaction, or hold it for the user's approval when it is
  a bulk edit. done gets :committed :none :approved or :rejected."
  [done & {:keys [hash]}]
  (let [{:keys [kind script before]} (:txn @world)
        c (st/counters world)
        th (thresholds)
        switch? (st/mode-switch? (first before) (:doc @world))]
    (if (or (= kind :host) (and (not (bulk? c th)) (not switch?)))
      (let [info (st/commit! world)
            res (if info :committed :none)]
        (swap! sb assoc :implicit false)
        (when (= kind :run) (record! script hash :run res c :none))
        (finish-commit! info)
        (done res))
      (let [[_ _ changed] (st/changes (first before) (:doc @world))
            [created] (st/changes (first before) (:doc @world))
            touched (distinct (concat created (map first changed)))
            to-mode (st/mode @world)
            title (if switch? (if (= to-mode :frame) "Switch to Single-Frame Mode" "Switch to Video Mode") "Bulk edit")
            text (str/join "\n" (cond-> [(str "Source: " (if (= kind :run) "macro run" "GUI callback") " of script " (or script "(unknown)"))
                                         (str "Version: " (some-> hash (subs 0 12)) "   origin: " (origin-of script hash))
                                         (str "Change set: " (fmt-counters c))
                                         (str "Thresholds: up to " (:creations th) " creation(s), " (:deletions th) " deletion(s), " (:writes th) " write(s)")
                                         ""
                                         "The preview shows the result. Nothing is committed until you approve."]
                                  switch? (into ["" (if (= to-mode :frame)
                                                      (str "The picture becomes frame " (st/held-frame @world)
                                                           ", held for the whole clip. The clip's audio and length don't change.")
                                                      "The clip's moving picture comes back. The held frame is remembered.")
                                                    "A mode switch by a script or the assistant always asks."])
                                  (seq touched) (conj (str "Elements changed: " (str/join ", " (map name touched))))))]
        (changed!)
        (ask-approval! title text
                       (fn [decision]
                         (let [res (if (= decision :approve) :approved :rejected)
                               info (if (= decision :approve) (st/commit! world) (do (st/rollback! world) nil))]
                           (swap! sb assoc :implicit false)
                           (log! :audit (str (str/lower-case title) " by " (or script "script") " (" (name kind) "): " (name res) " -- " (fmt-counters c)))
                           (emit! :approval (str/lower-case title) script decision)
                           (record! script hash (if (= kind :run) :run :callback) res c decision)
                           (finish-commit! info)
                           (done res)
                           (js/setTimeout pump! 0))))))))

(defn commit-host!
  "Commit a host transaction opened elsewhere (a preview drag)."
  []
  (finish-commit! (st/commit! world)))

(defn host-edit!
  "An edit made directly in the host UI: no approval."
  [label f]
  (if (st/in-txn? world)
    (do (log! :warning "busy: a transaction is open") false)
    (do (st/begin! world :host :label label)
        (try (f)
             (finish-commit! (st/commit! world))
             true
             (catch :default e
               (st/rollback! world)
               (log! :error (ex-message e))
               (changed!)
               false)))))

(defn undo! []
  (if (st/in-txn? world)
    (log! :warning "cannot undo while a transaction is open")
    (let [l (st/undo! world)]
      (when l (log! :info (str "undo: " l)) (emit! :undo :undo l))
      (changed!))))

(defn redo! []
  (if (st/in-txn? world)
    (log! :warning "cannot redo while a transaction is open")
    (let [l (st/redo! world)]
      (when l (log! :info (str "redo: " l)) (emit! :undo :redo l))
      (changed!))))

(defn select! [ids]
  (st/overlay-select world (vec ids))
  (changed!))

;; --- bound controls in GUI tools ------------------------------------------

(defn gesture-begin! [sid]
  (when-not (st/in-txn? world)
    (st/begin! world :gesture :script sid :label (str "Drag in " sid))
    (swap! sb assoc :implicit true)))

(defn gesture-end! [sid]
  (when (and (:implicit @sb) (st/in-txn? world) (= :gesture (st/txn-get world :kind)))
    (st/txn-set! world :gesture false)
    (commit-or-approve! (fn [_]) :hash (active sid))))

(defn bind-set!
  "A bound control changed path [id prop] to value. Returns nil or an error."
  [sid [id prop] value]
  (let [own? (not (st/in-txn? world))]
    (when own?
      (st/begin! world :callback :script sid :label (str "Edit by " sid)))
    (try (st/property-set world id prop value)
         (if own?
           (commit-or-approve! (fn [_]) :hash (active sid))
           (changed!))
         nil
         (catch :default e
           (when own? (st/rollback! world) (changed!))
           (emit! :script-error sid :callback (ex-message e) nil)
           (ex-message e)))))

;; ---------------------------------------------------------------------------
;; Jobs: macro runs and GUI tool loads

(defn submit! [job]
  (swap! sb update :jobs conj job)
  (js/setTimeout pump! 0))

(defn- finish-job! [result & [value]]
  (let [j (:job @sb)]
    (swap! sb assoc :job nil)
    (when-let [d (:done j)] (js/setTimeout #(d [result value]) 0))
    (js/setTimeout pump! 0)))

(defn- run-effects! [effects]
  (doseq [[op args] effects]
    (emit! :effect op args)))

(defn- apply-ops!
  "Replay recorded calls in the open transaction. Returns effects to run after
  commit, or throws."
  [ops]
  (reduce (fn [effects [op args :as x]]
            (let [[_ mode] (api/ops op)]
              (case mode
                (:mut :select) (do (api/replay! world x) effects)
                :effect (conj effects x)
                (throw (ex-info (str "unexpected call " op) {:code [:proto op]})))))
          [] ops))

(defn script-error! [phase sid {:keys [message code line]}]
  (log! :error (str (name phase) " " sid (when line (str " line " line)) ": " message
                    " (code: " (pr-str code) ")" (when (= phase :run) " -- state rolled back")))
  (emit! :script-error sid phase message line))

(defn- process-callbacks! []
  (loop []
    (let [{:keys [pending job]} @sb]
      (when (and (seq pending) (nil? (:approval @app)) (not (st/in-txn? world)))
        (let [{:keys [sid ops]} (first pending)]
          (swap! sb update :pending #(vec (rest %)))
          (st/begin! world :callback :script sid :label (str "Edit by " sid))
          (swap! sb assoc :implicit true)
          (let [effects (try (apply-ops! ops)
                             (catch :default e
                               (st/rollback! world)
                               (script-error! :callback sid {:message (ex-message e) :code (st/error-code e)})
                               ::failed))]
            (when-not (= effects ::failed)
              (commit-or-approve! (fn [res] (when (#{:committed :approved} res) (run-effects! effects)))
                                  :hash (active sid))))
          (changed!)
          (recur))))))

(defn pump! []
  (process-callbacks!)
  (let [{:keys [job jobs alive]} @sb]
    (when (and (nil? job) (seq jobs) alive (nil? (:approval @app)))
      (if (st/in-txn? world)
        (js/setTimeout pump! 50)
        (let [j (first jobs)
              id (:seq (swap! sb update :seq inc))]
          (swap! sb assoc :jobs (vec (rest jobs)) :job (assoc j :id id :started (js/Date.now)))
          (send! (sync-payload))
          (send! {:type (:type j) :job id :sid (:sid j) :code (:text j)}))))))

(defn- job-finished! [{:keys [kind sid status ops error value out ui] :as m}]
  (let [j (:job @sb)]
    (doseq [l out] (log! :script (str sid ": " l)))
    (when (contains? m :ui) (swap! app assoc-in [:editors sid] (or ui {})))
    (if (or (nil? j) (not= (:id j) (:job m)))
      (log! :warning (str "unexpected result for " sid))
      (let [h (:hash j)]
        (if (= kind :load)
          (if (= status :ok)
            (do (log! :info (str "loaded GUI tool " sid "@" (subs h 0 8))) (finish-job! :loaded))
            (do (script-error! :load sid error) (finish-job! :error error)))
          (if (= status :error)
            (do (record! sid h :run :error {:creations 0 :deletions 0 :writes 0} :none error)
                (script-error! :run sid error)
                (finish-job! :error error))
            (do (st/begin! world :run :script sid :label (str "Run " sid))
                (let [effects (try (apply-ops! ops)
                                   (catch :default e
                                     (st/rollback! world)
                                     (let [err {:message (str "host replay failed: " (ex-message e)) :code (st/error-code e)}]
                                       (script-error! :run sid err)
                                       (finish-job! :error err))
                                     ::failed))]
                  (when-not (= effects ::failed)
                    (commit-or-approve! (fn [res]
                                          (when (#{:committed :approved} res) (run-effects! effects))
                                          (finish-job! res value))
                                        :hash h))))))))))

(defn on-worker-message [{:keys [type sid] :as m}]
  (swap! sb assoc :last-seen (js/Date.now))
  (case type
    :ready nil
    :pong nil
    :result (job-finished! m)
    :ops (do (swap! sb update :pending conj {:sid sid :ops (:ops m)}) (pump!))
    :ui (swap! app assoc-in [:editors sid] (:editors m))
    :cb-error (script-error! :callback sid (:error m))
    :log (log! :script (str sid ": " (:text m)))
    nil))

(defn died! [reason]
  (let [{:keys [alive job crash-loop]} @sb]
    (when alive
      (swap! sb assoc :alive false :worker nil :pending [])
      (log! :warning (str "script sandbox terminated: " reason))
      ;; No committed state is lost: the host owns it.
      (when (:approval @app) (swap! app assoc :approval nil))
      (when (st/in-txn? world)
        (let [c (st/counters world) kind (st/txn-get world :kind)]
          (st/rollback! world)
          (when (and job (= kind :run)) (record! (:sid job) (:hash job) :run :killed c :none {:message reason}))))
      (when job
        (swap! sb assoc :job nil)
        (when-let [d (:done job)] (js/setTimeout #(d [:killed reason]) 0)))
      (swap! sb assoc :jobs [])
      (swap! app assoc :editors {})
      (changed!)
      (let [now (js/Date.now)
            crashes (filterv #(< (- now %) 60000) (conj (:crashes @sb) now))]
        (swap! sb assoc :crashes crashes)
        (if (> (count crashes) 3)
          (do (swap! sb assoc :crash-loop true)
              (log! :error "crash loop detected: restarting WITHOUT GUI tools")
              (js/setTimeout #(start-worker! false) 500))
          (js/setTimeout #(start-worker! (not crash-loop)) 500))))))

;; ---------------------------------------------------------------------------
;; Scripts

(defn submit-load! [sid h & [done]]
  (submit! {:type :load :sid sid :hash h :text (:text (version sid h)) :done done}))

(defn run-macro!
  ([sid] (run-macro! sid nil))
  ([sid done]
   (if-let [h (active sid)]
     (do (log! :info (str "run macro " sid "@" (subs h 0 8)))
         (submit! {:type :run :sid sid :hash h :text (:text (version sid h)) :done done}))
     (log! :error (str sid " has no active version")))))

(defn run-code!
  "Store code as a new version of macro sid and run it."
  [sid code origin done]
  (when-not (script-exists? sid) (add-script! sid :macro))
  (let [h (add-version! sid code origin)]
    (submit! {:type :run :sid sid :hash h :text code :done done})
    h))

(defn reload-gui-scripts! []
  (doseq [sid (gui-scripts)]
    (when-let [h (active sid)] (submit-load! sid h))))

(defonce last-seen (atom {:doc nil :selection nil :active {}}))

(defn activate! [sid h]
  (host-edit! (str "Activate " sid) #(st/set-extra! world [:active sid] h))
  (log! :info (str "activated " sid "@" (subs h 0 8))))

(defonce ^:private change-pending (atom false))

(defn flush-changes! []
  (reset! change-pending false)
  (let [wd @world
        {:keys [doc selection active]} @last-seen]
    (when (not= doc (:doc wd))
      (let [[_ _ changed] (if doc (st/changes doc (:doc wd)) [[] [] []])]
        (send! (sync-payload))
        (send! {:type :event :event :state :args [changed]})))
    (when (not= selection (:selection wd))
      (send! (sync-payload))
      (send! {:type :event :event :selection :args [(:selection wd)]})
      (emit! :select (:selection wd)))
    (let [act (get-in wd [:extra :active])]
      (when (and (not= act active) (not (:txn wd)))
        ;; The active version changed (activation, undo or redo): reload.
        (doseq [sid (distinct (concat (keys act) (keys active)))
                :let [old (get active sid) new (get act sid)]
                :when (and (not= old new) (= :gui (script-kind sid)))]
          (if new
            (submit-load! sid new)
            (do (send! {:type :unload :sid sid}) (swap! app update :editors dissoc sid))))
        (swap! last-seen assoc :active act)))
    (swap! last-seen assoc :doc (:doc wd) :selection (:selection wd))
    (emit! :changed)))

(defn changed! []
  (when-not @change-pending
    (reset! change-pending true)
    (js/setTimeout flush-changes! 0)))

(defn fire-event! [event & args]
  (send! {:type :event :event event :args (vec args)}))

(defn set-playhead! [f]
  (let [f (max 0 (min (dec (st/frames @world)) (js/Math.round f)))]
    (when (not= f (:playhead @app))
      (swap! app assoc :playhead f)
      (send! {:type :playhead :frame f})
      (send! {:type :event :event :playhead :args [f]}))
    f))

(defn reset-tracking! []
  (reset! last-seen {:doc (:doc @world) :selection (:selection @world) :active (get-in @world [:extra :active])}))

(defn init! []
  (start-worker! true)
  (reset-tracking!)
  (js/setInterval tick! 1000))
