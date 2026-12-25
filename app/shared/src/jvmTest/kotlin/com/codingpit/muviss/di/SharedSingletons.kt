package com.codingpit.muviss.di

import org.koin.core.annotation.KoinInternalApi
import org.koin.core.instance.SingleInstanceFactory
import org.koin.core.module.Module

/**
 * Forgets every singleton the shared Koin modules have cached, so the next graph built from them resolves its own.
 *
 * `appModules` is one set of [Module] objects for the whole JVM, and a `single` keeps its instance in the factory the
 * module holds (`SingleInstanceFactory.value`), not in the Koin that resolved it. A second graph built from the same
 * modules while the first is still open therefore reuses the first graph's singletons: its `MuvissDatabase`, its
 * `SettingsRepository` (so an "absent" graph already has a settings row, from an earlier test's database), its
 * `SyncEngine` and `SyncCoordinator` (with an earlier test's scope, already cancelled). A per-test `single { ... }`
 * override only replaces the definition it binds; everything else still carries the earlier graph's state. This is the
 * flake of #1130.
 *
 * The helper is for graphs built with `koinApplication` and never closed, which is what the tests here do. A graph
 * started with `startKoin` and ended with `stopKoin()` is different: closing the Koin instance drops its cached
 * instances, so the next graph resolves fresh ones without this helper (pinned by
 * `SharedSingletonsTest.a_started_and_stopped_graph_gives_the_next_graph_fresh_singletons`).
 *
 * Reaching the cached factories needs `Module.mappings`, which Koin marks internal. A test-only helper is the one place
 * that may use it, so the opt-in is here and nowhere else.
 */
@OptIn(KoinInternalApi::class)
internal fun dropSharedSingletons(modules: List<Module> = appModules) {
    fun Module.dropCached() {
        mappings.values.forEach { factory -> if (factory is SingleInstanceFactory<*>) factory.dropAll() }
        includedModules.forEach { it.dropCached() }
    }
    modules.forEach { it.dropCached() }
}
