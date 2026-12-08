plugins {
    id("muviss.kmp.compose")
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    // Instrumented tests (#460): the Accessibility Test Framework runs on a device or emulator. The device
    // compilation takes the fixtures (src/commonTestSupport), not all of commonTest: commonTest's tests have
    // backticked names with spaces, which DEX rejects (`Space characters in SimpleName`), and nothing on
    // the device should run them anyway.
    android {
        withDeviceTestBuilder {}.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            instrumentationRunnerArguments["package"] = "com.codingpit.muviss.feature.triage.ui.accessibility"
        }
    }
    sourceSets {
        // The fixtures live in their own directory, because a source set cannot `dependsOn` commonTest and
        // commonTest cannot depend on anything. Both compilations compile the same file.
        val fixtures = project.file("src/commonTestSupport/kotlin")
        commonTest.get().kotlin.srcDir(fixtures)
        getByName("androidDeviceTest").kotlin.srcDir(fixtures)
        getByName("androidDeviceTest").dependencies {
            implementation(projects.core.testing)
            implementation(projects.feature.triage.api)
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
            implementation(projects.feature.triage.domain)
            implementation(projects.feature.settings.api)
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
            // Test-only: the deck's use cases are constructed from real
            // domain types over fakes of the peer contracts, so what the
            // ViewModel exercises is production wiring rather than a mock of it.
            implementation(projects.feature.triage.api)
            implementation(projects.feature.collection.api)
            implementation(projects.feature.progress.api)
        }
        // Golden-image capture needs Skia, so the deck's screenshot tests are
        // JVM-only. `compose.uiTest` and the Skiko desktop binary arrive from
        // the `muviss.kmp.compose` convention.
        jvmTest.dependencies {
            implementation(projects.core.testing)
        }
    }
}
