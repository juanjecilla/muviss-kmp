package com.codingpit.muviss.feature.profile.ui

import androidx.compose.runtime.Composable

/** No store SDK here: the browser checkout (a RevenueCat Web Purchase Link) when the build has one, the fallback sheet otherwise. */
@Composable
actual fun rememberPaywallPresenter(): PaywallPresenter = rememberWebCheckoutPresenter()
