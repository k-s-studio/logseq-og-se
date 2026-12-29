(ns frontend.handler.find-in-page-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datascript.core :as d]
            [frontend.db :as db]
            [frontend.handler.editor :as editor-handler]
            [frontend.handler.find-in-page :as find-handler]
            [frontend.test.helper :as test-helper :refer [load-test-files]]
            [frontend.util.find-replace :as find-replace]))

(use-fixtures :each test-helper/start-and-destroy-db)

(def child-id "63c0a1b2-0000-4000-8000-00000000000a")

(def page-content
  (str "---\ntags: [foo]\n---\n\n"
       "- foo 1\n"
       "- zoom foo\n  id:: " child-id "\n"
       "\t- child foo\n"
       "\t- closed foo\n\t  collapsed:: true\n"
       "\t\t- hidden foo\n"
       "- foo 2 foo"))

(defn- matches
  [route q]
  (let [db (db/get-db)]
    (find-handler/scope-matches db (find-handler/scope-root-ids db route) q {})))

(defn- match-contents
  [route q]
  (map #(-> (d/entity (db/get-db) (:db/id %)) :block/content (.split "\n") first)
       (matches route q)))

(deftest scope-of-matches
  (load-test-files [{:file/path "pages/page.md" :file/content page-content}
                    {:file/path "pages/other.md" :file/content "- foo other"}
                    {:file/path "journals/2026_01_01.md" :file/content "- foo first"}
                    {:file/path "journals/2026_01_02.md" :file/content "- foo second"}
                    {:file/path "journals/2026_01_03.md" :file/content "- foo future"}])
  (testing "a page: neither its frontmatter nor the children of collapsed blocks"
    (is (= ["foo 1" "zoom foo" "child foo" "closed foo" "foo 2 foo" "foo 2 foo"]
           (match-contents {:route-name :page :page-name "Page"} "foo"))))
  (testing "a block that is zoomed into: that one and its descendants"
    (is (= ["zoom foo" "child foo" "closed foo"]
           (match-contents {:route-name :page :page-name child-id} "foo"))))
  (testing "a collapsed block that is zoomed into shows its children"
    (let [closed (:block/uuid (d/entity (db/get-db)
                                        (:db/id (last (matches {:route-name :page :page-name child-id} "closed")))))]
      (is (= ["closed foo" "hidden foo"]
             (match-contents {:route-name :page :page-name (str closed)} "foo")))))
  (testing "journals: those that are loaded, the last one first"
    (is (= ["foo second" "foo first"]
           (match-contents {:route-name :home :journals-length 3 :today 20260102} "foo")))
    (is (= ["foo second"]
           (match-contents {:route-name :all-journals :journals-length 1 :today 20260102} "foo"))))
  (testing "nothing elsewhere"
    (is (empty? (matches {:route-name :all-pages} "foo")))
    (is (empty? (matches {:route-name :page :page-name "missing"} "foo")))))

(deftest hidden-parts-survive-saving
  (let [content (str "DONE foo\n"
                     "id:: " child-id "\n"
                     ":LOGBOOK:\nCLOCK: [2026-01-01 Thu 10:00:00]--[2026-01-01 Thu 10:00:05] =>  00:00:05\n:END:\n"
                     "```cpp\nstd::foo bar;\n```")]
    (load-test-files [{:file/path "pages/page.md"
                       :file/content (str "- " (.replaceAll content "\n" "\n  "))}])
    (let [block (db/pull [:block/uuid (uuid child-id)])
          found (find-replace/find-matches content "foo" {:hidden-keys #{:id}})
          content' (find-replace/replace-matches content found "baz")]
      (is (= content (:block/content block)))
      (editor-handler/save-blocks! [[block content']] {:force? true :raw-content? true})
      (let [saved (db/pull [:block/uuid (uuid child-id)])]
        (is (= (.replaceAll content "foo" "baz") (:block/content saved)))
        (is (= child-id (get-in saved [:block/properties :id])))
        (is (= "DONE" (:block/marker saved)))))))
