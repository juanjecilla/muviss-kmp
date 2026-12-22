package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * A paid feature's remote on/off switch (#1158): the third gate after the build ([SyncAvailability]) and the
 * person's [EntitlementGate]. Off means the feature is not offered and nothing of it reaches the server. It
 * never signs anyone out and never touches local data, so turning it back on resumes where it left off.
 *
 * It only governs what the app does. What the server accepts is decided by the `entitlement` row alone.
 */
interface RemoteSwitch {
    /** Follows the served value, for what is on screen and for scheduling. */
    val enabled: Flow<Boolean>

    /** Asked before talking to the server. Waits for the stored copy, never for the network. */
    suspend fun isOn(): Boolean
}

/** Whether sync is switched on. */
interface SyncSwitch : RemoteSwitch {
    /** The default for an engine built on its own, as [EntitlementGate.AlwaysEntitled] is. */
    object AlwaysOn : SyncSwitch {
        override val enabled: Flow<Boolean> = flowOf(true)

        override suspend fun isOn(): Boolean = true
    }
}

/** Whether co-watch is switched on. Co-watch is built on sync, so it needs both switches. */
interface CoWatchSwitch : RemoteSwitch {
    object AlwaysOn : CoWatchSwitch {
        override val enabled: Flow<Boolean> = flowOf(true)

        override suspend fun isOn(): Boolean = true
    }
}

internal class RemoteSyncSwitch(private val remoteConfig: RemoteConfig) : SyncSwitch {
    override val enabled: Flow<Boolean> = remoteConfig.follow { it.syncEnabled }

    override suspend fun isOn(): Boolean = remoteConfig.awaitStored().syncEnabled
}

internal class RemoteCoWatchSwitch(private val remoteConfig: RemoteConfig) : CoWatchSwitch {
    override val enabled: Flow<Boolean> = remoteConfig.follow { it.coWatchOn }

    override suspend fun isOn(): Boolean = remoteConfig.awaitStored().coWatchOn
}

private val RemoteValues.coWatchOn: Boolean get() = syncEnabled && coWatchEnabled

/** The stored copy is read first, so a collector never sees the compiled default ahead of a stored value. */
private fun RemoteConfig.follow(read: (RemoteValues) -> Boolean): Flow<Boolean> = flow {
    awaitStored()
    emitAll(values.map(read))
}.distinctUntilChanged()
