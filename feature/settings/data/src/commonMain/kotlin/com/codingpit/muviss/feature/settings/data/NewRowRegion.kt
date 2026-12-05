package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.locale.SystemLocale
import com.codingpit.muviss.feature.settings.domain.SupportedLocales

/**
 * The region a brand-new `appSettings` row starts on (#1304): the device's region when the app lists services and
 * TMDB regions for it, otherwise [SupportedLocales.DEFAULT_REGION]. Read live, so a locale change before the row exists
 * is seen. Only a row being created takes it, through `ensureRowForRegion`; an existing row keeps its region.
 */
internal class NewRowRegion(private val locale: SystemLocale) {
    operator fun invoke(): String {
        val code = SupportedLocales.regionOf(locale.languageTag) ?: return SupportedLocales.DEFAULT_REGION
        return if (SupportedLocales.regions.any { it.code == code }) code else SupportedLocales.DEFAULT_REGION
    }
}
