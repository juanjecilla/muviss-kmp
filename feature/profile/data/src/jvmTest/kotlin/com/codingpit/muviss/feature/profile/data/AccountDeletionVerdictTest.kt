package com.codingpit.muviss.feature.profile.data

import com.codingpit.muviss.core.sync.AccountDeletionOutcome
import com.codingpit.muviss.core.sync.SyncFailureReason
import com.codingpit.muviss.feature.profile.domain.AccountDeletionVerdict
import kotlin.test.Test
import kotlin.test.assertEquals

class AccountDeletionVerdictTest {

    @Test
    fun each_outcome_is_stated_as_its_verdict() {
        assertEquals(AccountDeletionVerdict.Deleted, AccountDeletionOutcome.Deleted.toVerdict())
        assertEquals(AccountDeletionVerdict.DeletedLibraryKept, AccountDeletionOutcome.DeletedOtherAccountsLibraryKept.toVerdict())
        assertEquals(AccountDeletionVerdict.DeletedLibraryNotErased, AccountDeletionOutcome.DeletedLocalDataNotErased(SyncFailureReason.Unknown).toVerdict())
        assertEquals(AccountDeletionVerdict.Failed, AccountDeletionOutcome.Failed(SyncFailureReason.Offline).toVerdict())
        assertEquals(AccountDeletionVerdict.NotSignedIn, AccountDeletionOutcome.NotSignedIn.toVerdict())
        assertEquals(AccountDeletionVerdict.AccountChanged, AccountDeletionOutcome.AccountChanged.toVerdict())
    }
}
