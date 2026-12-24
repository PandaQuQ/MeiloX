package com.ljyh.mei.ui.component.playlist

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.ljyh.mei.ui.component.home.HomeCoverImage

@Composable
fun ImageCollageContent(
    imageUrls: List<String>,
    modifier: Modifier = Modifier
) {
    if (imageUrls.size < 5) return

    val context = LocalContext.current
    @Composable
    fun RowScope.tile(index: Int, description: String) {
        val url = imageUrls[index]
        HomeCoverImage(
            model = remember(context, url) { ImageRequest.Builder(context).data(url).crossfade(true).build() },
            contentDescription = description,
            modifier = Modifier.weight(1f).aspectRatio(1f),
        )
    }

    Column(modifier) {
        Row(Modifier.fillMaxWidth()) {
            tile(0, "Image 1 (1:1)")
            tile(1, "Image 2 (1:1)")
        }
        Row(Modifier.fillMaxWidth()) {
            tile(2, "Image 3 (3:1)")
            tile(3, "Image 4 (3:1)")
            tile(4, "Image 5 (3:1)")
            Spacer(Modifier.weight(1f))
        }
    }
}
