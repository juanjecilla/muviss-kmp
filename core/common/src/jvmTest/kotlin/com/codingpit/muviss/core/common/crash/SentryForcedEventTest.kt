package com.codingpit.muviss.core.common.crash

import com.sun.net.httpserver.HttpServer
import io.sentry.Breadcrumb
import io.sentry.EventProcessor
import io.sentry.Hint
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.protocol.App
import io.sentry.protocol.DebugImage
import io.sentry.protocol.DebugMeta
import io.sentry.protocol.Device
import io.sentry.protocol.OperatingSystem
import io.sentry.protocol.SentryStackFrame
import io.sentry.protocol.SentryStackTrace
import io.sentry.protocol.SentryThread
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Date
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Starts the real SDK the way the app does, points it at a server on this
 * machine and reads what it sends (#1668). What the SDK's integrations would
 * add is added through the JVM SDK itself, not through [SentryBackend].
 */
class SentryForcedEventTest {

    private val bodies = LinkedBlockingQueue<String>()
    private val gate = CrashReportGate()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    @BeforeTest
    fun start() {
        server.createContext("/") { exchange ->
            val gzipped = exchange.requestHeaders.getFirst("Content-Encoding") == "gzip"
            val body = if (gzipped) GZIPInputStream(exchange.requestBody) else exchange.requestBody
            bodies += body.readBytes().decodeToString()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        SentryBackend.start(
            CrashReportingConfig(dsn = "http://key@127.0.0.1:${server.address.port}/1", environment = "test", release = "r", dist = "1"),
            gate,
        )
    }

    @AfterTest
    fun stop() {
        Sentry.close()
        server.stop(0)
    }

    private fun reportWith(marker: String): String = assertNotNull(generateSequence { bodies.poll(10, TimeUnit.SECONDS) }.firstOrNull { marker in it }, "no report arrived")

    @Test
    fun a_sent_report_carries_the_screen_but_no_request_url() {
        Sentry.addBreadcrumb(Breadcrumb("SearchRoute").apply { category = "navigation" })
        Sentry.addBreadcrumb(Breadcrumb.http("https://api.themoviedb.org/3/search/multi?query=alien", "GET", 500))
        SentryBackend.capture(IllegalStateException("forced"))

        val report = reportWith("forced")
        assertTrue("SearchRoute" in report, "the screen breadcrumb is kept: $report")
        assertFalse("themoviedb" in report, "a request URL was sent: $report")
    }

    @Test
    fun a_sent_report_is_scrubbed_in_every_text_field() {
        val secret = "0123456789abcdef0123456789abcdef"
        val text = "x?api_key=$secret"
        Sentry.addBreadcrumb(Breadcrumb("SearchRoute").apply { category = "navigation" })
        Sentry.addBreadcrumb(Breadcrumb("crumb $text").apply { setData("detail", text) })
        Sentry.configureScope { scope ->
            scope.setTag("tag", text)
            scope.setExtra("extra", text)
            scope.setContexts("plain", text)
            scope.setContexts("nested", mapOf("list" to listOf(text), "density" to 3, "kept" to "harmless"))
        }
        SentryBackend.capture(IllegalStateException("forced $text", IOException("cause $text")))

        val report = reportWith("forced")
        assertFalse(secret in report, "not scrubbed: $report")
        listOf("IllegalStateException", "IOException", "SearchRoute", "harmless", "\"density\":3", "\"trace_id\"").forEach {
            assertTrue(it in report, "$it is kept: $report")
        }
    }

    @Test
    fun a_sent_report_carries_the_device_model_and_os_version_only() {
        Sentry.configureScope { scope ->
            scope.addEventProcessor(
                object : EventProcessor {
                    override fun process(event: SentryEvent, hint: Hint) = event.apply {
                        serverName = "marker-host"
                        val path = "/data/app/~~marker-a==/com.example.app-marker-b==/lib/kept.so"
                        debugMeta = DebugMeta().apply { images = listOf(DebugImage().apply { codeFile = path }) }
                        threads = listOf(
                            SentryThread().apply { stacktrace = SentryStackTrace(listOf(SentryStackFrame().apply { `package` = path })) },
                        )
                    }
                },
            )
            scope.contexts.setDevice(
                Device().apply {
                    id = "marker-id"
                    name = "marker-name"
                    bootTime = Date(0)
                    model = "kept-model"
                },
            )
            scope.contexts.setApp(App().apply { deviceAppHash = "marker-hash" })
            scope.contexts.setOperatingSystem(OperatingSystem().apply { version = "kept-version" })
        }
        SentryBackend.capture(IllegalStateException("forced"))

        val report = reportWith("forced")
        listOf("marker-", "server_name", "boot_time").forEach { assertFalse(it in report, "$it was sent: $report") }
        listOf("kept-model", "kept-version", "/data/app/com.example.app/lib/kept.so").forEach { assertTrue(it in report, "$it is kept: $report") }
    }

    @Test
    fun nothing_is_sent_while_reports_are_off() {
        gate.enabled = false
        SentryBackend.capture(IllegalStateException("forced"))
        Sentry.flush(TimeUnit.SECONDS.toMillis(5))

        assertNull(bodies.poll(1, TimeUnit.SECONDS))
    }
}
