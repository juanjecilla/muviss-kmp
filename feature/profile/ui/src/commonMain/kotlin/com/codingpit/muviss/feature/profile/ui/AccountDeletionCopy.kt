package com.codingpit.muviss.feature.profile.ui

import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.feature.profile.domain.AccountDeletionVerdict
import com.codingpit.muviss.feature.profile.ui.generated.resources.Res
import com.codingpit.muviss.feature.profile.ui.generated.resources.account_deletion_account_changed
import com.codingpit.muviss.feature.profile.ui.generated.resources.account_deletion_confirm_erase
import com.codingpit.muviss.feature.profile.ui.generated.resources.account_deletion_confirm_keep
import com.codingpit.muviss.feature.profile.ui.generated.resources.account_deletion_deleted
import com.codingpit.muviss.feature.profile.ui.generated.resources.account_deletion_deleted_library_kept
import com.codingpit.muviss.feature.profile.ui.generated.resources.account_deletion_failed
import com.codingpit.muviss.feature.profile.ui.generated.resources.account_deletion_library_not_erased
import com.codingpit.muviss.feature.profile.ui.generated.resources.account_deletion_not_signed_in

/*
 * The account-deletion wording (#1412). The confirmation says whether this device's library is erased with the
 * account or kept because it belongs to another one, and the result says the same for the outcome. Only the
 * copy lives here; when the confirmation and result are shown is the calling screen's (see docs/SYNC.md).
 */

/** The confirmation's last sentence: what happens to this device's library. Names the library, never the account. */
internal fun deleteAccountConfirmationText(libraryWillBeErased: Boolean): UiText = UiText.Resource(
    if (libraryWillBeErased) Res.string.account_deletion_confirm_erase else Res.string.account_deletion_confirm_keep,
)

internal fun AccountDeletionVerdict.toUiText(): UiText = UiText.Resource(
    when (this) {
        AccountDeletionVerdict.Deleted -> Res.string.account_deletion_deleted
        AccountDeletionVerdict.DeletedLibraryKept -> Res.string.account_deletion_deleted_library_kept
        AccountDeletionVerdict.DeletedLibraryNotErased -> Res.string.account_deletion_library_not_erased
        AccountDeletionVerdict.Failed -> Res.string.account_deletion_failed
        AccountDeletionVerdict.NotSignedIn -> Res.string.account_deletion_not_signed_in
        AccountDeletionVerdict.AccountChanged -> Res.string.account_deletion_account_changed
    },
)
