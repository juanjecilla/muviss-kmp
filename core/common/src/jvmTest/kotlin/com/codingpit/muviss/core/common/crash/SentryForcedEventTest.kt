package com.codingpit.muviss.core.common.crash

import com.sun.net.httpserver.HttpServer
import io.sentry.Breadcrumb
import io.sentry.Sentry
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Starts the real SDK the way the app does, points it at a server on this
 * machine and reads what it sends (#1668). The breadcrumb is added through the
 * JVM SDK itself, as an HTTP integration would, not through [SentryBackend].
 */
class SentryForcedEventTest {

    @Test
    fun a_sent_report_carries_the_screen_but_no_request_url() {
        val bodies = LinkedBlockingQueue<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val gzipped = exchange.requestHeaders.getFirst("Content-Encoding") == "gzip"
            val body = if (gzipped) GZIPInputStream(exchange.requestBody) else exchange.requestBody
            bodies += body.readBytes().decodeToString()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            SentryBackend.start(
                CrashReportingConfig(dsn = "http://key@127.0.0.1:${server.address.port}/1", environment = "test", release = "r", dist = "1"),
                CrashReportGate(),
            )
            SentryBackend.addBreadcrumb(NAVIGATION_CATEGORY, "SearchRoute")
            Sentry.addBreadcrumb(Breadcrumb.http("https://api.themoviedb.org/3/search/multi?query=alien", "GET", 500))
            SentryBackend.capture(IllegalStateException("forced"))

            val report = assertNotNull(generateSequence { bodies.poll(10, TimeUnit.SECONDS) }.firstOrNull { "forced" in it }, "no report arrived")
            assertTrue("SearchRoute" in report, "the screen breadcrumb is kept: $report")
            assertFalse("themoviedb" in report, "a request URL was sent: $report")
        } finally {
            Sentry.close()
            server.stop(0)
        }
    }
}
