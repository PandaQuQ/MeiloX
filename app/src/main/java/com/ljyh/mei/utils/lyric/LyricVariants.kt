package com.ljyh.mei.utils.lyric

import com.ljyh.mei.data.model.availableLrc
import com.ljyh.mei.data.model.wordTimedRomanization
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import com.ljyh.mei.ui.model.LyricVariant
import com.mocharealm.accompanist.lyrics.core.model.ISyncedLine
import com.mocharealm.accompanist.lyrics.core.model.SyncedLyrics
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.synced.SyncedLine
import kotlinx.coroutines.CancellationException

/** Parse each selectable version once so manual selection and automatic ranking use the same data. */
internal fun buildLyricVariants(
    sources: List<LyricSourceData>,
    isPureMusic: Boolean = false,
): List<LyricData> = buildList {
    fun addVersion(source: LyricSource, verbatim: Boolean, parse: () -> SyncedLyrics) {
        val lyrics = try {
            parse()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        if (lyrics.lines.none { it.hasLyricText() && it.hasValidLyricTime() }) return
        val hasTimedVocals = source != LyricSource.AM || lyrics.lines.any { it is KaraokeLine }
        add(LyricData(verbatim && hasTimedVocals, isPureMusic, source, lyrics))
    }

    sources.filterIsInstance<LyricSourceData.AM>().firstOrNull()?.let { source ->
        addVersion(LyricSource.AM, true) { TTMLParser().parse(source.lyric) }
    }
    sources.filterIsInstance<LyricSourceData.NetEase>().firstOrNull()?.lyric?.let { lyric ->
        lyric.yrc?.lyric?.takeIf(String::isNotBlank)?.let { yrc ->
            addVersion(LyricSource.NetEaseCloudMusic, true) {
                attachPhonetics(
                    lyric.parseNetEaseYrc(yrc),
                    lyric.wordTimedRomanization,
                )
            }
        }
        lyric.availableLrc?.takeIf(String::isNotBlank)?.let { lrc ->
            addVersion(LyricSource.NetEaseCloudMusic, false) {
                attachPhonetics(lyric.parseNetEaseLrc(lrc), lyric.romalrc?.lyric)
            }
        }
    }
    sources.filterIsInstance<LyricSourceData.QQMusic>().firstOrNull()?.let { source ->
        if (source.isQRC && source.lyric.lyric.isNotBlank()) {
            addVersion(LyricSource.QQMusic, true) {
                attachPhonetics(QRCParser.parse(source.lyric.lyric, source.lyric.trans), source.lyric.roma)
            }
        }
        val lrc = source.lineLyric?.lyric?.takeIf(String::isNotBlank)
            ?: source.lrcContent?.takeIf(String::isNotBlank)
            ?: source.lyric.lyric.takeIf { !source.isQRC && it.isNotBlank() }
        if (lrc != null) {
            val translation = source.lineLyric?.trans?.takeIf(String::isNotBlank) ?: source.lyric.trans
            val romanization = source.lineLyric?.roma?.takeIf(String::isNotBlank) ?: source.lyric.roma
            addVersion(LyricSource.QQMusic, false) {
                attachPhonetics(LRCParser.parse(lrc, translation), romanization)
            }
        }
    }
    sources.filterIsInstance<LyricSourceData.Provider>().firstOrNull()?.let { source ->
        val lyric = source.lyric
        lyric.wordTimed?.let { words ->
            addVersion(LyricSource.Provider, true) { attachPhonetics(QRCParser.parse(words, lyric.translation), lyric.romanization) }
        }
        addVersion(LyricSource.Provider, false) { attachPhonetics(LRCParser.parse(lyric.text, lyric.translation), lyric.romanization) }
    }
}

/**
 * Selects the optimal lyric variant across all loaded sources using peer-relative completeness
 * so neither truncated half-song word-timed lyrics win over complete line-timed lyrics, nor
 * genuinely sparse-vocal tracks lose word-timed lyrics due to fixed duration cliffs.
 */
internal fun selectAutomaticLyric(
    variants: List<LyricData>,
    durationMs: Long = 0,
    nativeSource: LyricSource? = null,
    priorityOrder: List<LyricVariant>? = null,
): LyricData? {
    val eligible = if (priorityOrder == null || nativeSource == null) variants else {
        val reference = variants.filter { it.source == nativeSource && it.hasUsableNativeLyricTimeline() }
            .minByOrNull { it.isVerbatim }
        if (reference == null) variants else variants.filterNot {
            it.source != nativeSource && it.conflictsWithNativeTimeline(reference)
        }
    }
    val measured = eligible.mapNotNull { data ->
        data.measureQuality(durationMs, nativeSource)?.let { data to it }
    }
    if (measured.isEmpty()) return null
    val peerBestCoverageMs = measured.maxOf { it.second.coverageMs }
    val peerBestSpanMs = measured.maxOf { it.second.vocalSpanMs }
    return measured
        .map { (data, metrics) -> data to metrics.toQuality(peerBestCoverageMs, peerBestSpanMs) }
        .maxWithOrNull(Comparator { first, second ->
            compareLyricChoices(first.first, first.second, second.first, second.second,
                priorityOrder, peerBestCoverageMs)
        })
        ?.first
}

// Missing translations or a different outro do not establish a conflict.
// Only compare unambiguous lines shared by both recordings, after any QQ offset correction.
private fun LyricData.conflictsWithNativeTimeline(reference: LyricData): Boolean {
    fun anchors(data: LyricData) = LyricTimelineAligner.extractCues(data)
        .filter { it.singleText != null }
        .groupBy { it.singleText }
        .mapNotNull { (text, lines) -> lines.singleOrNull()?.let { text to it.start } }
        .toMap()
    val original = anchors(reference)
    val offsets = anchors(this).mapNotNull { (text, start) ->
        original[text]?.let { it to (start.toLong() - it) }
    }
    if (offsets.size < 6 || offsets.maxOf { it.first } - offsets.minOf { it.first } < 20_000) return false
    return maxOf(offsets.count { it.second >= 1_500 }, offsets.count { it.second <= -1_500 }) * 5 >= offsets.size * 4
}

private fun LyricData.priorityRank(order: List<LyricVariant>): Int {
    val variant = lyricVariantOf(this) ?: return order.size
    return order.indexOf(variant).let { if (it < 0) order.size else it }
}

// All comparisons in one selection must share the same completeness threshold.
internal fun compareLyricChoices(
    first: LyricData,
    firstQuality: LyricQuality,
    second: LyricData,
    secondQuality: LyricQuality,
    priorityOrder: List<LyricVariant>?,
    bestCoverage: Long = maxOf(firstQuality.coverageMs, secondQuality.coverageMs),
): Int {
    if (priorityOrder == null) return firstQuality.compareTo(secondQuality)
    fun tier(data: LyricData, quality: LyricQuality): Int = when {
        quality.coverageMs * 100L < bestCoverage * 68L -> 0
        data.source == LyricSource.AM && !data.isVerbatim -> 1
        data.isVerbatim && !data.hasWordTiming() -> 1
        else -> 2
    }
    val completeness = tier(first, firstQuality).compareTo(tier(second, secondQuality))
    if (completeness != 0) return completeness
    val byOrder = second.priorityRank(priorityOrder).compareTo(first.priorityRank(priorityOrder))
    return if (byOrder != 0) byOrder else firstQuality.compareTo(secondQuality)
}

/** Corroborates a recording using both the vocal text and its absolute cue times. */
internal fun LyricData.nativeLyricTimelineFit(reference: LyricData): LyricTimelineFit? =
    LyricTimelineAligner.corroborateRecording(this, reference)?.fit

/** Checks that a word-timed candidate can follow the audio independently of catalog performer credits. */
internal fun LyricData.crossPerformerQrcTimelineFit(
    reference: LyricData,
    allowConstantOffset: Boolean = false,
): LyricTimelineFit? =
    LyricTimelineAligner.verifyWordCandidate(
        candidate = this,
        reference = reference,
        allowConstantOffset = allowConstantOffset,
        requireQqWordSource = true,
    )?.fit

internal fun LyricData.hasSubstantialWordTiming(): Boolean =
    isVerbatim && LyricTimelineAligner.hasSubstantialWordTimingCues(
        LyricTimelineAligner.extractCues(this, inspectWordTiming = true),
    )

internal fun LyricData.hasWordTiming(): Boolean =
    isVerbatim && lyricLine.lines.any { it is KaraokeLine && it.hasValidLyricTime() && it.wordTimingWeight() == 2 }

internal fun LyricData.hasUsableNativeLyricTimeline(): Boolean =
    LyricTimelineAligner.hasUsableReferenceTimeline(this)

internal data class LyricQuality(
    val score: Int,
    val coverage: Int,
    val matchesNativeSource: Boolean,
    val sourcePriority: Int,
    val hasSubstantialWordTiming: Boolean,
    val coverageMs: Long = coverage.toLong(),
) : Comparable<LyricQuality> {
    override fun compareTo(other: LyricQuality): Int =
        compareValuesBy(
            this,
            other,
            LyricQuality::hasSubstantialWordTiming,
            LyricQuality::score,
            LyricQuality::coverage,
            LyricQuality::matchesNativeSource,
            LyricQuality::sourcePriority,
        )
}

internal fun LyricData.lyricQuality(durationMs: Long, nativeSource: LyricSource?): LyricQuality? =
    measureQuality(durationMs, nativeSource)?.toQuality(peerBestCoverageMs = 0L, peerBestSpanMs = 0)

private data class LyricQualityMetrics(
    val score: Int,
    val coverageScore: Int,
    val coverageMs: Long,
    val vocalSpanMs: Int,
    val subdividedCoverageMs: Long,
    val subdividedSpanMs: Int,
    val validStarts: Int,
    val subdividedStarts: Int,
    val knownDurationMs: Long?,
    val coverageTargetMs: Long,
    val matchesNativeSource: Boolean,
    val sourcePriority: Int,
    val isVerbatim: Boolean,
) {
    fun toQuality(peerBestCoverageMs: Long, peerBestSpanMs: Int): LyricQuality {
        val ratioOk = isVerbatim && subdividedStarts > 0 &&
            subdividedStarts * 10L >= validStarts * 7L &&
            subdividedCoverageMs * 4L >= coverageMs * 3L

        // Standalone completeness check (used when evaluating a single variant in isolation).
        val minStandaloneCues = if (validStarts >= 10) 8 else maxOf(4, (validStarts * 3 + 3) / 4)
        val standaloneSubstantial = ratioOk &&
            subdividedStarts >= minStandaloneCues &&
            subdividedSpanMs >= minOf(20_000, (coverageTargetMs / 3L).toInt().coerceAtLeast(8_000)) &&
            subdividedSpanMs * 3L >= coverageTargetMs &&
            subdividedCoverageMs * 4L >= coverageTargetMs

        val substantial = if (peerBestCoverageMs <= 0L) {
            standaloneSubstantial
        } else {
            val matchesPeerCoverage = coverageMs * 100L >= peerBestCoverageMs * 68L
            val matchesPeerSpan = peerBestSpanMs < 20_000 || subdividedSpanMs * 100L >= peerBestSpanMs * 65L
            val isSparseTrack = knownDurationMs != null && peerBestCoverageMs * 4L < knownDurationMs
            when {
                // Demote a half-song or truncated word-timed variant when a much fuller peer exists.
                !matchesPeerCoverage || !matchesPeerSpan -> false
                standaloneSubstantial -> true
                // Promote genuine word timing on sparse-vocal tracks (e.g. EDM/Touhou with 6-9 vocal lines)
                // when it matches the fullest available lyric for the song.
                isSparseTrack && ratioOk && subdividedStarts >= 4 &&
                    coverageMs * 100L >= peerBestCoverageMs * 80L &&
                    subdividedSpanMs >= minOf(10_000, (peerBestSpanMs * 7 / 10).coerceAtLeast(4_000)) -> true
                else -> false
            }
        }

        return LyricQuality(
            score = score,
            coverage = coverageScore,
            matchesNativeSource = matchesNativeSource,
            sourcePriority = sourcePriority,
            hasSubstantialWordTiming = substantial,
            coverageMs = coverageMs,
        )
    }
}

private fun LyricData.measureQuality(durationMs: Long, nativeSource: LyricSource?): LyricQualityMetrics? {
    if (source == LyricSource.Empty || source == LyricSource.Loading) return null
    val knownDuration = durationMs.takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())
    val allLines = lyricLine.lines
    val sortedLines = if ((1 until allLines.size).any { allLines[it - 1].start > allLines[it].start }) {
        allLines.sortedBy { it.start }
    } else allLines
    val coverage = LyricCoverage()
    val wordCoverage = LyricCoverage()
    val subdividedWordCoverage = LyricCoverage()
    val translationCoverage = LyricCoverage()
    val phoneticCoverage = LyricCoverage()
    var validStarts = 0
    var invalidStarts = 0
    var lastValidStart = -1
    var lastInvalidStart: Int? = null
    var firstValidStart = -1
    var subdividedStarts = 0
    var firstSubdividedStart = -1
    var lastSubdividedStart = -1
    var hasAccompanimentVocals = false
    val hasExplicitEnd = isVerbatim || source == LyricSource.AM
    for (line in sortedLines) {
        val text = line.lyricText()
        if (!text.isLyricText()) continue
        // Inferred LRC ends may equal their starts when one timestamp has multiple rows.
        if (!hasExplicitEnd && line.start >= 0 && line.end == line.start) continue
        val start = line.start.toLong()
        if (!line.hasValidLyricTime() || knownDuration != null &&
            (start > knownDuration + EndToleranceMs || hasExplicitEnd && line.end > knownDuration + EndToleranceMs)
        ) {
            if (line.start != lastInvalidStart) invalidStarts++
            lastInvalidStart = line.start
            continue
        }
        if (line.start != lastValidStart) {
            validStarts++
            if (firstValidStart < 0) firstValidStart = line.start
        }
        lastValidStart = line.start

        val end = minOf(start + LineCoverageMs, knownDuration ?: Long.MAX_VALUE)
        coverage.include(start, end)
        if (text.hasDistinctAnnotation(line.lyricTranslation())) translationCoverage.include(start, end)
        if (line is KaraokeLine) {
            val timing = if (isVerbatim) line.wordTimingWeight() else 0
            if (timing > 0) wordCoverage.include(start, end)
            if (timing == 2) {
                subdividedWordCoverage.include(start, end)
                if (line.start != lastSubdividedStart) subdividedStarts++
                if (firstSubdividedStart < 0) firstSubdividedStart = line.start
                lastSubdividedStart = line.start
            }
            if (line is KaraokeLine.MainKaraokeLine && !line.accompanimentLines.isNullOrEmpty()) {
                hasAccompanimentVocals = true
            }
            if (text.hasDistinctAnnotation(line.phonetic) ||
                line.syllables.any { it.content.hasDistinctAnnotation(it.phonetic) }
            ) phoneticCoverage.include(start, end)
        }
    }
    // A few bad rows are recoverable, but a significant part outside the recording is not.
    if (coverage.total == 0L || invalidStarts >= 2 && invalidStarts * 2L > validStarts) return null

    // Use the union of equal windows beginning at vocal starts. Inferred LRC end times, duplicate
    // rows, and different line splitting cannot by themselves multiply timing or subtitle credit.
    val coverageTargetMs = (knownDuration ?: 90_000L).coerceAtLeast(LineCoverageMs)
    val annotationTargetMs = (coverageTargetMs * 55 / 100).coerceAtLeast(LineCoverageMs)
    val coverageScore = 5 * coverage.points(20, coverageTargetMs)
    val accompanimentBonus = if (hasAccompanimentVocals) 3 else 0
    val score = coverageScore +
        wordCoverage.points(16, annotationTargetMs) + subdividedWordCoverage.points(16, annotationTargetMs) +
        translationCoverage.points(16, annotationTargetMs) + phoneticCoverage.points(6, annotationTargetMs) +
        accompanimentBonus
    val subdividedSpan = if (firstSubdividedStart >= 0) (lastSubdividedStart - firstSubdividedStart).coerceAtLeast(0) else 0
    val vocalSpan = if (firstValidStart >= 0) (lastValidStart - firstValidStart).coerceAtLeast(0) else 0
    val sourcePriority = when (source) {
        LyricSource.AM -> 6
        LyricSource.NetEaseCloudMusic -> if (isVerbatim) 5 else 2
        LyricSource.QQMusic -> if (isVerbatim) 4 else 1
        LyricSource.Provider -> if (isVerbatim) 3 else 0
        LyricSource.Empty, LyricSource.Loading -> 0
    }
    return LyricQualityMetrics(
        score = score,
        coverageScore = coverageScore,
        coverageMs = coverage.total,
        vocalSpanMs = vocalSpan,
        subdividedCoverageMs = subdividedWordCoverage.total,
        subdividedSpanMs = subdividedSpan,
        validStarts = validStarts,
        subdividedStarts = subdividedStarts,
        knownDurationMs = knownDuration,
        coverageTargetMs = coverageTargetMs,
        matchesNativeSource = source == nativeSource,
        sourcePriority = sourcePriority,
        isVerbatim = isVerbatim,
    )
}

private const val LineCoverageMs = 7_000L
private const val EndToleranceMs = 3_000L
private const val WordBoundaryToleranceMs = 300L

private class LyricCoverage {
    var total = 0L
        private set
    private var coveredUntil = 0L

    fun include(start: Long, end: Long) {
        total += (end - maxOf(start, coveredUntil)).coerceAtLeast(0)
        coveredUntil = maxOf(coveredUntil, end)
    }

    fun points(maximum: Int, target: Long): Int = (total.coerceAtMost(target) * maximum / target).toInt()
}

internal fun ISyncedLine.hasValidLyricTime(): Boolean = start >= 0 && end > start

internal fun ISyncedLine.hasLyricText(): Boolean = lyricText().isLyricText()

internal fun ISyncedLine.lyricText(): String =
    when (this) {
        is SyncedLine -> content
        is KaraokeLine.MainKaraokeLine -> syllables.joinToString("") { it.content }.ifBlank {
            accompanimentLines.orEmpty().joinToString("") { line ->
                line.syllables.joinToString("") { it.content }
            }
        }
        is KaraokeLine -> syllables.joinToString("") { it.content }
        else -> ""
    }.trim()

internal fun String.isLyricText(): Boolean = LyricTextNormalizer.isSungLyricText(this)

private fun ISyncedLine.lyricTranslation(): String? = when (this) {
    is SyncedLine -> translation
    is KaraokeLine -> translation
    else -> null
}

private fun String.hasDistinctAnnotation(annotation: String?): Boolean {
    if (annotation.isNullOrBlank() || equals(annotation.trim(), ignoreCase = true)) return false
    val normalized = annotation.annotationKey()
    return normalized.isNotEmpty() && normalized != annotationKey()
}

private fun String.annotationKey(): String =
    LyricTextNormalizer.compactKey(this, foldCjkScript = false, foldKana = false)

internal fun KaraokeLine.wordTimingWeight(): Int {
    if (hasDistinctWordTimes()) return 2
    if (this is KaraokeLine.MainKaraokeLine && accompanimentLines.orEmpty().any { it.hasDistinctWordTimes() }) {
        return if (syllables.isEmpty()) 2 else 1
    }
    // A single full-line token can be genuinely timed, but cannot show within-line timing.
    return if (syllables.singleOrNull()?.let { it.start >= 0 && it.end > it.start } == true) 1 else 0
}

private fun KaraokeLine.hasDistinctWordTimes(): Boolean {
    val earliest = start - WordBoundaryToleranceMs
    val latest = end + WordBoundaryToleranceMs
    var firstStart: Int? = null
    for (word in syllables) {
        if (word.start < 0 || word.start < earliest || word.end <= word.start || word.end > latest ||
            !word.content.any(Char::isLetterOrDigit)
        ) continue
        if (firstStart == null) firstStart = word.start else if (firstStart != word.start) return true
    }
    return false
}

internal fun lyricVariantOf(data: LyricData): LyricVariant? = when (data.source) {
    LyricSource.AM -> LyricVariant.AppleMusic
    LyricSource.NetEaseCloudMusic -> if (data.isVerbatim) LyricVariant.NeteaseYrc else LyricVariant.NeteaseLrc
    LyricSource.QQMusic -> if (data.isVerbatim) LyricVariant.QqQrc else LyricVariant.QqLrc
    LyricSource.Provider -> if (data.isVerbatim) LyricVariant.ProviderQrc else LyricVariant.ProviderLrc
    LyricSource.Empty, LyricSource.Loading -> null
}

internal fun lyricVariantPreference(source: LyricSource?, stored: String?): LyricVariant? =
    LyricVariant.entries.firstOrNull { it.name == stored && it.source == source }

internal fun LyricData.matchesLyricPreference(source: LyricSource?, variant: LyricVariant?): Boolean =
    (source == null || this.source == source) && (variant == null || lyricVariantOf(this) == variant)

internal fun lyricPreview(data: LyricData): String = data.lyricLine.lines.asSequence()
    .map { it.lyricText() }.firstOrNull { it.isLyricText() }.orEmpty().take(160)
