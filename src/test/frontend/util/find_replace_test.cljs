(ns frontend.util.find-replace-test
  (:require [clojure.test :refer [deftest is are testing]]
            [frontend.util.find-replace :as find-replace]))

(def hidden-keys #{:id :collapsed :custom-id :logseq.order-list-type})

(defn- found
  [content q & {:as opts}]
  (find-replace/find-matches content q (merge {:hidden-keys hidden-keys} opts)))

(defn- replace-all
  [content q replacement & {:as opts}]
  (find-replace/replace-matches content (found content q opts) replacement))

(deftest find-matches
  (are [content q matches] (= matches (vec (found content q)))
    "foo bar Foo" "foo" [[0 3] [8 11]]
    ;; from left to right, without overlap
    "aaaaa" "aa" [[0 2] [2 4]]
    "" "a" []
    "abc" "" []
    "abc" "x" []
    "a  b" "  " [[1 3]]
    ;; CJK, and characters of two code units before the match
    "尋找與取代，再尋找" "尋找" [[0 2] [7 9]]
    "😀 foo" "foo" [[3 6]]
    ;; lower casing İ would shift the offsets
    "İİ foo" "FOO" [[3 6]])
  (testing "match case"
    (is (= [[8 11]] (found "foo bar Foo" "Foo" :match-case? true))))
  (testing "special characters are plain text"
    (are [content q] (= 1 (count (found content q)))
      "a.b axb" "a.b"
      "1 + (2*3)?" "(2*3)?"
      "[x] {y} ^z$ | \\d /e/ -" "[x] {y} ^z$ | \\d /e/ -"))
  (testing "only up to the given end"
    (is (= [[0 1]] (found "a b\na" "a" :end 3)))))

(deftest replace-matches
  (are [content q replacement result] (= result (replace-all content q replacement))
    "foo bar foo" "foo" "x" "x bar x"
    "foo bar foo" "foo" "" " bar "
    ;; not a loop
    "a b a" "a" "aa" "aa b aa"
    "foo" "foo" "$& $1 $$ $` \\1 \\n" "$& $1 $$ $` \\1 \\n"
    "我愛臺北，臺北" "臺北" "台中" "我愛台中，台中")
  (testing "a single match"
    (is (= "foo x foo"
           (find-replace/replace-matches "foo foo foo" [(second (found "foo foo foo" "foo"))] "x")))))

(deftest hidden-metadata-is-protected
  (testing "built-in properties, but not those of the user"
    (is (= "xd\nid:: 63c0a1b2-0000-4000-8000-00000000000a\ncollapsed:: true\nxdea:: xd"
           (replace-all "id\nid:: 63c0a1b2-0000-4000-8000-00000000000a\ncollapsed:: true\nidea:: id" "i" "x")))
    (is (empty? (found "foo\nid:: 63c0a1b2-0000-4000-8000-00000000000a\n  collapsed:: true" "a"))))
  (testing "logbook"
    (is (= "TODO x\n:LOGBOOK:\nCLOCK: [2026-01-01 Thu 10:00:00]\n:END:\nx"
           (replace-all "TODO clock\n:LOGBOOK:\nCLOCK: [2026-01-01 Thu 10:00:00]\n:END:\nclock" "clock" "x"))))
  (testing "the text after a drawer is not part of it"
    (is (= 1 (count (found "a\n:LOGBOOK:\nCLOCK: [2026-01-01 Thu]\n:END:\nend" "end")))))
  (testing "a drawer that isn't closed is text"
    (is (= 1 (count (found ":LOGBOOK:\nfoo" "foo")))))
  (testing "Org properties"
    (is (= "* b\n:PROPERTIES:\n:id: 63c0a1b2-0000-4000-8000-00000000000a\n:key: b\n:END:\nb"
           (replace-all "* a\n:PROPERTIES:\n:id: 63c0a1b2-0000-4000-8000-00000000000a\n:key: a\n:END:\na" "a" "b")))
    (is (empty? (found "x\n:PROPERTIES:\n:id: 1\n:END:" "properties")))
    (is (empty? (found "x\n:PROPERTIES:\n:CUSTOM_ID: 1\n:END:" "custom"))))
  (testing "ids of referenced blocks"
    (is (= "b ((63c0a1b2-0000-4000-8000-00000000000a)) b"
           (replace-all "a ((63c0a1b2-0000-4000-8000-00000000000a)) a" "a" "b")))))

(deftest next-match-index
  (let [matches [{:order 0 :start 5} {:order 2 :start 0} {:order 2 :start 7}]]
    (are [position idx] (= idx (find-replace/next-match-index matches position))
      [0 0] 0
      [0 5] 0
      [0 6] 1
      [1 0] 1
      [2 1] 2
      ;; from the start again
      [2 8] 0)
    (is (nil? (find-replace/next-match-index [] [0 0])))))

(deftest rendered-match
  (let [rendered (fn [content q nth-match text & [format]]
                   (find-replace/rendered-match content (vec (found content q)) nth-match text q false (or format :markdown)))]
    (is (= [4 7] (rendered "foo **foo**" "foo" 1 "foo foo")))
    (testing "the target of a link isn't rendered"
      (is (= [0 3] (rendered "[foo](http://foo.com) foo" "foo" 0 "foo foo")))
      (is (nil? (rendered "[foo](http://foo.com) foo" "foo" 1 "foo foo")))
      (is (= [4 7] (rendered "[foo](http://foo.com) foo" "foo" 2 "foo foo")))
      (is (nil? (rendered "[[http://foo.com][foo]]" "foo" 0 "foo" :org)))
      (is (= [0 3] (rendered "[[http://foo.com][foo]]" "foo" 1 "foo" :org))))
    (testing "nothing is guessed when the numbers differ"
      (is (nil? (rendered "foo $foo$" "foo" 0 "foo"))))))
