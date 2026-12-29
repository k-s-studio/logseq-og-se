(ns frontend.handler.find-in-page
  "The find bar (Electron only). With its replace row collapsed the search is the
  one of Electron, see frontend.handler.search. With the row expanded the bar works
  on the source of the blocks in the main view instead, so that what it finds is
  exactly what it replaces."
  (:require [clojure.set :as set]
            [clojure.string :as string]
            [datascript.core :as d]
            [electron.ipc :as ipc]
            [frontend.db :as db]
            [frontend.db.model :as db-model]
            [frontend.handler.block :as block-handler]
            [frontend.handler.editor :as editor-handler]
            [frontend.handler.search :as search-handler]
            [frontend.state :as state]
            [frontend.util :as util]
            [frontend.util.find-replace :as find-replace]
            [frontend.util.property :as property]
            [goog.dom :as gdom]
            [logseq.graph-parser.util.db :as db-util]
            [promesa.core :as p]))

;;; Scope

(defn scope-root-ids
  "Ids of the pages, or of the block that has been zoomed into, in the main view"
  [db {:keys [route-name page-name journals-length today]}]
  (case route-name
    :page
    (when page-name
      (let [block-id (parse-uuid page-name)
            root (d/entity db (if block-id
                                [:block/uuid block-id]
                                [:block/name (util/page-name-sanity-lc page-name)]))]
        (when (and root (not= "whiteboard" (:block/type root)))
          [(:db/id root)])))

    (:home :all-journals)
    (->> (d/q '[:find ?page ?day
                :in $ ?today
                :where
                [?page :block/journal? true]
                [?page :block/journal-day ?day]
                [(<= ?day ?today)]]
              db today)
         (sort-by second >)
         (map first)
         (take journals-length))

    nil))

(defn scope-blocks
  "The blocks shown for `root-id` in their order, those that aren't rendered yet
  included and the children of collapsed blocks left out. A page has all of its
  blocks, a block itself and its descendants."
  [db root-id]
  (let [block? (nil? (:block/name (d/entity db root-id)))]
    (db-model/get-paginated-blocks-no-cache db root-id
                                            (when block?
                                              {:include-start? true
                                               :scoped-block-id root-id}))))

(defn- hidden-keys
  "Names of the properties that aren't shown on the page"
  []
  (set/union (property/hidden-properties) property/hidden-editable-block-properties))

(defn scope-matches
  "Every match of `q` in the source of the blocks of `root-ids`"
  [db root-ids q {:keys [match-case? title-collapse?]}]
  (let [hidden-keys (hidden-keys)
        blocks (for [root-id root-ids
                     block (scope-blocks db root-id)]
                 [root-id block])]
    (->> blocks
         (map-indexed
          (fn [order [root-id {:block/keys [uuid content collapsed? pre-block?] :as block}]]
            ;; The pre-block has the properties of the page
            (when (and content (not pre-block?))
              (let [title-only? (and title-collapse? collapsed?)
                    matches (find-replace/find-matches
                             content q
                             {:match-case? match-case?
                              :hidden-keys hidden-keys
                              :end (when title-only? (string/index-of content "\n"))})]
                (map-indexed (fn [nth-match [start end]]
                               {:order order
                                :root-id root-id
                                :db/id (:db/id block)
                                :block/uuid uuid
                                :start start
                                :end end
                                :nth nth-match})
                             matches)))))
         (apply concat)
         vec)))

(defn- journal-node
  [idx]
  (aget (js/document.querySelectorAll "#journals > div > .journal-item") idx))

(defn- folded-journal?
  [idx]
  (some-> (journal-node idx)
          (.querySelector ":scope > .journal > .flex-col > .hidden")))

(defn- current-root-ids
  []
  (let [route-name (state/get-current-route)
        root-ids (scope-root-ids (db/get-db)
                                 {:route-name route-name
                                  :page-name (state/get-current-page)
                                  :journals-length (:journals-length @state/state)
                                  :today (db-util/date->int (js/Date.))})]
    (if (= route-name :page)
      root-ids
      (keep-indexed (fn [idx root-id] (when-not (folded-journal? idx) root-id)) root-ids))))

;;; State

(defonce ^:private *matches (atom []))
;; Whether the page or the query has changed since they were found
(defonce ^:private *stale? (atom true))
;; What has been highlighted last: id of a block -> its :node and the :ranges of its matches
(defonce ^:private *rendered (atom {}))
;; The current match has still to be scrolled to
(defonce ^:private *scroll-tries (atom 0))
(defonce ^:private *replacing? (atom false))

(def ^:private all-highlight "find-in-page-match")
(def ^:private current-highlight "find-in-page-current")

(defn- bar
  []
  (:ui/find-in-page @state/state))

(defn- update-bar!
  [m]
  (when (:active? (bar))
    (state/update-state! :ui/find-in-page #(merge % m))))

(defn replace-mode?
  []
  (boolean (and (:active? (bar)) (:replace? (bar)))))

;;; Highlights

(def ^:private blocks-selector
  "CSS selector of the blocks in the main view, not of embeds and references"
  "#main-content-container .page-blocks-inner .ls-block:not([data-embed]):not([data-query]):not([data-transclude])")

(defn block-selector
  [block-uuid]
  (str blocks-selector "[blockid=\"" block-uuid "\"]"))

(def ^:private foreign-text-selector
  "What is rendered in a block without being its own text"
  (string/join "," [".block-ref" ".block-ref-wrap" ".embed-block" ".embed-page" ".custom-query" ".dsl-query"
                    ".katex" ".CodeMirror-gutter-wrapper" ".CodeMirror-measure" ".CodeMirror-gutters"
                    "textarea" "button" "style" "script" "svg"]))

(defn- text-nodes
  [^js node]
  (let [walker (js/document.createTreeWalker
                node
                (bit-or js/NodeFilter.SHOW_TEXT js/NodeFilter.SHOW_ELEMENT)
                #js {:acceptNode (fn [^js n]
                                   (cond
                                     (= (.-nodeType n) js/Node.TEXT_NODE) js/NodeFilter.FILTER_ACCEPT
                                     (.matches n foreign-text-selector) js/NodeFilter.FILTER_REJECT
                                     :else js/NodeFilter.FILTER_SKIP))})]
    (loop [result []]
      (if-let [n (.nextNode walker)]
        (recur (conj result n))
        result))))

(defn- text-ranges
  "DOM ranges for `positions`, ascending [start end] in the text of `nodes`. Goes
  through the nodes once. The nil among the positions stay nil."
  [nodes positions]
  (loop [[^js node & others :as nodes] nodes
         node-start 0
         [[start end :as position] & more :as positions] positions
         ^js range nil
         result []]
    (cond
      (or (nil? node) (empty? positions))
      result

      (nil? position)
      (recur nodes node-start more nil (conj result nil))

      :else
      (let [node-end (+ node-start (count (.-data node)))]
        (cond
          (and (nil? range) (< start node-end))
          (recur nodes node-start positions
                 (doto (js/document.createRange) (.setStart node (- start node-start)))
                 result)

          (and range (<= end node-end))
          (do
            (.setEnd range node (- end node-start))
            (recur nodes node-start more nil (conj result range)))

          :else
          (recur others node-end positions range result))))))

(defn- block-ranges
  "The DOM ranges of `matches`, all those of one block"
  [^js block-node matches]
  (when-let [content-node (.querySelector block-node ".block-content")]
    (let [{:keys [q match-case?]} (bar)
          {:block/keys [content format]} (db/entity (:db/id (first matches)))
          nodes (text-nodes content-node)
          text (string/join (map #(.-data ^js %) nodes))]
      (text-ranges nodes (find-replace/rendered-matches
                          content (mapv (juxt :start :end) matches) text q match-case? format)))))

(defn- scroll-into-view!
  [^js target]
  (when-let [^js container (gdom/getElement "main-content-container")]
    (let [rect (.getBoundingClientRect target)
          container-rect (.getBoundingClientRect container)
          ;; The bar covers the top of the page
          top (+ (.-top container-rect) 100)
          bottom (- (.-bottom container-rect) 30)]
      (when (or (< (.-top rect) top) (> (.-bottom rect) bottom))
        (.scrollBy container #js {:top (- (.-top rect) (/ (+ top bottom) 2))
                                  :behavior "auto"})))))

(defn- load-block!
  "Gets a block rendered that the page hasn't loaded yet"
  [{:keys [root-id] :as match}]
  (let [idx (when-not (= :page (state/get-current-route))
              (.indexOf (to-array (scope-root-ids (db/get-db)
                                                  {:route-name :home
                                                   :journals-length (:journals-length @state/state)
                                                   :today (db-util/date->int (js/Date.))}))
                        root-id))
        ^js journal (when idx (journal-node idx))]
    (if (and journal (not (.querySelector journal ".page-blocks-inner")))
      ;; Journals are rendered when they come into view
      (.scrollIntoView journal #js {:block "center"})
      (block-handler/load-until! root-id (:db/id match)))))

(defn- clear-highlight!
  []
  (reset! *rendered {})
  (doseq [k [all-highlight current-highlight]]
    (.delete js/CSS.highlights k)))

(defn- set-highlight!
  [k priority ranges]
  (let [highlight (js/Highlight.)]
    (set! (.-priority highlight) priority)
    (doseq [range ranges]
      (.add highlight range))
    (.set js/CSS.highlights k highlight)))

(defn- current-match
  []
  (when-let [idx (:current (bar))]
    (nth @*matches idx nil)))

(declare sync-highlight!)

(defn- show-current!
  "Marks the current match, and scrolls to it if that is still to be done"
  []
  (when-let [match (current-match)]
    (let [{:keys [^js node ranges]} (get @*rendered (str (:block/uuid match)))
          range (nth ranges (:nth match) nil)]
      (update-bar! {:highlighted-block (when (and node (not range)) (:block/uuid match))})
      (set-highlight! current-highlight 1 (when range [range]))
      (when (pos? @*scroll-tries)
        (if node
          (do
            (reset! *scroll-tries 0)
            (scroll-into-view! (or range (.querySelector node ".block-main-container") node)))
          (do
            (swap! *scroll-tries dec)
            (load-block! match)
            ;; When loading it changes nothing on the page there is no next run
            (js/setTimeout sync-highlight! 100)))))))

(defn sync-highlight!
  "Highlights the matches in what is rendered now. Runs again whenever the page
  renders, as that replaces the text. Goes through the page once."
  []
  (clear-highlight!)
  (when (and (replace-mode?) (seq @*matches))
    (let [block-matches (group-by (comp str :block/uuid) @*matches)]
      (reset! *rendered
              (into {}
                    (keep (fn [^js node]
                            (let [id (.getAttribute node "blockid")]
                              (when-let [matches (get block-matches id)]
                                [id {:node node :ranges (block-ranges node matches)}]))))
                    (array-seq (js/document.querySelectorAll blocks-selector))))
      (set-highlight! all-highlight 0 (mapcat #(remove nil? (:ranges %)) (vals @*rendered)))
      (show-current!))))

;;; Search

(defn- set-current!
  [idx scroll?]
  (update-bar! {:current idx
                :matches (when (seq (:q (bar)))
                           {:matches (count @*matches)
                            :activeMatchOrdinal (if idx (inc idx) 0)})})
  (when scroll? (reset! *scroll-tries 30)))

(defn refresh!
  "Finds the matches again. The current one stays where it is, or is the next one
  from there or from `position`."
  [& {:keys [scroll? position]}]
  (when (replace-mode?)
    (let [{:keys [q match-case?]} (bar)
          position (or position
                       (when-let [{:keys [order start]} (current-match)] [order start])
                       [0 0])]
      (reset! *matches (if (empty? q)
                         []
                         (scope-matches (db/get-db) (current-root-ids) q
                                        {:match-case? match-case?
                                         :title-collapse? (:outliner/block-title-collapse-enabled? (state/get-config))})))
      (reset! *stale? false)
      (set-current! (find-replace/next-match-index @*matches position) scroll?)
      (sync-highlight!))))

(let [[search stop] (util/cancelable-debounce #(refresh! :scroll? true) 200)]
  (def ^:private debounced-refresh!
    (fn []
      (reset! *stale? true)
      (search)))
  (def ^:private stop-debounced-refresh! stop))

(let [[refresh] (util/cancelable-debounce #(when-not (:composing? (bar)) (refresh!)) 100)]
  (defn- refresh-on-change!
    "The page has changed below the bar. While the query is being composed it waits
  for the end of that."
    []
    (reset! *stale? true)
    (refresh)))

(defn search!
  "Searches a bit after the last call"
  []
  (if (replace-mode?)
    (debounced-refresh!)
    (search-handler/debounced-search)))

(defn stop-search!
  []
  (stop-debounced-refresh!)
  (search-handler/stop-debounced-search!))

(defn go!
  "To the next match or the previous one"
  [backward?]
  (if (replace-mode?)
    (do
      (stop-debounced-refresh!)
      (let [before (current-match)]
        (when @*stale? (refresh! :scroll? true))
        (when-let [idx (:current (bar))]
          ;; The query could have been changed since, its first match is the next one then
          (when (and before (= (select-keys before [:order :start :end])
                               (select-keys (current-match) [:order :start :end])))
            (set-current! (mod ((if backward? dec inc) idx) (count @*matches)) true)
            (show-current!)))))
    (do
      (state/set-state! [:ui/find-in-page :backward?] backward?)
      (search-handler/debounced-search))))

(defn loop!
  [backward?]
  (when (and (:active? (bar)) (not (state/editing?)))
    (go! backward?)))

;;; Replace

(defn- <end-editing!
  "Saves the block that is being edited and waits until its editor is gone: that
  one saves its text once more, which would undo a replace"
  []
  (when-let [id (state/get-edit-input-id)]
    (editor-handler/save-current-block!)
    (state/clear-edit!)
    (p/loop [tries 100]
      (when (and (gdom/getElement id) (pos? tries))
        (p/let [_ (p/delay 10)]
          (p/recur (dec tries)))))))

(defn- save-matches!
  "Replaces `matches` in one step for undo"
  [matches replacement]
  (->> (group-by :db/id matches)
       (keep (fn [[id matches]]
               (let [block (db/pull id)
                     content (:block/content block)
                     content' (find-replace/replace-matches content (map (juxt :start :end) matches) replacement)]
                 (when (not= content content')
                   [block content']))))
       ;; Forced, as it otherwise compares with the text without hidden properties
       (#(editor-handler/save-blocks! % {:force? true :raw-content? true}))))

(defn- <replace!
  [f]
  (when (and (replace-mode?) (not @*replacing?))
    (reset! *replacing? true)
    (stop-debounced-refresh!)
    (-> (p/let [_ (<end-editing!)]
          (when (replace-mode?)
            (let [before (current-match)]
              (refresh!)
              (f before (or (:replacement (bar)) "")))))
        (p/finally #(reset! *replacing? false)))))

(defn replace-current!
  "Replaces the current match and goes to the next one"
  []
  (<replace!
   (fn [before replacement]
     (when-let [{:keys [order start] :as match} (current-match)]
       (if (= (select-keys before [:db/id :start :end])
              (select-keys match [:db/id :start :end]))
         (do
           (save-matches! [match] replacement)
           (refresh! :scroll? true :position [order (+ start (count replacement))]))
         ;; Never replace something that hasn't been shown as the current match
         (do
           (set-current! (:current (bar)) true)
           (show-current!)))))))

(defn replace-all!
  []
  (<replace!
   (fn [_ replacement]
     (when (seq @*matches)
       (save-matches! @*matches replacement)
       (refresh!)))))

;;; Bar

(defn- show-replace!
  []
  (search-handler/stop-debounced-search!)
  (ipc/ipc "clear-find-in-page")
  (update-bar! {:replace? true :matches nil :current nil})
  (p/let [_ (<end-editing!)]
    (refresh! :scroll? true)))

(defn- hide-replace!
  []
  (stop-debounced-refresh!)
  (reset! *matches [])
  (clear-highlight!)
  (update-bar! {:replace? false :matches nil :current nil :highlighted-block nil})
  (search-handler/electron-find-in-page!))

(defn toggle-replace!
  []
  (if (replace-mode?) (hide-replace!) (show-replace!)))

(defn open-replace!
  []
  (when (util/electron?)
    (cond
      (replace-mode?)
      (some-> (gdom/getElement "replace-in-page-input") (.focus))

      (:active? (bar))
      (show-replace!)

      :else
      (do
        (search-handler/open-find-in-page!)
        (show-replace!)))))

(defn close!
  []
  (stop-debounced-refresh!)
  (reset! *matches [])
  (clear-highlight!)
  (search-handler/electron-exit-find-in-page!))

(defn watch-page!
  "Keeps matches and highlight up to date with the page. Returns a function that
  ends it."
  []
  (let [conn (db/get-db false)
        frame (atom nil)
        observer (js/MutationObserver.
                  (fn []
                    (when-not @frame
                      (reset! frame (js/requestAnimationFrame
                                     (fn []
                                       (reset! frame nil)
                                       (sync-highlight!)))))))]
    (when conn (d/listen! conn ::find-in-page (fn [_] (refresh-on-change!))))
    (some->> (gdom/getElement "main-content-container")
             (#(.observe observer % #js {:childList true :subtree true :characterData true})))
    (refresh-on-change!)
    (fn []
      (when conn (d/unlisten! conn ::find-in-page))
      (some-> @frame js/cancelAnimationFrame)
      (.disconnect observer))))
