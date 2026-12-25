package com.codingpit.muviss.core.billing

import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * Whether selling is switched on, remotely. Off means the store SDK is never started and the paywall
 * is the plain "not available yet" dialog, whatever the build carries. Like the sync switches it only
 * governs what the app does: what the server accepts is decided by the `entitlement` row alone.
 */
interface PaywallSwitch {
    /** Follows the served value, for what is on screen and for starting the SDK. */
    val enabled: Flow<Boolean>

    /** Waits for the stored copy, never for the network. */
    suspend fun isOn(): Boolean

    /** What an app without Remote Config gets: nothing is sold. */
    object AlwaysOff : PaywallSwitch {
        override val enabled: Flow<Boolean> = flowOf(false)

        override suspend fun isOn(): Boolean = false
    }
}

internal class RemotePaywallSwitch(private val remoteConfig: RemoteConfig) : PaywallSwitch {
    /** The stored copy is read first, so a collector never sees the compiled default ahead of a stored value. */
    override val enabled: Flow<Boolean> = flow {
        remoteConfig.awaitStored()
        emitAll(remoteConfig.values.map { it.paywallEnabled })
    }.distinctUntilChanged()

    override suspend fun isOn(): Boolean = remoteConfig.awaitStored().paywallEnabled
}
