(ns overlay.server
  "Local server: serves the app and proxies the assistant's requests to the
  Claude API, so the API key never reaches the browser.

    node out/server.js [--port 8787]

  It listens on 127.0.0.1 only. API requests must carry the per-launch token
  embedded in the page (other sites cannot read it) and a local Host header
  (against DNS rebinding). The script worker is served with a content
  security policy that blocks network access and eval."
  (:require ["http" :as http]
            ["https" :as https]
            ["fs" :as fs]
            ["path" :as path]
            ["crypto" :as crypto]
            [clojure.string :as str]))

(def api-url "https://api.anthropic.com/v1/messages")
(def api-version "2026-10-21")
(def api-betas "server-side-fallback-2026-07-01")
(def max-body (* 32 1024 1024))

(def root (path/resolve js/__dirname ".." "public"))
(def token (.toString (crypto/randomBytes 24) "hex"))

(def dev? (some #{"--dev"} (.-argv js/process)))

;; --dev relaxes the policies for shadow-cljs watch builds (eval, live reload).
(def dev-ws "ws://localhost:9630 ws://127.0.0.1:9630 http://localhost:9630")

(def page-csp
  (str/join "; " ["default-src 'self'" (str "script-src 'self'" (when dev? " 'unsafe-eval' http://localhost:9630"))
                  "worker-src 'self'" (str "connect-src 'self'" (when dev? (str " " dev-ws)))
                  "img-src 'self' data: blob:" "media-src 'self' blob:" "style-src 'self' 'unsafe-inline'"
                  "object-src 'none'" "base-uri 'none'" "form-action 'none'" "frame-ancestors 'none'"]))

;; Scripts in the worker get no network and no eval (no Function constructor).
(def worker-csp (if dev?
                   (str "default-src 'none'; script-src 'self' 'unsafe-eval'; connect-src " dev-ws)
                   "default-src 'none'; script-src 'self'"))

(def types {".html" "text/html; charset=utf-8" ".js" "text/javascript; charset=utf-8"
            ".css" "text/css; charset=utf-8" ".map" "application/json" ".png" "image/png"
            ".svg" "image/svg+xml" ".ico" "image/x-icon" ".json" "application/json"})

(defn- send [^js res status headers body]
  (.writeHead res status (clj->js (merge {"x-content-type-options" "nosniff"
                                          "referrer-policy" "no-referrer"
                                          "cache-control" "no-store"} headers)))
  (.end res body))

(defn- json [res status x] (send res status {"content-type" "application/json"} (js/JSON.stringify (clj->js x))))

(defn- local-host? [^js req port]
  (contains? #{(str "127.0.0.1:" port) (str "localhost:" port) (str "[::1]:" port)}
             (str/lower-case (or (.. req -headers -host) ""))))

(defn- same-origin? [^js req port]
  (let [o (.. req -headers -origin)]
    (or (nil? o) (contains? #{(str "http://127.0.0.1:" port) (str "http://localhost:" port)} o))))

(defn- serve-file [^js req ^js res]
  (let [u (js/URL. (.-url req) "http://localhost")
        p (js/decodeURIComponent (.-pathname u))
        p (if (= p "/") "/index.html" p)
        f (path/resolve root (str "." p))]
    (if (or (not (str/starts-with? f (str root path/sep))) (not (fs/existsSync f)) (.isDirectory (fs/statSync f)))
      (send res 404 {"content-type" "text/plain"} "not found")
      (let [ext (path/extname f)
            worker? (contains? #{"/js/worker.js" "/js/shared.js"} p)
            headers (cond-> {"content-type" (get types ext "application/octet-stream")
                             "content-security-policy" (if worker? worker-csp page-csp)
                             "cross-origin-opener-policy" "same-origin"}
                      worker? (assoc "cross-origin-resource-policy" "same-origin"))]
        (if (= ext ".html")
          (send res 200 headers (str/replace (fs/readFileSync f "utf8") "%%TOKEN%%" token))
          (send res 200 headers (fs/readFileSync f)))))))

(defn- read-body [^js req cb]
  (let [chunks #js [] size (atom 0)]
    (.on req "data" (fn [c]
                      (swap! size + (.-length c))
                      (if (> @size max-body)
                        (do (.destroy req) (cb nil))
                        (.push chunks c))))
    (.on req "end" #(when (<= @size max-body) (cb (js/Buffer.concat chunks))))))

(defn- proxy-messages [^js req ^js res]
  (let [key (.. js/process -env -ANTHROPIC_API_KEY)]
    (if (str/blank? key)
      (json res 503 {:type "error" :error {:type "no_key" :message "the server has no ANTHROPIC_API_KEY"}})
      (read-body req
                 (fn [body]
                   (if-not body
                     (json res 413 {:type "error" :error {:type "too_large" :message "request too large"}})
                     (let [^js up (https/request api-url
                                             #js {:method "POST"
                                                  :timeout 600000
                                                  :headers #js {"content-type" "application/json"
                                                                "x-api-key" key
                                                                "anthropic-version" api-version
                                                                "anthropic-beta" api-betas
                                                                "content-length" (.-length body)}}
                                             (fn [^js ur]
                                               (let [chunks #js []]
                                                 (.on ur "data" #(.push chunks %))
                                                 (.on ur "end" #(send res (.-statusCode ur) {"content-type" "application/json"}
                                                                      (js/Buffer.concat chunks))))))]
                       (.on up "timeout" #(.destroy up (js/Error. "upstream timeout")))
                       (.on up "error" #(json res 502 {:type "error" :error {:type "upstream" :message (.-message %)}}))
                       (.end up body))))))))

(defn handler [port]
  (fn [^js req ^js res]
    (let [u (.-url req)]
      (cond
        (not (local-host? req port)) (send res 421 {"content-type" "text/plain"} "misdirected request")
        (= u "/api/status")
        (json res 200 {:key (not (str/blank? (.. js/process -env -ANTHROPIC_API_KEY)))})
        (= u "/api/messages")
        (if (and (= "POST" (.-method req))
                 (= token (aget (.-headers req) "x-overlay-token"))
                 (same-origin? req port))
          (proxy-messages req res)
          (json res 403 {:type "error" :error {:type "forbidden" :message "missing or wrong token"}}))
        (str/starts-with? u "/api/") (json res 404 {:type "error" :error {:type "not_found"}})
        (#{"GET" "HEAD"} (.-method req)) (serve-file req res)
        :else (send res 405 {"content-type" "text/plain"} "method not allowed")))))

(defn main [& args]
  (let [port (or (some->> (drop-while #(not= % "--port") args) second js/parseInt) 8787)
        server (http/createServer (handler port))]
    (.listen server port "127.0.0.1"
             #(println (str "overlay-web: http://127.0.0.1:" port "/" (when dev? " (dev: relaxed CSP)")
                            (when (str/blank? (.. js/process -env -ANTHROPIC_API_KEY))
                              "  (no ANTHROPIC_API_KEY: the assistant is off)"))))))
