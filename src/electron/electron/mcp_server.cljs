(ns electron.mcp-server
  "MCP routes of the local API server. Each tool forwards to one renderer API
  method, implemented in logseq.api.mcp. Session handling follows upstream
  logseq/logseq 2.0.2."
  (:require ["@modelcontextprotocol/sdk/server/mcp.js" :refer [McpServer]]
            ["@modelcontextprotocol/sdk/server/streamableHttp.js" :refer [StreamableHTTPServerTransport]]
            ["@modelcontextprotocol/sdk/types.js" :refer [isInitializeRequest]]
            ["zod/v3" :as z] ;; zod 4 schemas don't work with the MCP SDK
            [electron.mcp-transport :as mcp-transport]
            [promesa.core :as p]))

;; Tools
;; =====

(defn- depth-schema []
  (-> (z/number)
      (.int)
      (.min 0)
      (.max 5)
      (.optional)
      (.describe "How many levels of #links to follow from the starting pages. Defaults to 0, only the starting pages. [[Page]] links are not followed.")))

(defn- max-chars-schema []
  (-> (z/number)
      (.int)
      (.positive)
      (.optional)
      (.describe "Budget for the total length of page contents, 30000 by default. A page that doesn't fit in what is left is listed under omitted by name only, and later, shorter pages may still fit.")))

(defn- block-schema
  "Schema of one block with `levels` levels of children below it. Spelled out
  instead of recursive so that the JSON schema needs no $ref. Strict, so that
  children nested too deep are an error and not silently dropped."
  [levels]
  (-> (z/object
       (cond-> #js {:content (-> (z/string)
                                 (.describe "Text of one block in Logseq Markdown, without the leading bullet"))}
         (pos? levels)
         (doto (aset "children" (-> (z/array (block-schema (dec levels)))
                                    (.optional)
                                    (.describe "Blocks nested under this one"))))))
      (.strict)))

(defn- read-options
  "The options argument shared by the reading renderer methods"
  [args]
  #js {:depth (aget args "depth")
       :maxChars (aget args "maxChars")})

(def ^:private hidden-note
  (str "Pages and blocks tagged with a hidden tag (set in Logseq) are left out: a hidden page is not returned, "
       "and a page missing some blocks says how many in hiddenBlocks. "
       "Content is never the file: to change a page, read its file and edit that."))

(def ^:private api-tools
  [{:name "getGraphInfo"
    :method "mcp_graph_info"
    :args (fn [_] #js [])
    :config #js {:title "Get Graph Info"
                 :description (str "Where the graph open in Logseq lives: its directory (path), pages and journals folders, preferred format, "
                                   "today's journal title and its file relative to path, and the git repo and ref it is bound to (git, null when unbound). "
                                   "To edit a page, join path with the page's file from getPageList and edit that file; read it first, as the read tools strip properties. "
                                   "File names (default triple-lowbar format): the page name with / written as ___, the characters :*?\"<>|#\\ percent-encoded, "
                                   "a leading . as %2E, plus .md or .org; journals are named by date like todayJournalFile. Prefer getPageList over deriving a name. "
                                   "Logseq commits the graph to git.ref on its own and never to the repo's branches: don't commit graph files with ordinary git commands.")}}
   {:name "getTaggedContent"
    :method "mcp_tagged_content"
    :args (fn [args] #js [(aget args "tag") (read-options args)])
    :config #js {:title "Get Tagged Content"
                 :description (str "Name and content of all pages whose frontmatter tags contain a tag (or an alias of it), or all of several tags. "
                                   "Inline #mentions don't make a page match. "
                                   "With depth, also returns the non-blank pages they link to with #, whatever their tags. "
                                   "Content is for reading: the frontmatter and block properties (key:: value lines) are removed, so it can differ from the file. "
                                   hidden-note)
                 :inputSchema #js {:tag (-> (z/union #js [(z/string) (-> (z/array (z/string)) (.min 1))])
                                             (.describe "Tag name, with or without #. An array of names returns only the pages that have all of these tags. For pages with any of several tags, call once per tag."))
                                   :depth (depth-schema)
                                   :maxChars (max-chars-schema)}}}
   {:name "getPageList"
    :method "mcp_page_list"
    :args (fn [args] #js [#js {:query (aget args "query")
                               :includeJournals (aget args "includeJournals")}])
    :config #js {:title "Get Page List"
                 :description (str "Pages that have a file, most recently updated first, with name, file (relative to getGraphInfo's path), "
                                   "tags, aliases and updatedAt. Pages only referenced by links have no file and aren't listed.")
                 :inputSchema #js {:query (-> (z/string)
                                              (.optional)
                                              (.describe "Keeps pages whose name or an alias contains this text, ignoring case. Omit to list every page."))
                                   :includeJournals (-> (z/boolean)
                                                        (.optional)
                                                        (.describe "Also list journal pages. Defaults to false."))}}}
   {:name "getJournal"
    :method "mcp_journal"
    :args (fn [args] #js [(aget args "date") (read-options args)])
    :config #js {:title "Get Journal"
                 :description (str "Name and content of the journal page of a date. With depth, also returns the non-blank pages it links to with #. "
                                   "pages is empty when there is no such journal, or when it is hidden: then hidden is true and its file exists, so never create it. "
                                   "Content is for reading: the frontmatter and block properties (key:: value lines) are removed, so it can differ from the file. "
                                   hidden-note)
                 :inputSchema #js {:date (-> (z/string) (.describe "YYYY-MM-DD"))
                                   :depth (depth-schema)
                                   :maxChars (max-chars-schema)}}}
   {:name "appendToTodayJournal"
    :method "mcp_append_to_today"
    :args (fn [args] #js [(aget args "blocks")])
    :config #js {:title "Append To Today's Journal"
                 :description "Appends blocks, each optionally with nested children, to the end of today's journal, creating the journal if needed. Never repeat a successful call."
                 :inputSchema #js {:blocks (-> (z/array (block-schema 5))
                                               (.min 1))}}}
   {:name "createPage"
    :method "mcp_create_page"
    :args (fn [args] #js [(aget args "title") (aget args "content")])
    :config #js {:title "Create Page"
                 :description "Creates a new page from a complete Markdown file. Fails if the page, its file or an alias of that name already exists, and for journal dates. To change an existing page, edit its file instead."
                 :inputSchema #js {:title (-> (z/string) (.describe "Page name, / separates namespaces"))
                                   :content (-> (z/string) (.describe "Logseq Markdown, preferably an outline of '- ' bullets, children indented with a tab. Page properties such as tags go in YAML frontmatter at the very top, e.g. '---\ntags: [a, b]\n---'; a tags:: bullet does not tag the page. No title property."))}}}])

(defn- text-response
  [text error?]
  #js {:content #js [#js {:type "text" :text text}]
       :isError error?})

(defn- call-tool
  "Calls the renderer method of a tool and turns the result into an MCP response"
  [api-fn {:keys [method args]} tool-args]
  (-> (p/let [body (api-fn method (args tool-args))]
        (if-let [error (and body (aget body "error"))]
          (text-response (str "API Error: " error) true)
          (text-response (js/JSON.stringify body) false)))
      (p/catch (fn [^js e]
                 (text-response (str "Unexpected API error: " (.-message e)) true)))))

(defn- create-mcp-server
  [api-fn]
  (let [^js mcp-server (McpServer. #js {:name "Logseq OG SE MCP Server"
                                        :version "0.1.0"})]
    (doseq [{:keys [config] :as tool} api-tools]
      (.registerTool mcp-server (:name tool) config (partial call-tool api-fn tool)))
    mcp-server))

;; Routes
;; ======
;; See https://modelcontextprotocol.io/specification/2025-03-26/basic/transports#streamable-http

;; Sessions
;; --------

(def ^:private idle-timeout-ms
  "A session nobody has sent a request to for this long, and that has no open
  SSE stream, is closed. Its client gets 404 next time and initializes again."
  (* 60 60 1000))

(def ^:private sweep-interval-ms (* 5 60 1000))

;; session id -> {:transport :last-seen ms :streams open GET streams}
(defonce ^:private *sessions
  (atom {}))

(defonce ^:private *sweeper
  (atom nil))

(defn- session-id
  [^js req]
  (aget (.-headers req) "mcp-session-id"))

(defn- touch-session!
  "The transport of session `sid`, marking it as used now; nil if unknown"
  [sid]
  (when-let [{:keys [transport]} (and sid (get @*sessions sid))]
    (swap! *sessions #(cond-> % (contains? % sid) (assoc-in [sid :last-seen] (js/Date.now))))
    transport))

(defn- sweep!
  []
  (let [now (js/Date.now)]
    (doseq [[_ {:keys [^js transport last-seen streams]}] @*sessions]
      (when (and (zero? streams) (> (- now last-seen) idle-timeout-ms))
        (.close transport)))
    (when (empty? @*sessions)
      (js/clearInterval @*sweeper)
      (reset! *sweeper nil))))

(defn- add-session!
  [sid transport]
  (swap! *sessions assoc sid {:transport transport :last-seen (js/Date.now) :streams 0})
  (when-not @*sweeper
    (reset! *sweeper (doto (js/setInterval sweep! sweep-interval-ms) (.unref)))))

(defn close-all-sessions!
  "Closes every session, e.g. when the API server stops"
  []
  (doseq [[_ {:keys [^js transport]}] @*sessions]
    (.close transport)))

;; Requests
;; --------

(defn- local-origin?
  [origin]
  (try
    (contains? #{"127.0.0.1" "localhost" "[::1]"} (.-hostname (js/URL. origin)))
    (catch :default _ false)))

(defn- send-error
  [^js res status code message]
  (-> res
      (.code status)
      (.send #js {:jsonrpc "2.0"
                  :error #js {:code code :message message}
                  :id nil})))

;; See https://modelcontextprotocol.io/specification/2025-06-18/basic/transports#security-warning
(defn- foreign-origin?
  "Whether the request comes from a web page on another host. Clients outside
  a browser send no Origin."
  [^js req]
  (when-let [origin (aget (.-headers req) "origin")]
    (not (local-origin? origin))))

(defn- send-foreign-origin
  [^js res]
  (send-error res 403 -32000 "Forbidden: Origin not allowed"))

(defn- send-missing-session
  [^js res]
  (send-error res 400 -32000 "Bad Request: No valid session ID provided"))

(defn- send-unknown-session
  "404 tells the client its session is gone and it has to initialize again"
  [^js res]
  (send-error res 404 -32001 "Session not found"))

(defn- with-session
  "Calls `(f transport sid)` for the session of a request, or answers with an
  error when there is none"
  [^js req ^js res f]
  (let [sid (session-id req)]
    (cond
      (foreign-origin? req) (send-foreign-origin res)
      (not sid) (send-missing-session res)
      :else (if-let [transport (touch-session! sid)]
              (f transport sid)
              (send-unknown-session res)))))

(defn- create-session!
  [api-fn {:keys [host port]} ^js req ^js res]
  (let [*transport (atom nil)
        ^js transport (StreamableHTTPServerTransport.
                       #js {:sessionIdGenerator (comp str random-uuid)
                            :onsessioninitialized #(add-session! % @*transport)
                            :enableDnsRebindingProtection true
                            :allowedHosts #js [(str host ":" port)]})
        ^js mcp-server (create-mcp-server api-fn)]
    (reset! *transport transport)
    ;; set before connect, which wraps onclose
    (set! (.-onclose transport)
          #(swap! *sessions dissoc (.-sessionId transport)))
    (p/do!
     (.connect mcp-server transport)
     (mcp-transport/handle-request! transport req res (.-body req))
     res)))

(defn handle-post-request
  [api-fn opts ^js req ^js res]
  (if (and (not (session-id req)) (isInitializeRequest (.-body req)))
    (if (foreign-origin? req)
      (send-foreign-origin res)
      (create-session! api-fn opts req res))
    (with-session req res
      (fn [transport _]
        (mcp-transport/handle-request! transport req res (.-body req))))))

(defn- update-streams!
  [sid f]
  (swap! *sessions #(cond-> % (contains? % sid) (update-in [sid :streams] f))))

(defn handle-get-request
  [^js req ^js res]
  (with-session req res
    (fn [transport sid]
      ;; an open SSE stream keeps the session alive
      (update-streams! sid inc)
      (.on (.-raw res) "close" (fn []
                                 (update-streams! sid dec)
                                 (touch-session! sid)))
      (mcp-transport/handle-request! transport req res))))

(defn handle-delete-request
  [^js req ^js res]
  (with-session req res
    (fn [^js transport _]
      (.close transport)
      (-> res (.code 200) (.send #js {:ok true})))))
