(ns frontend.util.find-replace
  "Literal find and replace on the Markdown/Org source of a block. Everything in
  here is pure, frontend.handler.find-in-page applies it to the graph."
  (:require [clojure.string :as string]
            [logseq.graph-parser.property :as gp-property]))

(def ^:private block-ref-pattern
  #"(?i)\(\([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\)\)")

(defn- pattern-ranges
  "[start end] of everything that `pattern` matches in `s`. With `group`, of that
  group, which has to be the end of the match but for `tail` characters."
  ([pattern s] (pattern-ranges pattern s nil 0))
  ([pattern s group tail]
   (let [re (js/RegExp. (.-source pattern) (str "g" (.-flags pattern)))]
     (->> (array-seq (js/Array.from (.matchAll s re)))
          (mapv (fn [^js m]
                  (let [end (- (+ (.-index m) (count (aget m 0))) tail)]
                    [(if group (- end (count (aget m group))) (.-index m)) end])))))))

(defn- lines-with-ranges
  [content]
  (loop [[line & others] (string/split content #"\n" -1)
         start 0
         result []]
    (if (nil? line)
      result
      (let [end (+ start (count line))]
        (recur others (inc end) (conj result {:line line :start start :end end}))))))

(defn- drawer-line
  "Trimmed and in upper case, to compare with :LOGBOOK:, :PROPERTIES: and :END:"
  [{:keys [line]}]
  (string/upper-case (string/trim line)))

(defn- property-line?
  "Whether the line sets a property of `hidden-keys`, a set of keywords"
  [line pattern hidden-keys]
  (when-let [k (second (re-find pattern line))]
    (let [k (string/lower-case k)]
      (or (contains? hidden-keys (keyword k))
          (contains? hidden-keys (keyword (string/replace k "_" "-")))))))

(defn protected-ranges
  "The [start end] parts of `content` that a replace must not touch, as they are
  hidden from the user: the properties in `hidden-keys`, logbook drawers, the
  lines around an Org property drawer and the ids in block references."
  [content hidden-keys]
  (loop [[{:keys [line start end] :as current} & others] (lines-with-ranges content)
         in-properties? false
         result (pattern-ranges block-ref-pattern content)]
    (if (nil? current)
      result
      (let [drawer (drawer-line current)
            drawer-end (when (contains? #{":LOGBOOK:" gp-property/properties-start} drawer)
                         (some #(when (string/starts-with? (drawer-line %) gp-property/properties-end) %) others))]
        (cond
          (and drawer-end (= drawer ":LOGBOOK:"))
          (recur (rest (drop-while #(not= % drawer-end) others)) false (conj result [start (:end drawer-end)]))

          drawer-end
          (recur others true (conj result [start end]))

          (and in-properties? (string/starts-with? drawer gp-property/properties-end))
          (recur others false (conj result [start end]))

          (or (property-line? line #"^\s*([^ ]+?)::(?:\s|$)" hidden-keys)
              (and in-properties? (property-line? line #"^\s*:([^: ]+):(?:\s|$)" hidden-keys)))
          (recur others in-properties? (conj result [start end]))

          :else
          (recur others in-properties? result))))))

(defn- overlap?
  [[start end] [start' end']]
  (and (< start end') (< start' end)))

(defn find-in-text
  "[start end] of every occurrence of `q` in `s`, from left to right and without
  overlap. `q` is plain text."
  [s q match-case?]
  (if (or (empty? s) (empty? q))
    []
    (pattern-ranges (js/RegExp. (string/replace q #"[$^.*+?()\[\]{}|/\\]" "\\$&")
                                ;; With `u` upper and lower case are compared by code point, so
                                ;; that the offsets are those of `s`
                                (if match-case? "u" "iu"))
                    s)))

(defn find-matches
  "[start end] of the occurrences of `q` in the source of a block, without those
  that touch hidden metadata. `end` limits it to the start of the content."
  [content q {:keys [match-case? hidden-keys end]}]
  (when-let [found (seq (find-in-text content q match-case?))]
    (let [protected (cond-> (protected-ranges content hidden-keys)
                      end (conj [end (inc (count content))]))]
      (vec (remove (fn [match] (some #(overlap? match %) protected)) found)))))

(defn replace-matches
  "Replaces the [start end] `matches` of `content` with the plain text
  `replacement`. What has been inserted isn't searched again."
  [content matches replacement]
  (loop [[[start end] & others] matches
         pos 0
         result ""]
    (if (nil? start)
      (str result (subs content pos))
      (recur others end (str result (subs content pos start) replacement)))))

(defn next-match-index
  "Index of the first of `matches` at `position` or after it, the first one of all
  if there is none. Positions are [order-of-the-block offset]."
  [matches position]
  (when (seq matches)
    (or (first (keep-indexed (fn [idx {:keys [order start]}]
                               (when-not (neg? (compare [order start] position)) idx))
                             matches))
        0)))

(defn rendered-matches
  "For each of `matches` in the source of a block its [start end] in `text`, the
  rendered text of the block. nil for those where it can't be told for sure, e.g.
  because they are in the target of a link and not rendered at all."
  [content matches text q match-case? format]
  (let [targets (if (= format :org)
                  (pattern-ranges #"\[\[([^\]\n]+)\]\[" content 1 2)
                  (pattern-ranges #"\]\(([^)\n]*)\)" content 1 1))
        visible? (mapv (fn [match] (not-any? #(overlap? match %) targets)) matches)
        rendered (find-in-text text q match-case?)]
    (if (= (count rendered) (count (filter true? visible?)))
      (loop [[v & others] visible?
             rendered rendered
             result []]
        (cond
          (nil? v) result
          v (recur others (rest rendered) (conj result (first rendered)))
          :else (recur others rendered (conj result nil))))
      (mapv (constantly nil) matches))))
