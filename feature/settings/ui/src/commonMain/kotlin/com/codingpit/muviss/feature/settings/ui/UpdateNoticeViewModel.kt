@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.CrashReporter
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.feature.settings.domain.CheckForUpdatesUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveUpdateNoticeUseCase
import com.codingpit.muviss.feature.settings.domain.SetUpdateCheckEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.UpdateNotice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The desktop update notice's row in Settings > About (#82, ADR 0041). Only composed where the platform offers it. */
class UpdateNoticeViewModel(
    private val observe: ObserveUpdateNoticeUseCase,
    private val setEnabled: SetUpdateCheckEnabledUseCase,
    private val check: CheckForUpdatesUseCase,
) : ViewModel() {

    private val toggles = Mutex()
    private val _state = MutableStateFlow(UpdateNotice())
    val state: StateFlow<UpdateNotice> = _state.asStateFlow()

    // One ordered pipeline for live updates and re-reads: a re-read restarts the observation (the restart runs the
    // select again), so a re-read cannot land after, and overwrite, a newer live value.
    private val reads = MutableStateFlow(0L)
    private val applied = MutableStateFlow(Read(number = -1L, succeeded = false))

    private data class Read(val number: Long, val succeeded: Boolean)

    init {
        reads
            .flatMapLatest { read ->
                // Caught inside, not on the whole pipeline: one failed read ends only this observation, and the next
                // resume subscribes again (#1973).
                observe()
                    .map<UpdateNotice, Pair<Long, UpdateNotice?>> { notice -> read to notice }
                    .catch { failure ->
                        CrashReporter.recordException(failure)
                        emit(read to null)
                    }
            }
            .onEach { (read, notice) ->
                if (notice != null) _state.update { notice }
                applied.value = Read(read, succeeded = notice != null)
            }
            .launchInReporting(viewModelScope)
    }

    /**
     * Called each time the Settings screen is resumed, not only when this view model is created: a tab switch restores
     * the back-stack entry without re-running `init`. Opening Settings is the only moment a check can run (ADR 0041).
     * The use case decides whether it is due, so a visit inside the day, or with the switch off, touches nothing.
     *
     * The row is read again first, and after the check: a write from another desktop process on the same profile
     * notifies only that process's listeners, so without the re-read this screen could show Off (and offer On) while
     * the check runs on consent the other process gave, or keep an answer the other process replaced.
     */
    fun onSettingsOpened() {
        viewModelScope.launchReporting {
            // A row that could not be read is not checked against: the screen may show a switch another process changed.
            if (!refresh()) return@launchReporting
            check()
            refresh()
        }
    }

    // Restarts the observation and waits until its fresh read is on screen. False when that read failed.
    private suspend fun refresh(): Boolean {
        val read = reads.updateAndGet { it + 1 }
        return applied.first { it.number >= read }.succeeded
    }

    /**
     * Turning the switch on checks straight away when a check is due; turning it off makes no request. The erase count
     * is read here, at the tap, so a tap queued behind a slower write still loses to a Delete all data that ran after
     * it. Taps are written one at a time in the order they were made, so the last tap is the value stored. The check
     * runs outside the lock: it is a network call, and the next tap must not wait for it.
     */
    fun onToggled(enabled: Boolean) {
        val requestedAt = setEnabled.request()
        viewModelScope.launchReporting {
            toggles.withLock { setEnabled(enabled, requestedAt) }
            if (enabled) check()
        }
    }
}
