@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.profile.data

import com.codingpit.muviss.core.billing.Entitlement
import com.codingpit.muviss.core.billing.EntitlementProvider
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.sync.DeepLinkRedirectTarget
import com.codingpit.muviss.core.sync.EntitlementGate
import com.codingpit.muviss.core.sync.NoOpSyncBackend
import com.codingpit.muviss.core.sync.OAUTH_REDIRECT_URI
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.SignInFeedback
import com.codingpit.muviss.core.sync.SyncAvailability
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncEngine
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncSwitch
import com.codingpit.muviss.core.sync.SyncTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.profile.domain.SyncAccountState
import com.codingpit.muviss.feature.profile.domain.SyncOutcomeSummary
import com.codingpit.muviss.feature.profile.domain.SyncProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two gates the profile screen has to tell apart (ADR 0018): a build
 * without sync renders nothing, while a build with sync that the user has not
 * paid for renders the row and a way to buy it. Getting these the same way
 * round would either hide a purchasable feature or advertise one the app
 * cannot perform.
 */
class CoreSyncRepositoryGatingTest {

    private class ImmediateDispatchers(d: CoroutineDispatcher) : AppDispatchers {
        override val default = d
        override val io = d
    }

    private class StubBackend(session: SyncSession?) : SyncBackend {
        override val id = SyncBackendId.SUPABASE
        override val session: Flow<SyncSession?> = MutableStateFlow(session)
        override suspend fun signInAnonymously() = error("not used")
        override suspend fun beginOAuth(provider: OAuthProvider, redirectUri: String) = Result.success("https://stub.test/authorize?provider=${provider.wireName}&redirect_to=$redirectUri")

        override suspend fun completeOAuth(authCode: String) = error("not used")
        override suspend fun signOut() = Unit
        override suspend fun push(changes: SyncChangeSet) = Result.success(Unit)
        override suspend fun pull(after: Map<SyncTable, SyncCursor>, onPage: suspend (SyncPage) -> Unit) = Result.success(Unit)
        override suspend fun syncGrantedUntil(): Long? = Long.MAX_VALUE
        override suspend fun refreshSession() = error("not used")
        override suspend fun fetchEntitlement() = error("not used")
        override suspend fun deleteAccount(accountId: String) = error("not used")
    }

    private class StubEntitlements(entitlement: Entitlement) : EntitlementProvider {
        override val entitlement: Flow<Entitlement> = MutableStateFlow(entitlement)
        override suspend fun refresh() = Unit
    }

    private val signedIn = SyncSession(
        backendId = SyncBackendId.SUPABASE,
        userId = "user-1",
        email = "person@example.com",
        accessToken = "token",
        refreshToken = null,
        expiresAtEpochMs = null,
    )

    private val feedback = SignInFeedback()

    private fun repository(
        configured: Boolean = true,
        entitlement: Entitlement = Entitlement.Active,
        session: SyncSession? = signedIn,
        switchedOn: Boolean = true,
        backendOverride: SyncBackend? = null,
    ): CoreSyncRepository {
        val database = inMemoryDatabase()
        val backend = backendOverride ?: StubBackend(session)
        val gate = EntitlementGate { entitlement.isEntitled }
        val clock = FakeClock(1_000L)
        val engine = SyncEngine(backend, database, ImmediateDispatchers(UnconfinedTestDispatcher()), clock, gate)
        return CoreSyncRepository(
            availability = SyncAvailability { configured },
            backend = backend,
            engine = engine,
            entitlements = StubEntitlements(entitlement),
            signInFeedback = feedback,
            redirectTarget = DeepLinkRedirectTarget(),
            flags = FakeFeatureFlags(),
            coordinator = idleCoordinator(engine, clock, CoroutineScope(Job())),
            syncSwitch = object : SyncSwitch {
                override val enabled = MutableStateFlow(switchedOn)

                override suspend fun isOn() = switchedOn
            },
        )
    }

    @Test
    fun sync_switched_off_remotely_reports_unavailable_to_a_signed_in_account() = runTest {
        val state = repository(entitlement = Entitlement.Active, switchedOn = false).observeAccount().first()

        assertEquals(SyncAccountState.Unavailable, state)
    }

    @Test
    fun a_build_without_sync_reports_unavailable_whatever_the_entitlement_says() = runTest {
        val state = repository(configured = false, entitlement = Entitlement.Active).observeAccount().first()

        // SYNC_ENABLED or the Supabase keys are missing, so there is nothing to
        // unlock — offering a purchase here would sell something the binary
        // cannot do.
        assertEquals(SyncAccountState.Unavailable, state)
    }

    @Test
    fun an_unentitled_signed_in_user_sees_a_locked_row_not_a_hidden_one() = runTest {
        val state = repository(entitlement = Entitlement.Inactive, session = signedIn).observeAccount().first()

        assertEquals(SyncAccountState.Locked(email = "person@example.com"), state)
    }

    @Test
    fun a_signed_out_user_is_offered_sign_in_not_a_paywall() = runTest {
        val state = repository(entitlement = Entitlement.Inactive, session = null).observeAccount().first()

        // The entitlement is learned through an account: a desktop user who paid
        // on a phone has no store here and could never get past a paywall that
        // offered no sign-in (#286, ADR 0019).
        assertEquals(SyncAccountState.SignedOut, state)
    }

    @Test
    fun a_lapsed_subscriber_keeps_a_way_out_of_their_account() = runTest {
        val state = repository(entitlement = Entitlement.Inactive, session = signedIn).observeAccount().first()

        // Locked carries the email so the screen can still offer sign-out;
        // without it a lapsed subscriber is trapped behind the paywall.
        assertEquals(SyncAccountState.Locked(email = "person@example.com"), state)
    }

    @Test
    fun an_entitled_signed_in_user_sees_their_account() = runTest {
        val state = repository(entitlement = Entitlement.Active, session = signedIn).observeAccount().first()

        assertEquals(SyncAccountState.SignedIn(email = "person@example.com"), state)
    }

    @Test
    fun an_unanswered_entitlement_locks_rather_than_granting() = runTest {
        val state = repository(entitlement = Entitlement.Unknown, session = signedIn).observeAccount().first()

        assertEquals(SyncAccountState.Locked(email = "person@example.com"), state)
    }

    @Test
    fun syncing_while_unentitled_reports_it_instead_of_silently_doing_nothing() = runTest {
        // The button can still be on screen when an entitlement lapses mid-session.
        assertEquals(SyncOutcomeSummary.NotEntitled, repository(entitlement = Entitlement.Inactive).syncNow())
    }

    @Test
    fun syncing_while_entitled_runs_a_cycle() = runTest {
        val outcome = repository(entitlement = Entitlement.Active).syncNow()

        assertEquals(SyncOutcomeSummary.Success(syncedAtEpochMs = 1_000L), outcome)
    }

    @Test
    fun sign_in_asks_for_the_redirect_the_manifest_and_supabase_agree_on() = runTest {
        val url = repository().beginSignIn(SyncProvider.GITHUB).getOrThrow()

        // The redirect has to be byte-identical in three places that cannot
        // reference each other — this constant, the Android manifest's intent
        // filter, and Supabase's additional_redirect_urls. GoTrue rejects a
        // redirect that is not on its allow-list, so a drift here fails at the
        // browser rather than at compile time. Desktop is the exception and
        // supplies its own loopback URL through OAuthRedirectTarget (ADR 0017),
        // which is why this asserts against the scheme-based target explicitly
        // rather than whatever happens to be bound.
        assertEquals("muviss://auth-callback", OAUTH_REDIRECT_URI)
        assertTrue(url.contains("redirect_to=$OAUTH_REDIRECT_URI"), "expected the redirect in: $url")
        assertTrue(url.contains("provider=github"), "expected the provider in: $url")
    }

    @Test
    fun starting_a_sign_in_marks_one_as_pending() = runTest {
        repository(session = null).beginSignIn(SyncProvider.GITHUB).getOrThrow()
        feedback.redirectedWithoutCode(hasError = true)

        assertEquals(com.codingpit.muviss.core.sync.SignInFailure.Declined, feedback.lastFailure.first())
    }

    @Test
    fun a_build_without_sync_never_has_a_pending_sign_in() = runTest {
        repository(configured = false, session = null, backendOverride = NoOpSyncBackend())
            .beginSignIn(SyncProvider.GITHUB)
        feedback.redirectedWithoutCode(hasError = true)

        assertNull(feedback.lastFailure.first())
    }
}
