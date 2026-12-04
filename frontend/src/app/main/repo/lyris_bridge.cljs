;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Lyris zero-backend RPC transport for embedded Penpot workspace.
;; Intercepts app.main.repo/cmd! and persists canonical Penpot documents & media
;; atomically through Lyris Desktop's loopback LocalDesktopAssetServer.

(ns app.main.repo.lyris-bridge
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cpc]
   [app.common.files.defaults :as cfd]
   [app.common.logging :as log]
   [app.common.time :as ct]
   [app.common.transit :as t]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.util.object :as obj]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]))

(log/set-level! :info)

(defonce lyris-team-id    (uuid/uuid "11111111-1111-4111-8111-111111111111"))
(defonce lyris-profile-id (uuid/uuid "22222222-2222-4222-8222-222222222222"))
(defonce lyris-project-id (uuid/uuid "33333333-3333-4333-8333-333333333333"))
(defonce default-file-id  (uuid/uuid "44444444-4444-4444-8444-444444444444"))

(defonce ^:private local-files (atom {}))
(defonce ^:private can-write*  (atom (:can-write (cf/lyris-boot))))

(defn set-can-write!
  [v]
  (reset! can-write* (boolean v)))

(defn can-write?
  []
  @can-write*)

(defn active-file-uuid
  []
  (let [{:keys [doc-id]} (cf/lyris-boot)]
    (or (some-> doc-id uuid/parse*)
        default-file-id)))

(defn- api-url
  [subpath]
  (let [{:keys [api-base]} (cf/lyris-boot)]
    (dm/str api-base subpath)))

(defn- project-doc-url
  [file-id]
  (let [{:keys [project-id]} (cf/lyris-boot)]
    (api-url (dm/str "/api/penpot/projects/"
                     (js/encodeURIComponent project-id)
                     "/docs/"
                     (js/encodeURIComponent (str file-id))))))

(defn- project-media-upload-url
  [filename mtype]
  (let [{:keys [project-id]} (cf/lyris-boot)]
    (api-url (dm/str "/api/penpot/projects/"
                     (js/encodeURIComponent project-id)
                     "/media?name="
                     (js/encodeURIComponent (or filename "image.png"))
                     "&mtype="
                     (js/encodeURIComponent (or mtype "image/png"))))))

(defn post-to-host!
  [payload]
  (try
    (when (and (some? js/window)
               (some? (.-parent js/window)))
      (let [{:keys [project-id host-origin]} (cf/lyris-boot)
            target-origin (if (and (string? host-origin) (not (str/blank? host-origin)))
                            host-origin
                            "*")
            msg (clj->js (merge {:source "lyris-penpot"
                                 :projectId project-id}
                                payload))]
        (.postMessage (.-parent js/window) msg target-origin)))
    (catch :default err
      (log/wrn :hint "post-to-host failed" :cause err))))

(def ^:private lyris-team-features
  #{"fdata/shape-data-type"
    "fdata/path-data"
    "styles/v2"
    "layout/grid"
    "components/v2"
    "plugins/runtime"
    "design-tokens/v1"
    "tokens/numeric-input"
    "variants/v1"
    "render-wasm/v1"
    "text-editor/v2"
    "text-editor-wasm/v1"})

(def ^:private lyris-file-features
  #{"fdata/shape-data-type"
    "fdata/path-data"
    "components/v2"
    "layout/grid"
    "design-tokens/v1"
    "variants/v1"})

(defn synthetic-profile
  []
  (let [{:keys [theme]} (cf/lyris-boot)
        now (ct/now)]
    {:id lyris-profile-id
     :fullname "Lyris 设计师"
     :email "designer@lyris.local"
     :lang "zh_cn"
     :theme (if (= "dark" theme) "dark" "light")
     :default-team-id lyris-team-id
     :default-project-id lyris-project-id
     :is-active true
     :is-muted false
     :created-at now
     :props {:renderer :wasm
             :onboarding-viewed true
             :onboarding-questions {:completed true}}}))

(defn synthetic-team
  []
  (let [now (ct/now)
        writable? @can-write*]
    {:id lyris-team-id
     :name "Lyris 商拍工作台"
     :is-default true
     :created-at now
     :modified-at now
     :features lyris-team-features
     :permissions {:type :membership
                   :is-owner writable?
                   :is-admin writable?
                   :can-edit writable?}}))

(defn synthetic-member
  []
  (let [writable? @can-write*]
    {:id lyris-profile-id
     :name "Lyris 设计师"
     :email "designer@lyris.local"
     :is-owner writable?
     :is-admin writable?
     :can-edit writable?}))

(defn synthetic-project
  []
  (let [{:keys [title]} (cf/lyris-boot)
        now (ct/now)]
    {:id lyris-project-id
     :team-id lyris-team-id
     :name (or title "Lyris 专业排版")
     :is-default true
     :is-pinned false
     :created-at now
     :modified-at now
     :count 1}))

(defn make-empty-file
  [file-id]
  (let [{:keys [title]} (cf/lyris-boot)
        now     (ct/now)
        page-id (uuid/next)
        data    (-> (ctf/make-file-data file-id page-id)
                    (assoc-in [:pages-index page-id :name] "主画板"))]
    {:id file-id
     :name (or title "Lyris 专业排版")
     :project-id lyris-project-id
     :team-id lyris-team-id
     :is-shared false
     :revn 0
     :vern 0
     :version cfd/version
     :created-at now
     :modified-at now
     :features lyris-file-features
     :migrations (d/ordered-set)
     :data data}))

(defn- promise->obs
  [p]
  (rx/create
   (fn [subscriber]
     (let [cancelled? (volatile! false)]
       (-> p
           (.then (fn [val]
                    (when-not @cancelled?
                      (rx/push! subscriber val)
                      (rx/end! subscriber))))
           (.catch (fn [err]
                     (when-not @cancelled?
                       (rx/error! subscriber err)))))
       (fn []
         (vreset! cancelled? true))))))

(defn- normalize-loaded-file
  [file file-id]
  (-> file
      (assoc :id file-id)
      (assoc :project-id lyris-project-id)
      (assoc :team-id lyris-team-id)
      (update :features #(into lyris-file-features %))
      (update :revn #(if (int? %) % 0))
      (update :vern #(if (int? %) % 0))
      (update :version #(or % cfd/version))))

(defn- fetch-or-init-file!
  [{:keys [id]}]
  (let [file-id (or id (active-file-uuid))
        url     (project-doc-url file-id)]
    (promise->obs
     (-> (js/fetch url #js {:method "GET"
                            :headers #js {"Accept" "application/transit+json, text/plain"}})
         (.then (fn [resp]
                  (cond
                    (= 200 (.-status resp))
                    (.then (.text resp)
                           (fn [txt]
                             (let [file (if (str/blank? txt)
                                          (make-empty-file file-id)
                                          (normalize-loaded-file (t/decode-str txt) file-id))]
                               (swap! local-files assoc file-id file)
                               file)))

                    (= 404 (.-status resp))
                    (let [file (make-empty-file file-id)]
                      (swap! local-files assoc file-id file)
                      file)

                    :else
                    (js/Promise.reject
                     (ex-info (dm/str "Failed to load local Penpot file (HTTP " (.-status resp) ")")
                              {:type :network :status (.-status resp)})))))))))

(defn- persist-file-snapshot!
  [file-id updated-file]
  (let [{:keys [project-id]} (cf/lyris-boot)
        url      (project-doc-url file-id)
        encoded  (t/encode-str updated-file)
        new-revn (:revn updated-file 0)]
    (-> (js/fetch url #js {:method "PUT"
                           :headers #js {"Content-Type" "application/transit+json; charset=utf-8"
                                         "X-Lyris-Project-Id" project-id
                                         "X-Lyris-Doc-Id" (str file-id)
                                         "X-Lyris-Revision" (str new-revn)}
                           :body encoded})
        (.then (fn [resp]
                 (if (.-ok resp)
                   (do
                     (swap! local-files assoc file-id updated-file)
                     (post-to-host! {:type "lyris-penpot-saved"
                                     :docId (str file-id)
                                     :revision new-revn})
                     {:id file-id
                      :revn new-revn
                      :lagged []})
                   (js/Promise.reject
                    (ex-info (dm/str "Local Penpot save rejected (HTTP " (.-status resp) ")")
                             {:type :persistence
                              :code (if (= 403 (.-status resp)) :read-only :save-failed)
                              :status (.-status resp)}))))))))

(defn- commit-and-persist-file!
  [{:keys [id revn changes] :as _params}]
  (if-not @can-write*
    (rx/throw (ex-info "Read-only session cannot save changes"
                       {:type :authorization
                        :code :read-only
                        :file-id id}))
    (let [file-id (or id (active-file-uuid))
          current (or (get @local-files file-id) (make-empty-file file-id))
          next-rev (inc (max (:revn current 0) (if (int? revn) revn 0)))
          updated (-> current
                      (update :data cpc/process-changes (vec changes) false)
                      (assoc :revn next-rev
                             :modified-at (ct/now)))]
      (promise->obs (persist-file-snapshot! file-id updated)))))

(defn- rename-local-file!
  [{:keys [id name]}]
  (if-not @can-write*
    (rx/throw (ex-info "Read-only session cannot rename file"
                       {:type :authorization :code :read-only}))
    (let [file-id (or id (active-file-uuid))
          current (or (get @local-files file-id) (make-empty-file file-id))
          updated (assoc current
                         :name (or name (:name current))
                         :revn (inc (:revn current 0))
                         :modified-at (ct/now))]
      (promise->obs
       (.then (persist-file-snapshot! file-id updated)
              (fn [_] updated))))))

(defn- read-blob-dimensions
  [blob]
  (if (fn? js/createImageBitmap)
    (-> (js/createImageBitmap blob)
        (.then (fn [bmp]
                 (let [w (.-width bmp)
                       h (.-height bmp)]
                   (when (fn? (.-close bmp)) (.close bmp))
                   {:width (max 1 (int w))
                    :height (max 1 (int h))})))
        (.catch (fn [_] {:width 1024 :height 1024})))
    (js/Promise.resolve {:width 1024 :height 1024})))

(defn upload-blob-as-media!
  [{:keys [file-id name content mtype]}]
  (let [{:keys [project-id]} (cf/lyris-boot)
        eff-mtype (or (not-empty mtype)
                      (not-empty (some-> content .-type))
                      "image/png")
        eff-name  (or (not-empty name) "image.png")
        url       (project-media-upload-url eff-name eff-mtype)]
    (-> (js/Promise.all #js [(read-blob-dimensions content)
                             (.arrayBuffer content)])
        (.then (fn [arr]
                 (let [dims (aget arr 0)
                       buf  (aget arr 1)]
                   (-> (js/fetch url #js {:method "POST"
                                          :headers #js {"Content-Type" eff-mtype
                                                        "X-Lyris-Project-Id" project-id}
                                          :body buf})
                       (.then (fn [resp]
                                (if (.-ok resp)
                                  (.json resp)
                                  (js/Promise.reject
                                   (ex-info (dm/str "Media upload failed (HTTP " (.-status resp) ")")
                                            {:type :persistence :status (.-status resp)})))))
                       (.then (fn [res]
                                (let [media-uuid (or (some-> (obj/get res "id") uuid/parse*)
                                                     (uuid/next))
                                      res-mtype  (or (obj/get res "mtype") eff-mtype)]
                                  {:id media-uuid
                                   :media-id media-uuid
                                   :file-id (or file-id (active-file-uuid))
                                   :name eff-name
                                   :width (:width dims)
                                   :height (:height dims)
                                   :mtype res-mtype
                                   :is-local true
                                   :created-at (ct/now)}))))))))))

(defn- upload-media-from-url!
  [{:keys [file-id name url]}]
  (-> (js/fetch url)
      (.then (fn [resp]
               (if (.-ok resp)
                 (.blob resp)
                 (js/Promise.reject
                  (ex-info (dm/str "Unable to fetch media URL (HTTP " (.-status resp) ")")
                           {:type :validation :code :unable-to-access-to-url})))))
      (.then (fn [blob]
               (upload-blob-as-media! {:file-id file-id
                                       :name (or name "lyris-image.png")
                                       :content blob
                                       :mtype (.-type blob)})))))

(defn- parse-font-variant-row
  [row]
  (let [id-u    (some-> (obj/get row "id") uuid/parse*)
        font-u  (some-> (obj/get row "fontId") uuid/parse*)
        woff2-u (some-> (obj/get row "woff2FileId") uuid/parse*)
        ttf-u   (some-> (obj/get row "ttfFileId") uuid/parse*)]
    (when (and id-u font-u)
      {:id id-u
       :team-id lyris-team-id
       :font-id font-u
       :font-family (obj/get row "fontFamily")
       :variant-name (or (obj/get row "variantName") "Regular")
       :font-weight (str (or (obj/get row "fontWeight") "400"))
       :font-style (or (obj/get row "fontStyle") "normal")
       :woff2-file-id woff2-u
       :ttf-file-id ttf-u})))

(defn- fetch-lyris-font-variants!
  []
  (promise->obs
   (-> (js/fetch (api-url "/api/fonts/catalog") #js {:method "GET"})
       (.then (fn [resp]
                (if (.-ok resp)
                  (.json resp)
                  #js [])))
       (.then (fn [items]
                (if (array? items)
                  (->> (array-seq items)
                       (keep parse-font-variant-row)
                       (vec))
                  [])))
       (.catch (fn [err]
                 (log/wrn :hint "failed to fetch Lyris commercial font catalog" :cause err)
                 [])))))

(defn get-cached-file
  [file-id]
  (get @local-files (or file-id (active-file-uuid))))

(defn- async-of
  "Emits `val` asynchronously on the microtask queue so Potok `(rx/merge (rx/of ...) stream-watcher)`
   pipelines finish subscribing before synthetic RPC responses arrive."
  [val]
  (promise->obs (js/Promise.resolve val)))

(defn handle-cmd!
  [id params]
  (case id
    :get-profile                    (async-of (synthetic-profile))
    :get-teams                      (async-of [(synthetic-team)])
    :get-team                       (async-of (synthetic-team))
    :get-team-info                  (async-of (synthetic-team))
    :get-team-members               (async-of [(synthetic-member)])
    :get-team-users                 (async-of [(synthetic-member)])
    :get-team-shared-files          (async-of [])
    :get-project                    (async-of (synthetic-project))
    :get-project-files              (async-of [(dissoc (or (get-cached-file (active-file-uuid))
                                                           (make-empty-file (active-file-uuid)))
                                                       :data)])
    :get-file                       (fetch-or-init-file! params)
    :update-file                    (commit-and-persist-file! params)
    :rename-file                    (rename-local-file! params)
    :upload-file-media-object       (promise->obs (upload-blob-as-media! params))
    :create-file-media-object-from-url (promise->obs (upload-media-from-url! params))
    :get-font-variants              (fetch-lyris-font-variants!)
    :get-file-libraries             (async-of [])
    :get-file-object-thumbnails     (async-of {})
    :get-file-fragment              (async-of {})
    :get-file-snapshots             (async-of [])
    :get-comment-threads            (async-of [])
    :get-unread-comment-threads     (async-of [])
    :get-profiles-for-file-comments (async-of [])
    :get-environment-data           (async-of {})
    :get-team-invitations           (async-of [])
    :get-webhooks                   (async-of [])
    :has-file-libraries             (async-of false)
    :update-profile-props           (async-of (synthetic-profile))
    (:create-file-object-thumbnail
     :upsert-file-object-thumbnail
     :delete-file-object-thumbnails
     :push-audit-events
     :check-nitrate-sso)
    (async-of (if (= id :check-nitrate-sso) {:authorized true} nil))

    (do
      (log/dbg :hint "lyris-bridge unhandled cmd (no-op)" :id id)
      (async-of nil))))
