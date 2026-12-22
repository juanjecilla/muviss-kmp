import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    // Its licensee reports (JS and Wasm) are part of About > Licenses (#615).
    id("muviss.licensee")
}

kotlin {
    // Warnings are errors, as in muviss.kmp.library (#485, #1738), for JS and Wasm alike.
    // `-PallowWarnings` switches it off for a local experiment, never for CI.
    compilerOptions {
        allWarningsAsErrors = !providers.gradleProperty("allowWarnings").isPresent
    }

    js {
        browser()
        binaries.executable()
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(projects.app.shared)

            implementation(libs.compose.ui)
        }
        // `webpack.config.d/copy-sqljs-wasm.js` needs `copy-webpack-plugin`
        // resolvable from this module's webpack execution context — see that
        // file for why (`sql-wasm.wasm` has to land at the site root for
        // `:core:database`'s web persistence driver to load it; see EPIC 13
        // and `docs/adr/0008-migration-baseline-and-deferred-web-persistence.md`).
        jsMain.dependencies {
            implementation(devNpm("copy-webpack-plugin", "14.0.0"))
        }
        wasmJsMain.dependencies {
            implementation(devNpm("copy-webpack-plugin", "14.0.0"))
        }
    }
}
