package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.locale.SystemLocale
import com.codingpit.muviss.core.database.NewRowRegionSource
import com.codingpit.muviss.feature.settings.domain.SupportedLocales

/**
 * The region a brand-new `appSettings` row starts on (#1304): the device's region when the app lists it, otherwise
 * [SupportedLocales.DEFAULT_REGION]. Read live, so a locale change before the row exists is seen. The database driver
 * asks it before the first statement of a fresh install (`NewRowSeedingDriver`), so every row creator gets it.
 */
internal class NewRowRegion(private val locale: SystemLocale) : NewRowRegionSource {
    override fun region(): String {
        val code = SupportedLocales.regionOf(locale.languageTag) ?: return SupportedLocales.DEFAULT_REGION
        return if (SupportedLocales.regions.any { it.code == code }) code else SupportedLocales.DEFAULT_REGION
    }
}
