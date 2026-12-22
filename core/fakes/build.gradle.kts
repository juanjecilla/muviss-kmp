plugins {
    id("muviss.kmp.library")
}

// The fakes a test needs without a screen. `:core:testing` uses Compose in its common code, and a module
// with no UI that reaches it cannot run its Wasm browser tests: Skiko lands on the test classpath, but its
// loader is only copied into a bundle that has Compose resources (#1318). So nothing here may bring in
// Compose. `:core:testing` exposes this module, so a test that depends on that one has these too.
kotlin {
    sourceSets {
        commonMain.dependencies {
            // `FakeClock` implements `AppClock` and `FakeFeatureFlags` implements `FeatureFlags`.
            // `:core:common` may never take this module as a dependency: that would close a cycle.
            api(projects.core.common)
            implementation(libs.kotlinx.coroutinesCore)
        }
    }
}
