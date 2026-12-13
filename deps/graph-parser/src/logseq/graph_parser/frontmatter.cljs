(ns logseq.graph-parser.frontmatter
  "Reads and edits the YAML frontmatter of a Markdown page, the block between
  two --- lines at the very start of the file.

  Only top level `key: value` pairs and lists are understood. Anything else,
  e.g. nested maps and block scalars, is skipped when reading and left as it
  is when editing."
  (:require [clojure.string :as string]
            [logseq.graph-parser.property :as gp-property]))

(def ^:private opening #"^---[ \t]*\r?\n")

(defn split
  "{:lines :body :eol} of `content`, nil when it has no frontmatter. :body is
  what follows the closing line."
  [content]
  (when-let [open (and (string? content) (re-find opening content))]
    (let [text (subs content (count open))]
      (when-let [^js close (.exec (js/RegExp. "^---[ \\t]*$" "m") text)]
        (let [yaml (subs text 0 (.-index close))]
          {:lines (if (string/blank? yaml) [] (string/split-lines yaml))
           :body (string/replace-first (subs text (+ (.-index close) (count (aget close 0))))
                                       #"^\r?\n" "")
           :eol (if (string/ends-with? open "\r\n") "\r\n" "\n")})))))

(defn frontmatter?
  [content]
  (some? (split content)))

(defn strip
  "`content` without its frontmatter"
  [content]
  (if-let [{:keys [body]} (split content)] body content))

(defn- normalize-key
  "Same key spelling as logseq.graph-parser.block/extract-properties"
  [k]
  (-> (name k) (string/trim) (string/lower-case) (string/replace #"[ _]" "-")))

(defn- linkable?
  [k]
  (contains? gp-property/editable-linkable-built-in-properties (keyword (normalize-key k))))

;; Reading
;; =======

(defn- unquote-scalar
  [s]
  (let [s (string/trim s)]
    (or (when (re-matches #"\"[\s\S]*\"" s)
          (try (let [v (js/JSON.parse s)] (when (string? v) v))
               (catch :default _ nil)))
        (when-let [[_ v] (re-matches #"'((?:[^']|'')*)'" s)]
          (string/replace v "''" "'"))
        s)))

(defn- split-items
  "Splits on the commas that are neither quoted nor inside [[ ]]"
  [s]
  (->> (re-seq #"(?:\"(?:\\.|[^\"\\])*\"|'(?:[^']|'')*'|\[\[[^\]]*\]\]|[^,，])+" s)
       (map unquote-scalar)
       (remove string/blank?)
       (vec)))

(defn- parse-value
  "A string, a vector of strings, or nil if the value is empty or not supported"
  [inline continuation]
  (let [inline (string/trim (or inline ""))
        continuation (remove string/blank? continuation)
        items (map #(second (re-matches #"\s*-(?:\s+(.*))?" %)) continuation)
        flow (string/join " " (cons inline (map string/trim continuation)))]
    (cond
      ;; [[page]] is a reference, not a list in a list
      (re-matches #"\[(?!\[)[\s\S]*\]" flow)
      (split-items (subs flow 1 (dec (count flow))))

      (and (string/blank? inline) (seq items) (every? some? items))
      (into [] (comp (map unquote-scalar) (remove string/blank?)) items)

      (or (seq continuation) (string/blank? inline))
      nil

      :else
      (unquote-scalar inline))))

(defn- entries
  "Top level keys with the range of lines they take up"
  [lines]
  (let [lines (vec lines)
        continues? #(re-find #"^(?:\s|-(?:\s|$)|$)" %)]
    (loop [idx 0
           result []]
      (if (>= idx (count lines))
        result
        (if-let [[_ k v] (re-matches #"(\"(?:\\.|[^\"\\])*\"|'[^']*'|[^\s:#'\"-][^:]*?)\s*::?(?:\s+(.*))?" (string/trimr (nth lines idx)))]
          (let [more (take-while continues? (subvec lines (inc idx)))
                more (drop (count (take-while string/blank? (reverse more))) (reverse more))
                end (+ idx 1 (count more))]
            (recur end (conj result {:key (unquote-scalar k)
                                     :start idx
                                     :end end
                                     :value (parse-value v (reverse more))})))
          (recur (inc idx) result))))))

(defn properties
  "[key value] pairs in file order, with lists joined by commas the way they
  are written in a key:: value line. nil when there is no frontmatter."
  [content]
  (when-let [{:keys [lines]} (split content)]
    (vec
     (for [{:keys [key value]} (entries lines)
           :when (if (coll? value) (seq value) (not (string/blank? value)))]
       [key (if (coll? value)
              (->> value
                   (map #(if (and (linkable? key) (re-find #"[,，]" %) (not (string/starts-with? % "[[")))
                           (str "[[" % "]]")
                           %))
                   (string/join ", "))
              value)]))))

;; Editing
;; =======

(declare from-properties)

(defn- ->scalar
  [v in-list?]
  (let [s (string/trim (str v))]
    (if (or (re-find #"^[\[\]{}&*!|>'\"%@`,#]|^[-?:](?:\s|$)|:(?:\s|$)|\s#|[\r\n]" s)
            (and in-list? (re-find #"[,，\[\]{}]" s)))
      (js/JSON.stringify s)
      s)))

(defn- ->key
  [k]
  (let [k (name k)]
    (if (string/starts-with? k "-") (js/JSON.stringify k) (->scalar k false))))

(defn- bare-page-name
  [s]
  (let [s (string/replace (string/trim s) #"^#+" "")]
    (or (second (re-matches #"\[\[([\s\S]*)\]\]" s)) s)))

(defn- ->items
  "Page names in a value of tags or alias"
  [value]
  (->> (if (coll? value) (map str value) (split-items (str value)))
       (map bare-page-name)
       (remove string/blank?)
       (distinct)))

(defn get-property
  "Value of a page property as a string, or as page names for tags and alias.
  Also reads the key:: value lines that `content` starts with."
  [content k]
  (when-let [value (some (fn [[k' v]] (when (= (normalize-key k) (normalize-key k')) v))
                         (properties (from-properties content)))]
    (if (linkable? k) (vec (->items value)) value)))

(defn- ->yaml
  [k value]
  (let [items (cond (linkable? k) (->items value)
                    (coll? value) (map str value))]
    (cond
      (seq items) (str "[" (string/join ", " (map #(->scalar % true) items)) "]")
      (or (some? items) (nil? value) (string/blank? (str value))) nil
      :else (->scalar value false))))

(defn- build
  [{:keys [lines body eol]}]
  (if (every? string/blank? lines)
    (string/replace body #"^(?:[ \t]*\r?\n)+" "")
    (str (string/join eol (concat ["---"] lines ["---"]))
         (when-not (string/blank? body) (str eol body)))))

(defn set-property
  "`content` with the property `k` set, in a new frontmatter if it has none.
  A blank value removes the property, and the frontmatter with its last one."
  [content k value]
  (let [{:keys [lines] :as parts} (or (split content) {:lines [] :body (or content "") :eol "\n"})
        {:keys [start end key]} (first (filter #(= (normalize-key k) (normalize-key (:key %)))
                                               (entries lines)))
        yaml (->yaml k value)
        line (when yaml [(str (->key (or key k)) ": " yaml)])]
    (if (or start line)
      (build (assoc parts :lines (if start
                                   (concat (take start lines) line (drop end lines))
                                   (concat lines line))))
      content)))

(def ^:private leading-properties
  "The key:: value lines at the start of a file that mldoc reads as properties,
  with any blank lines before them"
  #"^(?:[ \t]*\r?\n)*(?:[ \t]*[^\s:]+::(?: .*)?(?:\r?\n|$))+")

(defn from-properties
  "Turns the key:: value lines that `content` starts with into frontmatter.
  Keys without a value are kept. Of a repeated key the last value counts, as it
  does when parsing, except that repeated tags and alias are combined."
  [content]
  (if-let [prefix (when (and (string? content) (not (frontmatter? content)))
                    (re-find leading-properties content))]
    (let [pairs (keep #(next (re-matches #"\s*([^\s:]+)::(.*)" %)) (string/split-lines prefix))
          values (group-by (comp normalize-key first) pairs)
          lines (for [k (distinct (map (comp normalize-key first) pairs))
                      :let [same-key (get values k)
                            value (if (linkable? k)
                                    (mapcat (comp ->items second) same-key)
                                    (second (last same-key)))
                            yaml (->yaml k value)]]
                  (str (->key (ffirst same-key)) ":" (when yaml (str " " yaml))))]
      (build {:lines lines
              :body (subs content (count prefix))
              :eol (if (string/includes? prefix "\r\n") "\r\n" "\n")}))
    content))

(defn rename-tag
  "Renames a page in the tags of the frontmatter"
  [content old-name new-name]
  (let [same? #(= (string/lower-case (string/trim %)) (string/lower-case (string/trim old-name)))
        tags (some (fn [[k v]] (when (= "tags" (normalize-key k)) (->items v))) (properties content))]
    (if (some same? tags)
      (set-property content :tags (map #(if (same? %) new-name %) tags))
      content)))
