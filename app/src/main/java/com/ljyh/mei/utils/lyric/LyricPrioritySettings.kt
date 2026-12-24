package com.ljyh.mei.utils.lyric

import android.content.Context
import androidx.datastore.preferences.core.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.ljyh.mei.constants.LyricSourceVariantOverridesKey
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.ui.model.LyricVariant
import com.ljyh.mei.utils.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

data class LyricPrioritySettingsState(
    val sourceOverrides: Map<String, List<LyricVariant>> = emptyMap(),
) {
    fun orderFor(providerId: String?): List<LyricVariant>? =
        providerId?.let { id -> sourceOverrides[id]?.let { sourceOrder(id, it) } }
}

internal fun sourceOrder(providerId: String, saved: List<LyricVariant>? = null): List<LyricVariant> {
    val defaults = LyricVariant.DefaultPriorityOrder
    val order = saved ?: when (providerId) {
        ProviderIds.NETEASE -> defaults
        "qqmusic" -> listOf(LyricVariant.QqQrc, LyricVariant.AppleMusic, LyricVariant.NeteaseYrc,
            LyricVariant.QqLrc, LyricVariant.NeteaseLrc)
        else -> listOf(LyricVariant.ProviderQrc, LyricVariant.AppleMusic, LyricVariant.NeteaseYrc,
            LyricVariant.QqQrc, LyricVariant.ProviderLrc, LyricVariant.NeteaseLrc, LyricVariant.QqLrc)
    }
    return if (providerId == ProviderIds.NETEASE || providerId == "qqmusic" || providerId == ProviderIds.LOCAL) {
        order.filterNot { it == LyricVariant.ProviderQrc || it == LyricVariant.ProviderLrc }
    } else order
}

internal fun normalizeLyricVariantOrder(
    values: List<LyricVariant>,
    defaultOrder: List<LyricVariant> = LyricVariant.DefaultPriorityOrder,
): List<LyricVariant> {
    val default = defaultOrder.distinct()
    val result = values.filter { it in default }.distinct().toMutableList()
    for (variant in default) {
        if (variant in result) continue
        val defaultIndex = default.indexOf(variant)
        val next = default.drop(defaultIndex + 1).firstOrNull { it in result }
        if (next == null) result.add(variant) else result.add(result.indexOf(next), variant)
    }
    return result
}

private val lyricPriorityGson = Gson()
private val lyricVariantOverrideType = object : TypeToken<Map<String, List<String>?>>() {}.type

internal fun decodeLyricVariantOverrides(value: String?): Map<String, List<LyricVariant>> {
    if (value.isNullOrBlank()) return emptyMap()
    val decoded = runCatching {
        lyricPriorityGson.fromJson<Map<String, List<String>?>>(value, lyricVariantOverrideType)
    }.getOrNull() ?: return emptyMap()
    return buildMap {
        decoded.forEach { (providerId, names) ->
            val id = providerId.trim()
            if (id.isEmpty() || names == null) return@forEach
            val values = names.mapNotNull { name ->
                LyricVariant.entries.firstOrNull { it.name == name }
            }
            if (values.isNotEmpty()) put(id, normalizeLyricVariantOrder(values))
        }
    }
}

internal fun encodeLyricVariantOverrides(overrides: Map<String, List<LyricVariant>>): String =
    lyricPriorityGson.toJson(overrides.mapValues { (_, order) ->
        normalizeLyricVariantOrder(order).map(LyricVariant::name)
    })

@Singleton
class LyricPrioritySettingsStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val settings: StateFlow<LyricPrioritySettingsState> = context.dataStore.data
        .map { preferences ->
            LyricPrioritySettingsState(
                sourceOverrides = decodeLyricVariantOverrides(preferences[LyricSourceVariantOverridesKey]),
            )
        }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, LyricPrioritySettingsState())

    suspend fun setSourceOrder(providerId: String, order: List<LyricVariant>) {
        context.dataStore.edit { preferences ->
            val overrides = decodeLyricVariantOverrides(preferences[LyricSourceVariantOverridesKey])
            preferences[LyricSourceVariantOverridesKey] =
                encodeLyricVariantOverrides(overrides + (providerId to order))
        }
    }

    suspend fun removeSourceRule(providerId: String) {
        context.dataStore.edit { preferences ->
            val overrides = decodeLyricVariantOverrides(preferences[LyricSourceVariantOverridesKey])
            if (providerId !in overrides) return@edit
            val updated = overrides - providerId
            if (updated.isEmpty()) preferences.remove(LyricSourceVariantOverridesKey)
            else preferences[LyricSourceVariantOverridesKey] = encodeLyricVariantOverrides(updated)
        }
    }
}
