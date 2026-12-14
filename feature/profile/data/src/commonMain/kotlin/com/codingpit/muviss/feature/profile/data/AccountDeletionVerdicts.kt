package com.codingpit.muviss.feature.profile.data

import com.codingpit.muviss.core.sync.AccountDeletionOutcome
import com.codingpit.muviss.feature.profile.domain.AccountDeletionVerdict

/** The engine's answer as the profile feature states it (#1412). Exhaustive on purpose: a new outcome must say what the person is told. */
internal fun AccountDeletionOutcome.toVerdict(): AccountDeletionVerdict = when (this) {
    AccountDeletionOutcome.Deleted -> AccountDeletionVerdict.Deleted
    AccountDeletionOutcome.DeletedOtherAccountsLibraryKept -> AccountDeletionVerdict.DeletedLibraryKept
    is AccountDeletionOutcome.DeletedLocalDataNotErased -> AccountDeletionVerdict.DeletedLibraryNotErased
    is AccountDeletionOutcome.Failed -> AccountDeletionVerdict.Failed
    AccountDeletionOutcome.NotSignedIn -> AccountDeletionVerdict.NotSignedIn
    AccountDeletionOutcome.AccountChanged -> AccountDeletionVerdict.AccountChanged
}
