package com.ljyh.mei.utils.lyric

import com.google.gson.Gson
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.qq.u.SearchResult.Request.Data.Body.ItemSong
import com.ljyh.mei.data.model.qq.u.emptyData
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.source.api.SourceErrorCode
import com.ljyh.mei.source.api.SourceException
import com.ljyh.mei.source.api.SourceItem
import com.ljyh.mei.source.api.SourceLyrics
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.source.api.Track as SourceTrack
import com.ljyh.mei.source.lyrics.LyricRepository
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

private const val QQ_PLUGIN_PROVIDER_ID = "qqmusic"
private const val QQ_PLUGIN_DEFAULT_TIMEOUT_MS = 8_000L
private const val QQ_PLUGIN_MAX_QUERIES = 4
private const val QQ_PLUGIN_MAX_SEARCH_RESULTS = 40
private const val QQ_PLUGIN_MAX_LYRIC_CANDIDATES = 10
// Reserve a fallback window even for short preload requests.
internal fun qqPluginBudget(total: Long): Long = (total * 2 / 3).coerceAtMost(6_000L)

private val qqPluginGson = Gson()

private class QQPluginLookupException(message: String) : Exception(message)

private data class QQPluginLyricsOutcome(
    val recording: ItemSong,
    val song: QQSong,
    val ranked: RankedQQLyrics?,
    val error: String?,
)

/**
 * QQ Music login session is the preferred source for both catalog lookup and lyrics.
 * The existing direct U API remains as a fallback when the QQ source plugin is missing,
 * not ready, or returns no usable match.
 */
internal suspend fun LyricRepository.findQQLyrics(
    metadata: MediaMetadata,
    timeoutMillis: Long = QQ_PLUGIN_DEFAULT_TIMEOUT_MS,
    storedSong: QQSong? = null,
    nativeLineReference: suspend () -> LyricData? = { null },
    onIdentityConflict: () -> Unit = {},
    onWordTimingResolved: (String) -> Unit = {},
    onCandidatesProbed: (List<QQProbedCandidate>) -> Unit = {},
    onSearchResult: (Resource<List<ItemSong>>, QQRecordingMatches) -> Unit = { _, _ -> },
): QQLyricMatch? {
    if (timeoutMillis <= 0L) return null
    val started = TimeSource.Monotonic.markNow()
    fun remainingMillis() = timeoutMillis - started.elapsedNow().inWholeMilliseconds
    val isNativeQQ = metadata.trackRef.providerId == QQ_PLUGIN_PROVIDER_ID
    var pluginFailure: String? = null
    val pluginAvailable = qqPluginLyricsAvailable() && (isNativeQQ || qqPluginSearchAvailable())

    if (pluginAvailable) {
        val pluginBudget = qqPluginBudget(timeoutMillis)
        val pluginStarted = TimeSource.Monotonic.markNow()
        var finished = false
        val pluginMatch = withTimeoutOrNull(pluginBudget) {
            try {
                val result = findQQLyricsWithPlugin(
                    metadata = metadata,
                    storedSong = storedSong,
                    nativeLineReference = nativeLineReference,
                    onIdentityConflict = onIdentityConflict,
                    onWordTimingResolved = onWordTimingResolved,
                    onCandidatesProbed = onCandidatesProbed,
                    onSearchResult = onSearchResult,
                    remainingMillis = {
                        (pluginBudget - pluginStarted.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
                    },
                )
                finished = true
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                pluginFailure = error.toQQPluginFailureMessage()
                finished = true
                null
            }
        }
        if (pluginMatch != null) return pluginMatch
        if (!finished && pluginFailure == null) {
            pluginFailure = "QQ Music source plugin timed out"
        }
    }

    val fallbackBudget = remainingMillis()
    if (fallbackBudget <= 0L) return null
    var fallbackResult: Resource<List<ItemSong>>? = null
    var fallbackError: String? = null
    val result = findQQLyricsBuiltIn(
        metadata = metadata,
        timeoutMillis = fallbackBudget,
        storedSong = storedSong,
        nativeLineReference = nativeLineReference,
        onIdentityConflict = onIdentityConflict,
        onWordTimingResolved = onWordTimingResolved,
        onCandidatesProbed = onCandidatesProbed,
        onSearchResult = { searchResult, ranking ->
            fallbackResult = searchResult
            if (searchResult is Resource.Error) fallbackError = searchResult.message
            onSearchResult(searchResult, ranking)
        },
    )
    if (result == null && pluginFailure != null) {
        val hadCandidates = (fallbackResult as? Resource.Success)?.data?.isNotEmpty() == true
        if (!hadCandidates) {
            val fallbackDetail = fallbackError ?: "no usable QQ Music lyric candidates"
            onSearchResult(
                Resource.Error(
                    "QQ Music source plugin failed: $pluginFailure; built-in fallback: $fallbackDetail",
                ),
                QQRecordingMatches(emptyList()),
            )
        }
    }
    return result
}

internal suspend fun LyricRepository.fetchQQLyrics(
    song: QQSong,
    timeoutMillis: Long = QQ_PLUGIN_DEFAULT_TIMEOUT_MS,
    durationMs: Long = song.duration * 1_000L,
): QQLyricMatch? {
    if (timeoutMillis <= 0L) return null
    val started = TimeSource.Monotonic.markNow()
    val mid = song.mid?.takeIf(String::isNotBlank)
        ?: song.qid.takeUnless { it.toLongOrNull() != null }
    if (mid != null && qqPluginLyricsAvailable()) {
        val pluginBudget = qqPluginBudget(timeoutMillis)
        val pluginMatch = withTimeoutOrNull(pluginBudget) {
            try {
                val sourceLyrics = fetchQQPluginLyrics(TrackRef(QQ_PLUGIN_PROVIDER_ID, mid))
                    ?: return@withTimeoutOrNull null
                val ranked = sourceLyrics.toQQPluginRanked(durationMs)
                    ?: return@withTimeoutOrNull null
                ranked.toMatch(song)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        if (pluginMatch != null) return pluginMatch
    }
    val remaining = timeoutMillis - started.elapsedNow().inWholeMilliseconds
    if (remaining <= 0L) return null
    return fetchQQLyricsBuiltIn(song, remaining, durationMs)
}

internal suspend fun LyricRepository.searchQQPluginCandidates(
    keyword: String,
    timeoutMillis: Long = 3_500L,
): Resource<List<ItemSong>> {
    if (keyword.isBlank()) return Resource.Success(emptyList())
    if (!qqPluginLyricsAvailable() || !qqPluginSearchAvailable()) {
        return Resource.Error("QQ Music source plugin unavailable")
    }
    return try {
        val page = withTimeoutOrNull(timeoutMillis) { searchQQPlugin(keyword) }
            ?: return Resource.Error("QQ Music plugin search timed out")
        Resource.Success(
            page.items.filterIsInstance<SourceItem.TrackItem>()
                .mapNotNull { it.track.toQQPluginItemSong() }
                .distinctBy(ItemSong::id),
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Resource.Error(error.toQQPluginFailureMessage())
    }
}

internal suspend fun LyricRepository.fetchQQPluginProbedCandidates(
    metadata: MediaMetadata,
    songs: List<ItemSong>,
    timeoutMillis: Long = 3_500L,
): List<QQProbedCandidate> {
    if (songs.isEmpty() || timeoutMillis <= 0L) return emptyList()
    val outcomes = withTimeoutOrNull(timeoutMillis) {
        fetchQQPluginOutcomes(metadata, songs)
    } ?: return emptyList()
    return outcomes.mapNotNull { it.toQQProbedCandidate() }
}

private suspend fun LyricRepository.findQQLyricsWithPlugin(
    metadata: MediaMetadata,
    storedSong: QQSong?,
    nativeLineReference: suspend () -> LyricData?,
    onIdentityConflict: () -> Unit,
    onWordTimingResolved: (String) -> Unit,
    onCandidatesProbed: (List<QQProbedCandidate>) -> Unit,
    onSearchResult: (Resource<List<ItemSong>>, QQRecordingMatches) -> Unit,
    remainingMillis: () -> Long,
): QQLyricMatch? {
    if (metadata.trackRef.providerId == QQ_PLUGIN_PROVIDER_ID) {
        return findNativeQQLyricsWithPlugin(metadata, onWordTimingResolved, onCandidatesProbed, onSearchResult)
    }

    val keywords = QQLyricMatcher.searchKeywords(metadata).take(QQ_PLUGIN_MAX_QUERIES)
    if (keywords.isEmpty()) return null
    val outcomes = coroutineScope {
        keywords.map { keyword ->
            async {
                try {
                    searchQQPlugin(keyword).items
                        .filterIsInstance<SourceItem.TrackItem>()
                        .map { it.track } to null as String?
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    emptyList<SourceTrack>() to error.toQQPluginFailureMessage()
                }
            }
        }.awaitAll()
    }
    val tracks = outcomes.flatMap { it.first }
        .distinctBy { it.ref }
        .take(QQ_PLUGIN_MAX_SEARCH_RESULTS)
    if (tracks.isEmpty()) {
        if (outcomes.all { it.second != null }) {
            throw QQPluginLookupException(
                outcomes.firstNotNullOfOrNull { it.second } ?: "QQ Music plugin search failed",
            )
        }
        return null
    }
    val items = tracks.mapNotNull { it.toQQPluginItemSong() }.distinctBy(ItemSong::id)
    if (items.isEmpty()) return null
    val recordings = withContext(Dispatchers.Default) {
        QQLyricMatcher.rankRecordings(metadata, items)
    }
    onSearchResult(Resource.Success(items), recordings)

    val ranked = recordings.ranked
    val primary = ranked ?: recordings.needsTimeline
    val primaryIds = primary.mapTo(mutableSetOf(), ItemSong::id)
    val candidates = recordings.probeCandidates.ifEmpty {
        (primary + recordings.timelineWordAlternatives).distinctBy(ItemSong::id)
    }.take(QQ_PLUGIN_MAX_LYRIC_CANDIDATES)
    if (candidates.isEmpty()) return null

    val fetchedOutcomes = fetchQQPluginOutcomes(metadata, candidates)
    val successful = fetchedOutcomes.filter { it.ranked != null }
    if (successful.isEmpty()) {
        val errors = fetchedOutcomes.mapNotNull { it.error }.distinct()
        if (errors.isNotEmpty()) throw QQPluginLookupException(errors.first())
        return null
    }
    val fetched = successful.map { outcome ->
        FetchedQQRecording(
            recording = outcome.recording,
            song = outcome.song,
            lyrics = checkNotNull(outcome.ranked),
        )
    }
    val probed = successful.mapNotNull { it.toQQProbedCandidate() }
    for (candidate in probed) {
        if (candidate.hasWordTiming) onWordTimingResolved(candidate.song.qid)
    }
    if (probed.isNotEmpty()) onCandidatesProbed(probed)

    val firstDirect = if (ranked == null) null else {
        fetched.firstOrNull { it.recording.id in primaryIds }
    }
    val bestDirect = if (firstDirect == null ||
        QQLyricMatcher.isNativeTrackMatch(metadata, firstDirect.recording)
    ) {
        firstDirect
    } else {
        fetched
            .filter { it.recording.id in primaryIds }
            .filter { it === firstDirect || firstDirect.recording.sharesQQRecordingWith(it.recording) }
            .maxByOrNull { it.lyrics.quality }
    }

    val referenceBudget = remainingMillis()
    val reference = if (referenceBudget > 200L) {
        withTimeoutOrNull(referenceBudget) { nativeLineReference() }
            ?.takeIf {
                it.privateSession == null && it.source != LyricSource.Empty &&
                    it.source != LyricSource.Loading
            }
            ?.takeIf {
                withContext(Dispatchers.Default) { it.hasUsableNativeLyricTimeline() }
            }
    } else null

    val (_, selectedMatch, contradictsStored) = withContext(Dispatchers.Default) {
        if (reference != null) {
            selectWithReference(
                fetched = fetched,
                primaryIds = primaryIds,
                strictRanked = ranked != null,
                bestDirect = bestDirect,
                reference = reference,
                durationMs = metadata.duration,
                storedSong = storedSong,
                catalogScores = recordings.catalogScores,
            )
        } else {
            // Without a reference timeline, only strict unambiguous metadata matches are trusted.
            val winner = bestDirect?.let { it to it.match() }
            Triple(winner?.first, winner?.second, false)
        }
    }
    if (contradictsStored) onIdentityConflict()
    return selectedMatch
}

private suspend fun LyricRepository.findNativeQQLyricsWithPlugin(
    metadata: MediaMetadata,
    onWordTimingResolved: (String) -> Unit,
    onCandidatesProbed: (List<QQProbedCandidate>) -> Unit,
    onSearchResult: (Resource<List<ItemSong>>, QQRecordingMatches) -> Unit,
): QQLyricMatch? {
    val mid = metadata.trackRef.trackId.takeIf(String::isNotBlank) ?: return null
    val sourceLyrics = fetchQQPluginLyrics(TrackRef(QQ_PLUGIN_PROVIDER_ID, mid)) ?: return null
    val ranked = sourceLyrics.toQQPluginRanked(metadata.duration) ?: return null
    val song = QQSong(
        id = metadata.lyricStorageKey(),
        qid = stableQQPluginSongId(mid).toString(),
        title = metadata.title,
        artist = metadata.artists.joinToString(",") { it.name },
        album = metadata.album.title,
        duration = metadata.duration / 1_000L,
        mid = mid,
    )
    val match = ranked.toMatch(song)
    val hasWords = ranked.variants.any(LyricData::hasWordTiming)
    if (hasWords) onWordTimingResolved(song.qid)
    onCandidatesProbed(
        listOf(
            QQProbedCandidate(
                song = song,
                match = match,
                hasWordTiming = hasWords,
                preview = ranked.variants.firstOrNull()?.let(::lyricPreview).orEmpty(),
            ),
        ),
    )
    onSearchResult(Resource.Success(emptyList()), QQRecordingMatches(emptyList()))
    return match
}

private suspend fun LyricRepository.fetchQQPluginOutcomes(
    metadata: MediaMetadata,
    candidates: List<ItemSong>,
): List<QQPluginLyricsOutcome> = coroutineScope {
    val storageKey = metadata.lyricStorageKey()
    candidates.map { item ->
        async {
            val mid = item.pluginLyricsMid ?: item.mid.takeIf(String::isNotBlank)
            val song = item.toQQSong(storageKey)
            if (mid == null) {
                return@async QQPluginLyricsOutcome(
                    item, song, null, "QQ Music plugin candidate is missing a mid",
                )
            }
            try {
                val sourceLyrics = fetchQQPluginLyrics(TrackRef(QQ_PLUGIN_PROVIDER_ID, mid))
                QQPluginLyricsOutcome(
                    recording = item,
                    song = song,
                    ranked = sourceLyrics?.toQQPluginRanked(metadata.duration),
                    error = null,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                QQPluginLyricsOutcome(item, song, null, error.toQQPluginFailureMessage())
            }
        }
    }.awaitAll()
}

private fun QQPluginLyricsOutcome.toQQProbedCandidate(): QQProbedCandidate? {
    val ranked = ranked ?: return null
    return QQProbedCandidate(
        song = song,
        match = ranked.toMatch(song),
        hasWordTiming = ranked.variants.any(LyricData::hasWordTiming),
        preview = ranked.variants.firstOrNull()?.let(::lyricPreview).orEmpty(),
    )
}

private fun SourceTrack.toQQPluginItemSong(): ItemSong? {
    val mid = ref.trackId.takeIf(String::isNotBlank) ?: return null
    val title = title.trim().takeIf(String::isNotBlank) ?: return null
    val catalogAlbum = album
    val payload = mapOf(
        "id" to stableQQPluginSongId(mid),
        "mid" to mid,
        "name" to title,
        "title" to title,
        "subtitle" to "",
        "title_main" to title,
        "title_extra" to version.orEmpty(),
        "search_title" to title,
        "interval" to (durationMs / 1_000L),
        "singer" to artists.map { artist ->
            mapOf(
                "id" to 0,
                "mid" to (artist.ref?.artistId.orEmpty()),
                "name" to artist.name,
                "title" to artist.name,
            )
        },
        "album" to mapOf(
            "id" to 0,
            "mid" to (catalogAlbum.ref?.albumId.orEmpty()),
            "name" to catalogAlbum.title,
            "title" to catalogAlbum.title,
            "pmid" to (catalogAlbum.ref?.albumId.orEmpty()),
            "subtitle" to "",
            "time_public" to "",
        ),
        "file" to mapOf("media_mid" to mid),
        "ksong" to mapOf("id" to 0, "mid" to ""),
        "grp" to emptyList<Any>(),
        "type" to 0,
        "version" to 0,
    )
    return qqPluginGson.fromJson(qqPluginGson.toJson(payload), ItemSong::class.java)?.also {
        it.pluginLyricsMid = mid
    }
}

private fun SourceLyrics.toQQPluginRanked(durationMs: Long): RankedQQLyrics? {
    val lineText = text.trim().takeIf(String::isNotBlank)
    val wordText = wordTimed?.trim()?.takeIf(String::isNotBlank)
    if (lineText == null && wordText == null) return null
    val translation = translation.orEmpty()
    val romanization = romanization.orEmpty()
    val lineData = lineText?.let { emptyData.copy(lyric = it, trans = translation, roma = romanization) }
    val wordData = wordText?.let {
        emptyData.copy(lyric = it, trans = translation, roma = romanization, qrc = 1)
    }
    val raw = when {
        wordData != null && lineData != null ->
            LyricSourceData.QQMusic(wordData, isQRC = true, lineLyric = lineData)

        wordData != null -> LyricSourceData.QQMusic(wordData, isQRC = true)
        lineData != null -> LyricSourceData.QQMusic(lineData, isQRC = false)
        else -> return null
    }
    val variants = buildLyricVariants(listOf(raw))
    if (variants.isEmpty()) return null
    val finalRaw = if (raw.isQRC && variants.none { it.isVerbatim } && lineData != null) {
        raw.copy(lyric = lineData, isQRC = false, lineLyric = null)
    } else raw
    val quality = variants.mapNotNull { it.lyricQuality(durationMs, nativeSource = null) }
        .maxOrNull() ?: return null
    return RankedQQLyrics(finalRaw, variants.map { it.copy(fromQQPlugin = true) }, quality)
}

// Older bindings stored the local MID hash in qid. Keep that key for caches
// and resolve a verified service ID only at the network boundary.
internal suspend fun QQSong.builtInId(resolve: suspend (String) -> Long?): Long? {
    val numeric = qid.toLongOrNull()?.takeIf { it > 0 }
    val key = mid?.takeIf(String::isNotBlank) ?: qid.takeIf { numeric == null && it.isNotBlank() }
    if (key == null || (numeric != null && numeric != stableQQPluginSongId(key))) return numeric
    return resolve(key)?.takeIf { it > 0 }
}

internal fun stableQQPluginSongId(mid: String): Long {
    var hash = 1125899906842597L
    for (byte in mid.toByteArray(Charsets.UTF_8)) {
        hash = (hash xor (byte.toLong() and 0xff)) * 1099511628211L
    }
    return (hash and Long.MAX_VALUE).takeIf { it != 0L } ?: 1L
}

internal fun Throwable.toQQPluginFailureMessage(): String {
    if (this is QQPluginLookupException) return message ?: "QQ Music source plugin error"
    val code = (this as? SourceException)?.code
    val base = when (code) {
        SourceErrorCode.AUTH_REQUIRED -> "QQ Music source sign-in required"
        SourceErrorCode.AUTH_EXPIRED -> "QQ Music source session expired"
        SourceErrorCode.NETWORK -> "QQ Music source network error"
        SourceErrorCode.TIMEOUT -> "QQ Music source timed out"
        SourceErrorCode.NOT_FOUND -> "QQ Music source track not found"
        SourceErrorCode.UNSUPPORTED, SourceErrorCode.MISSING_PROVIDER ->
            "QQ Music source plugin unavailable"

        SourceErrorCode.INVALID_RESPONSE -> "QQ Music source returned an invalid response"
        SourceErrorCode.PLUGIN -> "QQ Music source plugin error"
        SourceErrorCode.UNAVAILABLE -> "QQ Music source unavailable"
        SourceErrorCode.PERMISSION_DENIED -> "QQ Music source network permission denied"
        SourceErrorCode.VERIFICATION_REQUIRED -> "QQ Music source verification required"
        SourceErrorCode.PLAYBACK_RESTRICTED -> "QQ Music source playback restricted"
        SourceErrorCode.AMBIGUOUS_MATCH -> "QQ Music source match is ambiguous"
        SourceErrorCode.CANCELLED -> "QQ Music source request cancelled"
        null -> "QQ Music source error"
    }
    return base
}
