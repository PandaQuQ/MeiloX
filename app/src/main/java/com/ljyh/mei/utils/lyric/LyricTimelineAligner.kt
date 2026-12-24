package com.ljyh.mei.utils.lyric

import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import kotlin.math.abs

internal data class LyricTimelineFit(
    val tightMatchPercent: Int,
    val medianErrorMs: Long,
) {
    fun isClearlyCloserThan(other: LyricTimelineFit): Boolean =
        tightMatchPercent >= other.tightMatchPercent + 20 &&
            medianErrorMs + 150L <= other.medianErrorMs
}

internal data class LyricTimelineVerification(
    val fit: LyricTimelineFit,
    val charRecallPercent: Int,
    val cueRecallPercent: Int,
    val spanCoveragePercent: Int,
    val medianSignedOffsetMs: Long,
    val offsetMadMs: Long,
    val driftMs: Long,
    /**
     * Shift to add to candidate timestamps (`candidateTime + lyricShiftMs ~= referenceTime`)
     * when the candidate is proven to be the exact same recording with a constant leading-silence
     * offset. Zero when the candidate already aligns at zero offset.
     */
    val lyricShiftMs: Int = 0,
) {
    val isOffsetCompensated: Boolean get() = lyricShiftMs != 0

    fun isClearlyBetterThan(other: LyricTimelineVerification): Boolean {
        if (isOffsetCompensated != other.isOffsetCompensated) return !isOffsetCompensated
        return fit.isClearlyCloserThan(other.fit)
    }
}

/**
 * Language-universal, global monotonic DP lyric & timeline aligner.
 *
 * Aligns a candidate lyric sheet against a native reference lyric sheet while handling:
 * - CJK Traditional/Simplified/Shinjitai variants, `々`, Katakana/Hiragana, and inline ruby readings
 * - 1:1, 1:2, 2:1, 1:3, 3:1, and 2:2 line-splitting differences in a single monotonic pass
 * - Isolated leading title/artist headers (e.g. `[00:00.00]Title - Artist`)
 * - Tempo drift / live / remix / preview / fake-karaoke rejection via MAD and half-song drift checks
 * - Optional constant-offset lock detection for single vs album master leading-silence differences
 */
internal object LyricTimelineAligner {
    private const val ZeroOffsetWindowMs = 1_200L
    private const val TightToleranceMs = 500L
    private const val MergedStartToleranceMs = 600L
    private const val MaxConstantOffsetMs = 4_000L
    private const val OffsetClusterHalfWidthMs = 220L
    private const val ConstantOffsetLocalWindowMs = 800L
    private const val MaxDpCues = 360

    private const val MinRecordingCues = 5
    private const val MinRecordingSpanMs = 12_000
    private const val MinWordFallbackSpanMs = 20_000
    private const val IsolatedHeaderStartMs = 3_000
    private const val IsolatedHeaderGapMs = 10_000

    internal data class AlignmentCue(
        val start: Int,
        var end: Int,
        val texts: MutableMap<String, Boolean> = mutableMapOf(),
    ) {
        val singleText: String? get() = texts.keys.singleOrNull()
        val hasAnyWordTiming: Boolean get() = texts.containsValue(true)
        val primaryLength: Int get() = texts.keys.maxOfOrNull(String::length) ?: 0
    }

    private data class AlignedBlock(
        val candidateStartIdx: Int,
        val candidateCount: Int,
        val referenceStartIdx: Int,
        val referenceCount: Int,
        val candidateStartMs: Int,
        val referenceStartMs: Int,
        val text: String,
        val similarity: Double,
        val candidateChars: Int,
        val referenceChars: Int,
        val wordTimedCount: Int,
    )

    private data class AlignmentStats(
        val blocks: List<AlignedBlock>,
        val matchedCandidateCues: Int,
        val matchedReferenceCues: Int,
        val tightCandidateCues: Int,
        val tightReferenceCues: Int,
        val tightBlockCount: Int,
        val charRecallPercent: Int,
        val cueRecallPercent: Int,
        val tightMatchPercent: Int,
        val spanCoveragePercent: Int,
        val matchedSpanMs: Int,
        val referenceSpanMs: Int,
        val distinctTexts: Int,
        val meanSimilarity: Double,
        val medianAbsErrorMs: Long,
        val medianSignedOffsetMs: Long,
        val offsetMadMs: Long,
        val driftMs: Long,
        val wordTimedMatchedCues: Int,
        val hasJoinedBlocks: Boolean,
    )

    fun extractCues(data: LyricData, inspectWordTiming: Boolean = false): List<AlignmentCue> {
        if (data.source == LyricSource.Empty || data.source == LyricSource.Loading) return emptyList()
        val byStart = mutableMapOf<Int, AlignmentCue>()
        for (line in data.lyricLine.lines) {
            if (!line.hasValidLyricTime()) continue
            val text = line.lyricText()
            if (!LyricTextNormalizer.isSungLyricText(text)) continue
            val key = LyricTextNormalizer.lyricAlignmentKey(text)
            if (key.length < 2) continue
            val cue = byStart.getOrPut(line.start) { AlignmentCue(line.start, line.end) }
            cue.end = minOf(cue.end, line.end)
            val wordTimed = inspectWordTiming && line is KaraokeLine && line.wordTimingWeight() == 2
            if (wordTimed || key !in cue.texts) cue.texts[key] = wordTimed
        }
        return byStart.values.sortedBy { it.start }
    }

    fun hasUsableReferenceTimeline(data: LyricData): Boolean {
        val cues = extractCues(data)
        if (cues.size < MinRecordingCues) return false
        val span = effectiveSpan(cues, skipHeader = false)
        if (span < MinRecordingSpanMs) return false
        return cues.asSequence().flatMap { it.texts.keys.asSequence() }.distinct().take(3).count() == 3
    }

    fun hasSubstantialWordTimingCues(cues: List<AlignmentCue>): Boolean {
        if (cues.isEmpty()) return false
        val wordTimed = cues.filter(AlignmentCue::hasAnyWordTiming)
        val minWordCues = if (cues.size >= 12) 8 else maxOf(4, (cues.size * 3 + 3) / 4)
        if (wordTimed.size < minWordCues) return false
        if (wordTimed.size * 10L < cues.size * 7L) return false
        val wordSpan = (wordTimed.last().start - wordTimed.first().start).coerceAtLeast(0)
        val totalSpan = effectiveSpan(cues, skipHeader = hasIsolatedHeader(cues))
        val minSpan = minOf(MinWordFallbackSpanMs, (totalSpan * 2 / 3).coerceAtLeast(8_000))
        return wordSpan >= minSpan
    }

    /**
     * Strict zero-offset recording corroboration (used to disambiguate competing QQ recordings
     * against a native reference lyric without compensating offsets).
     */
    fun corroborateRecording(candidate: LyricData, reference: LyricData): LyricTimelineVerification? {
        val candidateCues = extractCues(candidate, inspectWordTiming = false)
        val referenceCues = extractCues(reference, inspectWordTiming = false)
        if (minOf(candidateCues.size, referenceCues.size) < MinRecordingCues) return null
        val stats = evaluateAlignment(candidateCues, referenceCues, assumedOffsetMs = 0L, windowMs = ZeroOffsetWindowMs)
            ?: return null
        if (!passesRecordingChecks(stats, candidateCues, referenceCues)) return null
        return stats.toVerification(lyricShiftMs = 0)
    }

    /**
     * Verifies a word-timed candidate against a native reference lyric.
     *
     * First attempts zero-offset alignment (which always wins if valid). If `allowConstantOffset`
     * is true and zero-offset fails solely due to a clean constant leading-silence difference
     * (e.g. album compilation vs single master), verifies an ultra-tight constant-offset lock
     * and returns the shift needed to align the candidate to the playing audio.
     */
    fun verifyWordCandidate(
        candidate: LyricData,
        reference: LyricData,
        allowConstantOffset: Boolean = true,
        requireQqWordSource: Boolean = false,
    ): LyricTimelineVerification? {
        if (requireQqWordSource && candidate.source != LyricSource.QQMusic) return null
        if (!candidate.isVerbatim) return null
        val candidateCues = extractCues(candidate, inspectWordTiming = true)
        val referenceCues = extractCues(reference, inspectWordTiming = false)
        val minRequired = if (minOf(candidateCues.size, referenceCues.size) >= 10) 6 else 4
        if (minOf(candidateCues.size, referenceCues.size) < minRequired) return null
        if (!hasSubstantialWordTimingCues(candidateCues)) return null

        val zeroStats = evaluateAlignment(candidateCues, referenceCues, assumedOffsetMs = 0L, windowMs = ZeroOffsetWindowMs)
        if (zeroStats != null && passesZeroOffsetWordChecks(zeroStats, candidateCues, referenceCues)) {
            return zeroStats.toVerification(lyricShiftMs = 0)
        }

        if (!allowConstantOffset) return null
        val estimatedOffset = estimateConstantOffset(candidateCues, referenceCues)
        if (estimatedOffset != null && abs(estimatedOffset) in 421L..MaxConstantOffsetMs) {
            val shiftedStats = evaluateAlignment(
                candidateCues,
                referenceCues,
                assumedOffsetMs = estimatedOffset,
                windowMs = ConstantOffsetLocalWindowMs,
            )
            if (shiftedStats != null && passesConstantOffsetLockChecks(shiftedStats, candidateCues, referenceCues)) {
                val shift = (-shiftedStats.medianSignedOffsetMs).coerceIn(-MaxConstantOffsetMs, MaxConstantOffsetMs).toInt()
                return shiftedStats.toVerification(lyricShiftMs = shift)
            }
        }
        // Fallback for heavily re-segmented lyrics (e.g. 4:1 phrase splits, Kanji-vs-Hiragana,
        // or rapid beat-by-beat LRC vs grouped QRC) using time-windowed stream alignment.
        return verifyWindowedStreamAlignment(candidateCues, referenceCues)
    }

    private fun passesRecordingChecks(
        stats: AlignmentStats,
        candidateCues: List<AlignmentCue>,
        referenceCues: List<AlignmentCue>,
    ): Boolean {
        val minCues = minOf(effectiveCueCount(candidateCues, stats, true), effectiveCueCount(referenceCues, stats, false))
        val requiredPairs = minOf(MinRecordingCues, maxOf(4, (minCues * 7) / 10))
        if (stats.blocks.size < requiredPairs) return false
        if (stats.distinctTexts < 3) return false
        if (stats.meanSimilarity < 0.80) return false
        if (maxOf(stats.charRecallPercent, stats.cueRecallPercent) < 50 ||
            minOf(stats.charRecallPercent, stats.cueRecallPercent) < 38
        ) return false
        val minSpan = minOf(MinRecordingSpanMs, (stats.referenceSpanMs * 2 / 3).coerceAtLeast(8_000))
        if (stats.matchedSpanMs < minSpan || stats.spanCoveragePercent < 60) return false
        if (stats.tightBlockCount < 3 || stats.tightBlockCount * 5L < stats.blocks.size * 2L) return false
        if (stats.medianAbsErrorMs > 650L) return false
        if (stats.offsetMadMs > 320L || stats.driftMs > 550L) return false
        return true
    }

    private fun passesZeroOffsetWordChecks(
        stats: AlignmentStats,
        candidateCues: List<AlignmentCue>,
        referenceCues: List<AlignmentCue>,
    ): Boolean {
        val candEffective = effectiveCueCount(candidateCues, stats, isCandidate = true)
        val refEffective = effectiveCueCount(referenceCues, stats, isCandidate = false)
        val minEffective = minOf(candEffective, refEffective)
        val requiredPairs = if (minEffective >= 12) 6 else maxOf(4, (minEffective * 7 + 9) / 10)
        val distinctCap = minOf(
            candidateCues.asSequence().flatMap { it.texts.keys.asSequence() }.distinct().count(),
            referenceCues.asSequence().flatMap { it.texts.keys.asSequence() }.distinct().count(),
        )
        val requiredDistinct = if (minEffective >= 12) minOf(6, maxOf(4, distinctCap * 2 / 3)) else minOf(4, maxOf(3, distinctCap * 2 / 3))

        if (stats.blocks.size < requiredPairs) return false
        if (stats.distinctTexts < requiredDistinct) return false
        if (stats.meanSimilarity < 0.82) return false
        if (maxOf(stats.charRecallPercent, stats.cueRecallPercent) < 58 ||
            minOf(stats.charRecallPercent, stats.cueRecallPercent) < 48
        ) return false
        val minSpan = minOf(MinWordFallbackSpanMs, (stats.referenceSpanMs * 2 / 3).coerceAtLeast(10_000))
        if (stats.matchedSpanMs < minSpan || stats.spanCoveragePercent < 70) return false
        if (stats.tightMatchPercent < 45) return false
        if (stats.medianAbsErrorMs > 420L) return false
        if (stats.offsetMadMs > 280L || stats.driftMs > 480L) return false
        if (stats.wordTimedMatchedCues * 10L < stats.matchedCandidateCues * 7L) return false
        return true
    }

    private fun passesConstantOffsetLockChecks(
        stats: AlignmentStats,
        candidateCues: List<AlignmentCue>,
        referenceCues: List<AlignmentCue>,
    ): Boolean {
        if (stats.blocks.size < 8 || stats.distinctTexts < 6) return false
        if (stats.meanSimilarity < 0.85) return false
        if (stats.charRecallPercent < 68 || stats.cueRecallPercent < 55) return false
        val minSpan = minOf(MinWordFallbackSpanMs, (stats.referenceSpanMs * 3 / 4).coerceAtLeast(15_000))
        if (stats.matchedSpanMs < minSpan || stats.spanCoveragePercent < 75) return false
        // Ultra-tight tempo lock around the constant offset proves identical studio recording.
        if (stats.offsetMadMs > 180L || stats.driftMs > 280L) return false
        val residualTight = stats.blocks.count { block ->
            val signed = block.candidateStartMs.toLong() - block.referenceStartMs.toLong()
            abs(signed - stats.medianSignedOffsetMs) <= 350L
        }
        if (residualTight * 4L < stats.blocks.size * 3L) return false
        if (stats.wordTimedMatchedCues * 4L < stats.matchedCandidateCues * 3L) return false
        return true
    }

    private fun AlignmentStats.toVerification(lyricShiftMs: Int): LyricTimelineVerification {
        val reportedMedian = if (lyricShiftMs == 0) medianAbsErrorMs else offsetMadMs
        val reportedTight = if (lyricShiftMs == 0) tightMatchPercent else {
            val residualTight = blocks.sumOf { block ->
                val residual = abs((block.candidateStartMs.toLong() + lyricShiftMs) - block.referenceStartMs.toLong())
                if (residual <= TightToleranceMs) block.candidateCount else 0
            }
            if (matchedCandidateCues == 0) 0 else ((residualTight * 100L) / matchedCandidateCues).toInt().coerceIn(0, 100)
        }
        return LyricTimelineVerification(
            fit = LyricTimelineFit(reportedTight, reportedMedian),
            charRecallPercent = charRecallPercent,
            cueRecallPercent = cueRecallPercent,
            spanCoveragePercent = spanCoveragePercent,
            medianSignedOffsetMs = medianSignedOffsetMs,
            offsetMadMs = offsetMadMs,
            driftMs = driftMs,
            lyricShiftMs = lyricShiftMs,
        )
    }

    /**
     * Finds the densest cluster of candidate-minus-reference timestamp deltas among matching lyric
     * cues within +/-4.5 seconds, then returns the median delta inside that cluster.
     */
    private fun estimateConstantOffset(
        candidateCues: List<AlignmentCue>,
        referenceCues: List<AlignmentCue>,
    ): Long? {
        val deltas = mutableListOf<Long>()
        val refByKey = mutableMapOf<String, MutableList<Int>>()
        referenceCues.forEachIndexed { idx, cue ->
            for (key in cue.texts.keys) {
                if (key.length >= 4) refByKey.getOrPut(key, ::mutableListOf).add(idx)
            }
        }
        for (cCue in candidateCues) {
            val matchedRefIndices = mutableSetOf<Int>()
            for (key in cCue.texts.keys) {
                val exact = refByKey[key]
                if (exact != null) {
                    for (rIdx in exact) {
                        val delta = cCue.start.toLong() - referenceCues[rIdx].start.toLong()
                        if (abs(delta) <= MaxConstantOffsetMs + 500L && matchedRefIndices.add(rIdx)) {
                            deltas.add(delta)
                        }
                    }
                }
            }
            if (matchedRefIndices.isEmpty()) {
                val cKey = cCue.singleText?.takeIf { it.length >= 7 } ?: continue
                var bestDelta: Long? = null
                var bestSim = 0.82
                for (rCue in referenceCues) {
                    val delta = cCue.start.toLong() - rCue.start.toLong()
                    if (abs(delta) > MaxConstantOffsetMs + 500L) continue
                    val rKey = rCue.singleText?.takeIf { it.length >= 7 } ?: continue
                    val sim = LyricTextNormalizer.textSimilarity(cKey, rKey)
                    if (sim > bestSim) {
                        bestSim = sim
                        bestDelta = delta
                    }
                }
                if (bestDelta != null) deltas.add(bestDelta)
            }
        }
        if (deltas.size < 6) return null
        deltas.sort()
        var bestLeft = 0
        var bestRight = 0
        var left = 0
        for (right in deltas.indices) {
            while (deltas[right] - deltas[left] > OffsetClusterHalfWidthMs * 2L) left++
            if (right - left > bestRight - bestLeft) {
                bestLeft = left
                bestRight = right
            }
        }
        val clusterSize = bestRight - bestLeft + 1
        if (clusterSize < 6) return null
        return medianLong(deltas.subList(bestLeft, bestRight + 1))
    }

    /**
     * Global monotonic DP alignment between candidate and reference cues supporting
     * 1:1, 2:1, 1:2, 3:1, 1:3, and 2:2 merges within `windowMs` of `assumedOffsetMs`.
     */
    private fun evaluateAlignment(
        rawCandidateCues: List<AlignmentCue>,
        rawReferenceCues: List<AlignmentCue>,
        assumedOffsetMs: Long,
        windowMs: Long,
    ): AlignmentStats? {
        val candidateCues = if (rawCandidateCues.size > MaxDpCues) rawCandidateCues.take(MaxDpCues) else rawCandidateCues
        val referenceCues = if (rawReferenceCues.size > MaxDpCues) rawReferenceCues.take(MaxDpCues) else rawReferenceCues
        val m = candidateCues.size
        val n = referenceCues.size
        if (m == 0 || n == 0) return null

        val cols = n + 1
        val dp = DoubleArray((m + 1) * cols)
        // Move encoding: 0 = skip candidate (i-1, j), 1 = skip ref (i, j-1), >= 16 = (a shl 4) or b
        val move = IntArray((m + 1) * cols)
        val matchedMeta = HashMap<Int, Pair<String, Double>>()

        // Precompute valid contiguous runs of length 2 and 3 for both cue sequences.
        val candRun2 = BooleanArray(m) { i -> i >= 1 && canMergeRun(candidateCues, i - 1, 2) }
        val candRun3 = BooleanArray(m) { i -> i >= 2 && canMergeRun(candidateCues, i - 2, 3) }
        val refRun2 = BooleanArray(n) { j -> j >= 1 && canMergeRun(referenceCues, j - 1, 2) }
        val refRun3 = BooleanArray(n) { j -> j >= 2 && canMergeRun(referenceCues, j - 2, 3) }

        // Track active reference window per candidate index to keep DP nearly O(m * K).
        var rWindowStart = 0
        for (i in 1..m) {
            val cStart = candidateCues[i - 1].start.toLong() - assumedOffsetMs
            while (rWindowStart < n && referenceCues[rWindowStart].start.toLong() < cStart - windowMs - 6_000L) {
                rWindowStart++
            }
            val rowOff = i * cols
            val prevRowOff = (i - 1) * cols
            for (j in 1..n) {
                var best = dp[prevRowOff + j]
                var bestMove = 0
                val left = dp[rowOff + j - 1]
                if (left > best) {
                    best = left
                    bestMove = 1
                }

                // Skip expensive match attempts when completely outside the time band.
                if (j - 1 >= rWindowStart) {
                    val rStart1 = referenceCues[j - 1].start.toLong()
                    if (rStart1 <= cStart + windowMs + 6_000L) {
                        var bestText: String? = null
                        var bestSim = 0.0

                        fun tryTransition(a: Int, b: Int) {
                            if (i < a || j < b) return
                            if (a == 2 && !candRun2[i - 1]) return
                            if (a == 3 && !candRun3[i - 1]) return
                            if (b == 2 && !refRun2[j - 1]) return
                            if (b == 3 && !refRun3[j - 1]) return
                            val isMerged = a > 1 || b > 1
                            val err = abs(
                                (candidateCues[i - a].start.toLong() - assumedOffsetMs) -
                                    referenceCues[j - b].start.toLong(),
                            )
                            val maxErr = if (isMerged) minOf(windowMs, MergedStartToleranceMs) else windowMs
                            if (err > maxErr) return

                            val match = scoreBlock(
                                candidateCues, i - a, a,
                                referenceCues, j - b, b,
                                isMerged,
                            ) ?: return
                            val (text, sim, minChars) = match
                            val timeFactor = 1.0 - 0.12 * (err.toDouble() / maxErr.coerceAtLeast(1L))
                            val mergeFactor = if (isMerged) 0.96 else 1.0
                            val exactBonus = if (sim >= 0.9999) 0.02 else 0.0
                            val stepScore = sim * minChars * timeFactor * mergeFactor + exactBonus
                            val total = dp[(i - a) * cols + (j - b)] + stepScore
                            if (total > best) {
                                best = total
                                bestMove = (a shl 4) or b
                                bestText = text
                                bestSim = sim
                            }
                        }

                        tryTransition(1, 1)
                        tryTransition(2, 1)
                        tryTransition(1, 2)
                        tryTransition(3, 1)
                        tryTransition(1, 3)
                        tryTransition(2, 2)

                        if (bestMove >= 16) {
                            bestText?.let { matchedMeta[rowOff + j] = it to bestSim }
                        }
                    }
                }
                dp[rowOff + j] = best
                move[rowOff + j] = bestMove
            }
        }

        val blocks = mutableListOf<AlignedBlock>()
        var ci = m
        var rj = n
        while (ci > 0 && rj > 0) {
            val mv = move[ci * cols + rj]
            when {
                mv == 0 -> ci--
                mv == 1 -> rj--
                mv >= 16 -> {
                    val a = mv ushr 4
                    val b = mv and 0xF
                    val (text, sim) = matchedMeta[ci * cols + rj] ?: ("" to 0.0)
                    var cChars = 0
                    var wordCount = 0
                    for (k in (ci - a) until ci) {
                        val cue = candidateCues[k]
                        cChars += if (a == 1 && text in cue.texts) text.length else cue.primaryLength
                        val isWord = if (a == 1) cue.texts[text] == true || cue.hasAnyWordTiming else cue.hasAnyWordTiming
                        if (isWord) wordCount++
                    }
                    var rChars = 0
                    for (k in (rj - b) until rj) {
                        val cue = referenceCues[k]
                        rChars += if (b == 1 && text in cue.texts) text.length else cue.primaryLength
                    }
                    blocks.add(
                        AlignedBlock(
                            candidateStartIdx = ci - a,
                            candidateCount = a,
                            referenceStartIdx = rj - b,
                            referenceCount = b,
                            candidateStartMs = candidateCues[ci - a].start,
                            referenceStartMs = referenceCues[rj - b].start,
                            text = text,
                            similarity = sim,
                            candidateChars = cChars,
                            referenceChars = rChars,
                            wordTimedCount = wordCount,
                        ),
                    )
                    ci -= a
                    rj -= b
                }
                else -> break
            }
        }
        if (blocks.isEmpty()) return null
        blocks.reverse()

        val skipCandHeader = hasIsolatedHeader(candidateCues) && blocks.first().candidateStartIdx > 0
        val skipRefHeader = hasIsolatedHeader(referenceCues) && blocks.first().referenceStartIdx > 0

        val totalCandCues = (m - if (skipCandHeader) 1 else 0).coerceAtLeast(1)
        val totalRefCues = (n - if (skipRefHeader) 1 else 0).coerceAtLeast(1)
        val totalCandChars = candidateCues.drop(if (skipCandHeader) 1 else 0).sumOf(AlignmentCue::primaryLength).coerceAtLeast(1)
        val totalRefChars = referenceCues.drop(if (skipRefHeader) 1 else 0).sumOf(AlignmentCue::primaryLength).coerceAtLeast(1)

        var matchedCandCues = 0
        var matchedRefCues = 0
        var matchedCandChars = 0
        var matchedRefChars = 0
        var tightCandCues = 0
        var tightRefCues = 0
        var tightBlocks = 0
        var wordTimedMatched = 0
        var weightedSimSum = 0.0
        var weightedCharSum = 0
        var hasJoined = false
        val distinctTexts = mutableSetOf<String>()
        val signedOffsets = ArrayList<Long>(blocks.size)
        val absErrors = ArrayList<Long>(blocks.size)

        for (block in blocks) {
            matchedCandCues += block.candidateCount
            matchedRefCues += block.referenceCount
            matchedCandChars += block.candidateChars
            matchedRefChars += block.referenceChars
            wordTimedMatched += block.wordTimedCount
            if (block.candidateCount > 1 || block.referenceCount > 1) hasJoined = true
            distinctTexts.add(block.text)
            val weight = minOf(block.candidateChars, block.referenceChars)
            weightedSimSum += block.similarity * weight
            weightedCharSum += weight
            val signed = block.candidateStartMs.toLong() - block.referenceStartMs.toLong()
            val absErr = abs(signed)
            signedOffsets.add(signed)
            absErrors.add(absErr)
            if (absErr <= TightToleranceMs) {
                tightBlocks++
                tightCandCues += block.candidateCount
                tightRefCues += block.referenceCount
            }
        }

        val firstBlock = blocks.first()
        val lastBlock = blocks.last()
        val lastCandIdx = lastBlock.candidateStartIdx + lastBlock.candidateCount - 1
        val lastRefIdx = lastBlock.referenceStartIdx + lastBlock.referenceCount - 1
        val matchedCandSpan = (candidateCues[lastCandIdx].start - candidateCues[firstBlock.candidateStartIdx].start).coerceAtLeast(0)
        val matchedRefSpan = (referenceCues[lastRefIdx].start - referenceCues[firstBlock.referenceStartIdx].start).coerceAtLeast(0)
        val totalCandSpan = effectiveSpan(candidateCues, skipCandHeader).coerceAtLeast(1)
        val totalRefSpan = effectiveSpan(referenceCues, skipRefHeader).coerceAtLeast(1)

        val charRecall = minOf(
            (matchedCandChars * 100L / totalCandChars).toInt(),
            (matchedRefChars * 100L / totalRefChars).toInt(),
        ).coerceIn(0, 100)
        val cueRecall = minOf(
            (matchedCandCues * 100L / totalCandCues).toInt(),
            (matchedRefCues * 100L / totalRefCues).toInt(),
        ).coerceIn(0, 100)
        val tightMatchPercent = minOf(
            (tightCandCues * 100L / totalCandCues).toInt(),
            (tightRefCues * 100L / totalRefCues).toInt(),
        ).coerceIn(0, 100)
        val spanCoverage = minOf(
            (matchedCandSpan * 100L / totalCandSpan).toInt(),
            (matchedRefSpan * 100L / totalRefSpan).toInt(),
        ).coerceIn(0, 100)

        val sortedAbs = absErrors.sorted()
        val medianAbs = medianLong(sortedAbs)
        val sortedSigned = signedOffsets.sorted()
        val medianSigned = medianLong(sortedSigned)
        val deviations = signedOffsets.map { abs(it - medianSigned) }.sorted()
        val mad = medianLong(deviations)
        val drift = if (signedOffsets.size >= 4) {
            val mid = signedOffsets.size / 2
            val firstHalf = medianLong(signedOffsets.subList(0, mid).sorted())
            val secondHalf = medianLong(signedOffsets.subList(mid, signedOffsets.size).sorted())
            abs(secondHalf - firstHalf)
        } else 0L

        return AlignmentStats(
            blocks = blocks,
            matchedCandidateCues = matchedCandCues,
            matchedReferenceCues = matchedRefCues,
            tightCandidateCues = tightCandCues,
            tightReferenceCues = tightRefCues,
            tightBlockCount = tightBlocks,
            charRecallPercent = charRecall,
            cueRecallPercent = cueRecall,
            tightMatchPercent = tightMatchPercent,
            spanCoveragePercent = spanCoverage,
            matchedSpanMs = minOf(matchedCandSpan, matchedRefSpan),
            referenceSpanMs = totalRefSpan,
            distinctTexts = distinctTexts.size,
            meanSimilarity = if (weightedCharSum > 0) weightedSimSum / weightedCharSum else 0.0,
            medianAbsErrorMs = medianAbs,
            medianSignedOffsetMs = medianSigned,
            offsetMadMs = mad,
            driftMs = drift,
            wordTimedMatchedCues = wordTimedMatched,
            hasJoinedBlocks = hasJoined,
        )
    }

    private fun canMergeRun(cues: List<AlignmentCue>, startIdx: Int, count: Int): Boolean {
        if (startIdx < 0 || startIdx + count > cues.size) return false
        val firstStart = cues[startIdx].start
        for (offset in 0 until count) {
            val cue = cues[startIdx + offset]
            if (cue.singleText == null) return false
            if (offset > 0) {
                val prev = cues[startIdx + offset - 1]
                val gap = cue.start - prev.end
                if (gap !in -300..1_200 || cue.start - firstStart > 6_000) return false
            }
        }
        return true
    }

    private data class BlockMatch(val text: String, val similarity: Double, val minChars: Int)

    private fun scoreBlock(
        candidateCues: List<AlignmentCue>,
        cStart: Int,
        cCount: Int,
        referenceCues: List<AlignmentCue>,
        rStart: Int,
        rCount: Int,
        isMerged: Boolean,
    ): BlockMatch? {
        if (!isMerged) {
            val cTexts = candidateCues[cStart].texts.keys
            val rTexts = referenceCues[rStart].texts.keys
            // Fast exact path
            for (ct in cTexts) {
                if (ct in rTexts) return BlockMatch(ct, 1.0, ct.length)
            }
            var best: BlockMatch? = null
            for (ct in cTexts) {
                for (rt in rTexts) {
                    val sim = acceptedSimilarity(ct, rt, isMerged = false) ?: continue
                    val minLen = minOf(ct.length, rt.length)
                    if (best == null || sim * minLen > best.similarity * best.minChars) {
                        best = BlockMatch(ct, sim, minLen)
                    }
                }
            }
            return best
        }

        val cJoined = buildString {
            for (k in cStart until cStart + cCount) append(candidateCues[k].singleText ?: return null)
        }
        val rJoined = buildString {
            for (k in rStart until rStart + rCount) append(referenceCues[k].singleText ?: return null)
        }
        val sim = acceptedSimilarity(cJoined, rJoined, isMerged = true) ?: return null
        return BlockMatch(cJoined, sim, minOf(cJoined.length, rJoined.length))
    }

    private fun acceptedSimilarity(first: String, second: String, isMerged: Boolean): Double? {
        if (first == second) return 1.0
        val minLen = minOf(first.length, second.length)
        val maxLen = maxOf(first.length, second.length)
        if (minLen < 5 || minLen * 3 < maxLen * 2) return null
        val sim = LyricTextNormalizer.textSimilarity(first, second)
        val threshold = when {
            isMerged -> 0.92
            minLen < 8 -> 0.82
            else -> 0.72
        }
        return sim.takeIf { it >= threshold }
    }

    private fun hasIsolatedHeader(cues: List<AlignmentCue>): Boolean =
        cues.size >= 2 && cues[0].start <= IsolatedHeaderStartMs &&
            cues[1].start - cues[0].start >= IsolatedHeaderGapMs

    private fun effectiveCueCount(cues: List<AlignmentCue>, stats: AlignmentStats, isCandidate: Boolean): Int {
        val skip = hasIsolatedHeader(cues) &&
            (if (isCandidate) stats.blocks.first().candidateStartIdx else stats.blocks.first().referenceStartIdx) > 0
        return (cues.size - if (skip) 1 else 0).coerceAtLeast(1)
    }

    private fun effectiveSpan(cues: List<AlignmentCue>, skipHeader: Boolean): Int {
        if (cues.size < 2) return 0
        val firstStart = if (skipHeader) cues[1].start else cues[0].start
        return (cues.last().start - firstStart).coerceAtLeast(0)
    }

    private fun medianLong(sorted: List<Long>): Long {
        if (sorted.isEmpty()) return 0L
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2L
    }

    /**
     * Symmetric coarse-line-anchored segment alignment for songs where two providers slice the
     * same lyrics very differently (e.g. 4 phrases on one LRC line vs 4 QRC lines, beat-split
     * vocals, or frequent Kanji/Hiragana transcription differences).
     *
     * Anchors each segment on the natural vocal interval `[start, end)` of whichever lyric sheet
     * has coarser segmentation (never chopping phrases across arbitrary clock boundaries), then
     * verifies full-song textual agreement, span coverage, and onset tempo lock (MAD + drift).
     */
    private fun verifyWindowedStreamAlignment(
        candidateCues: List<AlignmentCue>,
        referenceCues: List<AlignmentCue>,
    ): LyricTimelineVerification? {
        val cand = if (hasIsolatedHeader(candidateCues)) candidateCues.drop(1) else candidateCues
        val ref = if (hasIsolatedHeader(referenceCues)) referenceCues.drop(1) else referenceCues
        if (cand.size < 8 || ref.size < 8) return null

        val refSpan = (ref.last().start - ref.first().start).coerceAtLeast(0)
        val candSpan = (cand.last().start - cand.first().start).coerceAtLeast(0)
        if (refSpan < 25_000 || candSpan < 25_000) return null
        if (minOf(refSpan, candSpan) * 100L < maxOf(refSpan, candSpan) * 65L) return null

        val coarseIsRef = ref.size <= cand.size
        val coarse = if (coarseIsRef) ref else cand
        val fine = if (coarseIsRef) cand else ref

        // Natural interval [start, end) of each coarse cue.
        data class CoarseSegment(val startMs: Int, val endMs: Int, val text: String)
        val segments = coarse.mapIndexedNotNull { idx, cue ->
            val text = cue.texts.keys.maxByOrNull(String::length) ?: return@mapIndexedNotNull null
            if (text.length < 3) return@mapIndexedNotNull null
            val nextStart = coarse.getOrNull(idx + 1)?.start
            val naturalEnd = when {
                nextStart != null && nextStart > cue.start -> minOf(nextStart, maxOf(cue.end, cue.start + 16_000))
                cue.end > cue.start -> cue.end
                else -> cue.start + 6_000
            }
            CoarseSegment(cue.start, naturalEnd.coerceAtLeast(cue.start + 500), text)
        }
        if (segments.size < 6) return null

        // Collect all fine cues belonging to segment [seg.startMs, seg.endMs) under candidate-minus-ref offset `candMinusRef`.
        fun collectFineCues(seg: CoarseSegment, candMinusRef: Long): List<AlignmentCue> {
            val fineMinusCoarse = if (coarseIsRef) candMinusRef else -candMinusRef
            val lo = seg.startMs + fineMinusCoarse - 450L
            val hi = seg.endMs + fineMinusCoarse - 450L
            return fine.filter { cue -> cue.start in lo until hi }
        }

        fun evaluateOffset(candMinusRef: Long): Double {
            val fineMinusCoarse = if (coarseIsRef) candMinusRef else -candMinusRef
            var weightedSim = 0.0
            var totalChars = 0
            var fineCursor = 0
            val fineSize = fine.size
            for (seg in segments) {
                val lo = seg.startMs + fineMinusCoarse - 450L
                val hi = seg.endMs + fineMinusCoarse - 450L
                while (fineCursor < fineSize && fine[fineCursor].start < lo) fineCursor++
                var idx = fineCursor
                val fineText = StringBuilder()
                while (idx < fineSize && fine[idx].start < hi) {
                    fine[idx].texts.keys.maxByOrNull(String::length)?.let(fineText::append)
                    idx++
                }
                if (fineText.length < 3) continue
                val dice = LyricTextNormalizer.bigramDice(seg.text, fineText.toString())
                weightedSim += dice * seg.text.length
                totalChars += seg.text.length
            }
            return if (totalChars == 0) 0.0 else weightedSim / segments.sumOf { it.text.length }
        }

        // Coarse-to-fine search for global `candMinusRef` offset in [-3600ms, +3600ms].
        var bestOffset = 0L
        var bestScore = evaluateOffset(0L)
        var s = -3_600L
        while (s <= 3_600L) {
            val sc = evaluateOffset(s)
            if (sc > bestScore) {
                bestScore = sc
                bestOffset = s
            }
            s += 250L
        }
        if (bestScore < 0.35) return null
        var refinedOffset = bestOffset
        var refinedScore = bestScore
        var r = bestOffset - 250L
        while (r <= bestOffset + 250L) {
            val sc = evaluateOffset(r)
            if (sc > refinedScore) {
                refinedScore = sc
                refinedOffset = r
            }
            r += 50L
        }

        // Score each natural segment at `refinedOffset` and measure true onset deltas!
        data class SegMatch(val segStartMs: Int, val text: String, val sim: Double, val candMinusRefMs: Long)
        val matchedSegs = mutableListOf<SegMatch>()
        var matchedChars = 0
        val totalCoarseChars = segments.sumOf { it.text.length }.coerceAtLeast(1)
        val distinctTexts = mutableSetOf<String>()

        for (seg in segments) {
            val fineSlice = collectFineCues(seg, refinedOffset)
            if (fineSlice.isEmpty()) continue
            val fineText = fineSlice.mapNotNull { it.texts.keys.maxByOrNull(String::length) }.joinToString("")
            if (fineText.length < 3) continue
            val minLen = minOf(seg.text.length, fineText.length)
            val maxLen = maxOf(seg.text.length, fineText.length)
            if (minLen * 5 < maxLen * 2) continue
            val sim = LyricTextNormalizer.textSimilarity(seg.text, fineText)
            val threshold = if (minLen < 8) 0.62 else 0.50
            if (sim >= threshold) {
                val firstFineStart = fineSlice.first().start.toLong()
                val rawDelta = firstFineStart - seg.startMs.toLong()
                val signedCandMinusRef = if (coarseIsRef) rawDelta else -rawDelta
                matchedSegs.add(SegMatch(seg.startMs, seg.text, sim, signedCandMinusRef))
                matchedChars += seg.text.length
                distinctTexts.add(seg.text)
            }
        }

        val minRequired = if (segments.size >= 12) 7 else maxOf(5, (segments.size * 7) / 10)
        if (matchedSegs.size < minRequired || distinctTexts.size < 5) return null

        val charRecall = (matchedChars * 100L / totalCoarseChars).toInt().coerceIn(0, 100)
        val lineRecall = (matchedSegs.size * 100) / segments.size
        if (maxOf(charRecall, lineRecall) < 62 || minOf(charRecall, lineRecall) < 52) return null

        val meanSim = matchedSegs.sumOf { it.sim * it.text.length } / matchedChars.coerceAtLeast(1)
        if (meanSim < 0.64) return null

        val matchedSpan = matchedSegs.last().segStartMs - matchedSegs.first().segStartMs
        val totalSpan = (segments.last().startMs - segments.first().startMs).coerceAtLeast(1)
        val spanCoverage = (matchedSpan * 100L / totalSpan).toInt().coerceIn(0, 100)
        if (spanCoverage < 72) return null

        val signedOffsets = matchedSegs.map { it.candMinusRefMs }
        val medianSigned = medianLong(signedOffsets.sorted())
        val mad = medianLong(signedOffsets.map { abs(it - medianSigned) }.sorted())
        val mid = signedOffsets.size / 2
        val drift = abs(
            medianLong(signedOffsets.subList(mid, signedOffsets.size).sorted()) -
                medianLong(signedOffsets.subList(0, mid).sorted()),
        )
        if (mad > 320L || drift > 480L) return null

        val applyShift = if (abs(medianSigned) >= 500L) {
            if (mad > 280L || drift > 420L || maxOf(charRecall, lineRecall) < 68) return null
            (-medianSigned).coerceIn(-MaxConstantOffsetMs, MaxConstantOffsetMs).toInt()
        } else 0

        val tightPercent = ((matchedSegs.count { abs(it.candMinusRefMs + applyShift) <= TightToleranceMs } * 100) / segments.size)
            .coerceIn(0, 100)
        val effectiveErr = if (applyShift == 0) medianLong(signedOffsets.map(::abs).sorted()) else mad
        return LyricTimelineVerification(
            fit = LyricTimelineFit(tightPercent, effectiveErr),
            charRecallPercent = charRecall,
            cueRecallPercent = lineRecall,
            spanCoveragePercent = spanCoverage,
            medianSignedOffsetMs = medianSigned,
            offsetMadMs = mad,
            driftMs = drift,
            lyricShiftMs = applyShift,
        )
    }

    /**
     * Applies an automatic alignment shift (`lyricShiftMs`) by embedding/adjusting an `[offset:X]`
     * header tag on raw LRC/QRC text so it parses cleanly and survives Room caching.
     * Per LRC/QRC specification, positive `[offset:X]` shifts timestamps earlier (`time - X`),
     * so `headerOffset = existingHeaderOffset - lyricShiftMs`.
     */
    fun applyShiftToRawLyric(raw: String, lyricShiftMs: Int): String {
        if (lyricShiftMs == 0 || raw.isBlank()) return raw
        val existingOffset = extractLyricHeaderOffsetMs(raw)
        val newHeaderOffset = (existingOffset.toLong() - lyricShiftMs).coerceIn(-300_000L, 300_000L).toInt()
        val offsetLineRegex = Regex("""^\s*\[\s*offset\s*:\s*[+-]?\d+\s*]\s*$""", RegexOption.IGNORE_CASE)
        val filtered = raw.lineSequence().filterNot { offsetLineRegex.matches(it) }.joinToString("\n")
        return if (newHeaderOffset == 0) filtered else "[offset:$newHeaderOffset]\n$filtered"
    }
}
