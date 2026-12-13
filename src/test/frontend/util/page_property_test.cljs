(ns frontend.util.page-property-test
  (:require [cljs.test :refer [are deftest testing]]
            [frontend.util.page-property :as property]))

(deftest test-insert-property
  (testing "add org page property"
    (are [x y] (= x y)
      (property/insert-property :org "" :title "title")
      "#+title: title"

      (property/insert-property :org "hello" :title "title")
      "#+title: title\nhello"

      (property/insert-property :org "#+title: title\nhello" :title "new title")
      "#+title: new title\nhello"

      (property/insert-property :org "#+title: title\nhello" :alias "alias1")
      "#+alias: alias1\n#+title: title\nhello"

      (property/insert-property :org "#+title: title\n#+alias: alias1\nhello" :alias "alias2")
      "#+title: title\n#+alias: alias2\nhello"

      (property/insert-property :org "#+title: title\n#+alias: alias1, alias2\nhello" :alias "alias3")
      "#+title: title\n#+alias: alias3\nhello"))

  (testing "add markdown page property"
    (are [x y] (= x y)
      (property/insert-property :markdown "" :title "title")
      "---\ntitle: title\n---"

      (property/insert-property :markdown "hello" :title "title")
      "---\ntitle: title\n---\nhello"

      (property/insert-property :markdown "---\ntitle: title\n---" :alias "alias1, alias2")
      "---\ntitle: title\nalias: [alias1, alias2]\n---"

      (property/insert-property :markdown "---\ntitle: title\n---" :title nil)
      ""))

  (testing "key:: value lines become frontmatter"
    (are [x y] (= x y)
      (property/insert-property :markdown "title:: title\nhello" :title "new title")
      "---\ntitle: new title\n---\nhello"

      (property/insert-property :markdown "title:: title\ntags:: [[a]], b" :icon "x")
      "---\ntitle: title\ntags: [a, b]\nicon: x\n---")))

(deftest test-insert-properties
  (testing "add org page properties"
    (are [x y] (= x y)

      (property/insert-properties :org "" {:title "title"})
      "#+title: title"

      (property/insert-properties :org "hello" {:title "title"})
      "#+title: title\nhello"

      (property/insert-properties :org "#+title: title\nhello"
                                  {:title "new title"
                                   :alias "alias1"})
      "#+alias: alias1\n#+title: new title\nhello"

      (property/insert-properties :org "#+title: title\n#+alias: alias1\nhello"
                                  {:title "new title"
                                   :alias "alias2"
                                   :aliases "aliases1"})
      "#+aliases: aliases1\n#+title: new title\n#+alias: alias2\nhello"

      (property/insert-properties :org "#+title: title\n#+alias: alias1, alias2\n#+aliases: aliases1\nhello"
                                  {:title "new title"
                                   :alias "alias2"
                                   :aliases "aliases1"})
      "#+title: new title\n#+alias: alias2\n#+aliases: aliases1\nhello"))

  (testing "add markdown page properties"
    (are [x y] (= x y)
      (property/insert-properties :markdown "" {:title "title"})
      "---\ntitle: title\n---"

      (property/insert-properties :markdown "title:: title\nhello"
                                  {:title "new title"
                                   :alias ["alias1"]
                                   :related ["a" "[[b]]"]})
      "---\ntitle: new title\nalias: [alias1]\nrelated: [\"[[a]]\", \"[[b]]\"]\n---\nhello")))

#_(cljs.test/run-tests)
