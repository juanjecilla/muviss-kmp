plugins {
    id("muviss.kmp.library")
    alias(libs.plugins.kotlinSerialization)
}

// About > Licenses entries that are not Maven artifacts (#1526) are data, generated into Kotlin here.
// `OssNonMavenLicenses` (build-logic) reads the same file for `verifyOssLicenses`.
val nonMavenLicensesDir = layout.buildDirectory.dir("generated/ossLicenses/commonMain/kotlin")

val generateNonMavenLicenses = tasks.register("generateNonMavenLicenses") {
    val data = layout.projectDirectory.file("oss-non-maven.json").asFile
    val outDir = nonMavenLicensesDir
    inputs.file(data)
    outputs.dir(outDir)
    doLast {
        val target = outDir.get()
            .file("com/codingpit/muviss/feature/settings/domain/NonMavenOssLicenses.kt").asFile
        target.parentFile.mkdirs()
        target.writeText(OssNonMavenLicenses.kotlinSource(data.readText(), "com.codingpit.muviss.feature.settings.domain"))
    }
}

kotlin {
    sourceSets {
        commonMain {
            kotlin.srcDir(generateNonMavenLicenses)
        }
        commonMain.dependencies {
            api(projects.models)
            api(projects.feature.settings.api)
            implementation(projects.core.common)
            implementation(projects.feature.collection.api)
            implementation(projects.feature.progress.api)
            implementation(libs.kotlinx.coroutinesCore)
            implementation(libs.kotlinx.serializationJson)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutinesTest)
        }
    }
}
