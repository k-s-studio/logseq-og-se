(ns logseq.api.mcp
  "Renderer side of the MCP tools in electron.mcp-server: graph info, tag and
  journal reads that follow # links, and writes that go through the editor and
  file handlers."
  (:require [cljs-bean.core :as bean]
            [clojure.set :as set]
            [clojure.string :as string]
            [datascript.core :as d]
            [electron.ipc :as ipc]
            [frontend.config :as config]
            [frontend.date :as date]
            [frontend.db :as db]
            [frontend.db.conn :as conn]
            [frontend.db.model :as db-model]
            [frontend.fs :as fs]
            [frontend.handler.editor :as editor-handler]
            [frontend.handler.file :as file-handler]
            [frontend.handler.page :as page-handler]
            [frontend.modules.file.core :as file-core]
            [frontend.modules.outliner.tree :as outliner-tree]
            [frontend.state :as state]
            [frontend.util :as util]
            [frontend.util.fs :as fs-util]
            [logseq.common.path :as path]
            [logseq.graph-parser.block :as gp-block]
            [logseq.graph-parser.frontmatter :as frontmatter]
            [logseq.graph-parser.mldoc :as gp-mldoc]
            [logseq.graph-parser.text :as text]
            [logseq.graph-parser.util :as gp-util]
            [promesa.core :as p]))

(def max-depth
  "Deepest # link expansion a caller can ask for"
  5)

(def default-max-chars
  "Default budget for the page contents of one read"
  30000)

(defn- fail!
  [message]
  (throw (js/Error. message)))

(defn- current-repo!
  []
  (let [repo (state/get-current-repo)]
    (when (or (nil? repo) (= repo config/local-repo))
      (fail! "No graph is open. Open a local graph in Logseq first."))
    repo))

(defn- clean-page-name
  "Accepts `name`, `#name`, `[[name]]` and `#[[name]]`"
  [s]
  (let [cleaned (when (string? s)
                  (-> (string/trim s)
                      (string/replace #"^#+" "")
                      (text/page-ref-un-brackets!)
                      (gp-util/remove-boundary-slashes)
                      (string/trim)))]
    (when (string/blank? cleaned)
      (fail! "A page name is required."))
    cleaned))

(def ^:private git-ref-namespace
  "Must match electron.git/ref-namespace"
  "refs/logseq-og-se/")

(defn- <git-binding
  "{:repo :ref} of the git repo the graph is bound to, or nil"
  [repo]
  (when (util/electron?)
    (p/let [^js result (ipc/ipc :gitBinding repo)
            ref (some-> result (aget "ref"))]
      (when ref
        {:repo (some-> (aget result "repo-path") (string/replace "\\" "/"))
         :ref (str git-ref-namespace ref)}))))

(defn <graph-info
  "Where the open graph lives, for callers that edit its files directly"
  []
  (p/let [repo (current-repo!)
          format (state/get-preferred-format)
          git (<git-binding repo)]
    {:path (config/get-repo-dir repo)
     :pagesDirectory (config/get-pages-directory)
     :journalsDirectory (config/get-journals-directory)
     :preferredFormat (name format)
     :todayJournal (date/today)
     :todayJournalFile (path/path-join (config/get-journals-directory)
                                       (str (date/journal-title->default (date/today))
                                            "." (config/get-file-extension format)))
     :git git}))

;; Reads
;; =====

(defn- blank-content?
  "True when a file holds nothing but empty bullets"
  [content]
  (string/blank? (string/replace (str content) #"(?m)^[ \t]*[-*]+[ \t]*\r?$" "")))

(defn- has-content?
  [page]
  (not (blank-content? (:file/content (:block/file page)))))

(def ^:private property-line
  "A `key:: value` line, also as the first line of a bullet"
  #"^[ \t]*(?:[-*][ \t]+)?[^\s:#\[\]`][^\s:]*::(?:[ \t]|$)")

(defn strip-properties
  "`content` without its frontmatter, and without its page and block property
  lines outside code fences"
  [content]
  (->> (string/split-lines (frontmatter/strip content))
       (reduce (fn [{:keys [fence?] :as acc} line]
                 (let [fence-line? (re-find #"^[ \t]*(?:[-*][ \t]+)?```" line)]
                   (cond-> acc
                     fence-line? (update :fence? not)
                     (or fence? fence-line? (not (re-find property-line line)))
                     (update :lines conj line))))
               {:fence? false :lines []})
       :lines
       (string/join "\n")
       ;; page properties leave the blank line that separated them behind
       (#(string/replace % #"^(?:[ \t]*\n)+" ""))))

;; Hidden tags
;; -----------
;; Pages whose frontmatter tags, and blocks whose tags:: property, name a hidden
;; tag are left out of what the read tools return. Only those count, not #tag or
;; [[tag]].

(def default-hidden-tags
  "Hidden tags while the graph's config.edn sets no :mcp/hidden-tags"
  ["whisper"])

(defn hidden-tags
  "The hidden tags configured for `repo`"
  [repo]
  (let [tags (:mcp/hidden-tags (state/get-config repo))]
    (if (sequential? tags) (vec tags) default-hidden-tags)))

(defn- tag->name
  "Page name of a tag as written in config.edn or a tags:: value"
  [tag]
  (let [name (some-> tag str string/trim (string/replace #"^#+" "") (text/page-ref-un-brackets!) (string/trim))]
    (when-not (string/blank? name)
      (util/page-name-sanity-lc name))))

(defn- hidden-names
  "Names of the hidden tags and of their aliases"
  [repo]
  (->> (hidden-tags repo)
       (keep tag->name)
       (mapcat (fn [name]
                 (cons name (keep #(:block/name (db/entity repo %))
                                  (db-model/page-alias-set repo name)))))
       (set)))

(defn- page-hidden?
  "Whether the frontmatter tags of `page` name a hidden tag"
  [names page]
  (boolean (some #(contains? names (:block/name %)) (:block/tags page))))

(defn- block-hidden?
  "Whether the block property tags:: of `block` names a hidden tag"
  [names block]
  (let [tags (get-in block [:block/properties :tags])
        tags (if (string? tags) (string/split tags #",") tags)]
    (boolean (some #(contains? names (tag->name %)) tags))))

(defn- prune
  "`tree` without hidden blocks, a hidden block taking its children along"
  [names tree]
  (->> tree
       (remove #(block-hidden? names %))
       (mapv #(update % :block/children (partial prune names)))))

(defn- count-blocks
  [tree]
  (reduce + (count tree) (map (comp count-blocks :block/children) tree)))

(defn- visible-content
  "{:raw :hidden-blocks}: the file content of `page`, or when some of its
  blocks are hidden, the page written out again from the db without them"
  [repo names page]
  (let [raw (or (:file/content (:block/file page)) "")
        blocks (db-model/get-page-blocks-no-cache repo (:block/name page))]
    (if-not (some #(block-hidden? names %) blocks)
      {:raw raw :hidden-blocks 0}
      (let [tree (outliner-tree/blocks->vec-tree repo blocks (:block/name page))
            visible (prune names tree)]
        {:raw (file-core/tree->file-content visible {:init-level file-core/init-level})
         :hidden-blocks (- (count-blocks tree) (count-blocks visible))}))))

(defn- page->result
  "A read page, nil when it is hidden. :file and :raw, the content the read
  returns before its properties are stripped, are for the walk only."
  [repo names depth page-id]
  (let [page (db/entity repo page-id)]
    (when-not (page-hidden? names page)
      (let [{:keys [raw hidden-blocks]} (visible-content repo names page)]
        (cond-> {:name (or (:block/original-name page) (:block/name page))
                 :depth depth
                 :file (:file/path (:block/file page))
                 :raw raw
                 :content (strip-properties raw)}
          (pos? hidden-blocks) (assoc :hiddenBlocks hidden-blocks))))))

(defn- hashtag-names
  "Names of the pages that `content` links to with #. [[Page refs]] don't count."
  [content format]
  (->> (gp-mldoc/->edn content (gp-mldoc/default-config format))
       (tree-seq coll? seq)
       ;; a property called Tag has the same head but a string as second item
       (filter #(and (vector? %) (= "Tag" (first %)) (sequential? (second %))))
       (keep gp-block/get-tag)
       (map text/page-ref-un-brackets!)
       (distinct)))

(defn- linked-page-id
  "Id of the page that `#page-name` leads to, if it has a non-blank file"
  [repo page-name]
  (let [page-name' (util/page-name-sanity-lc (db-model/get-redirect-page-name page-name))
        page (db/entity repo [:block/name page-name'])]
    (when (has-content? page)
      (:db/id page))))

(defn- linked-page-ids
  [repo {:keys [raw file]}]
  (when file
    (->> (hashtag-names raw (gp-util/get-format file))
         (keep #(linked-page-id repo %)))))

(defn- expand
  "Walks breadth first from `seed-ids`, following # links for `depth` levels.
  A page appears once, at the shallowest level that reaches it. Hidden pages
  and links in hidden blocks are not followed."
  [repo names seed-ids depth]
  (loop [level (vec (distinct seed-ids))
         current 0
         seen (set seed-ids)
         pages []]
    (if (empty? level)
      pages
      (let [found (into [] (keep #(page->result repo names current %)) level)
            next-level (if (< current depth)
                         (->> found
                              (mapcat #(linked-page-ids repo %))
                              (remove seen)
                              (distinct)
                              (vec))
                         [])]
        (recur next-level (inc current) (into seen next-level) (into pages found))))))

(defn- within-budget
  "Splits `pages` into those whose content fits in `max-chars` and the rest,
  which are listed without content. The first page is always kept."
  [pages max-chars]
  (loop [[page & more :as remaining] pages
         used 0
         kept []
         omitted []]
    (if (empty? remaining)
      {:pages kept :omitted omitted}
      (let [used' (+ used (count (:content page)))]
        (if (or (empty? kept) (<= used' max-chars))
          (recur more used' (conj kept page) omitted)
          (recur more used kept (conj omitted (dissoc page :content))))))))

(defn- read-pages
  [repo names seed-ids {:keys [depth maxChars]}]
  (-> (within-budget (expand repo names seed-ids (if (number? depth)
                                             (-> depth (max 0) (min max-depth))
                                             0))
                     (if (and (number? maxChars) (pos? maxChars))
                       maxChars
                       default-max-chars))
      (update :pages (partial mapv #(select-keys % [:name :content :hiddenBlocks])))
      (update :omitted (partial mapv #(select-keys % [:name])))))

(defn- pages-with-tag
  "Set of [name id] of the pages whose frontmatter tags name `tag-name` or one of
  its aliases"
  [repo tag-name]
  (if-let [tag-ids (seq (db-model/page-alias-set repo tag-name))]
    (set (d/q '[:find ?name ?page
                :in $ [?tag ...]
                :where
                [?page :block/tags ?tag]
                [?page :block/name ?name]]
              (conn/get-db repo)
              tag-ids))
    #{}))

(defn tagged-content
  "Pages whose frontmatter tags name `tag` or one of its aliases. With several
  tags in `tag`, the pages that have all of them."
  [tag opts]
  (let [repo (current-repo!)
        ->tag-name #(util/page-name-sanity-lc (clean-page-name %))
        tag-name (if (sequential? tag) (mapv ->tag-name tag) (->tag-name tag))
        tag-names (if (sequential? tag) tag-name [tag-name])
        _ (when (empty? tag-names) (fail! "At least one tag is required."))
        seed-ids (->> (map #(pages-with-tag repo %) tag-names)
                      (apply set/intersection)
                      (sort-by first)
                      (map second))]
    (assoc (read-pages repo (hidden-names repo) seed-ids opts) :tag tag-name)))

(defn- date->journal-day
  [s]
  (if-let [[_ y m d] (and (string? s) (re-matches #"(\d{4})-(\d{2})-(\d{2})" s))]
    (js/parseInt (str y m d) 10)
    (fail! "date must look like YYYY-MM-DD.")))

(defn journal
  "The journal page of `date-string` (YYYY-MM-DD). :hidden tells a hidden
  journal from a missing one."
  [date-string opts]
  (let [repo (current-repo!)
        names (hidden-names repo)
        day (date->journal-day date-string)
        ;; blocks carry :block/journal-day too, only pages have :block/name
        seed-ids (->> (d/q '[:find [?page ...]
                             :in $ ?day
                             :where
                             [?page :block/journal-day ?day]
                             [?page :block/name]]
                           (conn/get-db repo)
                           day)
                      (filter #(has-content? (db/entity repo %))))
        hidden? (some #(page-hidden? names (db/entity repo %)) seed-ids)]
    (cond-> (assoc (read-pages repo names seed-ids opts) :date date-string)
      hidden? (assoc :hidden true))))

(defn- original-names
  [pages]
  (->> pages
       (map #(or (:block/original-name %) (:block/name %)))
       (sort)
       (vec)))

(defn- updated-ms
  "Latest of the file's modified time, which Logseq records on its own writes
  and when the watcher sees an edit on disk, and the page's updated-at, which
  only edits in Logseq move"
  [page]
  (let [times (->> [(some-> (:file/last-modified-at (:block/file page)) (js/Date.) (.getTime))
                    (:block/updated-at page)]
                   (filter #(and (number? %) (not (js/isNaN %)))))]
    (when (seq times)
      (apply max times))))

(defn page-list
  "Pages that have a file, most recently updated first. `query` keeps those
  whose name or an alias contains it, ignoring case."
  [{:keys [query includeJournals]}]
  (let [repo (current-repo!)
        needle (when (and (string? query) (not (string/blank? query)))
                 (util/page-name-sanity-lc (string/trim query)))
        match? (fn [page]
                 (or (nil? needle)
                     (some #(string/includes? (:block/name %) needle)
                           (cons page (:block/alias page)))))]
    {:pages (->> (d/q '[:find [?page ...]
                        :where
                        [?page :block/name]
                        [?page :block/file]]
                      (conn/get-db repo))
                 (map #(db/entity repo %))
                 (filter #(or includeJournals (not (:block/journal? %))))
                 (filter match?)
                 (map #(vector % (updated-ms %)))
                 (sort-by (fn [[page ms]] [(- (or ms 0)) (:block/name page)]))
                 (mapv (fn [[page ms]]
                         (cond-> {:name (or (:block/original-name page) (:block/name page))
                                  :file (:file/path (:block/file page))
                                  :tags (original-names (:block/tags page))
                                  :aliases (original-names (:block/alias page))}
                           ms (assoc :updatedAt (.toISOString (js/Date. ms)))))))}))

;; Writes
;; ======

(defn- single-block?
  "False when `content` would be parsed into more than one block"
  [content format]
  (->> (gp-mldoc/->edn (str (config/get-block-pattern format) " " content)
                       (gp-mldoc/default-config format))
       (filter (fn [[node]] (= "Heading" (first node))))
       (count)
       (= 1)))

(defn- check-block
  "Validates one {:content :children} node and its descendants"
  [format {:keys [content children] :as block}]
  (when-not (and (map? block) (string? content) (not (string/blank? content)))
    (fail! "Every block needs a non-blank content string."))
  (when-not (single-block? content format)
    (fail! (str "Block content must stay a single block, without bullet or heading lines inside. "
                "Put nested items in children: " (pr-str content))))
  (when-not (or (nil? children) (sequential? children))
    (fail! "children must be an array of blocks."))
  {:content content
   :children (mapv #(check-block format %) children)})

(defn- last-top-block
  [page]
  (some-> (:block/_parent page)
          (db-model/sort-by-left page)
          (last)))

(defn append-to-today
  "Appends the block trees in `blocks` to the end of today's journal"
  [blocks]
  (let [repo (current-repo!)
        title (date/today)
        page-name (util/page-name-sanity-lc title)
        get-page #(db/entity repo [:block/name page-name])
        format (or (:block/format (get-page)) (state/get-preferred-format))
        _ (when-not (and (sequential? blocks) (seq blocks))
            (fail! "blocks must be a non-empty array."))
        ;; check everything before the first write
        tree (mapv #(check-block format %) blocks)]
    (when-not (get-page)
      (page-handler/create! title {:redirect? false
                                   :split-namespace? false
                                   :create-first-block? false
                                   :journal? true}))
    (when-not (last-top-block (get-page))
      (editor-handler/api-insert-new-block! "" {:page page-name :edit-block? false}))
    (let [target (last-top-block (get-page))
          ;; Replacing the empty last block would also overwrite whatever the
          ;; editor holds, so only do it while nothing is being edited
          replace? (and (string/blank? (:block/content target))
                        (empty? (:block/_parent target))
                        (not (state/editing?)))]
      (editor-handler/insert-block-tree tree format
                                        {:target-block (db/pull (:db/id target))
                                         :sibling? true
                                         :skip-empty-target? (not replace?)
                                         :edit-last-block? false})
      {:page title})))

(defn- sets-title?
  [content]
  (boolean
   (or (re-find #"(?im)^(?:-[ \t]+)?title::" content)
       (some (fn [[k _]] (= "title" (string/lower-case k))) (frontmatter/properties content)))))

(defn check-new-page
  "Validates a new page against the db and returns its cleaned up title"
  [title content]
  (let [repo (current-repo!)
        title' (clean-page-name title)
        page-name (util/page-name-sanity-lc title')
        page (db/entity repo [:block/name page-name])]
    (when-not (and (string? content) (not (string/blank? content)))
      (fail! "content must be a non-blank Markdown string."))
    (when (sets-title? content)
      (fail! "Remove the title property from content, the page is named by the title argument."))
    (when (date/valid-journal-title? title')
      (fail! "That title is a journal date. Use appendToTodayJournal, or edit the journal file."))
    (when (or (:block/file page)
              (and page (not (db-model/page-empty? repo (:db/id page)))))
      (fail! (str "Page already exists: " title')))
    (when-let [source (db-model/get-alias-source-page repo page-name)]
      (fail! (str title' " is an alias of the page " (:block/original-name source))))
    title'))

(defn <create-page
  "Writes a new Markdown page file and loads it into the db"
  [title content]
  (p/let [title' (check-new-page title content)
          repo (current-repo!)
          repo-dir (config/get-repo-dir repo)
          rpath (path/path-join (config/get-pages-directory)
                                (str (fs-util/file-name-sanity title') ".md"))
          exists? (fs/file-exists? repo-dir rpath)
          _ (when exists?
              (fail! (str "File already exists: " rpath)))
          _ (fs/write-plain-text-file! repo repo-dir rpath content {:skip-compare? true})
          ;; write-plain-text-file! only logs its errors
          written? (fs/file-exists? repo-dir rpath)
          _ (when-not written?
              (fail! (str "Failed to write " rpath)))]
    (file-handler/alter-file repo rpath content {:from-disk? true
                                                 :re-render-root? true})
    {:page title'
     :path (path/path-join repo-dir rpath)}))

;; API
;; ===

(defn- respond
  "Runs `f` and resolves to its result as JS. Failures resolve to {error}, as an
  Error object would not survive the trip to the main process."
  [f]
  (-> (js/Promise. (fn [resolve _reject] (resolve (f))))
      (p/then bean/->js)
      (p/catch (fn [e]
                 (js/console.error e)
                 #js {:error (or (ex-message e) (str e))}))))

(defn- ->clj
  [x]
  (js->clj x :keywordize-keys true))

(defn api-graph-info
  []
  (respond <graph-info))

(defn api-tagged-content
  [tag opts]
  (respond #(tagged-content (->clj tag) (->clj opts))))

(defn api-page-list
  [opts]
  (respond #(page-list (->clj opts))))

(defn api-journal
  [date-string opts]
  (respond #(journal date-string (->clj opts))))

(defn api-append-to-today
  [blocks]
  (respond #(append-to-today (->clj blocks))))

(defn api-create-page
  [title content]
  (respond #(<create-page title content)))
