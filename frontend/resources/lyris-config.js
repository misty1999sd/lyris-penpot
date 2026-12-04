// Lyris Desktop Embedded Penpot Runtime Configuration (MPL-2.0)
(function () {
  var params = new URLSearchParams(window.location.search || '');
  var publicUri = new URL('./', window.location.href).toString();
  var canWriteRaw = params.get('canWrite');
  var canWrite = canWriteRaw === null ? true : canWriteRaw !== 'false' && canWriteRaw !== '0';
  var theme = params.get('theme') === 'light' ? 'light' : 'dark';
  var projectId = params.get('projectId') || params.get('project') || 'default';
  var docId = params.get('docId') || '44444444-4444-4444-8444-444444444444';
  var title = params.get('title') || 'Lyris 专业排版';
  var hostOrigin = params.get('hostOrigin') || window.location.origin;

  window.lyrisPenpotEmbedded = true;
  window.__LYRIS_PENPOT_BOOT__ = {
    projectId: projectId,
    docId: docId,
    title: title,
    canWrite: canWrite,
    theme: theme,
    hostOrigin: hostOrigin,
    apiBase: window.location.origin,
  };

  window.penpotPublicURI = publicUri;
  window.penpotFlags = [
    'disable-onboarding',
    'disable-telemetry',
    'disable-google-fonts-provider',
    'disable-registration',
    'disable-login-with-password',
    'disable-dashboard-templates-section',
    'disable-admin-console',
    'disable-subscriptions',
    'disable-user-feedback',
    'disable-plugins-runtime',
    'disable-feature-plugins-runtime',
    'enable-hide-release-modal',
    'enable-feature-render-wasm',
    'enable-render-wasm-dpr',
    'enable-export-file-v3',
    'enable-background-blur',
    'enable-stroke-path',
    'enable-stroke-per-side',
  ].join(' ');
})();
