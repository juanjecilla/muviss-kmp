import com.diffplug.gradle.spotless.SpotlessExtension
import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeOutputKind
import org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest

plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.androidTest) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.sqldelight) apply false
    alias(libs.plugins.spotless)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kover)
    id("muviss.module-graph")
}

// Coverage (EPIC 38, #71): one merged report over every module's JVM tests,
// uploaded by CI as an artifact. Measured, not enforced — there is no threshold
// yet, because a number nobody has looked at is not a bar. `merge` applies
// Kover to the subprojects itself, so no module's build file mentions it.
// The JVM is where every commonTest runs in CI, so its numbers stand for the
// shared code; the Android-only hosts are left out (their unit tests run
// through testDebugUnitTest, which Kover's JVM report does not see).
kover {
    merge {
        subprojects { it.path !in setOf(":app:androidApp", ":app:baselineprofile") }
    }
    reports {
        filters {
            excludes {
                // Generated: Compose Resources accessors, SQLDelight queries,
                // the BuildConfig constants, and Compose's lambda holders.
                packages("*.generated.resources")
                classes("*.MuvissBuildConfig*", "*ComposableSingletons*", "com.codingpit.muviss.core.database.*Queries", "com.codingpit.muviss.core.database.*Impl*")
            }
        }
    }
}

// Captured in root scope where the `libs` accessor is available.
val ktlintVersion = libs.versions.ktlint.get()
val detektComposeRules = libs.detekt.composeRules

// Rules relaxed for this codebase (platform entrypoints named main.kt, PascalCase
// @Composable functions, expect/actual files named after their common declaration).
val ktlintOverrides = mapOf(
    "ktlint_standard_filename" to "disabled",
    "ktlint_standard_function-naming" to "disabled",
    "ktlint_standard_max-line-length" to "disabled",
)

// Formatting (Spotless + ktlint) and static analysis (Detekt) on every module.
allprojects {
    apply(plugin = "com.diffplug.spotless")
    apply(plugin = "io.gitlab.arturbosch.detekt")

    configure<SpotlessExtension> {
        kotlin {
            // A String target is an Ant-style pattern resolved by walking the
            // whole projectDir (including build/) and filtering afterward —
            // targetExclude filters the result, it doesn't stop the walk. That
            // races a concurrent Wasm compile writing/deleting build/klib/cache
            // mid-build (#128, #132). Rooting the fileTree at src/ keeps the
            // walk out of build/ entirely.
            target(fileTree("src") { include("**/*.kt") })
            ktlint(ktlintVersion).editorConfigOverride(ktlintOverrides)
        }
        kotlinGradle {
            target("*.gradle.kts")
            ktlint(ktlintVersion).editorConfigOverride(ktlintOverrides)
        }
    }

    configure<DetektExtension> {
        buildUponDefaultConfig = true
        parallel = true
        config.setFrom(rootProject.files("config/detekt/detekt.yml"))
        basePath = rootProject.projectDir.absolutePath
    }

    dependencies {
        add("detektPlugins", detektComposeRules)
        // :detekt-rules is our own custom rule set (ForbiddenViewModelScopeLaunch,
        // #107) — every module gets it except itself, or it would depend on itself.
        if (project.path != ":detekt-rules") {
            add("detektPlugins", project(":detekt-rules"))
        }
    }

    // Analyse all Kotlin sources (multiplatform-friendly) rather than the JVM-only default.
    tasks.withType<Detekt>().configureEach {
        setSource(files(projectDir.resolve("src")))
        include("**/*.kt")
        exclude("**/build/**")
        // :detekt-rules doesn't carry itself as a detektPlugins dependency (see
        // above), so the shared config's `muviss:` ruleset section is unknown
        // to detekt when analysing this module's own sources, and detekt's own
        // "misspelled/unknown config property" validation fails the build.
        // Spotless still formats it; detekt's own compiler + its unit tests
        // (ForbiddenViewModelScopeLaunchTest) are this module's real check.
        enabled = project.path != ":detekt-rules"
    }

    // A failing test's *message* is what says why it failed — for a golden,
    // the percentage of pixels that moved and where the diff image was
    // written. Gradle's default console output prints only the exception
    // class, which on CI leaves nothing to go on but `AssertionError`.
    tasks.withType<AbstractTestTask>().configureEach {
        testLogging {
            events(TestLogEvent.FAILED)
            exceptionFormat = TestExceptionFormat.FULL
            showExceptions = true
            showCauses = true
            showStackTraces = false
        }
    }

    linkSentryCocoaFramework()
}

// --- Web is deferred (docs/EPICS.md, "Web is deferred") ----------------------
//
// `muviss.webTests` in gradle.properties is the one switch for the JS and Wasm
// *test* tasks. Off (the default while web is deferred), every task that
// compiles or runs a browser test is disabled in every module, and so is the
// Compose UI check that cannot pass without a runnable JS binary (#686). The
// web main compiles, the webpack bundles and the npm lockfile check stay on:
// they are what catches commonMain code a browser target cannot take (#10).
// To bring the tests back, set the property to true and restore the `web-tests`
// job's `if:` in .github/workflows/ci.yml.
val webTestsEnabled: Boolean = providers.gradleProperty("muviss.webTests").orNull?.toBoolean() ?: false

if (!webTestsEnabled) {
    // Matches the JS/Wasm test lifecycle tasks, their test compilations (main
    // compiles are not matched), and the Compose checks for those targets.
    val webTestTask = Regex(
        "^(js|wasmJs)(Test|BrowserTest|NodeTest)$" +
            "|^compileTest.*(Js|WasmJs)(Optimize)?$" +
            "|^checkComposeUiTestConfigurationFor(Js|WasmJs)$" +
            "|^check(Js|WasmJs)TestComposeLibrariesCompatibility$",
    )
    allprojects {
        tasks.matching { webTestTask.matches(it.name) }.configureEach {
            enabled = false
        }
    }
}

// --- The web database worker's installed copy --------------------------------
//
// core/database/src/webWorker is an npm package in the repository. Yarn copies it into build/{js,wasm}/node_modules,
// where webpack bundles it, but the install tasks watch only package.json files and the locks, and Yarn leaves a
// package whose version is unchanged alone. After an edit to the worker the browser tests ran the old copy, or did
// not run at all (#1810). So the worker is an input of both, and the install refreshes its copy.
val webWorkerSource: Directory = layout.projectDirectory.dir("core/database/src/webWorker")

mapOf("kotlinNpmInstall" to "js", "kotlinWasmNpmInstall" to "wasm").forEach { (installTask, target) ->
    tasks.matching { it.name == installTask }.configureEach {
        // Locals: the action must not capture the build script, which the configuration cache cannot store.
        val source = webWorkerSource.asFile
        val installed = layout.buildDirectory.dir("$target/node_modules/muviss-sqljs-worker").get().asFile
        inputs.dir(source).withPropertyName("webWorkerSource").withPathSensitivity(PathSensitivity.RELATIVE)
        doLast { if (installed.isDirectory) source.copyRecursively(installed, overwrite = true) }
    }
}

project(":core:database") {
    tasks.withType<KotlinJsTest>().configureEach {
        inputs.dir(webWorkerSource).withPropertyName("webWorkerSource").withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

// --- Sentry's iOS SDK, for Apple link steps ---------------------------------
//
// `io.sentry:sentry-kotlin-multiplatform`'s iOS artifacts are cinterop klibs
// over Sentry's Objective-C SDK; the cinterop manifest carries
// `linkerOpts=-framework Sentry`, so the framework itself has to be on the
// linker's search path or every Apple *executable* link fails with
// `ld: framework 'Sentry' not found`. The `linkDebugTest*` / `linkReleaseTest*`
// binaries `./gradlew build` produces are linked by Gradle with no Xcode in the
// picture, which is why this is wired here. The zip resolves through the `ivy`
// repository declared in `settings.gradle.kts`.
//
// A cinterop's `linkerOpts` reach only the binaries *Gradle* links. `Shared` is
// a static framework, so Xcode's link of the app inherits its unresolved Sentry
// symbols and needs the same search path — app/iosApp points at this same
// unzipped directory rather than adding a second copy via SPM. Same story for
// sqlite3, from `co.touchlab:sqliter`, except that one is in the SDK and only
// needs `-lsqlite3`.
//
// `Sentry-Dynamic.xcframework`, not the static `Sentry.xcframework`: the static
// build carries Swift code, and linking it pulls in Swift's static
// compatibility shims (`__swift_FORCE_LOAD_$_swiftCompatibility56` and friends),
// which Kotlin/Native's link step has no Swift toolchain search paths for —
// hardcoding Xcode's `usr/lib/swift` directories would be the alternative. The
// dynamic build resolves those symbols from the dylib and needs nothing extra.
// Its slice holds the same `Sentry.framework`, so `-framework Sentry` is
// unchanged.
//
// Nothing below downloads anything on a non-Apple machine: the configuration is
// resolved only when [unzipSentryCocoa] actually runs, and that only happens as
// a dependency of an Apple link task.

val sentryCocoa: Configuration by configurations.creating {
    isTransitive = false
    isCanBeConsumed = false
}

dependencies {
    sentryCocoa("io.sentry.cocoa:Sentry-Dynamic.xcframework:${libs.versions.sentryCocoa.get()}@zip")
}

val sentryCocoaDir: Provider<Directory> = layout.buildDirectory.dir("sentry-cocoa")

val unzipSentryCocoa = tasks.register<Sync>("unzipSentryCocoa") {
    description = "Unpacks Sentry.xcframework so Apple link steps can find Sentry.framework."
    // Wrapped in a lambda so the configuration is resolved at execution time.
    from({ zipTree(sentryCocoa.singleFile) })
    into(sentryCocoaDir)
}

/**
 * The `.xcframework` slice for [konanTargetName], as the linker's `-F` argument
 * wants it: the directory *containing* `Sentry.framework`, not the framework.
 */
fun sentryCocoaSlice(konanTargetName: String): String? = when (konanTargetName) {
    "ios_arm64" -> "ios-arm64"
    "ios_simulator_arm64", "ios_x64" -> "ios-arm64_x86_64-simulator"
    else -> null
}

/**
 * Where the Swift compatibility shims (toolchain) and the Swift runtime stubs (SDK) live for
 * [slice], or nothing off a Mac. Resolved through `xcrun`, so it follows the selected Xcode.
 */
fun Project.swiftLibrarySearchPaths(slice: String): List<String> {
    if (!System.getProperty("os.name").startsWith("Mac")) return emptyList()
    val sdk = if (slice.endsWith("simulator")) "iphonesimulator" else "iphoneos"
    fun xcrun(vararg args: String): String = providers.exec { commandLine("xcrun", *args) }.standardOutput.asText.get().trim()
    val toolchainSwift = File(xcrun("--find", "swiftc")).parentFile.parentFile.resolve("lib/swift/$sdk")
    val sdkSwift = File(xcrun("--sdk", sdk, "--show-sdk-path")).resolve("usr/lib/swift")
    return listOf(toolchainSwift.absolutePath, sdkSwift.absolutePath)
}

fun Project.linkSentryCocoaFramework() {
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<KotlinMultiplatformExtension> {
            targets.withType<KotlinNativeTarget>().configureEach {
                val slice = sentryCocoaSlice(konanTarget.name) ?: return@configureEach
                val searchPath = rootProject.layout.buildDirectory
                    .dir("sentry-cocoa/Sentry-Dynamic.xcframework/$slice")
                    .get().asFile.absolutePath
                binaries.configureEach {
                    linkerOpts("-F", searchPath)
                    // Test executables are *run* here, by Gradle, outside any app
                    // bundle — so they also need a runtime search path, or the
                    // dynamic framework they just linked against is missing at
                    // launch (`dyld: Library not loaded: @rpath/Sentry.framework/Sentry`).
                    // Deliberately not applied to the `Shared` framework: an
                    // absolute path into this machine's build directory has no
                    // business in a shipped binary, and Xcode embeds Sentry into
                    // the app bundle itself. Note that "Xcode embeds it" is
                    // something app/iosApp has to be *told* to do, and for a long
                    // time was not: `Shared` is static (isStatic = true in
                    // app/shared/build.gradle.kts), so its unresolved
                    // `_OBJC_CLASS_$_Sentry*` symbols land on whoever links it.
                    // Both Xcode targets now carry SENTRY_XCFRAMEWORK_SLICE plus
                    // `-framework Sentry`, and the app target an "Embed
                    // Sentry.framework" phase — see project.pbxproj.
                    if (outputKind == NativeOutputKind.TEST) {
                        linkerOpts("-rpath", searchPath)
                        // Since sentry-kotlin-multiplatform 0.28.0 its cinterop klib carries
                        // Swift objects (`SentryKMPInternal.swift.o`), which reference Swift's
                        // static compatibility shims (`__swift_FORCE_LOAD_$_swiftCompatibility56`).
                        // Kotlin/Native's linker has no Swift search paths, so a test
                        // executable needs the toolchain's and the SDK's. `Shared` is static
                        // and Xcode links the app with Swift, so only tests need this.
                        swiftLibrarySearchPaths(slice).forEach { linkerOpts("-L$it") }
                    }
                    linkTaskProvider.configure { dependsOn(rootProject.tasks.named("unzipSentryCocoa")) }
                }
            }
        }
    }
}

// ADR 0004's dependency rule is part of `check`, not just a CI step (#483).
tasks.named("check") { dependsOn("verifyModuleGraph") }

// #598: Compose Resources shows `\'` as a literal backslash (Android's aapt would have unescaped
// it), so an escaped apostrophe in any composeResources strings.xml is a shipped bug. Wired into
// `check` next to verifyModuleGraph; the rendered text is pinned by ApostropheRenderingTest.
tasks.register("verifyComposeStringEscapes") {
    group = "verification"
    description = "Fails when a composeResources strings.xml escapes an apostrophe with a backslash."
    val root = rootDir
    val strings = fileTree(root) {
        include("**/composeResources/**/strings.xml")
        exclude("**/build/**")
    }
    inputs.files(strings).withPropertyName("composeStrings").withPathSensitivity(PathSensitivity.RELATIVE)
    doLast {
        val offenders = strings.files.sortedBy { it.path }.flatMap { file ->
            file.readLines().withIndex()
                .filter { "\\'" in it.value }
                .map { "${file.relativeTo(root)}:${it.index + 1}" }
        }
        if (offenders.isNotEmpty()) {
            throw GradleException(
                "Compose Resources would show the backslash in these strings (write a plain ' instead):\n" +
                    offenders.joinToString("\n") { "  $it" },
            )
        }
    }
}

tasks.named("check") { dependsOn("verifyComposeStringEscapes") }

// Dependabot alerts on the Kotlin/JS lockfiles (#726). `kotlinUpgradeYarnLock`
// keeps a transitive range at whatever version the lock already holds, so a
// patched release inside the range never arrives. These force the patched
// minimum for the packages whose fix is compatible with every range that
// requests them (same major). minimatch, glob and
// diff are left out: the fix is a major bump their consumers do not accept.
// body-parser and brace-expansion have two majors each in the tree, so one pin
// would force a major on one of them, and Yarn 1 resolutions do not reach a
// direct dependency by path ("karma/body-parser" leaves the range in place).
// Their patches sit inside the ranges already declared, so they are re-resolved
// in the lock instead: drop the stale `body-parser@^1.19.0:`-style entries from
// the staged build/js/yarn.lock, `yarn install --ignore-scripts` there with
// Kotlin's yarn (`~/.gradle/yarn/yarn-v1.22.22`), then copy it back.
// serialize-javascript is fixed by bumping our own copy-webpack-plugin pin to 14
// (which asks for ^7), not by a pin here. picomatch has no patched release yet.
// cross-spawn, terser and http-proxy-middleware (#1191) are pinned the same way:
// each is requested within its own major (^7.0.6, ^5.51.0, ^4.1.1), and the
// patch sits inside it. ws and engine.io moved to the patches that clear their
// alerts (#1191); both are only requested within ws 8 and engine.io 6.
// Build-time tooling only; none of it ships in the app bundle.
val yarnSecurityPins = mapOf(
    "fast-uri" to "3.1.9",
    "ws" to "8.23.0",
    "qs" to "6.16.1",
    "follow-redirects" to "1.16.2",
    "js-yaml" to "4.3.2",
    "source-map-js" to "1.2.2",
    "compression" to "1.8.2",
    "engine.io" to "6.6.12",
    "cross-spawn" to "7.1.0",
    "terser" to "5.51.3",
    "http-proxy-middleware" to "4.2.2",
)
rootProject.plugins.withType<org.jetbrains.kotlin.gradle.targets.js.yarn.YarnPlugin> {
    rootProject.extensions.configure<org.jetbrains.kotlin.gradle.targets.js.yarn.YarnRootExtension> {
        yarnSecurityPins.forEach { (name, version) -> resolution(name, version) }
    }
}
// The wasm tree has no test runner, so only the two packages it carries.
rootProject.plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnPlugin> {
    rootProject.extensions.configure<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnRootExtension> {
        yarnSecurityPins.filterKeys { it in setOf("fast-uri", "ws") }.forEach { (name, version) -> resolution(name, version) }
    }
}
