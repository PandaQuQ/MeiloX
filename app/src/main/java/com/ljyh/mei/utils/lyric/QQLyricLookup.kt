package com.ljyh.mei.utils.lyric

import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.qq.u.LyricResult
import com.ljyh.mei.data.model.qq.u.LyricResult.MusicMusichallSongPlayLyricInfoGetPlayLyricInfo.Data
import com.ljyh.mei.data.model.qq.u.SearchResult
import com.ljyh.mei.data.model.qq.u.SearchResult.Request.Data.Body.ItemSong
import com.ljyh.mei.data.model.qq.u.emptyData
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.source.lyrics.LyricRepository
import com.ljyh.mei.source.lyrics.QQLyricsExtension.BatchLyricRequest
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import com.ljyh.mei.utils.encrypt.QRCUtils
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.time.TimeSource

private const val DefaultQQLyricTimeoutMillis = 8_000L
private const val MaxQQNativeLookupMillis = 1_500L
private const val MaxQQSearchQueries = 4
private const val MaxSheetProbeCount = 10

internal fun TrackRef.hasDirectQQSongId(): Boolean =
    providerId == "qqmusic" && trackId.toLongOrNull()?.let { it > 0 } == true

internal data class QQLyricMatch(
    val song: QQSong,
    val lyrics: LyricSourceData.QQMusic,
    val variants: List<LyricData>,
)

internal data class QQProbedCandidate(
    val song: QQSong,
    val match: QQLyricMatch?,
    val hasWordTiming: Boolean,
    val preview: String,
)

internal data class RankedQQLyrics(
    val lyrics: LyricSourceData.QQMusic,
    val variants: List<LyricData>,
    val quality: LyricQuality,
) {
    fun toMatch(song: QQSong, timelineVerified: Boolean = false) = QQLyricMatch(
        song = song,
        lyrics = lyrics,
        variants = variants.map {
            it.copy(qqSongId = song.qid, isTimelineVerifiedWordFallback = timelineVerified)
        },
    )
}

internal suspend fun LyricRepository.findQQLyricsBuiltIn(
    metadata: MediaMetadata,
    timeoutMillis: Long = DefaultQQLyricTimeoutMillis,
    storedSong: QQSong? = null,
    nativeLineReference: suspend () -> LyricData? = { null },
    onIdentityConflict: () -> Unit = {},
    onWordTimingResolved: (String) -> Unit = {},
    onCandidatesProbed: (List<QQProbedCandidate>) -> Unit = {},
    onSearchResult: (Resource<List<ItemSong>>, QQRecordingMatches) -> Unit = { _, _ -> },
): QQLyricMatch? {
    val start = TimeSource.Monotonic.markNow()
    fun remainingMillis() = timeoutMillis - start.elapsedNow().inWholeMilliseconds

    // Fast path for QQ Music native tracks: resolve numeric ID and fetch QRC+LRC immediately
    // instead of blocking behind 4 catalog searches.
    if (metadata.trackRef.providerId == "qqmusic") {
        val native = withTimeoutOrNull(minOf(MaxQQNativeLookupMillis, remainingMillis() / 2)) {
            nativeQQSong(metadata)
        }
        if (native != null) {
            val nativeDuration = metadata.duration.takeIf { it > 0 } ?: native.duration * 1_000L
            val nativeMatch = fetchQQLyricsBuiltIn(native, remainingMillis(), nativeDuration)
            if (nativeMatch != null) {
                val hasWords = nativeMatch.variants.any(LyricData::hasWordTiming)
                if (hasWords) onWordTimingResolved(native.qid)
                onCandidatesProbed(
                    listOf(
                        QQProbedCandidate(
                            song = native,
                            match = nativeMatch,
                            hasWordTiming = hasWords,
                            preview = nativeMatch.variants.firstOrNull()?.let(::lyricPreview).orEmpty(),
                        ),
                    ),
                )
                val substantialWords = nativeMatch.variants.any {
                    it.lyricQuality(nativeDuration, nativeSource = null)?.hasSubstantialWordTiming == true
                }
                if (substantialWords) {
                    onSearchResult(Resource.Success(emptyList()), QQRecordingMatches(emptyList()))
                    return nativeMatch
                }
                // Native QQ track only has LRC: use it as ground-truth reference to try upgrading
                // to a timeline-verified QQ QRC from the catalog (e.g. album reissue -> original single QRC).
                val nativeRef = nativeMatch.variants.firstOrNull { !it.isVerbatim }
                if (nativeRef != null && nativeRef.hasUsableNativeLyricTimeline() && remainingMillis() > 1_200L) {
                    val upgraded = searchAndSelectQQLyrics(
                        metadata = metadata,
                        remainingMillis = ::remainingMillis,
                        storedSong = storedSong,
                        nativeLineReference = { nativeRef },
                        onIdentityConflict = {},
                        onWordTimingResolved = onWordTimingResolved,
                        onCandidatesProbed = onCandidatesProbed,
                        onSearchResult = onSearchResult,
                    )
                    if (upgraded != null && upgraded.variants.any {
                            it.lyricQuality(nativeDuration, nativeSource = null)?.hasSubstantialWordTiming == true
                        }
                    ) {
                        return upgraded
                    }
                }
                return nativeMatch
            }
        }
        if (metadata.trackRef.hasDirectQQSongId()) {
            onSearchResult(Resource.Success(emptyList()), QQRecordingMatches(emptyList()))
            return null
        }
    }

    return searchAndSelectQQLyrics(
        metadata = metadata,
        remainingMillis = ::remainingMillis,
        storedSong = storedSong,
        nativeLineReference = nativeLineReference,
        onIdentityConflict = onIdentityConflict,
        onWordTimingResolved = onWordTimingResolved,
        onCandidatesProbed = onCandidatesProbed,
        onSearchResult = onSearchResult,
    )
}

private suspend fun LyricRepository.searchAndSelectQQLyrics(
    metadata: MediaMetadata,
    remainingMillis: () -> Long,
    storedSong: QQSong?,
    nativeLineReference: suspend () -> LyricData?,
    onIdentityConflict: () -> Unit,
    onWordTimingResolved: (String) -> Unit,
    onCandidatesProbed: (List<QQProbedCandidate>) -> Unit,
    onSearchResult: (Resource<List<ItemSong>>, QQRecordingMatches) -> Unit,
): QQLyricMatch? {
    val searchBudget = (remainingMillis() / 2).coerceIn(1_000L, 3_500L)
    val (pool, recordings, preloadedReference) = coroutineScope {
        val refDeferred = async(start = CoroutineStart.LAZY) {
            withTimeoutOrNull(remainingMillis().coerceAtLeast(500L)) { nativeLineReference() }
                ?.takeIf { it.privateSession == null && it.source != LyricSource.Empty && it.source != LyricSource.Loading }
        }
        // Start fetching/awaiting native reference concurrently with QQ search!
        refDeferred.start()
        val searchPool = searchQQLyricCandidates(metadata, searchBudget)
        val rankedRecordings = withContext(Dispatchers.Default) {
            QQLyricMatcher.rankRecordings(metadata, (searchPool as? Resource.Success)?.data.orEmpty())
        }
        Triple(searchPool, rankedRecordings, refDeferred)
    }
    onSearchResult(pool, recordings)

    val ranked = recordings.ranked
    val primary = (ranked ?: recordings.needsTimeline)
    val candidates = recordings.probeCandidates.ifEmpty {
        (primary + recordings.timelineWordAlternatives).distinctBy(ItemSong::id)
    }
    val primaryIds = primary.mapTo(mutableSetOf(), ItemSong::id)
    val hasExact = ranked?.firstOrNull()?.let { QQLyricMatcher.isNativeTrackMatch(metadata, it) } == true

    if (candidates.isEmpty()) {
        preloadedReference.cancel()
        if (ranked == null) {
            if (metadata.trackRef.providerId != "qqmusic") onIdentityConflict()
            return null
        }
        return storedSong?.takeIf {
            !hasExact && QQLyricMatcher.isStoredSongCompatible(metadata, storedSong)
        }?.let { fetchQQLyricsBuiltIn(it, remainingMillis(), metadata.duration) }
    }

    // Batch-fetch all top candidates in ONE single `musicu.fcg` HTTP round-trip (~140ms).
    // Include LRC (`qrc=0`) alongside QRC (`qrc=1`) for the #1 strict candidate when present.
    val fetchBudget = remainingMillis().let { it - minOf(250L, it / 4) }.coerceAtLeast(500L)
    val topStrictId = ranked?.firstOrNull()?.id
    val fetched = batchFetchCandidates(
        metadata = metadata,
        candidates = candidates,
        lineFallbackIds = setOfNotNull(topStrictId),
        timeoutMillis = fetchBudget,
    )

    val probed = fetched.map { item ->
        val hasWords = item.lyrics?.variants?.any(LyricData::hasWordTiming) == true
        if (hasWords) onWordTimingResolved(item.song.qid)
        QQProbedCandidate(
            song = item.song,
            match = item.lyrics?.toMatch(item.song),
            hasWordTiming = hasWords,
            preview = item.lyrics?.variants?.firstOrNull()?.let(::lyricPreview).orEmpty(),
        )
    }
    if (probed.isNotEmpty()) onCandidatesProbed(probed)

    val usableFetched = fetched.mapNotNull { item ->
        item.lyrics?.let { FetchedQQRecording(item.recording, item.song, it) }
    }

    val directMatches = if (ranked == null) emptyList() else usableFetched.filter { it.recording.id in primaryIds }
    val firstDirect = directMatches.firstOrNull()
    val bestDirect = if (firstDirect == null || QQLyricMatcher.isNativeTrackMatch(metadata, firstDirect.recording)) {
        firstDirect
    } else {
        directMatches
            .filter { it === firstDirect || firstDirect.recording.sharesQQRecordingWith(it.recording) }
            .maxByOrNull { it.lyrics.quality }
    }

    // Wait for native lyric reference whenever available (any provider!) unless we already have
    // a native QQ exact match with substantial word timing.
    val reference = if (usableFetched.isNotEmpty() && !(hasExact && bestDirect?.lyrics?.quality?.hasSubstantialWordTiming == true)) {
        withTimeoutOrNull(remainingMillis().coerceAtLeast(300L)) { preloadedReference.await() }
    } else null
    preloadedReference.cancel()

    val usableReference = reference?.takeIf {
        withContext(Dispatchers.Default) { it.hasUsableNativeLyricTimeline() }
    }

    val (selectedRecording, selectedMatch, contradictsStored) = withContext(Dispatchers.Default) {
        if (usableReference != null) {
            selectWithReference(
                fetched = usableFetched,
                primaryIds = primaryIds,
                strictRanked = ranked != null,
                bestDirect = bestDirect,
                reference = usableReference,
                durationMs = metadata.duration,
                storedSong = storedSong,
                catalogScores = recordings.catalogScores,
            )
        } else {
            // Without a native reference timeline, only trust unambiguous strict metadata matches.
            val directWinner = bestDirect?.let { it to it.match() }
            Triple(directWinner?.first, directWinner?.second, false)
        }
    }

    if (contradictsStored) onIdentityConflict()
    if (selectedMatch != null) {
        // Ensure the winning QRC song also has its LRC fallback variant available for the sheet,
        // without blocking if budget is tight.
        val needsLineFallback = selectedMatch.lyrics.isQRC &&
            selectedMatch.lyrics.lineLyric == null &&
            remainingMillis() >= 600L
        return if (needsLineFallback && selectedRecording != null) {
            enrichWithLineFallback(selectedMatch, selectedRecording, remainingMillis(), metadata.duration)
        } else {
            selectedMatch
        }
    }

    if (ranked == null) {
        if (usableReference == null && metadata.trackRef.providerId != "qqmusic") onIdentityConflict()
        return null
    }
    return storedSong?.takeIf {
        !hasExact && candidates.none { c -> c.id.toString() == storedSong.qid } &&
            QQLyricMatcher.isStoredSongCompatible(metadata, storedSong)
    }?.let { fetchQQLyricsBuiltIn(it, remainingMillis(), metadata.duration) }
}

/**
 * Probes up to [MaxSheetProbeCount] QQ catalog songs in a single batched `musicu.fcg` HTTP call
 * so the Lyric Source sheet immediately shows `[逐字]` badges and lyric previews on manual searches.
 */
internal suspend fun LyricRepository.probeQQLyricCandidates(
    metadata: MediaMetadata,
    songs: List<ItemSong>,
    timeoutMillis: Long = 3_500L,
): List<QQProbedCandidate> {
    val target = songs.filter { it.id > 0 }.distinctBy(ItemSong::id).take(MaxSheetProbeCount)
    if (target.isEmpty() || timeoutMillis <= 0L) return emptyList()
    val pluginTargets = target.filter { !it.pluginLyricsMid.isNullOrBlank() }
    val builtInTargets = target.filter { it.pluginLyricsMid.isNullOrBlank() }
    val pluginProbed = if (pluginTargets.isNotEmpty()) {
        fetchQQPluginProbedCandidates(metadata, pluginTargets, timeoutMillis)
    } else {
        emptyList()
    }
    val builtInProbed = if (builtInTargets.isNotEmpty()) {
        batchFetchCandidates(metadata, builtInTargets, lineFallbackIds = emptySet(), timeoutMillis = timeoutMillis)
            .map { item ->
                val hasWords = item.lyrics?.variants?.any(LyricData::hasWordTiming) == true
                QQProbedCandidate(
                    song = item.song,
                    match = item.lyrics?.toMatch(item.song),
                    hasWordTiming = hasWords,
                    preview = item.lyrics?.variants?.firstOrNull()?.let(::lyricPreview).orEmpty(),
                )
            }
    } else {
        emptyList()
    }
    return pluginProbed + builtInProbed
}

private data class BatchFetchOutcome(
    val recording: ItemSong,
    val song: QQSong,
    val lyrics: RankedQQLyrics?,
)

private suspend fun LyricRepository.batchFetchCandidates(
    metadata: MediaMetadata,
    candidates: List<ItemSong>,
    lineFallbackIds: Set<Long>,
    timeoutMillis: Long,
): List<BatchFetchOutcome> {
    if (candidates.isEmpty() || timeoutMillis <= 0L) return emptyList()
    val storageKey = metadata.lyricStorageKey()
    val entries = candidates.mapNotNull { item ->
        val id = item.id.takeIf { it > 0 } ?: return@mapNotNull null
        Triple(item, item.toQQSong(storageKey), id)
    }
    if (entries.isEmpty()) return emptyList()

    val requests = buildList {
        for ((_, song, id) in entries) {
            add(BatchLyricRequest(key = "w_$id", song = song, songId = id, wordTimed = true))
            if (id in lineFallbackIds) {
                add(BatchLyricRequest(key = "l_$id", song = song, songId = id, wordTimed = false))
            }
        }
    }
    val responses = withTimeoutOrNull(timeoutMillis) { getLyricsBatch(requests) } ?: return emptyList()
    return withContext(Dispatchers.Default) {
        entries.map { (recording, song, id) ->
            val wordRes = responses["w_$id"]
            val lineRes = responses["l_$id"]
            val ranked = rankQQLyricResponses(wordRes, lineRes, id, metadata.duration)
            BatchFetchOutcome(recording, song, ranked)
        }
    }
}

private suspend fun LyricRepository.enrichWithLineFallback(
    match: QQLyricMatch,
    recording: FetchedQQRecording,
    timeoutMillis: Long,
    durationMs: Long,
): QQLyricMatch {
    val songId = match.song.qid.toLongOrNull()?.takeIf { it > 0 } ?: return match
    val lineRes = withTimeoutOrNull(minOf(timeoutMillis, 1_500L)) {
        getLyricLrc(match.song.title, match.song.album, match.song.artist, match.song.duration, songId)
    } ?: return match
    return withContext(Dispatchers.Default) {
        val rawLine = lineRes.decodedQQData(songId) ?: return@withContext match
        // Preserve any constant-offset header applied to the winning QRC!
        val qrcShift = extractLyricHeaderOffsetMs(match.lyrics.lyric.lyric)
        val rawOrigShift = extractLyricHeaderOffsetMs(recording.lyrics.lyrics.lyric.lyric)
        val appliedShiftMs = rawOrigShift - qrcShift
        val alignedLine = if (appliedShiftMs != 0) rawLine.withLyricShift(appliedShiftMs) else rawLine
        val bestLine = bestQQFormat(listOf(alignedLine), isWordTimed = false, durationMs = durationMs)
            ?: return@withContext match
        val enrichedWord = match.lyrics.lyric.copy(
            trans = match.lyrics.lyric.trans.ifBlank { bestLine.response.trans },
            roma = match.lyrics.lyric.roma.ifBlank { bestLine.response.roma },
        )
        val updatedSource = match.lyrics.copy(lyric = enrichedWord, lineLyric = bestLine.response)
        val isFallback = match.variants.any { it.isTimelineVerifiedWordFallback }
        val updatedVariants = buildLyricVariants(listOf(updatedSource)).map {
            it.copy(qqSongId = match.song.qid, isTimelineVerifiedWordFallback = isFallback)
        }
        if (updatedVariants.isEmpty()) match else match.copy(lyrics = updatedSource, variants = updatedVariants)
    }
}

internal data class FetchedQQRecording(
    val recording: ItemSong,
    val song: QQSong,
    val lyrics: RankedQQLyrics,
) {
    fun match(timelineVerified: Boolean = false) = lyrics.toMatch(song, timelineVerified = timelineVerified)
}

private data class VerifiedWordCandidate(
    val fetched: FetchedQQRecording,
    val match: QQLyricMatch,
    val quality: LyricQuality,
    val verification: LyricTimelineVerification,
    val isStrictMatch: Boolean,
    val catalogScore: Double,
)

private data class CorroboratedQQLyrics(
    val fetched: FetchedQQRecording,
    val match: QQLyricMatch,
    val verification: LyricTimelineVerification,
    val quality: LyricQuality,
)

internal fun selectWithReference(
    fetched: List<FetchedQQRecording>,
    primaryIds: Set<Long>,
    strictRanked: Boolean,
    bestDirect: FetchedQQRecording?,
    reference: LyricData,
    durationMs: Long,
    storedSong: QQSong?,
    catalogScores: Map<Long, Double>,
): Triple<FetchedQQRecording?, QQLyricMatch?, Boolean> {
    // 1. Evaluate every fetched word-timed candidate against the ground-truth reference timeline.
    val verifiedWords = fetched.mapNotNull { candidate ->
        val raw = candidate.lyrics.lyrics.takeIf { it.isQRC } ?: return@mapNotNull null
        val words = candidate.lyrics.variants.firstOrNull(LyricData::isVerbatim) ?: return@mapNotNull null
        val verification = LyricTimelineAligner.verifyWordCandidate(
            candidate = words,
            reference = reference,
            allowConstantOffset = true,
            requireQqWordSource = true,
        ) ?: return@mapNotNull null
        val isStrict = strictRanked && candidate.recording.id in primaryIds
        val (finalSource, finalVariants) = if (verification.lyricShiftMs != 0) {
            val shifted = raw.withLyricShift(verification.lyricShiftMs)
            val reparsed = buildLyricVariants(listOf(shifted)).map {
                it.copy(qqSongId = candidate.song.qid, isTimelineVerifiedWordFallback = !isStrict,
                    fromQQPlugin = words.fromQQPlugin)
            }
            if (reparsed.none(LyricData::isVerbatim)) return@mapNotNull null
            shifted to reparsed
        } else {
            val tagged = candidate.lyrics.variants.map {
                it.copy(qqSongId = candidate.song.qid, isTimelineVerifiedWordFallback = !isStrict)
            }
            raw to tagged
        }
        val finalWordVariant = finalVariants.firstOrNull(LyricData::isVerbatim) ?: return@mapNotNull null
        val quality = finalWordVariant.lyricQuality(durationMs, nativeSource = null) ?: return@mapNotNull null
        VerifiedWordCandidate(
            fetched = candidate,
            match = QQLyricMatch(candidate.song, finalSource, finalVariants),
            quality = quality,
            verification = verification,
            isStrictMatch = isStrict,
            catalogScore = catalogScores[candidate.recording.id] ?: 0.0,
        )
    }

    // Prefer zero-offset verified QRC over constant-offset-compensated QRC.
    val zeroOffsetWords = verifiedWords.filter { !it.verification.isOffsetCompensated }
    val wordWinner = if (zeroOffsetWords.isNotEmpty()) {
        zeroOffsetWords
            .closestToReference { it.verification.fit }
            .maxWithOrNull(
                compareBy<VerifiedWordCandidate> { it.quality }
                    .thenBy { it.isStrictMatch }
                    .thenBy { it.verification.fit.tightMatchPercent }
                    .thenByDescending { it.verification.fit.medianErrorMs }
                    .thenBy { it.catalogScore },
            )
    } else {
        verifiedWords.maxWithOrNull(
            compareBy<VerifiedWordCandidate> { it.quality }
                .thenBy { it.isStrictMatch }
                .thenByDescending { it.verification.offsetMadMs }
                .thenByDescending { abs(it.verification.lyricShiftMs) }
                .thenBy { it.catalogScore },
        )
    }

    // 2. Also evaluate corroboration for ambiguous/shortlist recordings (including line-timed).
    val corroborated = if (!strictRanked) {
        fetched.filter { it.recording.id in primaryIds }.mapNotNull { candidate ->
            candidate.lyrics.corroborate(candidate, reference, durationMs)
        }
    } else emptyList()

    val storedWasCompared = !strictRanked && fetched.any {
        it.recording.id in primaryIds && it.song.qid == storedSong?.qid &&
            it.lyrics.variants.any(LyricData::hasUsableNativeLyricTimeline)
    }
    val contradictsStored = storedWasCompared && corroborated.none { it.match.song.qid == storedSong?.qid }

    if (wordWinner != null) {
        return Triple(wordWinner.fetched, wordWinner.match, contradictsStored)
    }

    val finalists = corroborated.closestToReference { it.verification.fit }
    val firstFinalist = finalists.firstOrNull()
    val proven = if (firstFinalist != null &&
        finalists.drop(1).all { firstFinalist.fetched.recording.sharesQQRecordingWith(it.fetched.recording) }
    ) {
        finalists.maxByOrNull { it.quality }
    } else null

    if (proven != null) return Triple(proven.fetched, proven.match, contradictsStored)
    if (bestDirect != null) return Triple(bestDirect, bestDirect.match(), contradictsStored)
    return Triple(null, null, contradictsStored)
}

private fun LyricSourceData.QQMusic.withLyricShift(shiftMs: Int): LyricSourceData.QQMusic = copy(
    lyric = lyric.withLyricShift(shiftMs),
    lineLyric = lineLyric?.withLyricShift(shiftMs),
    lrcContent = lrcContent?.let { LyricTimelineAligner.applyShiftToRawLyric(it, shiftMs) },
)

private fun Data.withLyricShift(shiftMs: Int): Data = copy(
    lyric = LyricTimelineAligner.applyShiftToRawLyric(lyric, shiftMs),
    trans = LyricTimelineAligner.applyShiftToRawLyric(trans, shiftMs),
    roma = LyricTimelineAligner.applyShiftToRawLyric(roma, shiftMs),
)

private fun <T> List<T>.closestToReference(fit: (T) -> LyricTimelineFit): List<T> =
    filter { candidate -> none { fit(it).isClearlyCloserThan(fit(candidate)) } }

private fun RankedQQLyrics.corroborate(
    fetched: FetchedQQRecording,
    native: LyricData,
    durationMs: Long,
): CorroboratedQQLyrics? {
    val verified = variants.mapNotNull { variant ->
        val verification = LyricTimelineAligner.corroborateRecording(variant, native) ?: return@mapNotNull null
        val quality = variant.lyricQuality(durationMs, nativeSource = null) ?: return@mapNotNull null
        Triple(variant, verification, quality)
    }
    val bestVerification = verified.map { it.second }
        .maxWithOrNull(compareBy<LyricTimelineVerification> { it.fit.tightMatchPercent }.thenByDescending { it.fit.medianErrorMs })
        ?: return null
    val verifiedVariants = verified.map { it.first.copy(qqSongId = fetched.song.qid) }
    val hasWord = verifiedVariants.any { it.isVerbatim }
    val hasLine = verifiedVariants.any { !it.isVerbatim }
    val verifiedLyrics = when {
        hasWord -> lyrics.copy(lineLyric = lyrics.lineLyric.takeIf { hasLine }, lrcContent = lyrics.lrcContent.takeIf { hasLine })
        lyrics.isQRC -> LyricSourceData.QQMusic(lyrics.lineLyric ?: return null, isQRC = false)
        else -> lyrics
    }
    return CorroboratedQQLyrics(
        fetched = fetched,
        match = QQLyricMatch(fetched.song, verifiedLyrics, verifiedVariants),
        verification = bestVerification,
        quality = verified.maxOf { it.third },
    )
}

internal fun ItemSong.sharesQQRecordingWith(other: ItemSong): Boolean {
    val thisFile: ItemSong.File? = file
    val otherFile: ItemSong.File? = other.file
    val mediaId = thisFile?.mediaMid?.takeIf(String::isNotBlank) ?: return false
    if (mediaId != otherFile?.mediaMid || interval <= 0 || other.interval <= 0 || abs(interval - other.interval) > 1) {
        return false
    }
    val normalizedTitle = QQLyricMatcher.normalize(title.orEmpty().ifBlank { name.orEmpty() })
    if (normalizedTitle.isEmpty() ||
        normalizedTitle != QQLyricMatcher.normalize(other.title.orEmpty().ifBlank { other.name.orEmpty() })
    ) {
        return false
    }
    val singers = singerIdentities()
    return singers.isNotEmpty() && singers == other.singerIdentities()
}

private fun ItemSong.singerIdentities(): Set<String> = singer.orEmpty().filterNotNull().mapNotNull {
    it.id.takeIf { id -> id > 0 }?.let { id -> "id:$id" }
        ?: QQLyricMatcher.normalize(it.name.orEmpty()).takeIf(String::isNotBlank)
}.toSet()

internal suspend fun LyricRepository.searchQQLyricCandidates(
    metadata: MediaMetadata,
    timeoutMillis: Long = 3_500L,
): Resource<List<ItemSong>> {
    val keywords = QQLyricMatcher.searchKeywords(metadata).take(MaxQQSearchQueries)
    if (keywords.isEmpty()) return Resource.Success(emptyList())
    val results = withTimeoutOrNull(timeoutMillis) { searchNewBatch(keywords) }
        ?: return Resource.Error("QQ Music search timed out after ${timeoutMillis}ms")
    return mergeQQSearchResults(results)
}

internal suspend fun LyricRepository.fetchQQLyricsBuiltIn(
    song: QQSong,
    timeoutMillis: Long = DefaultQQLyricTimeoutMillis,
    durationMs: Long = song.duration * 1_000L,
): QQLyricMatch? = fetchRankedQQLyrics(song, timeoutMillis, durationMs)?.toMatch(song)

private suspend fun LyricRepository.fetchRankedQQLyrics(
    song: QQSong,
    timeoutMillis: Long,
    durationMs: Long,
): RankedQQLyrics? {
    if (timeoutMillis <= 0) return null
    return withTimeoutOrNull(timeoutMillis) {
        val id = song.builtInId { resolveQQSongId(it) } ?: return@withTimeoutOrNull null
        fetchByNumericId(song, id, durationMs)
    }
}

private suspend fun LyricRepository.fetchByNumericId(song: QQSong, id: Long, durationMs: Long): RankedQQLyrics? {
    val responses =
        getLyricsBatch(
            listOf(
                BatchLyricRequest(key = "w", song = song, songId = id, wordTimed = true),
                BatchLyricRequest(key = "l", song = song, songId = id, wordTimed = false),
            ),
        )
    return withContext(Dispatchers.Default) {
        rankQQLyricResponses(responses["w"], responses["l"], id, durationMs)
    }
}

internal fun selectQQLyricResponses(
    wordResponse: Resource<LyricResult>?,
    lineResponse: Resource<LyricResult>?,
    songId: Long,
    durationMs: Long,
): LyricSourceData.QQMusic? = rankQQLyricResponses(wordResponse, lineResponse, songId, durationMs)?.lyrics

private fun rankQQLyricResponses(
    wordResponse: Resource<LyricResult>?,
    lineResponse: Resource<LyricResult>?,
    songId: Long,
    durationMs: Long,
): RankedQQLyrics? {
    val word = wordResponse.decodedQQData(songId)
    val line = lineResponse.decodedQQData(songId)
    val bestWord = bestQQFormat(listOfNotNull(word, line), true, durationMs)
    val bestLine = bestQQFormat(listOfNotNull(line, word), false, durationMs)

    if (bestWord != null) {
        return RankedQQLyrics(
            LyricSourceData.QQMusic(bestWord.response, isQRC = true, lineLyric = bestLine?.response),
            listOfNotNull(bestWord.variant, bestLine?.variant),
            maxOf(bestWord.quality, bestLine?.quality ?: bestWord.quality),
        )
    }
    return bestLine?.let {
        RankedQQLyrics(LyricSourceData.QQMusic(it.response, isQRC = false), listOf(it.variant), it.quality)
    }
}

private data class QQLyricFormat(val response: Data, val variant: LyricData, val quality: LyricQuality)

private fun bestQQFormat(
    responses: List<Data>,
    isWordTimed: Boolean,
    durationMs: Long,
): QQLyricFormat? = responses.mapIndexedNotNull { index, response ->
    if (QRCParser.canParse(response.lyric) != isWordTimed) return@mapIndexedNotNull null
    val alternate = responses.getOrNull(if (index == 0) 1 else 0)
    val enriched = response.copy(
        trans = response.trans.ifBlank { alternate?.trans.orEmpty() },
        roma = response.roma.ifBlank { alternate?.roma.orEmpty() },
    )
    val lyrics = LyricSourceData.QQMusic(enriched, isQRC = isWordTimed)
    val variant = buildLyricVariants(listOf(lyrics)).singleOrNull() ?: return@mapIndexedNotNull null
    val quality = variant.lyricQuality(durationMs, nativeSource = null) ?: return@mapIndexedNotNull null
    QQLyricFormat(enriched, variant, quality)
}.maxByOrNull { it.quality }

internal fun Resource<SearchResult>.toQQSearchCandidates(): Resource<List<ItemSong>> = when (this) {
    is Resource.Success -> {
        val request: SearchResult.Request? = data.request
        val body = request?.data?.body
        val error = when {
            data.code != 0L -> "QQ Music search failed (code=${data.code})"
            request == null -> "QQ Music search response is missing request"
            request.code != 0L -> "QQ Music search failed (request.code=${request.code})"
            body == null -> "QQ Music search response is missing body"
            else -> null
        }
        if (error != null) {
            Resource.Error(error)
        } else {
            val songs = body?.itemSong.orEmpty().filterNotNull()
            val grouped = songs.flatMap { it.grp.orEmpty().filterNotNull() }
            Resource.Success((songs + grouped).filter { it.id > 0 }.distinctBy { it.id })
        }
    }
    is Resource.Error -> this
    Resource.Loading -> Resource.Loading
}

internal fun mergeQQSearchResults(results: List<Resource<SearchResult>>): Resource<List<ItemSong>> {
    val pools = results.map { it.toQQSearchCandidates() }
    val successful = pools.mapNotNull { (it as? Resource.Success)?.data }
    if (successful.isEmpty()) {
        return pools.filterIsInstance<Resource.Error>().firstOrNull()
            ?: Resource.Error("No QQ lyric search results")
    }
    return Resource.Success(successful.flatten().distinctBy { it.id })
}

internal fun ItemSong.toQQSong(songId: String): QQSong {
    val catalogAlbum: ItemSong.Album? = album
    return QQSong(
        id = songId,
        qid = id.toString(),
        title = LyricTextNormalizer.stripHtml(title.orEmpty().ifBlank { name.orEmpty() }),
        artist = singer.orEmpty().filterNotNull().joinToString(",") { LyricTextNormalizer.stripHtml(it.name.orEmpty()) },
        album = LyricTextNormalizer.stripHtml(catalogAlbum?.title.orEmpty().ifBlank { catalogAlbum?.name.orEmpty() }),
        duration = interval,
        mid = mid.orEmpty().takeIf(String::isNotBlank),
    )
}

private fun Resource<LyricResult>?.decodedQQData(songId: Long): Data? {
    val response = (this as? Resource.Success)?.data?.takeIf { it.code == 0 } ?: return null
    val info: LyricResult.MusicMusichallSongPlayLyricInfoGetPlayLyricInfo? =
        response.musicMusichallSongPlayLyricInfoGetPlayLyricInfo
    val data: Data = info?.takeIf { it.code == 0 }?.data ?: return null
    val song = data.songID.takeIf { it > 0 }
    val track = data.track?.id?.takeIf { it > 0 }
    if ((song ?: track) != songId || track != null && track != songId) return null
    return emptyData.copy(
        songID = songId,
        lyric = decodeQQText(data.lyric),
        trans = decodeQQText(data.trans, isTranslation = true),
        roma = decodeQQText(data.roma),
        qrcT = data.qrcT,
    ).takeIf { it.lyric.isNotBlank() }
}

private fun decodeQQText(text: String?, isTranslation: Boolean = false): String {
    val raw = text.orEmpty().trimStart('\uFEFF', '\n', '\r', ' ', '\t')
    return if (raw.startsWith("[")) raw else QRCUtils.decodeLyric(raw, isTranslation)
}
