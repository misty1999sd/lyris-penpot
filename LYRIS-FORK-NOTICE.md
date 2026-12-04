# Lyris-Penpot Fork Notice (MPL-2.0)

This repository (`misty1999sd/lyris-penpot`) is a derivative fork of [Penpot](https://github.com/penpot/penpot) pinned at upstream release tag **`2.19.5`** (`eaac3f58c42a56943c9e8e2ed4aedf580d4542dd`), adapted as a zero-backend embedded professional vector & layout editor kernel for Lyris Desktop.

All modified and newly added files under this repository remain licensed under the **Mozilla Public License, v. 2.0 (MPL-2.0)** — see [`LICENSE`](./LICENSE).

## Summary of Modifications Relative to Upstream `2.19.5`

1. **Zero-Backend Host Bridge (`frontend/src/app/main/repo/lyris_bridge.cljs`, `frontend/src/app/main/repo.cljs`)**:
   - Intercepts `app.main.repo/cmd!` when `window.lyrisPenpotEmbedded === true`.
   - Persists canonical Penpot documents and media locally via Lyris loopback storage (`/api/penpot/*`) instead of requiring Penpot backend / PostgreSQL / Redis.
   - Maps `canWrite` permissions from Lyris host so read-only sessions cannot persist changes.
2. **Embedded Workspace Bootstrap & WebSocket Disablement (`frontend/src/app/main/data/websocket.cljs`, `frontend/src/app/main/ui/routes.cljs`, `frontend/src/app/config.cljs`)**:
   - Disables WebSocket notifications, SaaS onboarding, telemetry, registration/login, and external Google Fonts when running embedded.
   - Boots directly into `:workspace` in `zh_cn` locale with synced light/dark theme.
3. **Commercial CJK Font Bridge for Skia WASM (`frontend/src/app/main/fonts.cljs`, `frontend/src/app/render_wasm/api/fonts.cljs`)**:
   - Registers Lyris commercial-free fonts (`:lyris` backend) into both browser CSS and Skia WASM via `/api/fonts/catalog` and `/api/fonts/ttf/:fontId/:variant`.
4. **Lyris Host Bidirectional Bridge & Workspace Toolbar (`frontend/src/app/main/ui/workspace/left_header.cljs`, `frontend/src/app/main/ui/workspace/right_header.cljs`, `frontend/src/app/main/lyris_host.cljs`)**:
   - Adds `postMessage` protocol (`lyris-penpot-v1`) for receiving initial studio cards/templates, triggering host AI image editing (`lyris-penpot-ai-edit`), exporting layered PSD data, and syncing PNG previews back to Lyris node canvas.
5. **Reproducible Static Bundle Build (`docker/Dockerfile.lyris-builder`, `scripts/build-lyris-bundle.sh`)**:
   - Compiles `render-wasm` + ClojureScript frontend release bundle for offline local embedding.
