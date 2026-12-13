(ns ^:no-doc frontend.util.page-property
  "Page properties: frontmatter in Markdown, #+key: lines in Org"
  (:require [clojure.string :as string]
            [frontend.db :as db]
            [frontend.format.block :as block]
            [frontend.modules.outliner.core :as outliner-core]
            [frontend.modules.outliner.file :as outliner-file]
            [frontend.modules.outliner.transaction :as outliner-tx]
            [frontend.state :as state]
            [frontend.util :as util]
            [logseq.db.schema :as db-schema]
            [logseq.graph-parser.frontmatter :as frontmatter]
            [logseq.graph-parser.property :as gp-property]
            [logseq.graph-parser.util.page-ref :as page-ref]))

(defn- insert-org-property
  [content key value]
  (let [key-part (str "#+" (string/lower-case (name key)) ": ")
        new-property-line (str key-part value)
        lines (string/split-lines content)
        key-exists? (atom false)
        lines (doall
               (map (fn [line]
                      (if (and (string/starts-with?
                                (string/lower-case line)
                                (string/lower-case key-part))
                               (not @key-exists?)) ; only replace the first match
                        (do
                          (reset! key-exists? true)
                          new-property-line)
                        line)) lines))
        lines (if (= lines [""]) nil lines)
        lines (if @key-exists? lines (cons new-property-line lines))]
    (string/join "\n" lines)))

(defn insert-property
  "`content` of a page's first block with the property set. In Markdown, a
  blank value removes it, and key:: value lines the content starts with are
  turned into frontmatter."
  [format content key value]
  (when (and (string? content) (not (string/blank? (name key))))
    (if (= format :org)
      (insert-org-property content key value)
      (-> (frontmatter/from-properties content)
          (frontmatter/set-property (string/lower-case (name key)) value)))))

(defn insert-properties
  [format content kvs]
  (reduce
   (fn [content [k v]]
     (let [k (if (string? k)
               (keyword (-> (string/lower-case k)
                            (string/replace " " "-")))
               k)
           v (cond
               (not (coll? v)) v
               (= format :org) (some->> (seq v) (distinct) (string/join ", "))
               (contains? gp-property/editable-linkable-built-in-properties k) v
               ;; a collection is a list of pages
               :else (map #(if (page-ref/page-ref? (str %)) % (page-ref/->page-ref (str %))) (distinct v)))]
       (insert-property format content k v)))
   content kvs))

(defn get-property
  "Value of a page property as a string, or as page names for tags and alias"
  [page-name key]
  (when-let [page (db/entity [:block/name (util/page-name-sanity-lc page-name)])]
    (when-let [{:block/keys [format content properties]}
               (db/get-pre-block (state/get-current-repo) (:db/id page))]
      (if (= format :org)
        (let [value (get properties (keyword key))]
          (if (contains? gp-property/editable-linkable-built-in-properties (keyword key))
            (cond (coll? value) (vec value)
                  (some? value) [(str value)])
            (some-> value str)))
        (frontmatter/get-property content key)))))

(defn- with-content
  "`block` with its properties read again from new content"
  [block content]
  (-> (apply dissoc block db-schema/retract-attributes)
      (assoc :block/content content)
      (block/parse-block)))

(defn with-properties
  "The Markdown page properties block `pre-block` with `properties` set on it,
  nil values being removed"
  [pre-block properties]
  (with-content pre-block (insert-properties :markdown (:block/content pre-block) properties)))

(defn- add-org-property!
  [page pre-block key value]
  (let [page-id {:db/id (:db/id page)}]
    (if pre-block
      (let [new-properties (assoc (:block/properties pre-block) key value)]
        (db/transact! [(assoc page-id :block/properties new-properties)
                       {:db/id (:db/id pre-block)
                        :block/properties new-properties
                        :block/content (insert-property :org (:block/content pre-block) key value)
                        :block/page page-id}]))
      (outliner-tx/transact!
       {:outliner-op :insert-blocks
        :additional-tx [(assoc page-id :block/properties {key value})]}
       (outliner-core/insert-blocks! {:block/uuid (db/new-block-id)
                                      :block/left page-id
                                      :block/parent page-id
                                      :block/page page-id
                                      :block/content (str "#+" (string/upper-case (name key)) ": " value)
                                      :block/format :org
                                      :block/properties {key value}
                                      :block/pre-block? true}
                                     page
                                     {:sibling? false})))))

(defn- add-markdown-property!
  [page pre-block key value]
  (let [page-id {:db/id (:db/id page)}
        content (insert-property :markdown (or (:block/content pre-block) "") key value)]
    (cond
      (and pre-block (string/blank? content))
      (outliner-tx/transact!
       {:outliner-op :delete-blocks}
       (outliner-core/delete-blocks! [pre-block] {:children? false}))

      pre-block
      (outliner-tx/transact!
       {:outliner-op :save-block}
       (outliner-core/save-block! (with-content pre-block content)))

      (not (string/blank? content))
      (let [block (with-content {:block/uuid (db/new-block-id)
                                 :block/left page-id
                                 :block/parent page-id
                                 :block/page page-id
                                 :block/format :markdown}
                    content)
            {:keys [tags alias] :as properties} (:block/properties block)
            ->pages (fn [names]
                      (map #(hash-map :block/name (util/page-name-sanity-lc %)
                                      :block/original-name %)
                           names))]
        (outliner-tx/transact!
         {:outliner-op :insert-blocks
          :additional-tx [(cond-> (assoc page-id
                                         :block/properties properties
                                         :block/properties-text-values (:block/properties-text-values block))
                            (coll? tags) (assoc :block/tags (->pages tags))
                            (coll? alias) (assoc :block/alias (->pages alias)))]}
         (outliner-core/insert-blocks! block page {:sibling? false}))))))

(defn add-property!
  "Sanitized page-name, unsanitized key / value"
  [page-name key value]
  (when-let [page (db/pull [:block/name (util/page-name-sanity-lc page-name)])]
    (let [key (keyword key)
          pre-block (db/get-pre-block (state/get-current-repo) (:db/id page))
          format (or (:block/format pre-block) (:block/format page) (state/get-preferred-format))
          value (cond
                  (and (= :filters key) (some? value)) (pr-str value)
                  (and (= :org format) (coll? value)) (string/join ", " value)
                  :else value)]
      (if (= format :org)
        (add-org-property! page pre-block key value)
        (add-markdown-property! page pre-block key value))
      (outliner-file/sync-to-file {:db/id (:db/id page)}))))
