(ns logseq.graph-parser.frontmatter-test
  (:require [cljs.test :refer [deftest is are testing]]
            [logseq.graph-parser.frontmatter :as frontmatter]))

(deftest split-and-strip
  (are [content body] (= body (frontmatter/strip content))
    "---\ntags: a\n---\n- x" "- x"
    "---\r\ntags: a\r\n---\r\n- x" "- x"
    "---\n---\n- x" "- x"
    "---\ntags: a\n---" ""
    ;; no frontmatter
    "---\n- x" "---\n- x"
    "- x\n---\ntags: a\n---" "- x\n---\ntags: a\n---"
    "----\ntags: a\n----" "----\ntags: a\n----"))

(deftest properties
  (are [yaml result] (= result (frontmatter/properties (str "---\n" yaml "\n---\n- x")))
    "tags: a, b" [["tags" "a, b"]]
    "tags: [a, \"b c\", 'd']" [["tags" "a, b c, d"]]
    "tags: [a,\n  b]\nx: y" [["tags" "a, b"] ["x" "y"]]
    "tags:\n  - a\n  - b\nauthor: me" [["tags" "a, b"] ["author" "me"]]
    "author: me\ntags:\n- a\n- \"b: c\"" [["author" "me"] ["tags" "a, b: c"]]
    "tags: [[a]], #b" [["tags" "[[a]], #b"]]
    "tags: [\"a, b\"]" [["tags" "[[a, b]]"]]
    "title: \"Foo: \\\"bar\\\"\"" [["title" "Foo: \"bar\""]]
    "source: https://x.com/a" [["source" "https://x.com/a"]]
    "tags:" []
    "\"#x\": 1\n'y': 2" [["#x" "1"] ["y" "2"]]
    "nested:\n  a: 1\ntext: |\n  foo\n  bar\ntags: a" [["tags" "a"]]
    "" [])
  (is (nil? (frontmatter/properties "tags:: a"))))

(deftest set-property
  (testing "creates, changes and removes"
    (are [content k v result] (= result (frontmatter/set-property content k v))
      "" :tags ["a" "b c"] "---\ntags: [a, b c]\n---"
      "- x" :tags "a, #b, [[c, d]]" "---\ntags: [a, b, \"c, d\"]\n---\n- x"
      "---\ntags:\n  - a\nx: 1\n---\n- x" :tags ["b"] "---\ntags: [b]\nx: 1\n---\n- x"
      "---\nTags: a\n---" :tags ["b"] "---\nTags: [b]\n---"
      "---\ntags: a\n---" :title "Foo: bar" "---\ntags: a\ntitle: \"Foo: bar\"\n---"
      "---\ntags: a\nx: 1\n---\n" :tags nil "---\nx: 1\n---"
      "---\ntags: a\n---\n\n- x" :tags [] "- x"
      "---\ntags: a\n---\n" :other nil "---\ntags: a\n---\n"
      "---\n\"#x\": 1\n---" "#x" "2" "---\n\"#x\": 2\n---"
      "---\r\na: 1\r\n---\r\n" :b "2" "---\r\na: 1\r\nb: 2\r\n---"))
  (testing "leaves what it doesn't understand alone"
    (is (= "---\n# note\nnested:\n  a: 1\nx: 2\n---"
           (frontmatter/set-property "---\n# note\nnested:\n  a: 1\nx: 1\n---" :x "2"))))
  (testing "written values are read back"
    (doseq [v ["{\"a\" true}" "[x](../a.pdf)" "a: b" "#b" "- a" "\"quoted\"" "中文，標點" "it's"]]
      (is (= [["k" v]] (frontmatter/properties (frontmatter/set-property "" :k v)))))))

(deftest from-properties
  (are [content result] (= result (frontmatter/from-properties content))
    "title:: T\ntags:: [[a]], b\ntext" "---\ntitle: T\ntags: [a, b]\n---\ntext"
    "\n\n  tags:: a\n\n- x\n" "---\ntags: [a]\n---\n\n- x\n"
    "a:: 1\r\nb:: 2\r\n- x\r\n- y" "---\r\na: 1\r\nb: 2\r\n---\r\n- x\r\n- y"
    ;; nothing is lost
    "#x:: 1\n[[y]]:: 2\ntags:: a" "---\n\"#x\": 1\n\"[[y]]\": 2\ntags: [a]\n---"
    "author::\ntags:: \nx:: 1" "---\nauthor:\ntags:\nx: 1\n---"
    "tags:: a\nx:: 1\ntags:: b" "---\ntags: [a, b]\nx: 1\n---")
  (testing "leaves anything else alone"
    (are [content] (= content (frontmatter/from-properties content))
      "text\na:: b\n"
      "- a:: b\n"
      "a::b\n"
      "std::vector\n"
      "---\na: 1\n---\nb:: 2\n"
      "\n\n- x\n"
      "")))

(deftest get-property
  (is (= ["a" "b"] (frontmatter/get-property "---\ntags: [a, b]\n---" :tags)))
  (is (= ["a" "b"] (frontmatter/get-property "tags:: #a, [[b]]" :tags)))
  (is (= "1" (frontmatter/get-property "---\nx: 1\n---" :x)))
  (is (nil? (frontmatter/get-property "---\nx: 1\n---" :y))))

(deftest rename-tag
  (is (= "---\ntags: [New, b]\n---" (frontmatter/rename-tag "---\ntags: [old, b]\n---" "Old" "New")))
  (is (= "---\ntags: a, b\n---" (frontmatter/rename-tag "---\ntags: a, b\n---" "old" "new")))
  (is (= "- old" (frontmatter/rename-tag "- old" "old" "new"))))
