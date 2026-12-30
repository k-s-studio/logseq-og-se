(ns logseq.api.mcp-test
  (:require [cljs.test :refer [deftest is testing use-fixtures]]
            [frontend.date :as date]
            [frontend.db :as db]
            [frontend.db.model :as db-model]
            [frontend.fs :as fs]
            [frontend.state :as state]
            [frontend.test.helper :as test-helper :include-macros true
             :refer [deftest-async load-test-files]]
            [frontend.util :as util]
            [logseq.api.mcp :as mcp]
            [promesa.core :as p]))

(use-fixtures :each
  {:before (fn []
             (test-helper/start-test-db!)
             (state/set-current-repo! test-helper/test-db))
   :after (fn []
            (state/set-current-repo! nil)
            (test-helper/destroy-test-db!))})

(defn- file
  [path & lines]
  {:file/path path
   :file/content (apply str (interpose "\n" lines))})

(defn- load-graph!
  []
  (load-test-files
   [(file "pages/tagged.md"
          "---" "tags: book" "---"
          ""
          "- reads #alpha, see [[beta]]"
          "\t- and #[[two words]]"
          "- `#in-code` #empty #nofile #nick")
    (file "pages/aliased.md" "---" "tags: books" "---" "" "- a")
    (file "pages/book.md" "---" "alias: books" "---" "" "- about books")
    (file "pages/mention.md" "- only mentions #book")
    (file "pages/alpha.md" "- #gamma")
    (file "pages/beta.md" "- b")
    (file "pages/two words.md" "- w")
    (file "pages/in-code.md" "- c")
    (file "pages/gamma.md" "- back to #tagged and #alpha")
    (file "pages/empty.md" "- " "- ")
    (file "pages/real.md" "---" "alias: nick" "---" "" "- the real page")
    (file "journals/2026_11_30.md" "- today #alpha")]))

(defn- summary
  [result]
  (mapv :name (:pages result)))

(deftest tagged-content-matches-page-property-only
  (load-graph!)
  (testing "pages tagged through the tag or its alias, not inline mentions"
    (is (= ["aliased" "tagged"]
           (summary (mcp/tagged-content "book" {})))))
  (testing "accepts # and [[ ]] around the name"
    (is (= (summary (mcp/tagged-content "book" {}))
           (summary (mcp/tagged-content "#[[Book]]" {})))))
  (testing "unknown tag"
    (is (= [] (:pages (mcp/tagged-content "nothing-here" {}))))))

(deftest tagged-content-with-several-tags
  (load-test-files
   [(file "pages/both.md" "---" "tags: book, draft" "---" "" "- both #linked")
    (file "pages/by alias.md" "---" "tags: [draft, books, extra]" "---" "" "- alias")
    (file "pages/one.md" "---" "tags: book" "---" "" "- one #draft")
    (file "pages/other.md" "---" "tags: draft" "---" "" "- other")
    (file "pages/secret.md" "---" "tags: book, draft, whisper" "---" "" "- s")
    (file "pages/linked.md" "- no tags")
    (file "pages/book.md" "---" "alias: books" "---" "" "- about books")])
  (testing "only pages with all tags, each through its aliases, in any order"
    (is (= ["both" "by alias"] (summary (mcp/tagged-content ["book" "draft"] {}))))
    (is (= ["both" "by alias"] (summary (mcp/tagged-content ["#draft" "[[Books]]"] {}))))
    (is (= ["by alias"] (summary (mcp/tagged-content ["book" "draft" "extra"] {})))))
  (testing "one tag in an array is the same as the tag alone"
    (is (= (summary (mcp/tagged-content "book" {}))
           (summary (mcp/tagged-content ["book"] {}))
           (summary (mcp/tagged-content ["book" "books"] {})))))
  (testing "nothing has an unknown tag"
    (is (= [] (summary (mcp/tagged-content ["book" "nothing-here"] {})))))
  (testing "linked pages don't need the tags"
    (is (= ["both" "by alias" "linked"]
           (summary (mcp/tagged-content ["book" "draft"] {:depth 1})))))
  (testing "the tags come back the way they were given"
    (is (= "book" (:tag (mcp/tagged-content "#Book" {}))))
    (is (= ["book" "draft"] (:tag (mcp/tagged-content ["#Book" "draft"] {})))))
  (testing "no tag at all is an error and not every page"
    (is (thrown-with-msg? js/Error #"At least one tag" (mcp/tagged-content [] {})))
    (is (thrown? js/Error (mcp/tagged-content ["book" " "] {})))))

(deftest tagged-content-follows-hashtags
  (load-graph!)
  (testing "one level: # links only, skipping code, blank and missing pages, resolving aliases"
    (is (= ["aliased" "tagged" "alpha" "two words" "real"]
           (summary (mcp/tagged-content "book" {:depth 1})))))
  (testing "deeper levels list every page once"
    (is (= ["aliased" "tagged" "alpha" "two words" "real" "gamma"]
           (summary (mcp/tagged-content "book" {:depth 5})))))
  (testing "a page carries its name and content without properties, nothing else"
    (is (= {:name "aliased" :content "- a"}
           (first (:pages (mcp/tagged-content "book" {}))))))
  (testing "an omitted page carries its name only"
    (is (= [{:name "tagged"}]
           (:omitted (mcp/tagged-content "book" {:maxChars 1}))))))

(deftest hashtag-in-page-property-is-followed
  (load-test-files [(file "pages/one.md" "---" "tags: #topic" "---" "" "- x")
                    (file "pages/topic.md" "- the topic")])
  (is (= ["one" "topic"]
         (summary (mcp/tagged-content "topic" {:depth 1})))))

(deftest page-tags-come-from-the-start-of-the-file
  (load-test-files [(file "pages/old.md" "tags:: topic" "" "- x")
                    (file "pages/hidden.md" "tags:: topic, whisper" "" "- x")
                    (file "pages/list.md" "---" "tags:" "  - topic" "---" "- y")
                    (file "pages/block.md" "- tags:: topic")])
  (is (= #{"old" "list"} (set (summary (mcp/tagged-content "topic" {}))))))

(deftest properties-are-stripped
  (is (= "- a\n  ---\n- b"
         (mcp/strip-properties "---\ntitle: t\ntags:\n  - x\nnote: kept nowhere\n---\n\n- a\n  ---\n- b"))
      "frontmatter goes as a whole, other --- lines stay")
  (is (= "- a\n\t- b\n- c"
         (mcp/strip-properties
          (str "tags:: x, y\nalias:: z\n\n"
               "- a\n  id:: 64a1b2c3-0000-0000-0000-000000000000\n  collapsed:: true\n"
               "\t- b\n- c"))))
  (is (= "- block\n  ```\n  key:: kept in code\n  ```"
         (mcp/strip-properties "- block\n  ```\n  key:: kept in code\n  ```"))
      "property-like lines inside code fences stay")
  (is (= "- only text: with one colon, a::b and [[x]]:: stay"
         (mcp/strip-properties "- only text: with one colon, a::b and [[x]]:: stay")))
  (is (= "- body" (mcp/strip-properties "- title-less:: page props\n- body"))
      "a first-block property line goes too"))

(deftest read-budget
  (load-graph!)
  (let [result (mcp/tagged-content "book" {:depth 1 :maxChars 1})]
    (is (= ["aliased"] (summary result)))
    (is (= ["tagged" "alpha" "two words" "real"] (mapv :name (:omitted result))))
    (is (not-any? :content (:omitted result)))))

(deftest page-list-filters-and-describes-pages
  (load-graph!)
  (let [names #(set (map :name (:pages (mcp/page-list %))))]
    (testing "pages with a file only, journals left out unless asked"
      (is (contains? (names {}) "tagged"))
      (is (not (contains? (names {}) "nofile")))
      (is (not (contains? (names {}) "Nov 30th, 2026")))
      (is (contains? (names {:includeJournals true}) "Nov 30th, 2026")))
    (testing "query matches name or alias, ignoring case; blank lists all"
      (is (= #{"two words"} (names {:query "TWO"})))
      (is (= #{"real"} (names {:query "nick"})))
      (is (= (names {}) (names {:query "  "})))))
  (is (= {:name "book" :file "pages/book.md" :tags [] :aliases ["books"]}
         (dissoc (first (:pages (mcp/page-list {:query "book"}))) :updatedAt)))
  (is (= ["book"]
         (:tags (first (:pages (mcp/page-list {:query "tagged"}))))))
  (testing "a file modified on disk later than any edit in Logseq comes first"
    (db/set-file-last-modified-at! test-helper/test-db "pages/beta.md" (js/Date. "2099-01-01T00:00:00Z"))
    (is (= {:name "beta" :updatedAt "2099-01-01T00:00:00.000Z"}
           (select-keys (first (:pages (mcp/page-list {}))) [:name :updatedAt])))))

(deftest journal-by-date
  (load-graph!)
  (is (= ["Nov 30th, 2026" "alpha" "gamma"]
         (summary (mcp/journal "2026-11-30" {:depth 2}))))
  (is (= "- today #alpha"
         (:content (first (:pages (mcp/journal "2026-11-30" {}))))))
  (is (= [] (:pages (mcp/journal "2020-01-01" {}))))
  (is (thrown-with-msg? js/Error #"YYYY-MM-DD" (mcp/journal "11/30/2026" {}))))

(defn- load-hidden-graph!
  []
  ;; set-config! ignores nil, and other tests leave their config behind
  (state/set-config! test-helper/test-db {})
  (load-test-files
   [(file "pages/open.md"
          "---" "tags: topic" "---"
          ""
          "- visible #linked"
          "- secret block #leak"
          "  tags:: whisper"
          "\t- secret child"
          "- tagged inline #whisper and [[whisper]] stays"
          "- last")
    (file "pages/closed.md" "---" "tags: topic, Whisper" "---" "" "- closed page")
    (file "pages/linked.md" "- linked #closed")
    (file "pages/leak.md" "- only linked from a hidden block")
    (file "pages/other.md" "---" "tags: topic" "---" "" "- x" "  tags:: private")
    (file "journals/2026_11_29.md" "---" "tags: whisper" "---" "" "- hidden day")]))

(deftest hidden-tags-leave-out-pages-and-blocks
  (load-hidden-graph!)
  (let [result (mcp/tagged-content "topic" {:depth 5})
        open (first (filter #(= "open" (:name %)) (:pages result)))]
    (testing "a page tagged whisper is not returned, nor followed to"
      (is (= ["open" "other" "linked"] (summary result))))
    (testing "a hidden block goes with its children; inline #whisper and [[whisper]] don't hide"
      (is (= (str "- visible #linked\n"
                  "- tagged inline #whisper and [[whisper]] stays\n"
                  "- last")
             (:content open)))
      (is (= 2 (:hiddenBlocks open))))
    (testing "links in a hidden block are not followed"
      (is (not-any? #(= "leak" (:name %)) (:pages result))))
    (testing "an unaffected page carries no hiddenBlocks"
      (is (not (contains? (second (:pages result)) :hiddenBlocks))))))

(deftest hidden-tags-come-from-config
  (load-hidden-graph!)
  (state/set-config! test-helper/test-db {:mcp/hidden-tags ["#Private"]})
  (try
    (is (= ["#Private"] (mcp/hidden-tags test-helper/test-db)) "kept as written")
    (let [pages (:pages (mcp/tagged-content "topic" {}))]
      (is (= ["closed" "open" "other"] (summary {:pages pages})) "whisper no longer hides")
      (is (= "" (:content (last pages))) "the private block is gone")
      (is (= 1 (:hiddenBlocks (last pages)))))
    (finally
      (state/set-config! test-helper/test-db {})))
  (is (= ["whisper"] (mcp/hidden-tags test-helper/test-db)) "whisper by default"))

(deftest hidden-journal-is-not-missing
  (load-hidden-graph!)
  (is (= {:pages [] :omitted [] :date "2026-11-29" :hidden true}
         (mcp/journal "2026-11-29" {})))
  (is (not (contains? (mcp/journal "2020-01-01" {}) :hidden)))
  (is (thrown-with-msg? js/Error #"already exists"
        (mcp/check-new-page "open" "- x"))
      "writes still see hidden pages")
  (is (thrown-with-msg? js/Error #"already exists"
        (mcp/check-new-page "closed" "- x"))))

(defn- today-tree
  "Today's journal as nested [content children] pairs"
  []
  (let [page (db/entity [:block/name (util/page-name-sanity-lc (date/today))])]
    (letfn [(walk [parent]
              (mapv (fn [block] [(:block/content block) (walk block)])
                    (db-model/sort-by-left (:block/_parent parent) parent)))]
      (walk page))))

(deftest append-to-new-journal
  (mcp/append-to-today [{:content "first" :children [{:content "child #alpha"
                                                      :children [{:content "grandchild"}]}]}
                        {:content "second"}])
  (is (= [["first" [["child #alpha" [["grandchild" []]]]]]
          ["second" []]]
         (today-tree))
      "creates the journal without leaving an empty block")
  (mcp/append-to-today [{:content "third\nwith a second line"}
                        {:content "```\n- not a bullet\n```"}])
  (is (= ["first" "second" "third\nwith a second line" "```\n- not a bullet\n```"]
         (mapv first (today-tree))))
  (is (some #(= "alpha" (:block/name (db/entity (:db/id %))))
            (mapcat :block/refs (db-model/get-page-blocks-no-cache
                                 (util/page-name-sanity-lc (date/today)))))
      "links in appended blocks are indexed"))

(deftest append-rejects-bad-input
  (doseq [blocks [[]
                  [{:content " "}]
                  [{:content "a\n- b"}]
                  [{:content "a\n## b"}]
                  [{:content "ok" :children [{:content "a\n\t- b"}]}]
                  [{:content "ok" :children "no"}]]]
    (is (thrown? js/Error (mcp/append-to-today blocks)) (pr-str blocks)))
  (is (nil? (db/entity [:block/name (util/page-name-sanity-lc (date/today))]))
      "nothing is created when the input is rejected"))

(deftest new-page-checks
  (load-graph!)
  (is (= "Fresh/Page" (mcp/check-new-page " [[Fresh/Page]] " "- x")))
  (is (= "nofile" (mcp/check-new-page "nofile" "- x"))
      "a page that is only referenced can be created")
  (doseq [[title content message]
          [["tagged" "- x" #"already exists"]
           ["Tagged" "- x" #"already exists"]
           ["nick" "- x" #"alias"]
           ["new" "  " #"content"]
           ["" "- x" #"name is required"]
           ["Nov 30th, 2026" "- x" #"journal"]
           ["new" "title:: other\n\n- x" #"title property"]
           ["new" "- title:: other" #"title property"]
           ["new" "---\ntags:\n  - a\nTitle: other\n---\n- x" #"title property"]]]
    (is (thrown-with-msg? js/Error message (mcp/check-new-page title content))
        (pr-str title content))))

(deftest-async create-page-writes-the-file-and-loads-it
  (let [disk (atom {})
        content "---\ntags: [made]\n---\n\n- hello"]
    ;; set explicitly, other test namespaces leave their own config behind
    (state/set-config! test-helper/test-db {:file/name-format :triple-lowbar})
    (test-helper/with-reset reset
      [fs/file-exists? (fn [_dir path] (p/resolved (contains? @disk path)))
       fs/write-plain-text-file! (fn [_repo _dir path content _opts]
                                   (swap! disk assoc path content)
                                   (p/resolved nil))]
      (-> (p/let [result (mcp/<create-page "Area/New Page" content)
                  _ (is (= {"pages/Area___New Page.md" content} @disk))
                  _ (is (= "Area/New Page" (:page result)))
                  _ (is (= ["Area/New Page"] (summary (mcp/tagged-content "made" {})))
                        "the new page is in the db")
                  _ (reset! disk {"pages/other.md" "- already on disk"})
                  error (p/catch (mcp/<create-page "other" "- x") ex-message)]
            (is (re-find #"File already exists" error))
            (is (= {"pages/other.md" "- already on disk"} @disk)))
          (p/finally (fn []
                       (reset)
                       (state/set-config! test-helper/test-db nil)))))))

(deftest-async api-boundary-takes-and-returns-js
  (p/let [appended (mcp/api-append-to-today
                    #js [#js {:content "a" :children #js [#js {:content "b"}]}])
          _ (is (= (date/today) (aget appended "page")))
          _ (is (= [["a" [["b" []]]]] (today-tree)))
          tagged (mcp/api-tagged-content #js ["a" "b"] js/undefined)
          _ (is (= ["a" "b"] (js->clj (aget tagged "tag"))))
          failed (mcp/api-journal "yesterday" js/undefined)]
    (is (re-find #"YYYY-MM-DD" (aget failed "error")))))
