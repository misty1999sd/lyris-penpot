;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.left-header
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.config :as cf]
   [app.main.data.common :as dcm]
   [app.main.data.modal :as modal]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.colors :as dc]
   [app.main.lyris-host :as lyris-host]
   [app.main.refs :as refs]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.icons :as deprecated-icon]
   [app.main.ui.workspace.main-menu :as main-menu]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

;; --- Header Component

(mf/defc left-header*
  [{:keys [file layout project class]}]
  (let [file-id     (:id file)
        file-name   (:name file)
        project-id  (:id project)
        shared?     (:is-shared file)
        persistence
        (mf/deref refs/persistence)

        ;; Nothing queued to save means the file is up to date.
        persistence-status
        (or (:status persistence) :saved)

        editing*    (mf/use-state false)
        editing?    (deref editing*)
        input-ref   (mf/use-ref nil)

        handle-blur
        (mf/use-fn
         (mf/deps file-id)
         (fn [_]
           (let [value (str/trim (-> input-ref mf/ref-val dom/get-value))]
             (when (not= value "")
               (st/emit! (dw/rename-file file-id value)))
             (reset! editing* false))))

        handle-name-keydown
        (mf/use-fn
         (mf/deps handle-blur)
         (fn [event]
           (when (kbd/enter? event)
             (handle-blur event))))

        start-editing-name
        (mf/use-fn
         (fn [event]
           (dom/prevent-default event)
           (reset! editing* true)))

        close-modals
        (mf/use-fn
         #(st/emit! (dc/stop-picker)
                    (modal/hide)))

        go-back
        (mf/use-fn
         (fn []
           (close-modals)
           (if cf/lyris-embedded?
             (lyris-host/trigger-exit-to-studio!)
             (st/emit! :interrupt
                       (dw/set-options-mode :design)
                       (dcm/go-to-dashboard-recent)))))

        nav-to-project
        (mf/use-fn
         (mf/deps project-id)
         (fn []
           (if cf/lyris-embedded?
             (lyris-host/trigger-exit-to-studio!)
             (st/emit! :interrupt
                       (dcm/go-to-dashboard-files ::rt/new-window true :project-id project-id)))))]

    (mf/with-effect [editing?]
      (when ^boolean editing?
        (dom/select-text! (mf/ref-val input-ref))))

    (if cf/lyris-embedded?
      [:header {:class (dm/str class " " (stl/css :workspace-header-left))
                :style {:display "flex" :alignItems "center" :gap "8px" :padding "0 10px"}}
       [:button {:type "button"
                 :on-click go-back
                 :title "返回节点流画布 (Alt+E)"
                 :aria-label "返回节点流画布"
                 :style {:height "26px" :padding "0 9px" :borderRadius "6px"
                         :border "1px solid rgba(148,163,184,0.28)"
                         :background "rgba(148,163,184,0.10)" :color "inherit"
                         :fontSize "11.5px" :fontWeight "600" :cursor "pointer"
                         :whiteSpace "nowrap" :display "inline-flex" :alignItems "center" :gap "5px"}}
        "← 节点画布"]
       [:div {:style {:fontSize "12px" :fontWeight "500" :opacity 0.78
                      :overflow "hidden" :textOverflow "ellipsis" :whiteSpace "nowrap" :maxWidth "120px"}
              :title file-name}
        file-name]
       [:div {:class (stl/css :menu-section) :style {:marginLeft "auto"}}
        [:> main-menu/menu* {:layout layout
                             :file file}]]]
      [:header {:class (dm/str class " " (stl/css :workspace-header-left))}
       [:a {:on-click go-back
            :class (stl/css :main-icon)} deprecated-icon/logo-icon]
       [:div {:alt (tr "workspace.sitemap")
              :class (stl/css :project-tree)}
        [:div
         {:class (stl/css :project-name)
          :on-click nav-to-project}
         (:name project)]
        (if ^boolean editing?
          [:input
           {:class (stl/css :file-name-input)
            :type "text"
            :ref input-ref
            :on-blur handle-blur
            :on-key-down handle-name-keydown
            :auto-focus true
            :default-value (:name file "")}]
          [:div
           {:class (stl/css :file-name)
            :title file-name
            :on-double-click start-editing-name}
           ;; Persistence state widget
           [:div {:class (case persistence-status
                           :pending (stl/css :status-notification :pending-status)
                           :saving (stl/css :status-notification :saving-status)
                           :saved (stl/css :status-notification :saved-status)
                           :retrying (stl/css :status-notification :retrying-status)
                           :error (stl/css :status-notification :error-status)
                           (stl/css :status-notification))
                  :title (case persistence-status
                           :pending (tr "workspace.header.saving")
                           :saving (tr "workspace.header.saving")
                           :saved (tr "workspace.header.saved")
                           :retrying (tr "workspace.header.retrying")
                           :error (tr "workspace.header.save-error")
                           nil)}
            (case persistence-status
              :pending deprecated-icon/status-alert
              :saving deprecated-icon/status-alert
              :saved deprecated-icon/status-tick
              :retrying deprecated-icon/status-alert
              :error deprecated-icon/status-wrong
              nil)]
           [:div {:class (stl/css :file-name-label)} file-name]])]
       (when ^boolean shared?
         [:span {:class (stl/css :shared-badge)} deprecated-icon/library])
       [:div {:class (stl/css :menu-section)}
        [:> main-menu/menu* {:layout layout
                             :file file}]]])))
