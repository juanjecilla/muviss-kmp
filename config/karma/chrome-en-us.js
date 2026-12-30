// Karma runs every browser test (jsBrowserTest, wasmJsBrowserTest) in a
// Chrome pinned to en-US. Compose Resources picks `values-<lang>` from the
// browser's language, and the host's language is whatever the developer or CI
// runner speaks: a Spanish browser asks karma for `values-es/strings.commonMain.cvr`,
// which karma does not serve, and the test fails with MissingResourceException
// (#1294). The JVM and iOS tests are pinned to en-US the same way
// (muviss.kmp.compose), and a test about another locale sets it itself.
//
// Kotlin's karma.config.d convention: this file is appended to the generated
// karma config (see muviss.kmp.library's `useConfigDirectory`).
config.set({
    browsers: ['ChromeHeadlessEnUS'],
    customLaunchers: {
        ChromeHeadlessEnUS: {
            base: 'ChromeHeadless',
            flags: ['--lang=en-US', '--accept-lang=en-US'],
        },
    },
});
