package com.codingpit.muviss.core.sync

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SignInFeedbackTest {
    private val feedback = SignInFeedback()

    private suspend fun shown() = feedback.lastFailure.first()

    @Test
    fun a_redirect_with_no_pending_sign_in_reports_nothing() = runTest {
        feedback.redirectedWithoutCode(hasError = true)
        feedback.redirectedWithoutCode(hasError = false)

        assertNull(shown())
    }

    @Test
    fun a_redirect_with_an_error_reports_a_declined_sign_in_while_one_is_pending() = runTest {
        feedback.attemptStarted()

        feedback.redirectedWithoutCode(hasError = true)

        assertEquals(SignInFailure.Declined, shown())
    }

    @Test
    fun a_redirect_with_nothing_reports_a_missing_code_while_a_sign_in_is_pending() = runTest {
        feedback.attemptStarted()

        feedback.redirectedWithoutCode(hasError = false)

        assertEquals(SignInFailure.NoCode, shown())
    }

    @Test
    fun a_pending_sign_in_is_reported_once() = runTest {
        feedback.attemptStarted()
        feedback.redirectedWithoutCode(hasError = true)
        feedback.consume()

        feedback.redirectedWithoutCode(hasError = true)

        assertNull(shown())
    }

    @Test
    fun a_finished_sign_in_is_no_longer_pending() = runTest {
        feedback.attemptStarted()
        feedback.attemptFinished()

        feedback.redirectedWithoutCode(hasError = true)

        assertNull(shown())
    }

    @Test
    fun any_reported_failure_ends_the_pending_sign_in() = runTest {
        feedback.attemptStarted()
        feedback.report(SignInFailure.Cancelled)

        feedback.redirectedWithoutCode(hasError = true)

        assertEquals(SignInFailure.Cancelled, shown())
    }
}
