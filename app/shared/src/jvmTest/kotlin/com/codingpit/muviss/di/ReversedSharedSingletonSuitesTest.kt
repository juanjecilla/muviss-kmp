package com.codingpit.muviss.di

import com.codingpit.muviss.progress.AtomicTickTest
import com.codingpit.muviss.storeshot.StoreShotTest
import org.junit.runner.RunWith
import org.junit.runners.Suite

/**
 * Runs the suites that share `appModules`' singletons a second time, in the reverse of the order Gradle's class scan
 * gives them (#1469, from #1270), so a suite that only passes because of what ran before it fails here.
 *
 * `StoreShotTest` returns at once without `-Pstoreshot`, so only a run with that property orders its graph first.
 * A new suite that builds a graph from `appModules` belongs in this list, ahead of the ones that sort before it.
 */
@RunWith(Suite::class)
@Suite.SuiteClasses(
    StoreShotTest::class,
    AtomicTickTest::class,
    SharedSingletonsTest::class,
    AppGraphTest::class,
)
class ReversedSharedSingletonSuitesTest
