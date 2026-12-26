import java.util.Properties

plugins {
    id("muviss.kmp.library")
}

// SYNC_ENTITLEMENT_OVERRIDE grants the sync entitlement without a store —
// the developer build's way in, and the only way in until a Play Console app
// and a RevenueCat product exist (ADR 0018). Absent (the default everywhere
// including CI), `NoEntitlementProvider` is bound and reports Inactive.
//
// Fail closed on purpose. The alternative — treating "no billing configured"
// as "everyone is entitled" — makes a misconfigured release give the paid
// feature away, and nothing in the build distinguishes that from intent.
// Failing closed makes the same mistake produce a visibly dead feature.
val entitlementOverride: Boolean = run {
    val props = Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { props.load(it) }
    (props.getProperty("SYNC_ENTITLEMENT_OVERRIDE") ?: System.getenv("SYNC_ENTITLEMENT_OVERRIDE")).toBoolean()
}

// The store SDK's public keys (RevenueCat). They ship in the binary, so they are not secrets, but a blank
// one keeps the SDK out of the build entirely: that absence is what makes a release build sell nothing.
// Per store, because RevenueCat issues one key per app.
fun billingProperty(name: String): String {
    val props = Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { props.load(it) }
    return (props.getProperty(name) ?: System.getenv(name))?.trim().orEmpty()
}
val revenueCatAndroidKey: String = billingProperty("REVENUECAT_ANDROID_KEY")
val revenueCatIosKey: String = billingProperty("REVENUECAT_IOS_KEY")
// A RevenueCat Web Purchase Link (public, https) for desktop and web, which have no store SDK. Blank sells nothing there.
val revenueCatWebCheckoutUrl: String = billingProperty("REVENUECAT_WEB_CHECKOUT_URL")

val buildConfigDir = layout.buildDirectory.dir("generated/muvissBuildConfig/commonMain/kotlin")

val generateBuildConfig by tasks.registering {
    val outDir = buildConfigDir
    val override = entitlementOverride
    val androidKey = revenueCatAndroidKey
    val iosKey = revenueCatIosKey
    val webCheckout = revenueCatWebCheckoutUrl
    inputs.property("entitlementOverride", override)
    inputs.property("revenueCatAndroidKey", androidKey)
    inputs.property("revenueCatIosKey", iosKey)
    inputs.property("revenueCatWebCheckoutUrl", webCheckout)
    outputs.dir(outDir)
    doLast {
        // A value ends up inside a Kotlin string literal. Local to the task so it serialises with the configuration cache.
        fun literal(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
        val target = outDir.get()
            .file("com/codingpit/muviss/core/billing/MuvissBuildConfig.kt").asFile
        target.parentFile.mkdirs()
        target.writeText(
            """
            package com.codingpit.muviss.core.billing

            internal object MuvissBuildConfig {
                const val SYNC_ENTITLEMENT_OVERRIDE: Boolean = $override
                const val REVENUECAT_ANDROID_KEY: String = "${literal(androidKey)}"
                const val REVENUECAT_IOS_KEY: String = "${literal(iosKey)}"
                const val REVENUECAT_WEB_CHECKOUT_URL: String = "${literal(webCheckout)}"
            }
            """.trimIndent() + "\n",
        )
    }
}

kotlin {
    sourceSets {
        commonMain {
            kotlin.srcDir(generateBuildConfig)
            dependencies {
                // AppClock only. `:core:sync` stays out (ADR 0018): the server's
                // record is reached through EntitlementSource, which the app shell binds.
                implementation(projects.core.common)
                implementation(libs.kotlinx.coroutinesCore)
                implementation(libs.koin.core)
            }
        }
        androidMain.dependencies {
            // Android + iOS only: purchases-kmp publishes no wasm-js artifact, so it can never be in commonMain.
            implementation(libs.revenuecat.purchasesCore)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.turbine)
        }
    }
}

// Muviss ships on Google Play only. The SDK brings the Amazon Appstore SDK for Amazon builds, under Amazon's
// own licence, which `licensee` rightly refuses; nothing here would ever call it.
configurations.configureEach {
    exclude(group = "com.revenuecat.purchases", module = "purchases-store-amazon")
}
