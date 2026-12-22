// #172: the co-watch UI test bundle pulls Node core modules into the browser
// build (`os`, `path`) through the test classpath. Webpack 5 no longer polyfills
// them, so the test bundle failed to resolve them. Neither module is used at
// runtime in the browser, so they resolve to empty modules here. Same approach
// as app/webApp's copy-sqljs-wasm.js, which does this for the app bundle.
config.resolve = config.resolve || {};
config.resolve.fallback = Object.assign({}, config.resolve.fallback, {
    os: false,
    path: false,
});
