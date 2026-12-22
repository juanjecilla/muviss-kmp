plugins {
    id("muviss.kmp.library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(projects.models)
            api(projects.feature.progress.api)
            implementation(projects.feature.collection.api)
            implementation(projects.core.common)
            implementation(projects.core.model)
            implementation(libs.kotlinx.coroutinesCore)
        }
        commonTest.dependencies {
            // `FakeClock`. Not `:core:testing`, which brings Compose with it (#1318).
            implementation(projects.core.fakes)
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.turbine)
        }
    }
}
