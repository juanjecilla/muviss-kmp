package com.codingpit.muviss.feature.profile.ui

import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.feature.profile.domain.AccountDeletionVerdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AccountDeletionCopyTest {

    @Test
    fun every_verdict_has_copy_of_its_own() {
        val copy = AccountDeletionVerdict.entries.map { it.toUiText() }

        assertTrue(copy.all { it is UiText.Resource }, "each verdict is a localized resource, never a message")
        assertEquals(AccountDeletionVerdict.entries.size, copy.toSet().size, "no two verdicts share a sentence")
    }

    @Test
    fun the_library_kept_verdict_is_not_worded_as_an_erased_one() {
        assertNotEquals(
            AccountDeletionVerdict.Deleted.toUiText(),
            AccountDeletionVerdict.DeletedLibraryKept.toUiText(),
            "a kept library must not read as an erased one",
        )
    }

    @Test
    fun the_confirmation_says_whether_this_devices_library_is_erased_or_kept() {
        assertNotEquals(deleteAccountConfirmationText(libraryWillBeErased = true), deleteAccountConfirmationText(libraryWillBeErased = false))
    }
}
