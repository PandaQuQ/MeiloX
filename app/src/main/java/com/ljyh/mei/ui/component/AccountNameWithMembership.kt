package com.ljyh.mei.ui.component

import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil3.DrawableImage
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Size
import com.ljyh.mei.source.api.SourceMembership
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerContentVisible
import com.ljyh.mei.ui.navigation.LocalMeiRoute
import io.github.neoruaa.glasmio.ui.GlasmioListRowText

@Composable
internal fun AccountNameWithMembership(
    name: String,
    membership: SourceMembership?,
    nameContent: @Composable (String, Modifier) -> Unit = { text, modifier -> GlasmioListRowText(text, modifier) },
) {
    if (membership == null) {
        nameContent(name, Modifier)
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        nameContent(name, Modifier.weight(1f, fill = false))
        MembershipBadge(membership)
    }
}

@Composable
private fun MembershipBadge(membership: SourceMembership) {
    val candidates = remember(membership.dynamicIconUrl, membership.iconUrl) {
        listOfNotNull(membership.dynamicIconUrl, membership.iconUrl).distinct()
    }
    var candidateIndex by remember(candidates) { mutableIntStateOf(0) }
    val currentUrl = candidates.getOrNull(candidateIndex)
    if (currentUrl == null) {
        OutlinedTextBadge(membership.label, Modifier.widthIn(max = 144.dp))
        return
    }
    key(currentUrl) {
        val route = LocalMeiRoute.current
        val isPageCurrent = if (route != null) {
            val nav = LocalNavController.current
            remember(nav, route) { derivedStateOf { nav.currentEntry == route } }.value
        } else {
            true
        }
        val isPlayerCovering = LocalPlayerContentVisible.current.value
        val lifecycleOwner = LocalLifecycleOwner.current
        var isLifecycleStarted by remember(lifecycleOwner) {
            mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        var wasStopped by remember(lifecycleOwner) { mutableStateOf(false) }
        var lifecycleReplayTick by remember(lifecycleOwner) { mutableIntStateOf(0) }

        var replayGeneration by remember { mutableIntStateOf(0) }
        var needsReplay by remember { mutableStateOf(false) }
        var lastHandledLifecycleTick by remember { mutableIntStateOf(lifecycleReplayTick) }
        var lastValidPainter by remember { mutableStateOf<Painter?>(null) }
        var lastValidSize by remember { mutableStateOf<ComposeSize?>(null) }

        val context = LocalContext.current
        val request = remember(context, currentUrl, replayGeneration) {
            ImageRequest.Builder(context)
                .data(currentUrl)
                .size(Size.ORIGINAL)
                .crossfade(false)
                .apply {
                    if (replayGeneration > 0) {
                        memoryCacheKey("$currentUrl#$replayGeneration")
                        memoryCachePolicy(CachePolicy.DISABLED)
                    }
                }
                .build()
        }
        val painter = rememberAsyncImagePainter(request, contentScale = ContentScale.Fit)
        val state by painter.state.collectAsState()
        val successPainter = (state as? AsyncImagePainter.State.Success)?.painter
        val invalidSuccess = successPainter != null &&
            (successPainter.intrinsicSize.width <= 0f || successPainter.intrinsicSize.height <= 0f)
        LaunchedEffect(state, candidateIndex, candidates) {
            if (successPainter != null && !invalidSuccess) {
                lastValidPainter = successPainter
                lastValidSize = successPainter.intrinsicSize
            } else if (state is AsyncImagePainter.State.Error || invalidSuccess) {
                lastValidPainter = null
                lastValidSize = null
                if (candidateIndex + 1 < candidates.size) {
                    candidateIndex++
                }
            }
        }
        val animatable = remember(state) {
            findAnimatable(((state as? AsyncImagePainter.State.Success)?.result?.image as? DrawableImage)?.drawable)
        }
        val currentAnimatable by rememberUpdatedState(animatable)
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> {
                        isLifecycleStarted = false
                        wasStopped = true
                        currentAnimatable?.stop()
                    }
                    Lifecycle.Event.ON_START -> {
                        isLifecycleStarted = true
                        if (wasStopped) {
                            wasStopped = false
                            lifecycleReplayTick++
                        }
                    }
                    else -> {}
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        val isAnimationActive = isLifecycleStarted && isPageCurrent && !isPlayerCovering
        LaunchedEffect(animatable, isAnimationActive, lifecycleReplayTick) {
            val target = animatable ?: return@LaunchedEffect
            if (!isAnimationActive) {
                target.stop()
                needsReplay = true
            } else if (needsReplay || lifecycleReplayTick != lastHandledLifecycleTick) {
                needsReplay = false
                lastHandledLifecycleTick = lifecycleReplayTick
                replayGeneration++
            } else {
                target.start()
            }
        }
        val activePainter: Painter?
        val activeSize: ComposeSize?
        if (successPainter != null && !invalidSuccess) {
            activePainter = painter
            activeSize = successPainter.intrinsicSize
        } else if (state is AsyncImagePainter.State.Loading && lastValidPainter != null && lastValidSize != null) {
            activePainter = lastValidPainter
            activeSize = lastValidSize
        } else {
            activePainter = null
            activeSize = null
        }
        if (activePainter != null && activeSize != null) {
            val height = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp() }
            val width = height * (activeSize.width / activeSize.height)
            Image(
                painter = activePainter,
                contentDescription = membership.label,
                modifier = Modifier.size(width.coerceAtMost(128.dp), height),
                contentScale = ContentScale.Fit,
            )
        } else {
            OutlinedTextBadge(membership.label, Modifier.widthIn(max = 144.dp))
        }
    }
}

private tailrec fun findAnimatable(drawable: Drawable?): Animatable? = when (drawable) {
    is Animatable -> drawable
    is DrawableWrapper -> findAnimatable(drawable.drawable)
    else -> null
}
