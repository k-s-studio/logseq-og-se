(ns frontend.components.find-in-page
  (:require [rum.core :as rum]
            [frontend.ui :as ui]
            [frontend.state :as state]
            [frontend.util :as util]
            [frontend.handler.find-in-page :as find-handler]
            [goog.object :as gobj]
            [goog.dom :as gdom]
            [frontend.mixins :as mixins]
            [clojure.string :as string]))

(rum/defc search-input
  [q matches replace?]
  (let [*composing? (rum/use-ref false)
        on-change-fn (fn [e]
                       (let [value (util/evalue e)
                             e-type (gobj/getValueByKeys e "type")]
                         (state/set-state! [:ui/find-in-page :q] value)
                         (cond (= e-type "compositionstart")
                               (do (rum/set-ref! *composing? true)
                                   (state/set-state! [:ui/find-in-page :composing?] true)
                                   (find-handler/stop-search!))

                               (= e-type "compositionend")
                               (do (rum/set-ref! *composing? false)
                                   (state/set-state! [:ui/find-in-page :composing?] false)))
                         (when-not (rum/deref *composing?)
                           (find-handler/search!))))]
    [:div.flex.w-48.relative
     [:input#search-in-page-input.form-input.block.sm:text-sm.sm:leading-5.my-2.border-none.mr-4.outline-none
      {:auto-focus true
       :placeholder "Find in page"
       :aria-label "Find in page"
       :value q
       :on-composition-start on-change-fn
       :on-composition-end on-change-fn
       :on-change on-change-fn}]
     (when-not (if replace? (empty? q) (string/blank? q))
       (when-let [total (:matches matches)]
         [:div#search-in-page-count.text-sm.absolute.top-2.right-0.py-2.px-4
          (:activeMatchOrdinal matches 0)
          "/"
          total]))
     [:div#search-in-page-placeholder.absolute.top-2.left-0.p-2.sm:text-sm]]))

(defn- keep-enter!
  "Enter is a shortcut for the next match, but not on the controls for replacing"
  [e]
  (when (= "Enter" (util/ekey e))
    (util/stop-propagation e)))

(rum/defc replace-row
  [replacement disabled?]
  [:div.flex.flex-row.items-center {:on-key-down keep-enter!}
   [:div.flex.w-48
    [:input#replace-in-page-input.form-input.block.sm:text-sm.sm:leading-5.my-2.border-none.mr-4.outline-none
     {:placeholder "Replace"
      :aria-label "Replace"
      :value (or replacement "")
      :on-change (fn [e] (state/set-state! [:ui/find-in-page :replacement] (util/evalue e)))
      :on-key-down (fn [^js e]
                     (when (and (= "Enter" (util/ekey e))
                                ;; This one confirms what an IME has composed
                                (not (util/native-event-is-composing? e))
                                (not= 229 (.-keyCode e)))
                       (util/stop e)
                       (find-handler/replace-current!)))}]]
   (ui/button
    (ui/icon "replace")
    :on-click find-handler/replace-current!
    :intent "link"
    :small? true
    :disabled disabled?
    :class "text-lg"
    :title "Replace")

   (ui/button
    "All"
    :on-click find-handler/replace-all!
    :intent "link"
    :small? true
    :disabled disabled?
    :title "Replace all")])

(rum/defc page-watcher
  [repo route-path journals-length]
  (rum/use-effect! find-handler/watch-page! [repo route-path journals-length])
  nil)

(rum/defc watch-page < rum/reactive
  "Follows the page while the replace row is expanded"
  []
  (page-watcher (state/sub :git/current-repo)
                (:path (state/sub :route-match))
                (state/sub :journals-length)))

(rum/defc search-inner < rum/static
  (mixins/event-mixin
   (fn [state]
     (mixins/hide-when-esc-or-outside
      state
      :node (gdom/getElement "search-in-page")
      :on-hide (fn []
                 (find-handler/close!)))))
  [{:keys [matches match-case? q replace? replacement highlighted-block]}]
  [:div#search-in-page.flex.flex-row.absolute.top-10.right-4.shadow-lg.px-2.py-1.faster-fade-in.items-stretch

   [:div.flex {:on-key-down keep-enter!}
    (ui/button
     (ui/icon (if replace? "chevron-down" "chevron-right"))
     :on-click find-handler/toggle-replace!
     :intent "link"
     :small? true
     :class "toggle-replace"
     :aria-expanded (boolean replace?)
     :title "Toggle Replace")]

   [:div.flex.flex-col
    [:div.flex.flex-row.items-center
     (search-input q matches replace?)

     (ui/button
      (ui/icon "letter-case")
      :on-click (fn []
                  (state/update-state! [:ui/find-in-page :match-case?] not)
                  (find-handler/search!))
      :intent "link"
      :small? true
      :title "Match case"
      :class (str (when match-case? "active ") "text-lg"))

     (ui/button
      (ui/icon "caret-up")
      :on-click #(find-handler/go! true)
      :intent "link"
      :small? true
      :class "text-lg"
      :title "Previous result")

     (ui/button
      (ui/icon "caret-down")
      :on-click #(find-handler/go! false)
      :intent "link"
      :small? true
      :class "text-lg"
      :title "Next result")

     (ui/button
      (ui/icon "x")
      :on-click #(find-handler/close!)
      :intent "link"
      :small? true
      :class "text-lg"
      :title "Close")]

    (when replace?
      (replace-row replacement (or (empty? q) (= 0 (:matches matches)))))]

   (when replace?
     (watch-page))

   ;; A rule instead of a class, the block isn't rendered by this component
   (when highlighted-block
     [:style (str (find-handler/block-selector highlighted-block)
                  " > .block-main-container .block-content-wrapper"
                  "{outline: 2px solid var(--ls-find-in-page-current-color); border-radius: 2px;}")])])

(rum/defc search < rum/reactive
  []
  (let [{:keys [active?] :as opt} (state/sub :ui/find-in-page)]
    (when active?
      (search-inner opt))))
