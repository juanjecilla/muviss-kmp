plugins {
    id("muviss.kmp.library")
    alias(libs.plugins.kotlinSerialization)
}

// The Lineup Discover shows before one was ever fetched (EPIC 54), as a constant: a Compose resource belongs to a UI
// module's internal `Res`, which this module cannot read. `scripts/lineup/validate.sh` checks the file.
val generateBundledLineup by tasks.registering {
    val source = layout.projectDirectory.file("lineup/bundled.json")
    val outDir = layout.buildDirectory.dir("generated/bundledLineup/commonMain/kotlin")
    inputs.file(source)
    outputs.dir(outDir)
    doLast {
        val text = source.asFile.readText().replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("\r", "").replace("\n", "\\n")
        outDir.get().file("com/codingpit/muviss/feature/search/data/BundledLineup.kt").asFile.run {
            parentFile.mkdirs()
            writeText("package com.codingpit.muviss.feature.search.data\n\ninternal const val BUNDLED_LINEUP: String = \"$text\"\n")
        }
    }
}

kotlin {
    sourceSets {
        commonMain { kotlin.srcDir(generateBundledLineup) }
        commonMain.dependencies {
            api(projects.feature.search.api)
            implementation(projects.feature.search.domain)
            implementation(projects.core.network)
            // AppSettingsSearchOnboarding reads appSettings (EPIC 30, #73).
            implementation(projects.core.database)
            implementation(libs.sqldelight.coroutinesExtensions)
            implementation(projects.core.common)
            implementation(libs.koin.core)
            // The Lineup is fetched here (EPIC 54), not through a TMDB provider.
            implementation(libs.ktor.clientCore)
            // The "For you" copy is stored as JSON (#785).
            implementation(libs.kotlinx.serializationJson)
        }
        commonTest.dependencies {
            implementation(projects.core.network)
            implementation(libs.kotlinx.coroutinesTest)
        }
        jvmTest.dependencies {
            // `FakeClock` and `inMemoryDatabase()`.
            implementation(projects.core.testing)
            implementation(libs.sqldelight.sqliteDriver)
            implementation(libs.ktor.clientMock)
        }
    }
}
