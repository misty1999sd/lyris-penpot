import * as h from "./_helpers.js";

await h.ensureDirectories();
await h.compileStyles();
await h.copyAssets();
if (process.env.SKIP_FONT_PREVIEW_SPRITE !== "1") {
  await h.compileFontsPreviewSprite();
}
await h.copyWasmPlayground();
await h.compileSvgSprites();
await h.compileTranslations();
await h.compileTemplates();
await h.compilePolyfills();
