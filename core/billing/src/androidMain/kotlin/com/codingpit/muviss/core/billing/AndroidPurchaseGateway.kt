package com.codingpit.muviss.core.billing

import com.revenuecat.purchases.kmp.Purchases
import com.revenuecat.purchases.kmp.PurchasesConfiguration
import com.revenuecat.purchases.kmp.ktx.awaitLogIn
import com.revenuecat.purchases.kmp.ktx.awaitLogOut
import com.revenuecat.purchases.kmp.ktx.awaitRestore

/**
 * The Android [PurchaseGateway]: RevenueCat's `purchases-kmp` behind [ConfiguredOncePurchaseGateway]'s rules.
 *
 * The Application is bound over `billingModule`'s [NoPurchaseGateway] with this (as `androidSecretStore` is
 * for the secrets). The key is compiled in from `REVENUECAT_ANDROID_KEY`; blank, [isAvailable] is false and the
 * SDK is never touched. The SDK takes its Context from androidx.startup, so none is passed here.
 */
fun androidPurchaseGateway(apiKey: String = MuvissBuildConfig.REVENUECAT_ANDROID_KEY): PurchaseGateway = ConfiguredOncePurchaseGateway(apiKey, RevenueCatSdk)

private object RevenueCatSdk : PurchasesSdk {
    override fun configure(apiKey: String, appUserId: String) {
        Purchases.configure(PurchasesConfiguration(apiKey = apiKey) { this.appUserId = appUserId })
    }

    override suspend fun logIn(appUserId: String) {
        Purchases.sharedInstance.awaitLogIn(appUserId)
    }

    override suspend fun logOut() {
        Purchases.sharedInstance.awaitLogOut()
    }

    override suspend fun restore() {
        Purchases.sharedInstance.awaitRestore()
    }
}
