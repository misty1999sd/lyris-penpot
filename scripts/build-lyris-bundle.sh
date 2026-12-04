#!/usr/bin/env bash
set -euo pipefail

# Build standalone offline static bundle of Lyris-Penpot (2.19.5 fork)
# Output: dist-lyris-penpot/ (ready to be served under /penpot/ in Lyris Desktop)

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
FRONTEND_DIR="${ROOT_DIR}/frontend"
OUT_DIR="${ROOT_DIR}/dist-lyris-penpot"

export NODE_ENV=production
export VERSION="${VERSION:-2.19.5-lyris}"
export VERSION_TAG="${VERSION_TAG:-2.19.5-lyris}"
export ASSET_PATH="${ASSET_PATH:-/penpot/js}"
export WORKER_ASSET_PATH="${WORKER_ASSET_PATH:-/penpot/js/worker}"
export PENPOT_BUILD_OPTIMIZATIONS="${PENPOT_BUILD_OPTIMIZATIONS:-advanced}"

if [ -d "/home/antigravity/.local/clojure/bin" ]; then
  export PATH="/home/antigravity/.local/clojure/bin:${PATH}"
fi

cd "${FRONTEND_DIR}"

if [ ! -f "resources/public/js/render-wasm.wasm" ] || [ ! -f "src/app/render_wasm/api/shared.js" ]; then
  echo "ERROR: render-wasm artifacts missing. Run render-wasm/build frontend first." >&2
  exit 1
fi

echo "==> [1/4] Building frontend static assets (CSS, SVG sprites, translations, HTML templates)..."
mkdir -p resources/public/css resources/public/js/worker
if [ -f "packages/ui/dist/ui.css" ]; then
  cp packages/ui/dist/ui.css resources/public/css/ui.css
fi
SKIP_FONT_PREVIEW_SPRITE=1 pnpm run build:app:assets

echo "==> [2/4] Compiling ClojureScript release bundle (main + worker)..."
clojure -M:dev:shadow-cljs release main worker

echo "==> [3/4] Bundling JS external libs..."
pnpm run build:app:libs

echo "==> [4/4] Assembling slimmed dist-lyris-penpot/ static bundle..."
rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}"
rsync -a \
  --exclude='*.map' \
  --exclude='wasm-playground/' \
  --exclude='fonts/fonts-preview-sprite.svg' \
  --exclude='images/features/' \
  --exclude='images/thumbnails/' \
  --exclude='images/form/' \
  --exclude='images/email/' \
  --exclude='images/on-*.gif' \
  --exclude='images/login-*' \
  --exclude='images/onboarding-*' \
  --exclude='images/registration-*' \
  --exclude='images/walkthrough-*' \
  --exclude='images/hands-on-*' \
  --exclude='images/beta-*' \
  --exclude='images/penpot-*' \
  --exclude='images/deco-*' \
  --exclude='challenge.html' \
  --exclude='render.html' \
  --exclude='rasterizer.html' \
  resources/public/ "${OUT_DIR}/"

# Keep only zh_cn, zh_hant, and en translations to trim installer size
find "${OUT_DIR}/js" -maxdepth 1 -name 'translation.*.js' \
  ! -name 'translation.en.js' \
  ! -name 'translation.zh_cn.js' \
  ! -name 'translation.zh_hant.js' \
  -delete

# Install Lyris embedded runtime config.js
cp resources/lyris-config.js "${OUT_DIR}/js/config.js"

# Rewrite any absolute CSS url("/images/...") -> url("../images/...") for clean /penpot/ subpath hosting
node -e '
const fs = require("node:fs");
const path = require("node:path");
const cssPath = path.join(process.argv[1], "css", "main.css");
if (fs.existsSync(cssPath)) {
  const src = fs.readFileSync(cssPath, "utf8");
  const patched = src
    .replace(/url\(\s*"\/images\//g, "url(\"../images/")
    .replace(/url\(\s*'\''\/images\//g, "url('\''../images/")
    .replace(/url\(\s*\/images\//g, "url(../images/");
  fs.writeFileSync(cssPath, patched, "utf8");
}
' "${OUT_DIR}"

echo "==> Done! Bundle size:"
du -sh "${OUT_DIR}"
ls -lh "${OUT_DIR}/index.html" "${OUT_DIR}/js/config.js" "${OUT_DIR}/js/render-wasm.wasm" "${OUT_DIR}/js/main.js" "${OUT_DIR}/js/worker/main.js"
