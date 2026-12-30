(ns overlay.host.project
  "Projects: one file with the complete editing state (D18) -- document,
  undo/redo, script versions, history, imported images and the video's
  metadata. Browsers cannot keep file paths, so the video itself is not in
  the file: after opening a project, the user picks the video again."
  (:require [clojure.string :as str]
            [overlay.state :as st]
            [overlay.wire :as wire]
            [overlay.host.engine :as eng]
            [overlay.host.render :as render]
            [overlay.host.video :as video]))

(def format-id "overlay-web-project/1")

(defonce saved-at (atom 0))   ; undo depth at the last save, for the unsaved-changes warning

(defn- read-file [file as]
  (js/Promise.
   (fn [resolve reject]
     (let [r (js/FileReader.)]
       (set! (.-onload r) #(resolve (.-result r)))
       (set! (.-onerror r) #(reject (.-error r)))
       (if (= as :text) (.readAsText r file) (.readAsDataURL r file))))))

(defn- download-text! [text filename type]
  (let [url (js/URL.createObjectURL (js/Blob. #js [text] #js {:type type}))
        a (js/document.createElement "a")]
    (set! (.-href a) url) (set! (.-download a) filename)
    (.appendChild js/document.body a) (.click a) (.remove a)
    (js/setTimeout #(js/URL.revokeObjectURL url) 60000)))

(defn project-name []
  (or (some-> (:video @eng/project) :name (str/replace #"\.[^.]+$" "")) "untitled"))

(defn data []
  (let [w @eng/world]
    {:format format-id
     :state (select-keys w [:doc :extra :undo :redo])
     :project (select-keys @eng/project [:scripts :history :images :video :settings])}))

(defn save! []
  (if (st/in-txn? eng/world)
    (eng/log! :warning "finish the current edit or approval first")
    (do (download-text! (wire/encode (data)) (str (project-name) ".ovw") "application/json")
        (reset! saved-at (count (:undo @eng/world)))
        (eng/log! :info "project saved"))))

(defn unsaved? [] (not= @saved-at (count (:undo @eng/world))))

(defn- resources-for [proj]
  (cond-> (reduce (fn [r [id im]] (assoc r id {:type :image :width (:width im) :height (:height im) :name (:name im)}))
                  st/builtin-resources (:images proj))
    (:video proj) (assoc :video_001 (video/resource (get-in proj [:video :info])))))

(defn load-data! [d]
  (when-not (and (map? d) (= format-id (:format d)))
    (throw (ex-info "not an Overlay DSL project file" {})))
  (let [proj (merge {:scripts {} :history [] :images {} :video nil :settings eng/default-settings} (:project d))
        state (:state d)]
    (reset! render/images {})
    (doseq [[id im] (:images proj)] (render/register-image! id (:url im)))
    (reset! eng/project proj)
    (reset! eng/world (assoc (st/new-world)
                             :doc (merge (st/empty-doc) (:doc state))
                             :extra (or (:extra state) {:active {}})
                             :undo (vec (:undo state)) :redo (vec (:redo state))
                             :resources (resources-for proj)))
    (video/detach!)
    (swap! eng/app assoc :playhead 0 :editors {})
    (reset! saved-at (count (:undo @eng/world)))
    ;; Everything the worker had belongs to the old project.
    (eng/kill! "project opened")
    (eng/reset-tracking!)
    (eng/changed!)
    (when-let [v (:video proj)]
      (eng/log! :info (str "open the video " (:name v) " to see it in the preview (Open Video…)")))))

(defn open! [file]
  (-> (read-file file :text)
      (.then #(load-data! (wire/decode %)))
      (.then #(eng/log! :info (str "opened " (.-name file))))
      (.catch #(eng/log! :error (str "open project: " (ex-message %))))))

(defn new! []
  (load-data! {:format format-id :state {} :project {}})
  (eng/log! :info "new project"))

(defn open-video! [file]
  (swap! eng/app assoc :busy "Reading the video…")
  (-> (video/probe file)
      (.then (fn [info]
               (video/attach! file info)
               (swap! eng/project assoc :video {:name (:name info) :info info})
               (st/resource-add! eng/world :video_001 (video/resource info))
               (let [w @eng/world]
                 (when (or (not= (:width info) (get-in w [:doc :width])) (not= (:height info) (get-in w [:doc :height]))
                           (not= (:fps info) (get-in w [:doc :fps])))
                   (eng/host-edit! (str "Use video " (:name info))
                                   #(swap! eng/world update :doc assoc :width (:width info) :height (:height info)
                                           :fps (:fps info)))))
               (eng/set-playhead! 0)
               (eng/changed!)
               (eng/log! :info (str "video " (:name info) ": " (:width info) "x" (:height info) ", "
                                    (st/rate-string (:fps info)) " fps, " (:frames info) " frames, "
                                    (.toFixed (:seconds info) 1) " s" (when-not (:audio info) ", no audio")))))
      (.catch #(eng/log! :error (str "open video: " (ex-message %))))
      (.finally #(swap! eng/app assoc :busy nil))))

(defn- image-size [url]
  (js/Promise. (fn [resolve reject]
                 (let [img (js/Image.)]
                   (set! (.-onload img) #(resolve [(.-naturalWidth img) (.-naturalHeight img)]))
                   (set! (.-onerror img) #(reject (js/Error. "not an image")))
                   (set! (.-src img) url)))))

(defn import-image!
  "Add an image file as a resource (stored in the project as a data URL).
  Promise of the new resource id."
  [file]
  (-> (read-file file :data-url)
      (.then (fn [url] (.then (image-size url) (fn [[w h]] [url w h]))))
      (.then (fn [[url w h]]
               (let [base (-> (.-name file) (str/replace #"\.[^.]+$" "") (str/replace #"[^A-Za-z0-9_]" "_"))
                     base (str "img_" (str/replace base #"^_+" ""))
                     id (loop [n 1] (let [k (keyword (if (= n 1) base (str base "_" n)))]
                                      (if (get-in @eng/world [:resources k]) (recur (inc n)) k)))]
                 (swap! eng/project assoc-in [:images id] {:name (.-name file) :width w :height h :url url})
                 (st/resource-add! eng/world id {:type :image :width w :height h :name (.-name file)})
                 (render/register-image! id url)
                 (eng/changed!)
                 (eng/log! :info (str "imported image " (.-name file) " as " id " (" w "x" h ")"))
                 id)))
      (.catch #(eng/log! :error (str "import image: " (ex-message %))))))
