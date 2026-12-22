package com.codingpit.muviss.schedule

import com.codingpit.muviss.core.common.secrets.SecretStore
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * The scheduled run's [SecretStore], over `secretsModule`'s. That one is built on first resolution, and
 * building it writes to the OS key store, which a run with no window must not do (ADR 0042).
 */
internal val headlessSecretsModule: Module = module {
    single<SecretStore> { NoVaultSecretStore }
}

private object NoVaultSecretStore : SecretStore {
    override suspend fun get(name: String): String? = null

    override suspend fun put(name: String, value: String) = refuse()

    override suspend fun clear(name: String) = refuse()

    override suspend fun clearAll() = refuse()

    private fun refuse(): Nothing = error("A scheduled check never writes a secret.")
}
