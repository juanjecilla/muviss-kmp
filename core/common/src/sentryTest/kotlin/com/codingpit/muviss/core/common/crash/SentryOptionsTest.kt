package com.codingpit.muviss.core.common.crash

import io.sentry.kotlin.multiplatform.SentryEvent
import io.sentry.kotlin.multiplatform.SentryOptions
import io.sentry.kotlin.multiplatform.protocol.Breadcrumb
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What [configure] sets on a real [SentryOptions], on the JVM and on iOS (#1668). */
class SentryOptionsTest {

    private val gate = CrashReportGate()
    private val options = SentryOptions().apply {
        configure(CrashReportingConfig(dsn = "https://key@o1.ingest.sentry.io/1", environment = "test", release = "r", dist = "1"), gate)
    }

    private fun afterBeforeBreadcrumb(crumb: Breadcrumb): Breadcrumb? = assertNotNull(options.beforeBreadcrumb).invoke(crumb)

    private fun httpCrumb() = Breadcrumb(type = "http", category = "http").apply { setData("url", "https://api.themoviedb.org/3/search/multi?query=alien") }

    @Test
    fun failed_request_capture_is_off() {
        assertFalse(options.enableCaptureFailedRequests)
    }

    @Test
    fun an_http_breadcrumb_is_dropped_and_a_screen_one_is_kept() {
        assertNull(afterBeforeBreadcrumb(httpCrumb()))
        assertEquals("SearchRoute", afterBeforeBreadcrumb(Breadcrumb(type = "navigation", category = NAVIGATION_CATEGORY, message = "SearchRoute"))?.message)
    }

    @Test
    fun an_event_that_already_holds_an_http_breadcrumb_loses_it() {
        val event = SentryEvent().apply {
            breadcrumbs = mutableListOf(httpCrumb(), Breadcrumb(type = "navigation", category = NAVIGATION_CATEGORY, message = "SearchRoute"))
        }

        val sent = assertNotNull(assertNotNull(options.beforeSend).invoke(event))

        assertEquals(listOf<String?>("SearchRoute"), sent.breadcrumbs.map { it.message })
    }
}
