package com.ljyh.mei.ui.screen.social

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.icons.SfIcon

private val OfficialMessagesAvatarBackground = Color(0xFFFC3D4A)

@Composable
internal fun OfficialMessagesAvatar() {
    Box(
        Modifier.size(44.dp).background(OfficialMessagesAvatarBackground, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        SfIcon(
            "speaker.wave.2.fill", null, size = 24.dp,
            tint = Color.White,
        )
    }
}
