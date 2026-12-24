package com.ljyh.mei.ui.screen.setting

import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import io.github.neoruaa.glasmio.core.LocalGlassColors
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ljyh.mei.R
import com.ljyh.mei.constants.AutoCacheEnabledKey
import com.ljyh.mei.constants.AutoCachePlaybackThresholdKey
import com.ljyh.mei.constants.AutoCacheQualityKey
import com.ljyh.mei.constants.DownloadPathKey
import com.ljyh.mei.constants.DownloadQuality
import com.ljyh.mei.constants.DownloadQualityKey
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.ui.GlasmioSegmentedControl
import com.ljyh.mei.ui.navigation.MeiloXPinnedListPage
import io.github.neoruaa.glasmio.ui.GlasmioStepper
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import io.github.neoruaa.glasmio.ui.GlasmioTextField
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.icons.SfSymbol
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerAwareWindowInsets
import com.ljyh.mei.utils.DownloadManager
import com.ljyh.mei.utils.rememberEnumPreference
import com.ljyh.mei.utils.rememberPreference

@Composable
fun DownloadSetting() {
    val navController = LocalNavController.current
    val insets = LocalPlayerAwareWindowInsets.current.asPaddingValues()
    val (downloadPath, onDownloadPathChange) = rememberPreference(
        DownloadPathKey,
        DownloadManager.getDefaultDownloadPath(),
    )
    val (downloadQuality, onDownloadQualityChange) = rememberEnumPreference(
        DownloadQualityKey,
        DownloadQuality.EXHIGH,
    )
    val (automaticCache, onAutomaticCacheChange) = rememberPreference(AutoCacheEnabledKey, false)
    val (threshold, onThresholdChange) = rememberPreference(AutoCachePlaybackThresholdKey, 5)
    val (automaticQuality, onAutomaticQualityChange) = rememberEnumPreference(
        AutoCacheQualityKey,
        DownloadQuality.EXHIGH,
    )

    MeiloXPinnedListPage(
        title = stringResource(R.string.download_settings),
        onNavigateBack = navController::navigateUp,
        bottomPadding = insets.calculateBottomPadding(),
    ) {
        item {
            SettingsGroup(stringResource(R.string.download_storage)) {
                GlasmioListRow(
                    title = stringResource(R.string.download_save_location),
                    systemName = "folder",
                )
                GlasmioTextField(
                    value = downloadPath,
                    onValueChange = onDownloadPathChange,
                )
            }
        }
        item {
            SettingsGroup(stringResource(R.string.download_quality)) {
                DownloadQuality.entries.forEach { quality ->
                    DownloadQualitySelectionRow(quality = quality, selected = quality == downloadQuality, onClick = { onDownloadQualityChange(quality) })
                }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.automatic_cache)) {
                SettingsToggleRow(
                    title = stringResource(R.string.automatic_cache_by_play_count),
                    symbol = "arrow.down.circle",
                    description = stringResource(R.string.automatic_cache_description),
                    checked = automaticCache,
                    onCheckedChange = onAutomaticCacheChange,
                )
            }
        }
        if (automaticCache) {
            item {
                SettingsGroup(stringResource(R.string.automatic_cache_threshold)) {
                    GlasmioListRow(
                        title = stringResource(R.string.automatic_cache_count, threshold),
                        trailing = {
                            GlasmioStepper(value = threshold, onValueChange = onThresholdChange, range = 1..100)
                        },
                    )
                }
            }
            item {
                SettingsGroup(stringResource(R.string.automatic_cache_quality)) {
                    DownloadQuality.entries.forEach { quality ->
                        DownloadQualitySelectionRow(quality = quality, selected = quality == automaticQuality, onClick = { onAutomaticQualityChange(quality) })
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadQualitySelectionRow(
    quality: DownloadQuality,
    selected: Boolean,
    onClick: () -> Unit,
) {
    GlasmioListRow(
        title = quality.label,
        subtitle = quality.description,
        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        trailing = {
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                if (selected) {
                    SfIcon(
                        "checkmark", contentDescription = null, size = 22.dp, fontSize = 17.sp,
                        weight = FontWeight(590), tint = LocalGlassColors.current.accent,
                        fontFeatureSettings = "", fitGlyphToBounds = false,
                    )
                }
            }
        },
    )
}
