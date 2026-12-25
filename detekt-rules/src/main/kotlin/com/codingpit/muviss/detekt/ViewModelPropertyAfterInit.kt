package com.codingpit.muviss.detekt

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassInitializer
import org.jetbrains.kotlin.psi.KtProperty

/**
 * Flags a property with an initializer or delegate declared below an `init` block in a `*ViewModel`
 * class (#1322, the bug behind #1296 and #1319).
 *
 * Kotlin runs initializers and `init` blocks in declaration order. If `init` calls a function that
 * stores into a property declared further down, the initializer then runs and resets it. The JVM
 * backend omits a `= null` initializer, so that case passes on Android and desktop and fails only on
 * JS and Wasm, whose tests are off by default. Requiring every property above the first `init`
 * removes the order dependency without having to prove which functions `init` reaches.
 *
 * A property with only an accessor has nothing to run, and a companion object's properties are
 * initialized with the class, so neither is flagged.
 */
class ViewModelPropertyAfterInit(config: Config = Config.empty) : Rule(config) {

    override val issue: Issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.Defect,
        description = "A ViewModel property declared after init is initialized after init has run, " +
            "which resets what init stored — declare it above the init block.",
        debt = Debt.FIVE_MINS,
    )

    override fun visitClass(klass: KtClass) {
        super.visitClass(klass)
        if (klass.name?.endsWith("ViewModel") != true) return
        klass.body?.declarations.orEmpty()
            .dropWhile { it !is KtClassInitializer }
            .filterIsInstance<KtProperty>()
            .filter { it.hasInitializer() || it.hasDelegate() }
            .forEach { report(CodeSmell(issue, Entity.from(it), "${it.name}: ${issue.description}")) }
    }
}
