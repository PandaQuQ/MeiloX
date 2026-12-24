package com.ljyh.mei.ui.screen.setting

import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.preference.GlasmioSwitchPreference
import io.github.neoruaa.glasmio.ui.GlasmioReorderableGroup

@Composable
internal fun SettingsToggleRow(
    title: String,
    symbol: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    description: String? = null,
    enabled: Boolean = true,
    toggleModifier: Modifier = Modifier,
    modifier: Modifier = Modifier,
) {
    GlasmioSwitchPreference(
        modifier = modifier,
        title = { Text(title) },
        description = description,
        icon = symbol?.let { { SettingsOptionIcon(it) } },
        checked = checked,
        onCheckedChange = onCheckedChange,
        isEnabled = enabled,
        switchContentDescription = title,
        switchModifier = toggleModifier,
        switchOnTintColor = LocalGlassColors.current.accent,
    )
}

@Composable
internal fun <T> SettingsReorderableGroup(
    items: List<T>,
    onReorder: (List<T>) -> Unit,
    dragHandleContentDescription: String,
    moveUpLabel: String,
    moveDownLabel: String,
    modifier: Modifier = Modifier,
    itemContent: @Composable RowScope.(T) -> Unit,
) {
    GlasmioReorderableGroup(
        items = items,
        onReorder = onReorder,
        dragHandleContentDescription = dragHandleContentDescription,
        moveUpLabel = moveUpLabel,
        moveDownLabel = moveDownLabel,
        modifier = modifier,
        separatorStartInset = SettingsOptionIconSize + SettingsOptionIconGap,
        itemContent = itemContent,
    )
}
