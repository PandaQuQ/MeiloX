package com.ljyh.mei.ui.component.player.component

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import io.github.neoruaa.glasmio.glass.GlasmioMenuAnchorState
import io.github.neoruaa.glasmio.ui.GlasmioCascadingMenu
import io.github.neoruaa.glasmio.ui.GlasmioCascadingMenuItem

@Composable
internal fun PlayerPopoverCascadingMenu(
    anchorBounds: Rect?,
    menuAnchorState: GlasmioMenuAnchorState?,
    viewportBounds: Rect?,
    title: String,
    expandedDescription: String,
    collapsedDescription: String,
    centerHorizontally: Boolean,
    expandFromAnchor: Alignment.Horizontal?,
    forceBelowAnchor: Boolean,
    useAccentIcons: Boolean,
    onDismiss: () -> Unit,
    items: List<GlasmioCascadingMenuItem>,
) = GlasmioCascadingMenu(
    anchorBounds = anchorBounds,
    menuAnchorState = menuAnchorState,
    viewportBounds = viewportBounds,
    title = title,
    expandedDescription = expandedDescription,
    collapsedDescription = collapsedDescription,
    centerHorizontally = centerHorizontally,
    expandFromAnchor = expandFromAnchor,
    forceBelowAnchor = forceBelowAnchor,
    useAccentIcons = useAccentIcons,
    popoverMotion = true,
    onDismiss = onDismiss,
    items = items,
)
