(ns overlay.wire
  "Messages between the host and the script worker, as transit JSON."
  (:require [cognitect.transit :as t]))

(def ^:private writer (t/writer :json))
(def ^:private reader (t/reader :json))

(defn encode [x] (t/write writer x))
(defn decode [s] (t/read reader s))
