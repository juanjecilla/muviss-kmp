package com.codingpit.muviss.feature.settings.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.feature.settings.domain.SetShelfCategoryShownUseCase
import com.codingpit.muviss.feature.settings.domain.SettingsActions
import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.error_generic
import com.codingpit.muviss.models.ShelfCategory
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

data class PersonalizationUiState(
    val loading: Boolean = true,
    val error: UiText? = null,
    val mutedGenreCount: Int = 0,
    val mutedGenresInSearch: Boolean = false,
    /** The kinds of Discover shelf that are off. */
    val hiddenShelfCategories: Set<ShelfCategory> = emptySet(),
)

/** Drives the Personalization screen's own rows. The "What's next?" rows have [NextPickSettingsViewModel]. */
class PersonalizationViewModel(
    private val observeSettings: ObserveSettingsUseCase,
    private val actions: SettingsActions,
    private val setShelfCategoryShown: SetShelfCategoryShownUseCase,
) : ViewModel() {

    private val _state = MutableStateFlow(PersonalizationUiState())
    val state: StateFlow<PersonalizationUiState> = _state.asStateFlow()

    // Declared above `init`, which assigns it: a property initializer below would run afterwards and reset it.
    private var observation: Job? = null

    init {
        observe()
    }

    /** Re-subscribes after a failed load (#73): a Flow that threw is finished and will not emit again on its own. */
    fun retry() {
        _state.update { it.copy(loading = true, error = null) }
        observe()
    }

    fun onMutedGenresInSearchToggled(enabled: Boolean) {
        viewModelScope.launchReporting { actions.setMutedGenresInSearch(enabled) }
    }

    fun onShelfCategoryToggled(category: ShelfCategory, shown: Boolean) {
        viewModelScope.launchReporting { setShelfCategoryShown(category, shown) }
    }

    private fun observe() {
        observation?.cancel()
        observation = observeSettings()
            .catch { e -> _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } }
            .onEach { settings ->
                _state.value = PersonalizationUiState(
                    loading = false,
                    mutedGenreCount = settings.mutedGenres.size,
                    mutedGenresInSearch = settings.mutedGenresInSearch,
                    hiddenShelfCategories = settings.hiddenShelfCategories,
                )
            }
            .launchInReporting(viewModelScope)
    }
}
