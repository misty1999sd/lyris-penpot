;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Lyris Desktop <-> Penpot bidirectional postMessage host bridge (lyris-penpot-v1).
;; Supports:
;;   - Live theme & canWrite synchronization
;;   - Studio card / template import -> native Penpot Frame + Image + Text layers
;;   - Selected layer/frame AI edit request -> 66code image generation -> layer insertion
;;   - Client-side WASM PNG preview sync back to Lyris node-flow canvas
;;   - Client-side layered PSD layer extraction via render-wasm

(ns app.main.lyris-host
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.logging :as log]
   [app.common.math :as mth]
   [app.common.render-wasm.wasm :as wasm-state]
   [app.common.types.fills :as types.fills]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.zoom :as dwz]
   [app.main.fonts :as fonts]
   [app.main.repo.lyris-bridge :as lyris-bridge]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [app.util.object :as obj]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(log/set-level! :info)

(defonce ^:private listener-installed? (atom false))
(defonce ^:private active-source-node-id (atom nil))
(defonce ^:private source-node->frame-id (atom {}))

(defn- bytes->base64
  [^js u8]
  (let [len (.-length u8)
        chunks #js []
        step 8192]
    (loop [i 0]
      (when (< i len)
        (let [end (min len (+ i step))
              sub (.subarray u8 i end)]
          (.push chunks (.apply js/String.fromCharCode nil sub))
          (recur end))))
    (js/btoa (.join chunks ""))))

(defn- parse-hex-and-alpha
  "Parses #RGB, #RRGGBB, or rgba(r,g,b,a) into {:hex \"#RRGGBB\" :alpha number} or nil."
  [raw]
  (when (and (string? raw) (not (str/blank? raw)))
    (let [s (str/trim raw)]
      (cond
        (or (= s "transparent") (= s "none"))
        nil

        (re-matches #"^#[0-9a-fA-F]{6}$" s)
        {:hex (str/upper s) :alpha 1.0}

        (re-matches #"^#[0-9a-fA-F]{3}$" s)
        (let [r (subs s 1 2)
              g (subs s 2 3)
              b (subs s 3 4)]
          {:hex (str/upper (str "#" r r g g b b)) :alpha 1.0})

        (re-matches #"^#[0-9a-fA-F]{8}$" s)
        (let [hex (str/upper (subs s 0 7))
              a   (/ (js/parseInt (subs s 7 9) 16) 255.0)]
          {:hex hex :alpha (max 0.0 (min 1.0 a))})

        :else
        (when-let [m (re-matches #"^rgba?\(\s*([0-9.]+)\s*,\s*([0-9.]+)\s*,\s*([0-9.]+)(?:\s*,\s*([0-9.]+))?\s*\)$" s)]
          (let [to-hex (fn [n]
                         (let [h (.toString (max 0 (min 255 (js/Math.round (js/parseFloat n)))) 16)]
                           (if (= 1 (count h)) (str "0" h) h)))
                hex (str/upper (str "#" (to-hex (nth m 1)) (to-hex (nth m 2)) (to-hex (nth m 3))))
                a   (if (nth m 4) (max 0.0 (min 1.0 (js/parseFloat (nth m 4)))) 1.0)]
            {:hex hex :alpha a}))))))

(def ^:private studio-font-family-map
  {"puhuiti"      "阿里巴巴普惠体 3.0"
   "sans"         "阿里巴巴普惠体 3.0"
   "smiley"       "得意黑"
   "display"      "得意黑"
   "din"          "DINish"
   "mono"         "DINish"
   "barlow"       "Barlow Condensed"
   "source-sans"  "思源黑体"
   "source-serif" "思源宋体"
   "serif"        "思源宋体"
   "misans"       "MiSans"
   "opposans"     "OPPO Sans 4.0"})

(defn- resolve-penpot-font
  [studio-font-key weight style]
  (let [target-family (or (get studio-font-family-map studio-font-key)
                          studio-font-key
                          "阿里巴巴普惠体 3.0")
        found         (or (fonts/find-font-family target-family)
                          (fonts/find-font-family "阿里巴巴普惠体 3.0")
                          (first @fonts/fonts))
        eff-weight    (str (or weight 700))
        eff-style     (if (= style "italic") "italic" "normal")
        variant       (when found
                        (or (fonts/find-closest-variant found eff-weight eff-style)
                            (fonts/get-default-variant found)))]
    (if found
      {:font-id (:id found)
       :font-family (:family found)
       :font-variant-id (or (:id variant) "normal-400")
       :font-weight (or (:weight variant) eff-weight)
       :font-style (or (:style variant) eff-style)}
      {:font-id "sourcesanspro"
       :font-family "sourcesanspro"
       :font-variant-id "regular"
       :font-weight eff-weight
       :font-style eff-style})))

(defn- make-text-content
  [{:keys [text font-key font-size font-weight font-style color align line-height letter-spacing strikethrough opacity]}]
  (let [font-attrs (resolve-penpot-font font-key font-weight font-style)
        parsed-clr (or (parse-hex-and-alpha color) {:hex "#111111" :alpha 1.0})
        eff-alpha  (* (:alpha parsed-clr) (if (number? opacity) opacity 1.0))
        lines      (str/split (or text "") #"\r?\n")
        paragraphs (mapv (fn [line]
                           {:type "paragraph"
                            :text-align (or align "left")
                            :text-direction "ltr"
                            :children
                            [(merge font-attrs
                                    {:text (if (empty? line) " " line)
                                     :font-size (str (max 8 (mth/round (or font-size 24))))
                                     :line-height (str (or line-height 1.2))
                                     :letter-spacing (str (or letter-spacing 0))
                                     :text-decoration (if strikethrough "line-through" "none")
                                     :text-transform "none"
                                     :fills [{:fill-color (:hex parsed-clr)
                                              :fill-opacity eff-alpha}]})]})
                         lines)]
    {:type "root"
     :vertical-align "center"
     :children [{:type "paragraph-set"
                 :children paragraphs}]}))

(defn- next-board-origin
  [state]
  (let [objects (dsh/lookup-page-objects state)
        frames  (->> (vals objects)
                     (filter #(and (cfh/frame-shape? %)
                                   (not= (:id %) uuid/zero))))]
    (if (empty? frames)
      [80 80]
      (let [max-x (reduce max 0 (map #(+ (:x % 0) (:width % 0)) frames))]
        [(+ max-x 120) 80]))))

(defn- fetch-and-upload-image!
  [file-id name url]
  (-> (js/fetch url)
      (.then (fn [resp]
               (if (.-ok resp)
                 (.blob resp)
                 (js/Promise.reject (js/Error. (str "Image fetch failed: " (.-status resp)))))))
      (.then (fn [blob]
               (lyris-bridge/upload-blob-as-media!
                {:file-id file-id
                 :name (or name "lyris-layer.png")
                 :content blob
                 :mtype (or (not-empty (.-type blob)) "image/png")})))))

(defn- import-studio-board!
  "Converts a Lyris Studio image card (plus Bento insets & layered texts) into a
   native editable Penpot Artboard (Frame + Image fills + Native Text shapes).
   If the same sourceNodeId already has a live frame on the current page, selects
   and focuses it instead of duplicating."
  [payload]
  (let [state       @st/state
        file-id     (or (:current-file-id state) (lyris-bridge/active-file-uuid))
        source-id   (obj/get payload "sourceNodeId")
        force-new?  (boolean (obj/get payload "forceNew"))
        objects     (dsh/lookup-page-objects state)
        existing-id (when (and source-id (not force-new?))
                      (let [fid (get @source-node->frame-id source-id)]
                        (when (and fid (contains? objects fid))
                          fid)))]
    (when source-id
      (reset! active-source-node-id source-id))
    (if existing-id
      (do
        (st/emit! (dws/select-shapes (d/ordered-set existing-id))
                  dwz/zoom-to-selected-shape)
        (lyris-bridge/post-to-host!
         {:type "lyris-penpot-board-imported"
          :frameId (str existing-id)
          :sourceNodeId source-id
          :reused true}))
      (let [board-title (or (obj/get payload "title") "电商精修画板")
            board-w     (max 200 (int (or (obj/get payload "width") 1024)))
            board-h     (max 200 (int (or (obj/get payload "height") 1024)))
            base-url    (obj/get payload "baseImageUrl")
            insets      (or (array-seq (obj/get payload "insets")) [])
            texts       (or (array-seq (obj/get payload "texts")) [])
            [fx fy]     (next-board-origin state)
            frame-id    (uuid/next)
            frame-shape (cts/setup-shape {:id frame-id
                                          :type :frame
                                          :name board-title
                                          :x fx
                                          :y fy
                                          :width board-w
                                          :height board-h
                                          :fills [{:fill-color "#FFFFFF" :fill-opacity 1.0}]})]
        (when source-id
          (swap! source-node->frame-id assoc source-id frame-id))
        (st/emit! (dwsh/add-shape frame-shape {:no-select? false :skip-edition? true}))
      (let [base-p (if (and (string? base-url) (not (str/blank? base-url)))
                     (-> (fetch-and-upload-image! file-id (str board-title "-主图") base-url)
                         (.then (fn [media]
                                  (let [bg-shape (cts/setup-shape
                                                  {:type :rect
                                                   :name "商品主图"
                                                   :x fx
                                                   :y fy
                                                   :width board-w
                                                   :height board-h
                                                   :parent-id frame-id
                                                   :frame-id frame-id
                                                   :fills (types.fills/create
                                                           {:fill-opacity 1.0
                                                            :fill-image {:width (:width media)
                                                                         :height (:height media)
                                                                         :mtype (:mtype media)
                                                                         :id (:id media)
                                                                         :keep-aspect-ratio true}})})]
                                    (st/emit! (dwsh/add-shape bg-shape {:no-select? true :skip-edition? true})))))
                         (.catch (fn [err] (log/wrn :hint "base image import failed" :cause err))))
                     (js/Promise.resolve nil))

            ;; Pre-fetch all Bento insets in parallel, then emit shapes strictly AFTER base image in z-order
            insets-fetch-p (js/Promise.all
                            (clj->js
                             (map-indexed
                              (fn [idx inset]
                                (let [u  (obj/get inset "url")
                                      rx (or (obj/get inset "x") 0)
                                      ry (or (obj/get inset "y") 0)
                                      rw (max 32 (or (obj/get inset "w") 200))
                                      rh (max 32 (or (obj/get inset "h") 200))
                                      r  (or (obj/get inset "borderRadius") 16)
                                      nm (or (obj/get inset "title") (str "拼贴细节 " (inc idx)))
                                      bc (parse-hex-and-alpha (obj/get inset "borderColor"))
                                      bw (or (obj/get inset "borderWidth") 0)]
                                  (if (and (string? u) (not (str/blank? u)))
                                    (-> (fetch-and-upload-image! file-id nm u)
                                        (.then (fn [media]
                                                 {:media media :rx rx :ry ry :rw rw :rh rh :r r :nm nm :bc bc :bw bw}))
                                        (.catch (fn [err]
                                                  (log/wrn :hint "inset import failed" :cause err)
                                                  nil)))
                                    (js/Promise.resolve nil))))
                              insets)))]
        (-> (js/Promise.all #js [base-p insets-fetch-p])
            (.then (fn [results]
                     (doseq [item (array-seq (aget results 1))]
                       (when item
                         (let [{:keys [media rx ry rw rh r nm bc bw]} item
                               shape (cts/setup-shape
                                      (cond-> {:type :rect
                                               :name nm
                                               :x (+ fx rx)
                                               :y (+ fy ry)
                                               :width rw
                                               :height rh
                                               :r1 r :r2 r :r3 r :r4 r
                                               :parent-id frame-id
                                               :frame-id frame-id
                                               :fills (types.fills/create
                                                       {:fill-opacity 1.0
                                                        :fill-image {:width (:width media)
                                                                     :height (:height media)
                                                                     :mtype (:mtype media)
                                                                     :id (:id media)
                                                                     :keep-aspect-ratio true}})}
                                        (and bc (pos? bw))
                                        (assoc :strokes [{:stroke-color (:hex bc)
                                                          :stroke-opacity (:alpha bc)
                                                          :stroke-width bw
                                                          :stroke-style :solid
                                                          :stroke-alignment :inner}])))]
                           (st/emit! (dwsh/add-shape shape {:no-select? true :skip-edition? true})))))
                     (doseq [[idx txt] (map-indexed vector texts)]
                       (let [rx  (or (obj/get txt "x") 24)
                             ry  (or (obj/get txt "y") 24)
                             rw  (max 32 (or (obj/get txt "w") 240))
                             rh  (max 20 (or (obj/get txt "h") 48))
                             nm  (or (obj/get txt "title") (str "文案层 " (inc idx)))
                             bg  (parse-hex-and-alpha (obj/get txt "bgColor"))
                             bc  (parse-hex-and-alpha (obj/get txt "borderColor"))
                             bw  (or (obj/get txt "borderWidth") 0)
                             rad (or (obj/get txt "borderRadius") 0)
                             px  (or (obj/get txt "paddingX") 0)
                             py  (or (obj/get txt "paddingY") 0)
                             op  (if (number? (obj/get txt "opacity")) (obj/get txt "opacity") 1.0)]
                         ;; Optional badge/pill background rectangle behind text
                         (when (or bg (and bc (pos? bw)))
                           (let [pill (cts/setup-shape
                                       (cond-> {:type :rect
                                                :name (str nm " · 底框")
                                                :x (+ fx rx)
                                                :y (+ fy ry)
                                                :width rw
                                                :height rh
                                                :r1 rad :r2 rad :r3 rad :r4 rad
                                                :opacity op
                                                :parent-id frame-id
                                                :frame-id frame-id
                                                :fills (if bg [{:fill-color (:hex bg) :fill-opacity (:alpha bg)}] [])}
                                         (and bc (pos? bw))
                                         (assoc :strokes [{:stroke-color (:hex bc)
                                                           :stroke-opacity (:alpha bc)
                                                           :stroke-width bw
                                                           :stroke-style :solid
                                                           :stroke-alignment :inner}])))]
                             (st/emit! (dwsh/add-shape pill {:no-select? true :skip-edition? true}))))
                         ;; Native editable Penpot Text shape
                         (let [content (make-text-content
                                        {:text (or (obj/get txt "text") "")
                                         :font-key (obj/get txt "fontFamily")
                                         :font-size (or (obj/get txt "fontSize") 28)
                                         :font-weight (or (obj/get txt "fontWeight") 700)
                                         :font-style (or (obj/get txt "fontStyle") "normal")
                                         :color (or (obj/get txt "color") "#FFFFFF")
                                         :align (or (obj/get txt "align") "left")
                                         :line-height (or (obj/get txt "lineHeight") 1.2)
                                         :letter-spacing (or (obj/get txt "letterSpacing") 0)
                                         :strikethrough (boolean (obj/get txt "strikethrough"))
                                         :opacity op})
                               tshape  (cts/setup-shape
                                        {:type :text
                                         :name nm
                                         :x (+ fx rx px)
                                         :y (+ fy ry py)
                                         :width (max 24 (- rw (* 2 px)))
                                         :height (max 18 (- rh (* 2 py)))
                                         :grow-type :fixed
                                         :parent-id frame-id
                                         :frame-id frame-id
                                         :content content})]
                           (st/emit! (dwsh/add-shape tshape {:no-select? true :skip-edition? true})))))
                     (st/emit! (dws/select-shapes (d/ordered-set frame-id))
                               dwz/zoom-to-selected-shape
                               ::dps/force-persist)
                     (lyris-bridge/post-to-host!
                      {:type "lyris-penpot-board-imported"
                       :frameId (str frame-id)
                       :sourceNodeId source-id})))))))))

(defn- resolve-target-frame
  "Returns selected shape (or enclosing frame / first top-level frame on page)."
  [state]
  (let [objects  (dsh/lookup-page-objects state)
        selected (dsh/lookup-selected state)
        first-id (first selected)
        sel-obj  (when first-id (get objects first-id))]
    (cond
      (some? sel-obj)
      (if (cfh/frame-shape? sel-obj)
        sel-obj
        (let [parent-frame (get objects (:frame-id sel-obj))]
          (if (and parent-frame (not= (:id parent-frame) uuid/zero))
            parent-frame
            sel-obj)))

      :else
      (->> (vals objects)
           (filter #(and (cfh/frame-shape? %)
                         (not= (:id %) uuid/zero)))
           (first)))))

(defn trigger-sync-preview!
  "Renders current artboard via Skia render-wasm and sends PNG back to Lyris node canvas."
  []
  (let [state (deref st/state)
        frame (resolve-target-frame state)]
    (if (and frame (wasm-state/ready?))
      (try
        (let [bytes (wasm.api/render-shape-pixels (:id frame) 1 :png)
              b64   (bytes->base64 bytes)]
          (lyris-bridge/post-to-host!
           {:type "lyris-penpot-sync-preview"
            :sourceNodeId @active-source-node-id
            :frameId (str (:id frame))
            :title (:name frame)
            :width (mth/round (:width frame 1024))
            :height (mth/round (:height frame 1024))
            :pngDataUrl (str "data:image/png;base64," b64)}))
        (catch :default err
          (log/error :hint "sync preview render failed" :cause err)
          (lyris-bridge/post-to-host! {:type "lyris-penpot-error" :message (str "预览渲染失败: " err)})))
      (lyris-bridge/post-to-host!
       {:type "lyris-penpot-error"
        :message "当前画布暂无可同步的画板或渲染引擎未就绪"}))))

(defn trigger-ai-edit!
  "Exports currently selected shape/frame PNG and requests Lyris 66code AI image edit."
  [mode]
  (let [state    (deref st/state)
        objects  (dsh/lookup-page-objects state)
        selected (dsh/lookup-selected state)
        shape    (or (some-> (first selected) objects)
                     (resolve-target-frame state))]
    (if (and shape (wasm-state/ready?))
      (try
        (let [bytes (wasm.api/render-shape-pixels (:id shape) 1 :png)
              b64   (bytes->base64 bytes)]
          (lyris-bridge/post-to-host!
           {:type "lyris-penpot-ai-edit"
            :mode (or mode "relight")
            :shapeId (str (:id shape))
            :frameId (str (if (cfh/frame-shape? shape) (:id shape) (:frame-id shape)))
            :name (:name shape)
            :width (mth/round (:width shape 1024))
            :height (mth/round (:height shape 1024))
            :pngDataUrl (str "data:image/png;base64," b64)}))
        (catch :default err
          (log/error :hint "AI edit snapshot failed" :cause err)))
      (lyris-bridge/post-to-host!
       {:type "lyris-penpot-error"
        :message "请先在画布中选中一个图片层或画板"}))))

(defn trigger-export-psd!
  "Walks the active artboard child tree, renders each layer via Skia render-wasm,
   and hands structured layer PNGs to Lyris Host to package a real multi-layer .psd."
  []
  (let [state   (deref st/state)
        objects (dsh/lookup-page-objects state)
        frame   (resolve-target-frame state)]
    (if (and frame (wasm-state/ready?))
      (try
        (let [fx       (:x frame 0)
              fy       (:y frame 0)
              fw       (max 1 (mth/round (:width frame 1024)))
              fh       (max 1 (mth/round (:height frame 1024)))
              comp-png (bytes->base64 (wasm.api/render-shape-pixels (:id frame) 1 :png))
              children (->> (cfh/get-children objects (:id frame))
                            (mapv (fn [child]
                                    (let [png-b64 (try
                                                    (bytes->base64 (wasm.api/render-shape-pixels (:id child) 1 :png))
                                                    (catch :default _ nil))]
                                      {:id (str (:id child))
                                       :name (or (:name child) (name (:type child)))
                                       :type (name (:type child))
                                       :left (mth/round (- (:x child fx) fx))
                                       :top (mth/round (- (:y child fy) fy))
                                       :width (max 1 (mth/round (:width child 1)))
                                       :height (max 1 (mth/round (:height child 1)))
                                       :opacity (if (number? (:opacity child)) (:opacity child) 1.0)
                                       :hidden (boolean (:hidden child))
                                       :pngBase64 png-b64})))
                            (filterv :pngBase64))]
          (lyris-bridge/post-to-host!
           {:type "lyris-penpot-export-psd"
            :title (or (:name frame) "lyris-design")
            :width fw
            :height fh
            :compositePngBase64 comp-png
            :layers children}))
        (catch :default err
          (log/error :hint "PSD layer extraction failed" :cause err)
          (lyris-bridge/post-to-host! {:type "lyris-penpot-error" :message (str "分层 PSD 导出失败: " err)})))
      (lyris-bridge/post-to-host!
       {:type "lyris-penpot-error"
        :message "请先创建或选中一个画板后再导出分层 PSD"}))))

(defn trigger-exit-to-studio!
  []
  (st/emit! ::dps/force-persist)
  (lyris-bridge/post-to-host! {:type "lyris-penpot-exit"}))

(defn- insert-ai-image!
  [payload]
  (let [state    (deref st/state)
        file-id  (or (:current-file-id state) (lyris-bridge/active-file-uuid))
        url      (obj/get payload "imageUrl")
        name     (or (obj/get payload "name") "Lyris AI 生成层")
        frame-id (or (some-> (obj/get payload "frameId") uuid/parse*)
                     (some-> (resolve-target-frame state) :id))
        objects  (dsh/lookup-page-objects state)
        frame    (when frame-id (get objects frame-id))]
    (when (and (string? url) (not (str/blank? url)))
      (-> (fetch-and-upload-image! file-id name url)
          (.then (fn [media]
                   (let [x     (if frame (:x frame 0) 100)
                         y     (if frame (:y frame 0) 100)
                         w     (if frame (:width frame (:width media)) (:width media))
                         h     (if frame (:height frame (:height media)) (:height media))
                         shape (cts/setup-shape
                                (cond-> {:type :rect
                                         :name name
                                         :x x
                                         :y y
                                         :width w
                                         :height h
                                         :fills (types.fills/create
                                                 {:fill-opacity 1.0
                                                  :fill-image {:width (:width media)
                                                               :height (:height media)
                                                               :mtype (:mtype media)
                                                               :id (:id media)
                                                               :keep-aspect-ratio true}})}
                                  (and frame (not= (:id frame) uuid/zero))
                                  (assoc :parent-id (:id frame) :frame-id (:id frame))))]
                     (st/emit! (dwsh/add-shape shape {:no-select? false :skip-edition? true})
                               ::dps/force-persist)
                     (lyris-bridge/post-to-host!
                      {:type "lyris-penpot-image-inserted"
                       :shapeId (str (:id shape))}))))
          (.catch (fn [err]
                    (log/error :hint "insert AI image failed" :cause err)
                    (lyris-bridge/post-to-host!
                     {:type "lyris-penpot-error"
                      :message (str "AI 图片回插失败: " err)})))))))

(defn- apply-live-theme!
  [theme]
  (let [eff (if (= theme "dark") "dark" "light")
        cls (if (= eff "dark") "default" "light")
        body (.querySelector js/document "body")]
    (when body
      (.removeAttribute body "class")
      (.add (.-classList body) cls))
    (st/emit! (fn [state]
                (assoc-in state [:profile :theme] eff)))))

(defn- apply-can-write!
  [writable?]
  (let [w (boolean writable?)]
    (lyris-bridge/set-can-write! w)
    (st/emit! (fn [state]
                (-> state
                    (assoc-in [:permissions :can-edit] w)
                    (assoc-in [:current-team :permissions :can-edit] w)
                    (assoc-in [:teams lyris-bridge/lyris-team-id :permissions :can-edit] w))))))

(defn- handle-host-message!
  [^js event]
  (let [data (.-data event)]
    (when (and (some? data)
               (= "lyris-host" (obj/get data "source")))
      (let [msg-type (obj/get data "type")]
        (case msg-type
          "lyris-penpot-theme"
          (apply-live-theme! (obj/get data "theme"))

          "lyris-penpot-set-can-write"
          (apply-can-write! (obj/get data "canWrite"))

          "lyris-penpot-import-board"
          (import-studio-board! data)

          "lyris-penpot-insert-image"
          (insert-ai-image! data)

          "lyris-penpot-request-preview"
          (trigger-sync-preview!)

          "lyris-penpot-request-psd"
          (trigger-export-psd!)

          "lyris-penpot-force-save"
          (st/emit! ::dps/force-persist)

          nil)))))

(defn- handle-global-keydown!
  [^js event]
  ;; Alt+E quickly toggles back to the Lyris AI node canvas
  (when (and (.-altKey event)
             (= "e" (str/lower (or (.-key event) ""))))
    (.preventDefault event)
    (trigger-exit-to-studio!)))

(defn initialize
  []
  (ptk/reify ::initialize
    ptk/WatchEvent
    (watch [_ _ stream]
      (if-not cf/lyris-embedded?
        (rx/empty)
        (do
          (when (compare-and-set! listener-installed? false true)
            (.addEventListener js/window "message" handle-host-message!)
            (.addEventListener js/window "keydown" handle-global-keydown!)
            ;; Expose clean debug/E2E hook on window for automated acceptance tests
            (obj/set! js/window "__LYRIS_PENPOT_API__"
                      #js {:importBoard import-studio-board!
                           :syncPreview trigger-sync-preview!
                           :exportPsd trigger-export-psd!
                           :triggerAiEdit trigger-ai-edit!
                           :exitToStudio trigger-exit-to-studio!
                           :setCanWrite apply-can-write!
                           :isWasmReady (fn [] (boolean (wasm-state/ready?)))
                           :getShapeCount (fn []
                                            (let [objs (dsh/lookup-page-objects @st/state)]
                                              (max 0 (dec (count objs)))))
                           :createTestText (fn [txt]
                                             (let [state @st/state
                                                   [fx fy] (next-board-origin state)
                                                   fid (uuid/next)
                                                   tid (uuid/next)
                                                   fshape (cts/setup-shape
                                                           {:id fid :type :frame :name "验收画板"
                                                            :x fx :y fy :width 800 :height 800
                                                            :fills [{:fill-color "#FFFFFF" :fill-opacity 1.0}]})
                                                   tshape (cts/setup-shape
                                                           {:id tid :type :text :name "验收文案"
                                                            :x (+ fx 60) :y (+ fy 80) :width 680 :height 120
                                                            :grow-type :fixed
                                                            :parent-id fid :frame-id fid
                                                            :content (make-text-content
                                                                      {:text (or txt "LYRIS PENPOT 实测")
                                                                       :font-key "puhuiti"
                                                                       :font-size 48
                                                                       :font-weight 700
                                                                       :color "#111111"
                                                                       :align "left"})})]
                                               (st/emit! (dwsh/add-shape fshape {:no-select? true :skip-edition? true})
                                                         (dwsh/add-shape tshape {:no-select? true :skip-edition? true})
                                                         (dws/select-shapes (d/ordered-set fid))
                                                         dwz/zoom-to-selected-shape
                                                         ::dps/force-persist)
                                               (str fid)))
                           :getAllTextContent (fn []
                                                (let [objs (dsh/lookup-page-objects @st/state)]
                                                  (->> (vals objs)
                                                       (filter cfh/text-shape?)
                                                       (mapcat (fn [s]
                                                                 (for [ps (get-in s [:content :children])
                                                                       p  (:children ps)
                                                                       c  (:children p)]
                                                                   (:text c))))
                                                       (str/join "\n"))))}))
          (->> stream
               (rx/filter (ptk/type? ::dw/workspace-initialized))
               (rx/take 1)
               (rx/delay 150)
               (rx/tap (fn [_]
                         (lyris-bridge/post-to-host!
                          {:type "lyris-penpot-ready"
                           :docId (str (lyris-bridge/active-file-uuid))
                           :wasmReady (boolean (wasm-state/ready?))})))
               (rx/ignore)))))))
