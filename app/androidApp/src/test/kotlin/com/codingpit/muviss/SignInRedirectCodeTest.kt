package com.codingpit.muviss

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SignInRedirectCodeTest {
    /** The `hasError` of each redirect reported as carrying no code. */
    private val reported = mutableListOf<Boolean>()

    private fun read(code: String?, hasError: Boolean = false) = signInRedirectCode(code, hasError) { reported += it }

    @Test
    fun `a redirect with a code returns it and reports nothing`() {
        assertEquals("abc123", read("abc123"))
        assertEquals(emptyList<Boolean>(), reported)
    }

    @Test
    fun `a redirect with an error and no code is reported`() {
        assertNull(read(code = null, hasError = true))
        assertEquals(listOf(true), reported)
    }

    @Test
    fun `a blank code counts as no code`() {
        assertNull(read(code = " "))
        assertEquals(listOf(false), reported)
    }
}
