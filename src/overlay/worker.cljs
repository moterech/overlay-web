(ns overlay.worker
  "The script sandbox: a Web Worker running overlay.dsl. The host can
  terminate it at any time (watchdog), and it is served with a content
  security policy that blocks all network access."
  (:require [overlay.dsl :as dsl]
            [overlay.wire :as wire]))

(defn- post [m] (js/postMessage (wire/encode m)))

(defonce env (dsl/new-env post))

(defn- handle [{:keys [type sid] :as m}]
  (case type
    :sync (dsl/sync! env m)
    :playhead (swap! env assoc-in [:host :playhead] (:frame m))
    :run (post (merge {:type :result :job (:job m) :sid sid :kind :run} (dsl/run! env sid (:code m))))
    :load (post (merge {:type :result :job (:job m) :sid sid :kind :load} (dsl/load! env sid (:code m))))
    :unload (dsl/unload! env sid)
    :event (dsl/fire! env (:event m) (:args m))
    :invoke (dsl/invoke-cmd! env (:cmd m) (:args m))
    :ping (post {:type :pong :n (:n m)})
    nil))

(defn- lock-down!
  "Defence in depth: scripts cannot reach JS globals through SCI anyway."
  []
  (doseq [n ["fetch" "XMLHttpRequest" "WebSocket" "EventSource" "importScripts" "indexedDB" "caches"
             "BroadcastChannel" "WebTransport"]]
    (try (js/Object.defineProperty js/self n #js {:value js/undefined :writable false :configurable false})
         (catch :default _ nil))))

(defn init []
  (set! (.-onmessage js/self)
        (fn [e]
          (let [m (wire/decode (.-data e))]
            (try (handle m)
                 (catch :default err
                   (post {:type :log :sid (:sid m) :text (str "worker error: " (ex-message err))}))))))
  (lock-down!)
  (post {:type :ready}))
