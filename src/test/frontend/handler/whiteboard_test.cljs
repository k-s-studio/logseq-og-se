(ns frontend.handler.whiteboard-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [frontend.db :as db]
            [frontend.handler.whiteboard :as whiteboard-handler]
            [frontend.test.helper :as test-helper]))

(def page-name "board")
(def shape-a "658e7e5c-0000-4000-8000-00000000000a")
(def shape-b "658e7e5c-0000-4000-8000-00000000000b")

(use-fixtures :each
  (fn [f]
    (reset! whiteboard-handler/*last-shapes-nonce {})
    (test-helper/start-and-destroy-db f)
    (reset! whiteboard-handler/*last-shapes-nonce {})))

(defn- shape
  [id type nonce fill]
  #js {:id id
       :nonce nonce
       :serialized #js {:id id :type type :nonce nonce :fill fill}})

(defn- persist!
  "Saves the shapes, from back to front, at the given time"
  [now shapes]
  (let [page #js {:id "page"
                  :name page-name
                  :bindings #js {}
                  :nonce 1
                  :shapes (to-array shapes)
                  :getShapeById (fn [id] (first (filter #(= id (.-id %)) shapes)))}
        app #js {:pages (js/Map. #js [#js ["page" page]])
                 :getCleanUpAssets (fn [] #js [])}
        original-now js/Date.now]
    (set! js/Date.now (constantly now))
    (try
      (whiteboard-handler/transact-tldr-delta! page-name app false)
      (finally
        (set! js/Date.now original-now)))))

(defn- saved-shape
  [id]
  (-> (db/entity [:block/uuid (uuid id)])
      :block/properties
      :logseq.tldraw.shape
      (select-keys [:type :fill])))

(deftest save-change-after-conversion
  (doseq [delay-ms [0 1 2]]
    (testing (str "saved " delay-ms "ms after the conversion")
      (test-helper/reset-test-db!)
      (reset! whiteboard-handler/*last-shapes-nonce {})
      (db/transact! (whiteboard-handler/get-default-new-whiteboard-tx page-name "page"))
      (let [created 1700000000000
            converted (+ created 5000)
            b (shape shape-b "box" (+ created 100) "")]
        (persist! (+ created 1000) [(shape shape-a "box" created "") b])
        (is (= {:type "box" :fill ""} (saved-shape shape-a)))

        ;; replaced by a new shape at the front, whose nonce is the current time
        (persist! (+ converted delay-ms) [b (shape shape-a "ellipse" converted "")])
        (is (= {:type "ellipse" :fill ""} (saved-shape shape-a)))

        ;; each change adds 1 to the nonce
        (persist! (+ converted 1000) [b (shape shape-a "ellipse" (inc converted) "red")])
        (is (= {:type "ellipse" :fill "red"} (saved-shape shape-a)))))))
