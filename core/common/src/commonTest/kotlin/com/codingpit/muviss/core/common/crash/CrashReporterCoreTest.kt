package com.codingpit.muviss.core.common.crash

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrashReporterCoreTest {

    private class FakeBackend : CrashBackend {
        var starts = 0
        var lastConfig: CrashReportingConfig? = null
        var lastGate: CrashReportGate? = null
        val captured = mutableListOf<Throwable>()
        val breadcrumbs = mutableListOf<Pair<String, String>>()

        override fun start(config: CrashReportingConfig, gate: CrashReportGate) {
            starts++
            lastConfig = config
            lastGate = gate
        }

        override fun capture(throwable: Throwable) {
            captured += throwable
        }

        override fun addBreadcrumb(category: String, message: String) {
            breadcrumbs += category to message
        }
    }

    private val config = CrashReportingConfig(
        dsn = "https://key@o1.ingest.sentry.io/1",
        environment = "production",
        release = "com.codingpit.muviss@1.2.3+45",
        dist = "45",
    )

    @Test
    fun a_backend_says_whether_the_platform_has_a_reporter() {
        assertTrue(CrashReporterCore(FakeBackend()).isAvailable)
        val web = object : CrashBackend {
            override val isAvailable = false
            override fun start(config: CrashReportingConfig, gate: CrashReportGate) = Unit
            override fun capture(throwable: Throwable) = Unit
            override fun addBreadcrumb(category: String, message: String) = Unit
        }
        assertFalse(CrashReporterCore(web).isAvailable)
    }

    @Test
    fun init_is_idempotent() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)

        repeat(5) { core.init(config, enabled = true) }

        assertEquals(1, backend.starts)
    }

    @Test
    fun the_later_guard_call_cannot_overrule_the_consent_the_host_read() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)

        core.init(config, enabled = false)
        core.init(config, enabled = true) // MuvissApp()'s guard

        assertFalse(backend.lastGate!!.enabled)
    }

    @Test
    fun a_blank_dsn_never_reaches_the_sdk_and_does_not_burn_the_one_start() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)

        core.init(config.copy(dsn = ""), enabled = true)
        core.recordException(IllegalStateException("x"))
        assertEquals(0, backend.starts)
        assertTrue(backend.captured.isEmpty())

        core.init(config, enabled = true)
        assertEquals(1, backend.starts)
    }

    @Test
    fun the_backend_is_handed_the_config_it_needs_to_match_a_mapping() {
        val backend = FakeBackend()

        CrashReporterCore(backend).init(config, enabled = true)

        assertEquals(config, backend.lastConfig)
    }

    @Test
    fun a_recorded_exception_reaches_the_sdk_only_while_reporting_is_allowed() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)
        core.init(config, enabled = true)
        val first = IllegalStateException("one")
        val second = IllegalStateException("two")
        val third = IllegalStateException("three")

        core.recordException(first)
        core.setEnabled(false)
        core.recordException(second)
        core.setEnabled(true)
        core.recordException(third)

        assertEquals(listOf<Throwable>(first, third), backend.captured)
    }

    @Test
    fun the_switch_is_the_same_gate_the_sdks_before_send_reads() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)
        core.init(config, enabled = true)

        core.setEnabled(false)

        // beforeSend drops every event — including a real crash the SDK caught
        // itself — by reading exactly this.
        assertFalse(backend.lastGate!!.enabled)
    }

    @Test
    fun recording_before_init_does_nothing_and_does_not_throw() {
        val backend = FakeBackend()

        CrashReporterCore(backend).recordException(IllegalStateException("too early"))

        assertTrue(backend.captured.isEmpty())
    }

    @Test
    fun an_sdk_that_throws_never_takes_the_app_down() {
        val exploding = object : CrashBackend {
            override fun start(config: CrashReportingConfig, gate: CrashReportGate) = error("sdk init failed")

            override fun capture(throwable: Throwable) = error("sdk capture failed")

            override fun addBreadcrumb(category: String, message: String) = error("sdk breadcrumb failed")
        }
        val core = CrashReporterCore(exploding)

        core.init(config, enabled = true)
        core.recordException(IllegalStateException("x"))
    }

    @Test
    fun a_routine_failure_is_not_reported_and_anything_else_still_is() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)
        val routine = IllegalStateException("routine")
        val bug = IllegalStateException("bug")
        core.init(config.copy(isRoutine = { it === routine }), enabled = true)

        core.recordException(routine)
        core.recordException(bug)

        assertEquals(listOf<Throwable>(bug), backend.captured)
    }

    @Test
    fun an_uncaught_routine_failure_is_still_reported() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)
        val routine = IllegalStateException("routine")
        core.init(config.copy(isRoutine = { it === routine }), enabled = true)

        core.recordUncaught(routine)

        assertEquals(listOf<Throwable>(routine), backend.captured)
    }

    @Test
    fun the_consent_gate_stops_the_handled_and_the_uncaught_path_alike() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)
        val routine = IllegalStateException("routine")
        val bug = IllegalStateException("bug")
        core.init(config.copy(isRoutine = { it === routine }), enabled = true)
        core.setEnabled(false)

        core.recordException(bug)
        core.recordUncaught(bug)
        core.recordUncaught(routine)

        assertTrue(backend.captured.isEmpty())
    }

    @Test
    fun a_routine_rule_that_throws_reports_the_failure_rather_than_losing_it() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)
        val bug = IllegalStateException("bug")
        core.init(config.copy(isRoutine = { error("rule failed") }), enabled = true)

        core.recordException(bug)

        assertEquals(listOf<Throwable>(bug), backend.captured)
    }

    @Test
    fun a_navigation_crumb_names_the_screen_and_never_its_arguments() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)
        core.init(config, enabled = true)

        core.recordNavigation("com.codingpit.muviss.feature.library.ui.ListRoute/{listId}?name=Alien%20Night")
        core.recordNavigation("com.codingpit.muviss.feature.detail.ui.DetailRoute/tt0111161")

        assertEquals(
            listOf("navigation" to "ListRoute", "navigation" to "DetailRoute"),
            backend.breadcrumbs,
        )
        assertTrue(backend.breadcrumbs.none { (_, message) -> message.contains("Alien") || message.contains("tt0111161") })
    }

    @Test
    fun no_navigation_is_recorded_while_reporting_is_off() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)
        core.init(config, enabled = true)

        core.setEnabled(false)
        core.recordNavigation("com.codingpit.muviss.feature.search.ui.SearchRoute")

        assertTrue(backend.breadcrumbs.isEmpty())
    }

    @Test
    fun no_navigation_is_recorded_before_the_sdk_is_started() {
        val backend = FakeBackend()
        val core = CrashReporterCore(backend)

        core.recordNavigation("com.codingpit.muviss.feature.search.ui.SearchRoute")
        core.init(config.copy(dsn = ""), enabled = true)

        assertTrue(backend.breadcrumbs.isEmpty())
    }

    @Test
    fun a_failing_breadcrumb_call_never_takes_the_app_down() {
        val exploding = object : CrashBackend {
            override fun start(config: CrashReportingConfig, gate: CrashReportGate) = Unit

            override fun capture(throwable: Throwable) = Unit

            override fun addBreadcrumb(category: String, message: String) = error("sdk breadcrumb failed")
        }
        val core = CrashReporterCore(exploding)
        core.init(config, enabled = true)

        core.recordNavigation("com.codingpit.muviss.feature.search.ui.SearchRoute")
    }
}
