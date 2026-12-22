package com.codingpit.muviss.feature.profile.domain

/**
 * How deleting the signed-in account ended, as the person must be told it (#1412). Carries no text: the copy
 * is the UI's. The data layer maps `:core:sync`'s outcome to this, so the UI never sees a sync type.
 */
enum class AccountDeletionVerdict {
    /** The account and its data are gone, and this device's library was erased with them. */
    Deleted,

    /** The account is gone, but this device's library belongs to another account and was kept. */
    DeletedLibraryKept,

    /** The account is gone, but this device's library could not be erased; "Delete all data" clears it. */
    DeletedLibraryNotErased,

    /** The server did not confirm, so nothing was deleted. */
    Failed,

    /** Nobody was signed in, so there was no account to delete. */
    NotSignedIn,

    /** Another account signed in before the deletion ran, so nothing was deleted. */
    AccountChanged,
}

/**
 * What the person is asked to confirm (#1412): deleting [accountId], and what happens to this device's library with it.
 * Handed back to [SyncRepository.deleteAccount], so the account deleted is the one they were asked about even if
 * another one signs in while the question is on screen. [email] is null when the provider shared none.
 */
data class AccountDeletionRequest(val accountId: String, val email: String?, val libraryWillBeErased: Boolean)
