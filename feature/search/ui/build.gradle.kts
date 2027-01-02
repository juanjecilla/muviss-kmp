plugins {
    id("muviss.kmp.compose")
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    // Instrumented tests (#460): the Accessibility Test Framework runs on a device or emulator. The device
    // compilation takes the fixtures (src/commonTestSupport), not all of commonTest: commonTest's tests have
    // backticked names with spaces, which DEX rejects (`Space characters in SimpleName`), and nothing on the
    // device should run them anyway. Same arrangement as feature/triage/ui (#1357).
    android {
        withDeviceTestBuilder {}.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            instrumentationRunnerArguments["package"] = "com.codingpit.muviss.feature.search.ui.accessibility"
        }
    }
    sourceSets {
        val fixtures = project.file("src/commonTestSupport/kotlin")
        commonTest.get().kotlin.srcDir(fixtures)
        getByName("androidDeviceTest").kotlin.srcDir(fixtures)
        getByName("androidDeviceTest").dependencies {
            implementation(projects.core.testing)
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.androidx.compose.uiTestJunit4)
            implementation(libs.androidx.compose.uiTestJunit4Accessibility)
            implementation(libs.androidx.test.runner)
            runtimeOnly(libs.androidx.compose.uiTestManifest)
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(projects.feature.search.domain)
            implementation(projects.feature.collection.api)
            implementation(projects.feature.progress.api)
            implementation(projects.feature.settings.api)
            implementation(projects.feature.triage.api)
            // The Notification Nudge on Detail (EPIC 47); contract only (ADR 0004).
            implementation(projects.feature.onboarding.api)
            implementation(projects.core.designsystem)
            implementation(projects.models)
            // DetailViewModel needs AppClock: bulk marks tick aired episodes only.
            implementation(projects.core.common)
            implementation(libs.navigation.compose)
            implementation(libs.kotlinx.serializationJson)
            implementation(libs.kotlinx.coroutinesCore)
            // The Image Viewer: zoom and swipe-down-to-dismiss.
            implementation(libs.telephoto.zoomable)
            implementation(libs.telephoto.flick)
            implementation(libs.koin.compose)
            implementation(libs.koin.composeViewmodel)
            implementation(libs.androidx.lifecycle.viewmodel)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)
        }
        commonTest.dependencies {
            // `FakeClock` (the shared `AppClock` fake).
            implementation(projects.core.testing)
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.turbine)
        }
        // Golden capture needs Skia, so the Search screenshot is JVM-only.
        jvmTest.dependencies {
            implementation(projects.core.testing)
        }
    }
}
