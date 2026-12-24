package com.ljyh.mei.ui.component.player.component.sheet

import com.ljyh.mei.ui.component.sheet.SheetCardGroupSpacing
import com.ljyh.mei.ui.component.MeiloXProgressIndicator
import com.ljyh.mei.ui.component.sheet.MeiloXBottomSheet
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.kyant.capsule.ContinuousRoundedRectangle
import com.ljyh.mei.R
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.ui.component.player.PlayerViewModel
import io.github.neoruaa.glasmio.ui.GlasmioSheetButton
import io.github.neoruaa.glasmio.ui.GlasmioGroupedList
import io.github.neoruaa.glasmio.ui.LocalGlasmioSheetContentPadding
import io.github.neoruaa.glasmio.ui.glasmioGroupedListBackground
import io.github.neoruaa.glasmio.scaffold.rememberGlasmioHeaderScrollEdge
import com.ljyh.mei.ui.component.sheet.rememberMeiloXSheetDismissal
import io.github.neoruaa.glasmio.ui.GlasmioSheetTopToolbar
import io.github.neoruaa.glasmio.ui.GlasmioSheetToolbarButton
import io.github.neoruaa.glasmio.ui.GlasmioSheetState
import io.github.neoruaa.glasmio.ui.GlasmioTextField
import io.github.neoruaa.glasmio.ui.rememberGlasmioSheetState
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.icons.SfIcon
import com.ljyh.mei.ui.local.LocalPlayerConnection
import com.ljyh.mei.ui.model.LyricCandidate
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.utils.TimeUtils.formatDuration
import com.ljyh.mei.utils.TimeUtils.formatSeconds
import com.ljyh.mei.utils.lyric.hasDirectQQSongId
import kotlinx.coroutines.delay
import kotlin.math.abs

private const val LyricSearchDebounceMillis = 350L

@Composable
fun QQMusicSelectSheet(
    viewmodel: PlayerViewModel,
    mediaMetadata: MediaMetadata,
    onDismiss: () -> Unit,
) {
    val searchResult by viewmodel.searchResult.collectAsState()
    val candidates by viewmodel.lyricCandidates.collectAsState()
    val offsetMs by viewmodel.lyricOffsetMs.collectAsState()
    val sheetState = rememberGlasmioSheetState(skipPartiallyExpanded = false)
    val connection = LocalPlayerConnection.current
    val playingMetadata = connection?.mediaMetadata?.collectAsState()?.value
    val track = mediaMetadata.trackRef
    val closeRequested = connection != null && playingMetadata?.trackRef != track
    val retainedCandidates = remember(track) { mutableStateOf(candidates) }
    val retainedOffset = remember(track) { mutableStateOf(offsetMs) }
    val retainedSearch = remember(track) { mutableStateOf(searchResult) }
    SideEffect {
        if (!closeRequested) {
            retainedCandidates.value = candidates
            retainedOffset.value = offsetMs
            retainedSearch.value = searchResult
        }
    }
    val displayedSearch = if (closeRequested) retainedSearch.value else searchResult
    LyricSelectionSheet(
        mediaMetadata = mediaMetadata,
        candidates = if (closeRequested) retainedCandidates.value else candidates,
        offsetMs = if (closeRequested) retainedOffset.value else offsetMs,
        isLoading = displayedSearch is Resource.Loading,
        errorMessage = if (displayedSearch is Resource.Error) {
            val timeout = displayedSearch.message.orEmpty().contains("timed out", ignoreCase = true)
            stringResource(if (timeout) R.string.lyric_search_timeout else R.string.lyric_search_failed)
        } else null,
        onSelectCandidate = { viewmodel.selectLyricCandidate(mediaMetadata, it) },
        onAdjustOffset = { viewmodel.adjustLyricOffset(mediaMetadata, it) },
        onResetOffset = { viewmodel.resetLyricOffset(mediaMetadata) },
        onResetSource = { viewmodel.resetLyricSource(mediaMetadata) },
        onDismiss = onDismiss,
        onSearch = { query -> viewmodel.searchQQSong(mediaMetadata, query) },
        sheetState = sheetState,
        closeRequested = closeRequested,
        searchPrefilledQuery = (track.hasDirectQQSongId() || track.providerId == "qqmusic") &&
            (displayedSearch as? Resource.Success)?.data?.isEmpty() == true,
    )
}

@Composable
internal fun LyricSelectionSheet(
    mediaMetadata: MediaMetadata,
    candidates: List<LyricCandidate>,
    offsetMs: Int,
    isLoading: Boolean,
    errorMessage: String?,
    onSelectCandidate: (LyricCandidate) -> Unit,
    onAdjustOffset: (Int) -> Unit,
    onResetOffset: () -> Unit,
    onResetSource: () -> Unit,
    onDismiss: () -> Unit,
    onSearch: (String) -> Unit = {},
    sheetState: GlasmioSheetState = rememberGlasmioSheetState(skipPartiallyExpanded = false),
    closeRequested: Boolean = false,
    searchPrefilledQuery: Boolean = false,
) {
    val dismissal = rememberMeiloXSheetDismissal(onDismiss, sheetState = sheetState)
    val listState = rememberLazyListState()
    val closing = dismissal.isDismissing
    val canSearch = !closing && !closeRequested
    val track = mediaMetadata.trackRef
    val initialArtist = mediaMetadata.artists.firstOrNull()?.name.orEmpty()
    var title by rememberSaveable(track, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(mediaMetadata.title))
    }
    var artist by rememberSaveable(track, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initialArtist))
    }
    val prefilledQuery = remember(track) {
        lyricSearchQuery(mediaMetadata.title, initialArtist)
    }
    var dispatchedQuery by remember(track) { mutableStateOf<String?>(null) }
    val query = lyricSearchQuery(title.text, artist.text)
    val composing = title.composition != null || artist.composition != null

    fun searchNow() {
        if (!canSearch) return
        dispatchedQuery = query
        onSearch(query)
    }

    fun closeSheet(afterClose: () -> Unit = {}) {
        dismissal.requestDismiss(afterClose)
    }

    LaunchedEffect(track, query, composing, canSearch, searchPrefilledQuery) {
        // The player normally searches as the track loads. Its direct QQ lookup skips the catalog.
        val shouldSearch = query != prefilledQuery || dispatchedQuery != null || searchPrefilledQuery
        if (canSearch && !composing && shouldSearch && query != dispatchedQuery) {
            delay(LyricSearchDebounceMillis)
            if (query != dispatchedQuery) {
                dispatchedQuery = query
                onSearch(query)
            }
        }
    }

    LaunchedEffect(closeRequested) {
        if (closeRequested) closeSheet()
    }

    MeiloXBottomSheet(
        onDismissRequest = dismissal::onDismissed,
        skipPartiallyExpanded = false,
        fitContent = false,
        sheetState = sheetState,
        title = stringResource(R.string.lyric_selection_title),
        topBarBlurProgress = rememberGlasmioHeaderScrollEdge(listState),
        topBar = {
            val focusManager = LocalFocusManager.current
            GlasmioSheetTopToolbar(
                title = stringResource(R.string.lyric_selection_title),
                actions = {
                    GlasmioSheetToolbarButton(onClick = {
                        focusManager.clearFocus()
                        closeSheet()
                    }, enabled = !closing) {
                        SfIcon("xmark", stringResource(R.string.lyric_selection_close), size = 20.dp)
                    }
                },
            )
        },
    ) {
        val sheetPadding = LocalGlasmioSheetContentPadding.current
        val focusManager = LocalFocusManager.current
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f).testTag("lyric-selection-list"),
            contentPadding = PaddingValues(
                start = 16.dp, top = sheetPadding.calculateTopPadding() + 8.dp,
                end = 16.dp, bottom = sheetPadding.calculateBottomPadding() + 16.dp,
            ),
        ) {
            item(key = "reference") {
                CurrentReferenceHeader(
                    title = title,
                    artist = artist,
                    duration = mediaMetadata.duration,
                    enabled = canSearch,
                    onTitleChange = { title = it },
                    onArtistChange = { artist = it },
                    onSearch = {
                        focusManager.clearFocus()
                        searchNow()
                    },
                )
            }
            item(key = "timing") {
                GlasmioGroupedList(Modifier.padding(top = SheetCardGroupSpacing)) {
                    LyricTimingControls(
                        offsetMs = offsetMs,
                        enabled = !closing,
                        onAdjustOffset = onAdjustOffset,
                        onResetOffset = onResetOffset,
                        onResetSource = onResetSource,
                    )
                }
            }
            if (candidates.isNotEmpty()) item(key = "candidate-section-gap") { Spacer(Modifier.height(SheetCardGroupSpacing)) }
            itemsIndexed(candidates, key = { _, candidate -> candidate.key }) { index, candidate ->
                val shape = when {
                    candidates.size == 1 -> ContinuousRoundedRectangle(26.dp)
                    index == 0 -> ContinuousRoundedRectangle(topStart = 26.dp, topEnd = 26.dp)
                    index == candidates.lastIndex -> ContinuousRoundedRectangle(bottomStart = 26.dp, bottomEnd = 26.dp)
                    else -> RectangleShape
                }
                val separator = LocalGlassColors.current.separator
                Box(Modifier.fillMaxWidth().glasmioGroupedListBackground(shape)) {
                    LyricCandidateItem(
                        modifier = Modifier.drawBehind {
                            if (index > 0) drawLine(
                                separator, Offset(16.dp.toPx(), 0.5.dp.toPx()),
                                Offset(size.width - 16.dp.toPx(), 0.5.dp.toPx()), 1.dp.toPx(),
                            )
                        },
                        candidate = candidate,
                        targetDuration = mediaMetadata.duration,
                        enabled = !closing,
                        onClick = {
                            focusManager.clearFocus()
                            closeSheet { onSelectCandidate(candidate) }
                        },
                    )
                }
            }
            // Search status supplements native candidates instead of replacing them.
            if (isLoading) {
                item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        MeiloXProgressIndicator(size = 24.dp)
                    }
                }
            } else if (errorMessage != null) {
                item(key = "error") {
                    Text(errorMessage, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(20.dp))
                }
            } else if (candidates.isEmpty()) {
                item(key = "empty") {
                    Text(
                        stringResource(R.string.lyric_selection_empty),
                        color = LocalGlassColors.current.secondaryContent,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            }
        }
    }
}

private fun lyricSearchQuery(title: String, artist: String): String =
    listOf(title.trim(), artist.trim()).filter(String::isNotEmpty).joinToString(" ")

@Composable
private fun LyricTimingControls(
    offsetMs: Int,
    enabled: Boolean,
    onAdjustOffset: (Int) -> Unit,
    onResetOffset: () -> Unit,
    onResetSource: () -> Unit,
) {
    val colors = LocalGlassColors.current
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.lyric_selection_delay), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            GlasmioSheetButton(onClick = { onAdjustOffset(-500) }, enabled = enabled) {
                Text(stringResource(R.string.lyric_selection_earlier))
            }
            Text(
                stringResource(R.string.lyric_selection_offset, offsetMs / 1000.0),
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).testTag("lyric-selection-offset"),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium,
                color = colors.content,
            )
            GlasmioSheetButton(onClick = { onAdjustOffset(500) }, enabled = enabled) {
                Text(stringResource(R.string.lyric_selection_later))
            }
        }
        Text(
            stringResource(R.string.lyric_selection_delay_hint),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryContent,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlasmioSheetButton(onClick = onResetOffset, enabled = enabled, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.lyric_selection_reset_delay), style = MaterialTheme.typography.labelLarge)
            }
            GlasmioSheetButton(onClick = onResetSource, enabled = enabled, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.lyric_selection_reset_source), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun CurrentReferenceHeader(
    title: TextFieldValue,
    artist: TextFieldValue,
    duration: Long,
    enabled: Boolean,
    onTitleChange: (TextFieldValue) -> Unit,
    onArtistChange: (TextFieldValue) -> Unit,
    onSearch: () -> Unit,
) {
    val titleLabel = stringResource(R.string.lyric_selection_track_title)
    val artistLabel = stringResource(R.string.lyric_selection_track_artist)
    val keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search)
    val keyboardActions = KeyboardActions(onSearch = { onSearch() })
    GlasmioGroupedList {
        GlasmioTextField(
            value = title,
            onValueChange = onTitleChange,
            modifier = Modifier.testTag("lyric-search-title").semantics { contentDescription = titleLabel },
            placeholder = titleLabel,
            enabled = enabled,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            trailing = {
                Text(
                    text = formatDuration(duration),
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalGlassColors.current.secondaryContent,
                    modifier = Modifier.padding(start = 12.dp),
                )
            },
        )
        GlasmioTextField(
            value = artist,
            onValueChange = onArtistChange,
            modifier = Modifier.testTag("lyric-search-artist").semantics { contentDescription = artistLabel },
            placeholder = artistLabel,
            enabled = enabled,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
        )
    }
}

@Composable
private fun LyricCandidateItem(
    modifier: Modifier = Modifier,
    candidate: LyricCandidate,
    targetDuration: Long,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val candidateSeconds = candidate.durationMs / 1000
    val targetSeconds = targetDuration / 1000
    val durationDiff = abs(targetSeconds - candidateSeconds)
    val isDurationMatch = durationDiff <= 3
    val secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant
    val (sourceIcon, sourceName) = when (candidate.source) {
        LyricSource.NetEaseCloudMusic -> R.drawable.netease to R.string.lyric_selection_source_netease
        LyricSource.QQMusic -> R.drawable.qq to R.string.lyric_selection_source_qq
        LyricSource.AM -> R.drawable.am to R.string.lyric_selection_source_am
        LyricSource.Empty, LyricSource.Loading, LyricSource.Provider -> R.drawable.empty to R.string.lyric_selection_source_other
    }
    val sourceLabel = stringResource(sourceName)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag("lyric-candidate-${candidate.key}")
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = candidate.coverUrl,
            contentDescription = null,
            modifier = Modifier
                .size(52.dp)
                .clip(ContinuousRoundedRectangle(6.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentScale = ContentScale.Crop,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = candidate.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (candidate.isWordTimed) {
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = ContinuousRoundedRectangle(4.dp),
                    ) {
                        Text(
                            stringResource(R.string.lyric_version_word),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryColor,
                            maxLines = 1,
                        )
                    }
                }
                if (candidate.isSelected) {
                    Spacer(Modifier.width(8.dp))
                    SfIcon("checkmark", stringResource(R.string.lyric_version_selected), size = 16.dp)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(
                    painterResource(sourceIcon),
                    contentDescription = sourceLabel,
                    tint = secondaryColor,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = if (candidate.variant != null) sourceLabel else
                        listOf(candidate.artist, candidate.album).filter(String::isNotBlank).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            if (candidate.preview.isNotBlank()) {
                Text(
                    text = candidate.preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalGlassColors.current.secondaryContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = formatSeconds(candidateSeconds),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isDurationMatch) FontWeight.Bold else FontWeight.Normal,
                color = if (isDurationMatch) Color(0xFF4CAF50) else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (durationDiff != 0L && durationDiff < 60) {
                Text(
                    text = "${if (candidateSeconds > targetSeconds) "+" else "-"}${durationDiff}s",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isDurationMatch) Color(0xFF4CAF50) else MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                )
            }
        }
    }
}
