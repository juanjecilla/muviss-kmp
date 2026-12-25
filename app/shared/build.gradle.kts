import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import java.util.Properties

plugins {
    id("muviss.kmp.compose")
    // Its licensee report is the iOS framework's runtime graph (About > Licenses, #615).
    id("muviss.licensee")
}

// Sentry DSN is read from local.properties (gitignored) or the SENTRY_DSN env
// var and baked into a generated constant, same mechanism as the TMDB key in
// :core:network (see ADR 0007). Left blank, CrashReporter.init() no-ops.
val sentryDsn: String = run {
    val props = Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { props.load(it) }
    props.getProperty("SENTRY_DSN") ?: System.getenv("SENTRY_DSN") ?: ""
}

// The `environment` Sentry files an event under, so a developer's crash on a
// debug build never lands among production ones. `SENTRY_ENVIRONMENT` in
// local.properties or the environment wins; otherwise a build that asked for a
// release artefact (a `*Release*` / `bundle*` / `package*Distribution` task, or
// Xcode's `CONFIGURATION=Release` when it drives the shared framework) is
// `production`, and everything else is `development`. Guessing from task names
// is a heuristic and it is deliberately the default only — CI's release job can
// pin it explicitly — but the failure mode is benign: a mislabelled
// environment, not a lost report. Read at configuration time, which the
// configuration cache is fine with (the requested task names are part of its key).
val sentryEnvironment: String = run {
    val props = Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { props.load(it) }
    val explicit = (props.getProperty("SENTRY_ENVIRONMENT") ?: System.getenv("SENTRY_ENVIRONMENT"))?.takeIf { it.isNotBlank() }
    val releaseRequested = gradle.startParameter.taskNames.any { task ->
        val name = task.substringAfterLast(':')
        name.contains("release", ignoreCase = true) ||
            name.startsWith("bundle") ||
            (name.startsWith("package") && name.contains("Distribution")) ||
            name.startsWith("createReleaseDistributable")
    } || System.getenv("CONFIGURATION").equals("Release", ignoreCase = true)
    explicit ?: if (releaseRequested) "production" else "development"
}

val buildConfigDir = layout.buildDirectory.dir("generated/muvissBuildConfig/commonMain/kotlin")

val generateBuildConfig = tasks.register("generateBuildConfig") {
    val outDir = buildConfigDir
    val dsn = sentryDsn
    val environment = sentryEnvironment
    // Declared as inputs so a changed DSN or environment regenerates the file: with
    // outputs alone Gradle called the task up to date and kept the old constants.
    inputs.property("sentryDsn", dsn)
    inputs.property("sentryEnvironment", environment)
    outputs.dir(outDir)
    doLast {
        val target = outDir.get()
            .file("com/codingpit/muviss/MuvissBuildConfig.kt").asFile
        target.parentFile.mkdirs()
        target.writeText(
            """
            package com.codingpit.muviss

            internal object MuvissBuildConfig {
                const val SENTRY_DSN: String = "$dsn"
                const val SENTRY_ENVIRONMENT: String = "$environment"
            }
            """.trimIndent() + "\n",
        )
    }
}

kotlin {
    // iOS framework consumed by the Xcode app.
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Shared"
            isStatic = true
        }
        // Release frameworks ship without DWARF line tables, so the app's dSYM
        // symbolicates Kotlin frames to a symbol and no file or line (WS3, the
        // iOS dSYM upload). Light debug info adds the line tables only.
        target.binaries.getFramework(NativeBuildType.RELEASE).freeCompilerArgs += "-Xadd-light-debug=enable"
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(generateBuildConfig)
        }
        commonMain.dependencies {
            implementation(projects.core.common)
            implementation(projects.core.designsystem)
            implementation(projects.core.network)
            implementation(projects.core.remoteconfig)
            implementation(projects.core.secrets)
            implementation(projects.core.database)
            implementation(projects.core.billing)
            implementation(projects.core.sync)

            // Feature UI (screens + nav sections)
            implementation(projects.feature.search.ui)
            implementation(projects.feature.collection.ui)
            implementation(projects.feature.progress.ui)
            implementation(projects.feature.profile.ui)
            implementation(projects.feature.settings.ui)
            implementation(projects.feature.triage.api)
            implementation(projects.feature.triage.ui)
            implementation(projects.feature.cowatch.ui)
            implementation(projects.feature.onboarding.ui)
            implementation(projects.feature.nextpick.ui)

            // Feature data (Koin modules)
            implementation(projects.feature.search.data)
            implementation(projects.feature.collection.data)
            implementation(projects.feature.progress.data)
            implementation(projects.feature.profile.data)
            implementation(projects.feature.settings.data)
            // The account-deletion bridge erases through settings' own use case (ADR 0019).
            implementation(projects.feature.settings.domain)
            implementation(projects.feature.triage.data)
            implementation(projects.feature.cowatch.data)
            implementation(projects.feature.onboarding.data)
            implementation(projects.feature.nextpick.data)
            // The shell asks onboarding whether the introduction has been seen (its contract only).
            implementation(projects.feature.onboarding.api)
            // The Completion stream the store-review listener collects (#410).
            implementation(projects.feature.progress.api)

            implementation(libs.navigation.compose)
            implementation(libs.compose.material3.adaptiveNavigationSuite)
            implementation(libs.compose.material3.adaptive)
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            implementation(libs.koin.composeViewmodel)
            implementation(libs.coil.compose)
            implementation(libs.coil.networkKtor)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.compose.uiToolingPreview)
        }
        // Native tests for the iOS glue: deep-link parsing, the background-refresh
        // decision, the Undo marker and the widget palette (run on the simulator).
        iosTest.dependencies {
            implementation(libs.kotlin.test)
        }
        // The one place the whole Koin graph exists, so the one place it can
        // be assembled and checked (see `AppGraphTest`).
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
            // EPIC 51 (#400): AppGraphTest names Next Pick's domain contracts to prove they resolve.
            implementation(projects.feature.nextpick.domain)
            implementation(libs.sqldelight.sqliteDriver)
            // AppGraphTest resolves the Next Pick preferences contract (EPIC 51, #403); the shell has no other use for it.
            implementation(projects.feature.nextpick.api)
            // NextPickResultModeWritersTest (#927) calls each appSettings writer through the contract it is bound as.
            implementation(projects.feature.triage.domain)
            implementation(projects.feature.search.domain)
            implementation(projects.feature.onboarding.domain)
            implementation(projects.feature.cowatch.api)
            // The automatic-sync suites (EPIC 40) run the real Koin graph, the
            // real SyncEngine and the real Supabase backend over
            // `FakeSupabaseServer`'s MockEngine, and drive the real Profile screen.
            implementation(projects.core.testing)
            implementation(projects.feature.collection.api)
            implementation(projects.feature.progress.api)
            // StoreShot sets the theme through the repository (see StoreShotTest).
            implementation(projects.feature.settings.domain)
            implementation(projects.feature.profile.domain)
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.turbine)
            implementation(libs.ktor.clientCore)
            implementation(libs.ktor.clientMock)
            implementation(libs.ktor.clientContentNegotiation)
            implementation(libs.ktor.serializationJson)
            implementation(libs.kotlinx.serializationJson)
        }
    }
}

// StoreShot (EPIC 33, #76): `-Pstoreshot` renders the Play and landing
// screenshots into the repository instead of skipping (see StoreShotTest).
val storeShot: Boolean = providers.gradleProperty("storeshot").isPresent
val repoRootPath: String = rootDir.absolutePath
tasks.withType<Test>().configureEach {
    systemProperty("muviss.storeshot", storeShot.toString())
    systemProperty("muviss.repo.root", repoRootPath)
    if (storeShot) outputs.upToDateWhen { false }
    // PlayListingLimitsTest reads the Play listing; without this a listing edit
    // alone would leave jvmTest up to date and the limits unchecked.
    inputs.dir(rootDir.resolve("fastlane/metadata/android"))
        .withPropertyName("playListing")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
