package com.ljyh.mei.ui.screen.setting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ljyh.mei.source.api.MusicProvider
import com.ljyh.mei.source.api.SourceCapability
import com.ljyh.mei.source.core.ProviderRegistry
import com.ljyh.mei.ui.model.LyricVariant
import com.ljyh.mei.utils.lyric.LyricPrioritySettingsStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A selectable audio source for per-source lyric priority overrides. */
data class LyricSourceOption(val providerId: String, val displayName: String)

@HiltViewModel
class LyricPrioritySettingsViewModel @Inject constructor(
    private val store: LyricPrioritySettingsStore,
    registry: ProviderRegistry,
) : ViewModel() {
    val settings = store.settings

    val sources = registry.providers
        .map(::toLyricSourceOptions)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            toLyricSourceOptions(registry.providers.value),
        )

    fun setSourceOrder(providerId: String, order: List<LyricVariant>) {
        viewModelScope.launch { store.setSourceOrder(providerId, order) }
    }

    fun removeSourceRule(providerId: String) {
        viewModelScope.launch { store.removeSourceRule(providerId) }
    }
}

private fun toLyricSourceOptions(providers: List<MusicProvider>): List<LyricSourceOption> =
    providers.filter { SourceCapability.PLAYBACK in it.capabilities }.map { provider ->
        LyricSourceOption(provider.id, provider.displayName.ifBlank { provider.id })
    }.distinctBy(LyricSourceOption::providerId)
