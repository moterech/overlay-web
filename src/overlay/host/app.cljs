(ns overlay.host.app
  "Entry point of the browser app."
  (:require [reagent.dom.client :as rdc]
            [overlay.state :as st]
            [overlay.host.engine :as eng]
            [overlay.host.chat :as chat]
            [overlay.host.preview :as preview]
            [overlay.host.project :as project]
            [overlay.host.render :as render]
            [overlay.host.video :as video]
            [overlay.host.ui :as ui]
            [overlay.host.selftest :as selftest]))

(defonce root (atom nil))

(defn- typing? [e]
  (let [t (.-target e)]
    (or (#{"INPUT" "TEXTAREA" "SELECT"} (.-tagName t)) (.-isContentEditable t))))

(defn- on-key [e]
  (let [mod (or (.-metaKey e) (.-ctrlKey e))
        k (.-key e)]
    (cond
      (and mod (= "z" (.toLowerCase k)) (not (typing? e)))
      (do (.preventDefault e) (if (.-shiftKey e) (eng/redo!) (eng/undo!)))
      (= k "Escape") (reset! preview/capture-ui nil)
      (typing? e) nil
      (#{"Delete" "Backspace"} k)
      (let [sel (:selection @eng/world)]
        (when (seq sel)
          (.preventDefault e)
          (eng/host-edit! (str "Delete " (clojure.string/join ", " (map name sel)))
                          #(apply st/overlay-delete eng/world sel))))
      (= k " ") (do (.preventDefault e) (if (:playing @eng/app) (video/pause!) (video/play!))))))

(defn- on-effect [op args]
  (case op
    :preview/seek (do (video/pause!) (eng/set-playhead! (first args)) (eng/changed!))
    :preview/play (video/play!)
    :preview/pause (video/pause!)
    :preview/render (eng/ask-approval! "Render video"
                                       (str "A script asks to export the video with the overlays burnt in ("
                                            (st/frames @eng/world) " frames). Approve to start the export.")
                                       #(when (= % :approve) (ui/export!)))
    nil))

(defn ^:export init []
  (eng/on! :changed preview/redraw!)
  (eng/on! :effect on-effect)
  (reset! render/on-image-load preview/redraw!)
  (swap! chat/deps assoc :snapshot preview/preview-images :sheet preview/contact-sheet)
  (chat/init!)
  (eng/init!)
  (chat/check-key!)
  (js/window.addEventListener "keydown" on-key)
  (js/window.addEventListener "resize" preview/redraw!)
  (js/window.addEventListener "beforeunload" (fn [e] (when (project/unsaved?) (.preventDefault e) (set! (.-returnValue e) ""))))
  (add-watch eng/app ::playhead (fn [_ _ o n] (when (not= (:playhead o) (:playhead n)) (preview/redraw!))))
  (let [r (rdc/create-root (js/document.getElementById "app"))]
    (reset! root r)
    (rdc/render r [ui/root]))
  (when (re-find #"selftest" (.-search js/location))
    (selftest/start!)))
