plugins {
    id("muviss.kmp.compose")
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    // Instrumented tests (#1483): the Accessibility Test Framework runs on a device or emulator. The device
    // compilation takes the fixtures (src/commonTestSupport), not all of commonTest, whose backticked names DEX rejects.
    android {
        withDeviceTestBuilder {}.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            instrumentationRunnerArguments["package"] = "com.codingpit.muviss.feature.settings.ui.accessibility"
        }
    }
    sourceSets {
        val fixtures = project.file("src/commonTestSupport/kotlin")
        commonTest.get().kotlin.srcDir(fixtures)
        getByName("androidDeviceTest").kotlin.srcDir(fixtures)
        getByName("androidDeviceTest").dependencies {
            implementation(projects.core.testing)
            implementation(projects.feature.collection.api)
            implementation(projects.feature.progress.api)
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.turbine)
            implementation(libs.androidx.compose.uiTestJunit4)
            implementation(libs.androidx.compose.uiTestJunit4Accessibility)
            implementation(libs.androidx.test.runner)
            runtimeOnly(libs.androidx.compose.uiTestManifest)
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(projects.feature.settings.domain)
            implementation(projects.feature.nextpick.api)
            implementation(projects.core.common)
            implementation(projects.core.designsystem)
            implementation(projects.models)
            implementation(libs.navigation.compose)
            implementation(libs.kotlinx.serializationJson)
            implementation(libs.kotlinx.coroutinesCore)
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
            // Test-only, for ImportViewModelTest's fakes — production code here
            // only ever depends on settings:domain's ImportActions.
            implementation(projects.feature.collection.api)
            implementation(projects.feature.progress.api)
        }
        // Golden-image capture needs Skia, so the screenshot tests are
        // JVM-only. `compose.uiTest` and the Skiko desktop binary arrive from
        // the `muviss.kmp.compose` convention.
        jvmTest.dependencies {
            implementation(projects.core.testing)
        }
        // FileImporter.android.kt (EPIC 18) needs an activity-result launcher
        // to bridge the system document picker back into a suspend call.
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
        }
    }
}
