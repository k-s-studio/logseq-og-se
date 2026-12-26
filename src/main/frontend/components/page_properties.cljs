(ns frontend.components.page-properties
  "The properties of a Markdown page: the panel under the page title that shows
  them, and the menu to set them. The menu writes to the frontmatter of the page,
  see frontend.util.page-property."
  (:require [clojure.string :as string]
            [frontend.components.block :as component-block]
            [frontend.components.select :as select]
            [frontend.config :as config]
            [frontend.context.i18n :refer [t]]
            [frontend.handler.editor :as editor-handler]
            [frontend.handler.notification :as notification]
            [frontend.handler.page :as page-handler]
            [frontend.handler.route :as route-handler]
            [frontend.mixins :as mixins]
            [frontend.search :as search]
            [frontend.state :as state]
            [frontend.ui :as ui]
            [frontend.util :as util]
            [frontend.util.page-property :as page-property]
            [frontend.util.property :as property]
            [logseq.graph-parser.property :as gp-property]
            [logseq.shui.ui :as shui]
            [rum.core :as rum]))

(defn- built-in-labels
  []
  [["tags" (t :page-property/tags)]
   ["alias" (t :page-property/alias)]
   ["icon" (t :page-property/icon)]
   ["public" (t :page-property/public)]
   ["exclude-from-graph-view" (t :page-property/exclude-from-graph-view)]])

(def ^:private excluded
  "Title is edited in place, filters belong to the linked references"
  #{"title" "filters"})

(defn- property-items
  []
  (let [labels (built-in-labels)
        built-in (set (map first labels))]
    (concat
     (for [[k label] labels]
       {:value k :label label})
     (->> (search/get-all-properties)
          (remove #(or (built-in %) (excluded %)))
          (sort)
          (map #(hash-map :value % :label %))))))

(defn- ->property-name
  [q]
  (-> (string/trim q) (string/lower-case) (string/replace #"[\s_]+" "-")))

(defn- valid-name?
  [k]
  (and (not (string/includes? k ":"))
       (gp-property/valid-property-name? (str ":" k))))

(rum/defc item-cp
  [icon {:keys [value label new?]} chosen?]
  [:div.flex.flex-row.items-center.gap-2.w-full {:class (when chosen? "chosen")}
   [:span.opacity-40 (ui/icon icon {:size 15})]
   [:span.flex-1 (or label value)]
   (when (and label (not new?) (not= label value))
     [:span.text-xs.opacity-40 value])])

(rum/defc property-select
  [on-chosen]
  (select/select
   {:items (property-items)
    :close-modal? false
    :input-default-placeholder (t :page-property/add-or-change)
    :extract-fn #(str (:label %) " " (:value %))
    :item-cp (fn [item chosen?] (item-cp (if (:new? item) "plus" "letter-t") item chosen?))
    :transform-fn (fn [items q]
                    (let [k (->property-name q)]
                      (if-let [exact (first (filter #(= k (:value %)) items))]
                        (cons exact (remove #{exact} items))
                        (cond-> items
                          (not (or (string/blank? k) (excluded k)))
                          (concat [{:value k :label (t :page-property/create k) :new? true}])))))
    :on-chosen (fn [{:keys [value]}]
                 (if (valid-name? value)
                   (on-chosen value)
                   (notification/show! (t :page-property/invalid-name value) :warning)))}))

(rum/defcs pages-value < (rum/local nil ::items)
  {:will-mount (fn [state]
                 (let [[page-name k] (:rum/args state)]
                   (reset! (::items state) (vec (page-property/get-property page-name k)))
                   state))}
  "Value of tags and alias, saved on every change"
  [state page-name k]
  (let [*items (::items state)
        save! (fn [items]
                (reset! *items (vec items))
                (page-handler/set-page-property! page-name k items))
        same? (fn [a b] (= (util/page-name-sanity-lc a) (util/page-name-sanity-lc b)))]
    [:div
     (when (seq @*items)
       [:div.flex.flex-row.flex-wrap.gap-1.px-2.pb-1
        (for [item @*items]
          [:span.flex.items-center.gap-1.rounded.px-2.text-sm.bg-gray-03
           {:key item}
           item
           [:a.opacity-50.hover:opacity-100
            {:title (t :page-property/remove)
             :on-click #(save! (remove #{item} @*items))}
            (ui/icon "x" {:size 13})]])])
     (select/select
      {:items []
       :close-modal? false
       :input-default-placeholder (t :page-property/search-page)
       :item-cp (fn [item chosen?] (item-cp (if (:new? item) "plus" "file") item chosen?))
       :transform-fn (fn [_ q]
                       (let [q (string/trim q)]
                         (when-not (string/blank? q)
                           (let [pages (remove (fn [p] (some #(same? p %) @*items))
                                               (editor-handler/get-matched-pages q))
                                 exact (filter #(same? q %) pages)
                                 others (map #(hash-map :value %) (remove #(same? q %) pages))]
                             (cond
                               (seq exact) (concat (map #(hash-map :value %) exact) others)
                               (some #(same? q %) @*items) others
                               :else (cons {:value q :label (t :page-property/add-item q) :new? true}
                                           others))))))
       :on-chosen (fn [{:keys [value]}] (save! (conj @*items value)))})]))

(rum/defcs text-value < (rum/local "" ::value)
  {:will-mount (fn [state]
                 (let [[page-name k] (:rum/args state)]
                   (reset! (::value state) (or (page-property/get-property page-name k) ""))
                   state))}
  [state page-name k close-fn]
  (let [*value (::value state)
        save! (fn [value]
                (page-handler/set-page-property! page-name k value)
                (close-fn))]
    [:div
     [:input {:type "text"
              :auto-focus true
              :placeholder (t :page-property/value-placeholder)
              :value @*value
              :on-change #(reset! *value (util/evalue %))
              :on-key-down (fn [^js e]
                             (when (and (= "Enter" (.-key e)) (not (util/native-event-is-composing? e)))
                               (util/stop e)
                               (save! (string/trim @*value))))}]
     (when-let [values (->> (if (contains? #{:boolean} (get gp-property/built-in-property-types (keyword k)))
                              ["true" "false"]
                              (search/property-value-search k "" 8))
                            (map str)
                            (remove #(or (string/blank? %) (= % @*value)))
                            (distinct)
                            (seq))]
       [:div.suggestions
        (for [value values]
          [:a.menu-link.flex.px-2.py-1.text-sm {:key value :on-click #(save! value)} value])])]))

(defn- close-on-outside-click
  "The dropdown does so too, but not where a parent keeps mouse events to itself,
  as a journal does"
  [state]
  (let [[_ close-fn] (:rum/args state)]
    (mixins/listen state js/window "mousedown"
                   (fn [^js e]
                     (when-let [^js dropdown (some-> ^js (rum/dom-node state) (.closest ".ui__dropdown-trigger"))]
                       (when-not (.contains dropdown (.-target e))
                         (close-fn))))
                   {:capture true})))

(rum/defcs property-menu < (rum/local nil ::key) (mixins/event-mixin close-on-outside-click)
  {:will-mount (fn [state]
                 (let [[_ _ initial-key] (:rum/args state)]
                   (reset! (::key state) initial-key)
                   state))}
  "Starts with the list of properties, or with `initial-key` if there is one"
  [state page-name close-fn _initial-key]
  (let [*key (::key state)
        k @*key]
    [:div.ls-page-property-menu
     (if-not k
       (property-select #(reset! *key %))
       [:<>
        [:div.flex.flex-row.items-center.gap-2.px-2.pb-1.text-sm
         [:a.opacity-50.hover:opacity-100 {:data-property k :on-click #(reset! *key nil)} (ui/icon "arrow-left" {:size 15})]
         [:span.flex-1.font-medium (get (into {} (built-in-labels)) k k)]
         (when (seq (page-property/get-property page-name k))
           [:a.opacity-50.hover:opacity-100
            {:title (t :page-property/remove)
             :on-click (fn []
                         (page-handler/set-page-property! page-name k nil)
                         (close-fn))}
            (ui/icon "trash" {:size 15})])]
        (if (contains? gp-property/editable-linkable-built-in-properties (keyword k))
          (pages-value page-name k)
          (text-value page-name k close-fn))])]))

(def ^:private menu-class
  (util/hiccup->class "origin-top-left.absolute.left-0.mt-1"))

(rum/defc title-actions
  [page-name]
  (when-not (or config/publishing? (util/mobile?))
    [:div.ls-page-title-actions
     (ui/dropdown
      (fn [{:keys [toggle-fn]}]
        (shui/button
         {:variant :ghost
          :size :sm
          :class "ls-set-page-property px-2 py-0 h-6 text-xs opacity-70"
          :on-click (fn [] (toggle-fn))}
         (t :page-property/set-property)))
      (fn [{:keys [close-fn]}]
        (property-menu page-name close-fn nil))
      {:modal-class menu-class})]))

(defn- open-property-page!
  [k]
  (when (contains? #{true nil} (:property-pages/enabled? (state/get-config)))
    (route-handler/redirect-to-page! k)))

(rum/defc panel-row
  [config page-name block [k value] read-only?]
  (let [k-name (name k)
        label (get (into {} (built-in-labels)) k-name k-name)
        content (fn [open-fn]
                  [:<>
                   [:div.ls-page-property-name
                    (ui/icon (case k-name "tags" "hash" "alias" "tags" "letter-t") {:size 15})
                    (if open-fn
                      [:a.ls-page-property-key
                       {:data-property k-name
                        :on-click (fn [^js e]
                                    (if (util/meta-key? e)
                                      (open-property-page! k-name)
                                      (open-fn)))}
                       label]
                      [:span.ls-page-property-key {:data-property k-name} label])]
                   [:div.ls-page-property-value
                    (when open-fn
                      {:class "cursor-pointer"
                       ;; links in the value do their own thing
                       :on-click (fn [^js e]
                                   (when-not (.closest (.-target e) "a, button, input, .page-ref, .block-ref")
                                     (open-fn)))})
                    [:span.ls-page-property-bullet]
                    [:div.flex-1.min-w-0
                     (component-block/property-value-cp config block k value)]]])]
    (if read-only?
      [:div.ls-page-property-row (content nil)]
      (ui/dropdown
       (fn [{:keys [open-fn]}] (content open-fn))
       (fn [{:keys [close-fn]}] (property-menu page-name close-fn k-name))
       {:trigger-class "ls-page-property-row"
        :modal-class menu-class}))))

(rum/defc panel
  "Shows the properties of `block`, the frontmatter block of the page"
  [config page-name block read-only?]
  (let [{:block/keys [properties properties-order invalid-properties]} block
        read-only? (or read-only? config/publishing? (util/mobile?))
        ;; without an order nothing would be filtered
        rows (when (seq properties)
               (property/get-visible-ordered-properties properties
                                                        (or (seq properties-order) (keys properties))
                                                        {:pre-block? true
                                                         :page-id (:db/id (:block/page block))}))]
    (when (or (seq rows) (seq invalid-properties))
      [:div.ls-page-properties
       (component-block/invalid-properties-cp invalid-properties)
       (when (seq rows)
         [:div.ls-page-properties-rows
          (for [[k :as row] rows]
            (rum/with-key (panel-row config page-name block row read-only?) (name k)))])
       (when (and (seq rows) (not read-only?))
         (ui/dropdown
          (fn [{:keys [toggle-fn]}]
            (shui/button
             {:variant :secondary
              :size :sm
              :class "ls-add-page-property px-2 py-0 h-6 text-xs"
              :on-click (fn [] (toggle-fn))}
             (ui/icon "plus" {:size 13})
             [:span.ml-1 (t :page-property/add-property)]))
          (fn [{:keys [close-fn]}]
            (property-menu page-name close-fn nil))
          {:trigger-class "ls-add-page-property-wrap"
           :modal-class menu-class}))])))
