(ns frontend.handler.page-property-test
  "Where page properties come from and go to, with the db in between"
  (:require [cljs.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as string]
            [frontend.db :as db]
            [frontend.db.model :as db-model]
            [frontend.handler.editor :as editor]
            [frontend.handler.editor.property :as editor-property]
            [frontend.modules.file.core :as file]
            [frontend.modules.outliner.core :as outliner-core]
            [frontend.modules.outliner.transaction :as outliner-tx]
            [frontend.modules.outliner.tree :as tree]
            [frontend.test.fixtures :as fixtures]
            [frontend.test.helper :as test-helper :refer [load-test-files]]
            [frontend.util.page-property :as page-property]))

(use-fixtures :each
  fixtures/load-test-env
  fixtures/react-components
  fixtures/reset-db)

(defn- load-page!
  [& lines]
  (load-test-files [{:file/path "pages/p.md" :file/content (string/join "\n" lines)}]))

(defn- page [] (db/entity [:block/name "p"]))

(defn- file-content
  []
  (let [blocks (db-model/get-page-blocks-no-cache test-helper/test-db "p")]
    (file/tree->file-content (tree/blocks->vec-tree test-helper/test-db blocks "p")
                             {:init-level file/init-level})))

(defn- first-block
  []
  (first (db-model/sort-by-left (:block/_parent (page)) (page))))

(defn- tags [] (set (map :block/name (:block/tags (page)))))

(deftest typing-in-the-first-block-sets-no-page-property
  (load-page! "- " "- b")
  (editor/save-block! test-helper/test-db (:block/uuid (first-block)) "tags:: a\nfoo:: bar")
  (is (= "- tags:: a\n  foo:: bar\n- b" (file-content)))
  (is (nil? (:block/pre-block? (first-block))))
  (is (= #{"a"} (get-in (first-block) [:block/properties :tags])) "it is a block property")
  (is (empty? (tags)))
  (is (empty? (:block/properties (page)))))

(deftest lines-at-the-start-of-the-file-become-frontmatter
  (load-page! "title:: P" "tags:: [[a]], b" "author::" "" "- b")
  (is (= #{"a" "b"} (tags)))
  (is (= {:title "P" :tags #{"a" "b"}} (:block/properties (page))))
  (is (= "---\ntitle: P\ntags: [a, b]\nauthor:\n---\n\n- b" (file-content)))
  (is (= "title:: P\ntags:: [[a]], b\nauthor::\n\n- b" (db/get-file test-helper/test-db "pages/p.md"))
      "what is on disk is still known, to detect conflicts when writing")
  (testing "and can be edited as such"
    (editor/save-block! test-helper/test-db (:block/uuid (first-block)) "---\ntitle: P\ntags: c\n---")
    (is (= "---\ntitle: P\ntags: c\n---\n\n- b" (file-content)))
    (is (= #{"c"} (tags)))))

(deftest references-to-converted-lines-are-kept
  (let [id "64a1b2c3-0000-4000-8000-000000000000"]
    (load-page! "tags:: a" (str "id:: " id) "" "- b")
    (is (= id (str (:block/uuid (first-block)))))))

(deftest set-page-properties
  (testing "a page without properties"
    (load-page! "- b")
    (page-property/add-property! "p" :tags ["a" "B c"])
    (is (= "---\ntags: [a, B c]\n---\n\n- b" (file-content)))
    (is (= #{"a" "b c"} (tags)))
    (is (= ["a" "B c"] (page-property/get-property "p" :tags))))
  (testing "changing and adding"
    (page-property/add-property! "p" :tags ["a"])
    (page-property/add-property! "p" :icon "x")
    (is (= "---\ntags: [a]\nicon: x\n---\n\n- b" (file-content)))
    (is (= #{"a"} (tags)))
    (is (= {:tags #{"a"} :icon "x"} (:block/properties (page)))))
  (testing "filters can be read back"
    (page-property/add-property! "p" :filters {"a" true})
    (is (= "{\"a\" true}" (get-in (page) [:block/properties :filters])))
    (page-property/add-property! "p" :filters nil))
  (testing "removing"
    (page-property/add-property! "p" :tags nil)
    (is (empty? (tags)))
    (page-property/add-property! "p" :icon "")
    (is (= "- b" (file-content)))
    (is (empty? (:block/properties (page))))))

(deftest setting-a-property-on-converted-lines
  (load-page! "title:: P" "tags:: [[a]], b" "" "- b")
  (page-property/add-property! "p" :icon "x")
  (is (= "---\ntitle: P\ntags: [a, b]\nicon: x\n---\n\n- b" (file-content)))
  (is (= #{"a" "b"} (tags))))

(deftest block-property-api-on-the-properties-block
  (load-page! "---" "tags: [a]" "---" "" "- b")
  (editor-property/set-block-property! (:block/uuid (first-block)) :foo "bar")
  (is (= "---\ntags: [a]\nfoo: bar\n---\n\n- b" (file-content)))
  (is (= #{"a"} (tags))))

(deftest editing-frontmatter-by-hand
  (load-page! "---" "tags:" "  - a" "---" "" "- b")
  (is (= #{"a"} (tags)))
  (editor/save-block! test-helper/test-db (:block/uuid (first-block)) "---\ntags:\n  - a\n  - c\n---")
  (is (= "---\ntags:\n  - a\n  - c\n---\n\n- b" (file-content)))
  (is (= #{"a" "c"} (tags)))
  (testing "taking the --- away makes it an ordinary block"
    (editor/save-block! test-helper/test-db (:block/uuid (first-block)) "foo:: bar")
    (is (= "- foo:: bar\n- b" (file-content)))
    (is (empty? (tags)))
    (is (empty? (:block/properties (page))))))

(defn- find-block
  [content]
  (some #(when (= content (:block/content %)) (db/pull (:db/id %)))
        (db-model/get-page-blocks-no-cache test-helper/test-db "p")))

(defn- transact!
  [f & args]
  (outliner-tx/transact! {:outliner-op :test} (apply f args)))

(deftest page-properties-only
  (testing "nothing but frontmatter"
    (load-page! "---" "tags: a" "---" "" "- b")
    (is (db-model/page-properties-only? (first-block))))
  (testing "text shares the block"
    (load-page! "---" "tags: a" "---" "" "text" "" "- b")
    (is (db-model/frontmatter-block? (first-block)))
    (is (not (db-model/page-properties-only? (first-block)))))
  (testing "it has children"
    (load-page! "---" "tags: a" "---" "" "- b")
    (db/transact! [{:db/id (:db/id (find-block "b")) :block/parent (:db/id (first-block))}])
    (is (not (db-model/page-properties-only? (first-block)))))
  (testing "ordinary block"
    (load-page! "- tags:: a")
    (is (not (db-model/frontmatter-block? (first-block))))))

(deftest blocks-stay-below-the-frontmatter
  (load-page! "---" "tags: a" "---" "" "- b" "- c")
  (let [frontmatter (fn [] (db/pull (:db/id (first-block))))
        unchanged "---\ntags: a\n---\n\n- b\n- c"]
    (testing "the first block goes neither up nor under it"
      (transact! outliner-core/move-blocks-up-down! [(find-block "b")] true)
      (is (= unchanged (file-content)))
      (transact! outliner-core/indent-outdent-blocks! [(find-block "b")] true)
      (is (= unchanged (file-content)))
      (transact! outliner-core/indent-outdent-blocks! [(find-block "b") (find-block "c")] true)
      (is (= unchanged (file-content))))
    (testing "it does not move itself"
      (transact! outliner-core/move-blocks-up-down! [(frontmatter)] false)
      (is (= unchanged (file-content))))
    (testing "blocks moved to the start of the page or into it end up after it"
      (transact! outliner-core/move-blocks! [(find-block "c")] (db/pull [:block/name "p"]) false)
      (is (= "---\ntags: a\n---\n\n- c\n- b" (file-content)))
      (transact! outliner-core/move-blocks! [(find-block "b")] (frontmatter) false)
      (is (= "---\ntags: a\n---\n\n- b\n- c" (file-content))))
    (testing "so do new ones"
      (editor/api-insert-new-block! "d" {:block-uuid (:block/uuid (frontmatter)) :edit-block? false})
      (editor/api-insert-new-block! "e" {:block-uuid (:block/uuid (frontmatter)) :before? true :edit-block? false})
      (is (= "---\ntags: a\n---\n\n- e\n- d\n- b\n- c" (file-content))))))
