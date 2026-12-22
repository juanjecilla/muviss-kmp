package com.codingpit.muviss

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.tooling.preview.Preview
import com.codingpit.muviss.core.common.notifications.NotificationPermissionRequester
import com.codingpit.muviss.core.common.review.ReviewPrompter
import com.codingpit.muviss.core.sync.OAUTH_CODE_PARAM
import com.codingpit.muviss.core.sync.SignInFeedback
import com.codingpit.muviss.notifications.AndroidNotificationPermissionRequester
import com.codingpit.muviss.review.AndroidReviewPrompter
import org.koin.core.context.GlobalContext

/**
 * Thin Android host. Two concerns live here rather than in shared `commonMain` code,
 * because both are Android-specific platform APIs with no KMP seam elsewhere in the app yet:
 *
 * - The `POST_NOTIFICATIONS` runtime permission (API 33+). It is only ever asked for at the
 *   moment the user turns notifications on — in Onboarding, the Notification Nudge or
 *   Settings (EPIC 47) — through [AndroidNotificationPermissionRequester], which this
 *   activity lends its result launcher to. It used to be asked once a show was saved
 *   (EPIC 30, #73), and before that on the very first launch; a denial on 13+ is sticky.
 * - Reading the notification tap's deep-link extra (`EXTRA_DEEP_LINK_MEDIA_ID`,
 *   set by `notifications.NewEpisodesNotifier`) and forwarding it into
 *   `MuvissApp()`, which navigates to that show's `DetailRoute` once
 *   composed (see its doc comment). `singleTask` launch mode (manifest) plus
 *   [onNewIntent] mean re-tapping a notification while the app is already
 *   running updates the same instance instead of stacking a new one.
 */
class MainActivity : ComponentActivity() {

    private var deepLinkMediaId by mutableStateOf<String?>(null)
    private var openNextPick by mutableStateOf(false)
    private var oauthCode by mutableStateOf<String?>(null)

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            notificationPermissions?.onResult(granted)
        }

    /** The process-wide review prompter, lent this activity so Play's review sheet has a window to draw on (#410). */
    private val reviewPrompter: AndroidReviewPrompter?
        get() = GlobalContext.getOrNull()?.get<ReviewPrompter>() as? AndroidReviewPrompter

    /** The process-wide requester, if the host bound the Android one (it always does outside tests). */
    private val notificationPermissions: AndroidNotificationPermissionRequester?
        get() = GlobalContext.getOrNull()?.get<NotificationPermissionRequester>() as? AndroidNotificationPermissionRequester

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // A recreated activity (rotation, process death) gets its launch intent back, extras and all:
        // only a fresh launch reads it, and a recreation restores what was still pending (#805). The
        // Pick Session request (#806, the widget's empty state or muviss://next-pick) follows the same rule.
        val isRecreated = savedInstanceState != null
        deepLinkMediaId = startupExtraValue(
            isRecreated = isRecreated,
            fromIntent = intent.deepLinkMediaIdExtra(),
            savedPending = savedInstanceState?.getString(STATE_PENDING_DEEP_LINK_MEDIA_ID),
        )
        openNextPick = startupExtraValue(
            isRecreated = isRecreated,
            fromIntent = true.takeIf { intent.opensNextPick() },
            savedPending = true.takeIf { savedInstanceState?.getBoolean(STATE_PENDING_OPEN_NEXT_PICK) == true },
        ) ?: false
        // Read on a fresh launch only: reading a redirect without a code reports it.
        oauthCode = if (isRecreated) null else intent.oauthCode()
        notificationPermissions?.attach(
            launch = { requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) },
            // Android's own answer to "may I ask again?": false after a refusal the OS will no longer show (#326).
            rationale = { shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) },
        )
        // The store's review sheet (#410) needs this activity to draw on; it is taken back in onDestroy.
        reviewPrompter?.attach(this)

        setContent {
            MuvissApp(
                deepLinkMediaId = deepLinkMediaId,
                onDeepLinkConsumed = { deepLinkMediaId = null },
                openNextPick = openNextPick,
                onOpenNextPickConsumed = { openNextPick = false },
                oauthCode = oauthCode,
                onOAuthCodeConsumed = { oauthCode = null },
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Only a still-pending value is saved: once the consumer clears it, a recreation has nothing to restore.
        deepLinkMediaId?.let { outState.putString(STATE_PENDING_DEEP_LINK_MEDIA_ID, it) }
        if (openNextPick) outState.putBoolean(STATE_PENDING_OPEN_NEXT_PICK, true)
    }

    override fun onDestroy() {
        // A launcher belongs to its activity; a request in flight when it goes is a refusal.
        notificationPermissions?.detach()
        reviewPrompter?.detach(this)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        deepLinkMediaId = intent.deepLinkMediaIdExtra()
        openNextPick = intent.opensNextPick()
        oauthCode = intent.oauthCode()
    }

    private fun Intent.deepLinkMediaIdExtra(): String? = getStringExtra(EXTRA_DEEP_LINK_MEDIA_ID)

    /**
     * The widget's empty state, which carries [EXTRA_OPEN_NEXT_PICK], or a `muviss://next-pick` link from
     * elsewhere (`MuvissDeepLinks`, the manifest's `next-pick` filter).
     */
    private fun Intent.opensNextPick(): Boolean = getBooleanExtra(EXTRA_OPEN_NEXT_PICK, false) || data?.let { MuvissDeepLinks.isNextPick(it.scheme, it.host) } == true

    /**
     * The authorization code from an OAuth redirect (`muviss://auth-callback?code=…`,
     * see the manifest's second intent filter and ADR 0014).
     *
     * Null for every other launch. A redirect with no code, such as a declined sign-in, is
     * reported through [SignInFeedback], which ignores it unless a sign-in is pending.
     */
    private fun Intent.oauthCode(): String? {
        val redirect = data?.takeIf { it.scheme == OAUTH_SCHEME && it.host == OAUTH_HOST } ?: return null
        val hasError = !redirect.getQueryParameter("error").isNullOrBlank() || !redirect.getQueryParameter("error_description").isNullOrBlank()
        return signInRedirectCode(redirect.getQueryParameter(OAUTH_CODE_PARAM), hasError) {
            GlobalContext.getOrNull()?.get<SignInFeedback>()?.redirectedWithoutCode(it)
        }
    }

    companion object {
        /** Set by `notifications.NewEpisodesNotifier` on a per-show notification's tap intent. */
        const val EXTRA_DEEP_LINK_MEDIA_ID = "com.codingpit.muviss.DEEP_LINK_MEDIA_ID"

        private const val STATE_PENDING_DEEP_LINK_MEDIA_ID = "com.codingpit.muviss.PENDING_DEEP_LINK_MEDIA_ID"
        private const val STATE_PENDING_OPEN_NEXT_PICK = "com.codingpit.muviss.PENDING_OPEN_NEXT_PICK"

        /** Set by the "Watch next" widget's empty state to open the Pick Session (EPIC 51, #700). */
        const val EXTRA_OPEN_NEXT_PICK = "com.codingpit.muviss.OPEN_NEXT_PICK"

        // Must match the manifest's intent filter and :core:sync's
        // OAUTH_REDIRECT_URI. Split into scheme/host here because that is how
        // an Android Uri exposes them.
        private const val OAUTH_SCHEME = "muviss"
        private const val OAUTH_HOST = "auth-callback"
    }
}

/** The code a sign-in redirect carries, or null after telling [onNoCode] whether it carried an error. */
internal fun signInRedirectCode(code: String?, hasError: Boolean, onNoCode: (hasError: Boolean) -> Unit): String? {
    if (!code.isNullOrBlank()) return code
    onNoCode(hasError)
    return null
}

@Preview
@Composable
fun AppAndroidPreview() {
    MuvissApp()
}
