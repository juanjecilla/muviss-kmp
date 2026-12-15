// Compose Resources are fetched by the test bundle from `./composeResources/...`,
// which resolves to `/composeResources/...` on karma's own origin. Kotlin's
// generated karma config serves only the test bundle, so every string lookup
// 404s and the test fails with MissingResourceException (the same symptom as
// the locale pin in chrome-en-us.js, which is why both files exist). Serve the
// package's `kotlin/composeResources` tree (karma's basePath is the package
// directory, JS and Wasm alike) and map the URL the bundle asks for onto it.
config.files = config.files || [];
config.files.push({
    pattern: 'kotlin/composeResources/**/*',
    included: false,
    served: true,
    watched: false,
});
config.proxies = Object.assign({}, config.proxies, {
    '/composeResources/': '/base/kotlin/composeResources/',
});
