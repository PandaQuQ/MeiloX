package com.ljyh.mei.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.neoruaa.glasmio.glass.LocalBlurBackdrop
import io.github.neoruaa.glasmio.glass.render.backdrops.LayerBackdrop
import io.github.neoruaa.glasmio.ui.GlasmioPopUpButton

internal val LocalPopUpButtonPageBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

@Composable
internal fun <T> MeiloXPopUpButton(
    selected: T,
    items: List<T>,
    onSelected: (T) -> Unit,
    label: @Composable (T) -> String,
    enabled: Boolean = true,
) {
    GlasmioPopUpButton(
        selected = selected,
        items = items,
        onSelected = onSelected,
        label = label,
        enabled = enabled,
        backdrop = LocalPopUpButtonPageBackdrop.current ?: LocalBlurBackdrop.current,
    )
}
