import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import java.util.Properties

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    // Its licensee reports (JS and Wasm) are part of About > Licenses (#615).
    id("muviss.licensee")
    id("muviss.version")
}

kotlin {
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

// -----------------------------------------------------------------------
// Source maps for web crash reports (#161). A production bundle is minified, so without its maps a stack trace in
// Sentry shows webpack's mangled names and columns. `uploadWebSourceMaps` sends each target's production maps with
// `sentry-cli`, stamped with the `release` and `dist` the browser SDK reports (`WebSourceMaps`, which says why they
// must match).
//
// Off unless `SENTRY_AUTH_TOKEN`, `SENTRY_ORG` and `SENTRY_PROJECT` are all present (env or local.properties), as the
// Android upload is: a fresh clone and CI's per-PR builds have none, and the tasks then do nothing and touch no network.
// It is not part of `assemble` or `check`; run it after the distribution it uploads:
//   ./gradlew :app:webApp:jsBrowserDistribution :app:webApp:uploadWebSourceMaps
// `sentry-cli` has to be on the PATH. The token reaches it through the environment, never its arguments.
// -----------------------------------------------------------------------
val localProperties =
    Properties().apply {
        val file = rootProject.file("local.properties")
        if (file.exists()) file.inputStream().use { load(it) }
    }

fun sentrySetting(key: String): String? = localProperties.getProperty(key)?.takeIf { it.isNotBlank() } ?: System.getenv(key)?.takeIf { it.isNotBlank() }

val sentryAuthToken: String? = sentrySetting("SENTRY_AUTH_TOKEN")
val sentryOrg: String? = sentrySetting("SENTRY_ORG")
val sentryProject: String? = sentrySetting("SENTRY_PROJECT")
val uploadSourceMaps = WebSourceMaps.isConfigured(sentryAuthToken, sentryOrg, sentryProject)
val webRelease = WebSourceMaps.releaseOf(muvissVersion.name, muvissVersion.code)
val webDist = muvissVersion.code

// One per target; the distribution directories are the ones the CI "Production ... distribution" steps build.
val sourceMapTargets = mapOf("Js" to "js", "Wasm" to "wasmJs")
val uploadTasks = sourceMapTargets.map { (label, target) ->
    val distribution = "${target}BrowserDistribution"
    val directory = layout.buildDirectory.dir("dist/$target/productionExecutable")
    tasks.register<Exec>("upload${label}SourceMaps") {
        group = "publishing"
        description = "Uploads the $target production bundle's source maps to Sentry (#161). Does nothing without SENTRY_AUTH_TOKEN, SENTRY_ORG and SENTRY_PROJECT."
        mustRunAfter(distribution)
        val dir = directory.get().asFile
        val configured = uploadSourceMaps
        onlyIf {
            configured && dir.isDirectory && WebSourceMaps.hasMaps(dir.walkTopDown().filter { it.isFile }.map { it.name }.toList())
        }
        if (uploadSourceMaps) {
            commandLine(WebSourceMaps.uploadArguments(sentryOrg!!, sentryProject!!, webRelease, webDist, dir.absolutePath))
            environment("SENTRY_AUTH_TOKEN", sentryAuthToken!!)
        } else {
            commandLine("true")
        }
    }
}

tasks.register("uploadWebSourceMaps") {
    group = "publishing"
    description = "Uploads both web targets' production source maps to Sentry (#161), when Sentry is configured."
    dependsOn(uploadTasks)
}
