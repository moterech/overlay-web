(ns overlay.project-file
  "The project file format: plain EDN, one map.

    ;; overlay-web project
    {:format \"overlay-web-project/2\"
     :state {:doc … :extra … :undo [...] :redo [...]}
     :project {:scripts … :history […] :images … :video … :settings …}}

  It is read with the EDN reader (no code is evaluated), so the only tagged
  literals accepted are EDN's built-in #inst and #uuid."
  (:require [clojure.string :as str]
            [cljs.tools.reader.edn :as edn]))

(def format-id "overlay-web-project/2")
(def extension ".edn")
(def mime-type "application/edn")

(defn encode
  "EDN text for a project map: one top-level key per line, after a comment
  line. Throws if the text would not read back as the same value, so a file
  that can't be opened again is never written."
  [m]
  (let [text (binding [*print-namespace-maps* false *print-length* nil *print-level* nil
                       *print-meta* false]
               (str ";; overlay-web project\n{"
                    (str/join "\n " (for [[k v] m] (str (pr-str k) " " (pr-str v))))
                    "}\n"))]
    (when-not (= m (try (edn/read-string text) (catch :default _ ::unreadable)))
      (throw (ex-info "the project contains values that can't be saved as EDN" {})))
    text))

(defn decode
  "The project map in EDN text. Throws on anything but an overlay-web project."
  [text]
  (let [d (try (edn/read-string text)
               (catch :default e
                 (throw (ex-info (str "not an EDN file: " (ex-message e)) {}))))]
    (when-not (and (map? d) (= format-id (:format d)))
      (throw (ex-info "not an overlay-web project file" {})))
    d))
