package com.codingpit.muviss.detekt

import io.gitlab.arturbosch.detekt.test.compileAndLint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ViewModelPropertyAfterInitTest {

    private fun lint(code: String) = ViewModelPropertyAfterInit().compileAndLint(code)

    /** The shape of #1319: `init` stores a job, and the property's `= null` runs afterwards. */
    @Test
    fun a_nullable_job_declared_after_the_init_that_stores_it_is_flagged() {
        val findings = lint(
            """
            class MutedGenresViewModel {
                init {
                    browse()
                }

                private var browseJob: Any? = null

                private fun browse() {
                    browseJob = Any()
                }
            }
            """.trimIndent(),
        )

        assertEquals(1, findings.size)
    }

    @Test
    fun a_delegated_property_after_init_is_flagged() {
        val findings = lint(
            """
            class SomeViewModel {
                init {
                    println()
                }

                private val name by lazy { "a" }
            }
            """.trimIndent(),
        )

        assertEquals(1, findings.size)
    }

    @Test
    fun a_property_above_init_is_not_flagged() {
        val findings = lint(
            """
            class SomeViewModel {
                private var job: Any? = null

                init {
                    job = Any()
                }
            }
            """.trimIndent(),
        )

        assertTrue(findings.isEmpty())
    }

    @Test
    fun a_getter_and_a_companion_property_after_init_are_not_flagged() {
        val findings = lint(
            """
            class SomeViewModel {
                init {
                    println()
                }

                val size: Int get() = 1

                companion object {
                    val NAME = "a"
                }
            }
            """.trimIndent(),
        )

        assertTrue(findings.isEmpty())
    }

    @Test
    fun a_class_that_is_not_a_view_model_is_not_flagged() {
        val findings = lint(
            """
            class SomeRepository {
                init {
                    println()
                }

                private var job: Any? = null
            }
            """.trimIndent(),
        )

        assertTrue(findings.isEmpty())
    }
}
