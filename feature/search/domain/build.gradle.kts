plugins {
    id("muviss.kmp.library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(projects.models)
            api(projects.feature.search.api)
            implementation(projects.core.common)
            implementation(projects.feature.collection.api)
            // The Lineup file (EPIC 54) is read element by element, so one bad shelf does not cost the rest.
            implementation(libs.kotlinx.serializationJson)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutinesTest)
        }
    }
}
