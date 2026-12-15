// Test-bundle stand-in for Skiko's ESM loader (#1295).
//
// Modules without Compose UI (the domain modules, lib:shimmer) reach Skiko only
// through the test classpath (`compose-ui-graphics` via :core:testing), and
// Skiko's real `skiko.mjs` is copied into a test package only when the module
// has Compose resources. Without it webpack fails with
// "Can't resolve './skiko.mjs'" and the bundle never runs. These tests never
// render, so the stand-in only has to satisfy what skiko-kjs reads at module
// init: `skikoApi`'s callback-scope hooks (the wrapper captures them as values).
// Nothing else is called. JS only (muviss.kmp.library). Modules that do render (the ones with the compose
// plugin) keep Skiko's own file; muviss.kmp.library adds this stub only where
// the compose plugin is absent.
const noop = () => undefined;

export const skikoApi = {
    _createLocalCallbackScope: noop,
    _releaseLocalCallbackScope: noop,
    _registerCallback: noop,
};
export default undefined;
