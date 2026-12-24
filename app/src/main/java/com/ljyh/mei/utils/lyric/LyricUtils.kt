package com.ljyh.mei.utils.lyric

import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.wordTimedTranslation
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import com.ljyh.mei.ui.model.LyricVariant
import com.mocharealm.accompanist.lyrics.core.model.SyncedLyrics
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.synced.SyncedLine

fun createDefaultLyricData(
    message: String,
    isPureMusic: Boolean = false,
    source: LyricSource = LyricSource.Empty
): LyricData {
    return LyricData(
        isVerbatim = false,
        isPureMusic = isPureMusic,
        source = source,
        lyricLine = LRCParser.parse("[00:00.00]${message}", null)
    )
}

/** Keep a usable snapshot while parallel sources are still resolving. */
internal fun selectLyricUpdate(
    current: LyricData,
    candidate: LyricData,
    sourcesFinished: Boolean,
    alignmentFinished: Boolean,
    durationMs: Long = 0,
    nativeSource: LyricSource? = null,
    priorityOrder: List<LyricVariant>? = null,
): LyricData {
    if (candidate == current) return current
    val currentQuality = current.lyricQuality(durationMs, nativeSource)
    val candidateQuality = candidate.lyricQuality(durationMs, nativeSource)
    if (candidateQuality == null) {
        if (currentQuality != null || !sourcesFinished) return current
        return if (candidate.source == LyricSource.Empty && candidate.lyricLine.lines.isNotEmpty()) candidate
        else createDefaultLyricData("没有歌词", isPureMusic = candidate.isPureMusic)
    }
    if (currentQuality != null) {
        val comparison = compareLyricChoices(candidate, candidateQuality, current, currentQuality, priorityOrder)
        if (comparison < 0) return current
        if (comparison == 0 && !alignmentFinished) return current
    }
    return candidate
}

/** Keep the requested recording and format even when their quality differs from the automatic choice. */
internal fun selectPreferredLyricUpdate(
    current: LyricData,
    candidate: LyricData,
    preferredSource: LyricSource?,
    sourcesFinished: Boolean,
    alignmentFinished: Boolean,
    preferredVariant: LyricVariant? = null,
    durationMs: Long = 0,
    nativeSource: LyricSource? = null,
    priorityOrder: List<LyricVariant>? = null,
): LyricData {
    val previous = current.takeIf {
        it.source == LyricSource.Loading || it.source == LyricSource.Empty ||
            it.matchesLyricPreference(preferredSource, preferredVariant)
    } ?: createDefaultLyricData("歌词加载中", source = LyricSource.Loading)
    val matching = candidate.takeIf {
        it.source == LyricSource.Loading || it.source == LyricSource.Empty ||
            it.matchesLyricPreference(preferredSource, preferredVariant)
    } ?: createDefaultLyricData("没有歌词", isPureMusic = candidate.isPureMusic)
    if (matching == previous) return previous
    if (preferredVariant != null && alignmentFinished && lyricVariantOf(matching) == preferredVariant &&
        matching.lyricQuality(0, nativeSource) != null
    ) {
        return matching
    }
    return selectLyricUpdate(
        previous, matching, sourcesFinished, alignmentFinished,
        durationMs = if (preferredVariant == null) durationMs else 0,
        nativeSource = nativeSource,
        priorityOrder = priorityOrder,
    )
}

internal fun MediaMetadata.nativeLyricSource(): LyricSource? = when (trackRef.providerId) {
    ProviderIds.NETEASE -> LyricSource.NetEaseCloudMusic
    "qqmusic" -> LyricSource.QQMusic
    ProviderIds.LOCAL -> null
    else -> LyricSource.Provider
}

internal fun Lyric.parseNetEaseLrc(lrc: String): SyncedLyrics =
    cloudLineLyrics ?: LRCParser.parse(lrc, tlyric?.lyric)

internal fun Lyric.parseNetEaseYrc(yrc: String): SyncedLyrics {
    val lyrics = YRCParser.parse(yrc, wordTimedTranslation)
    val cloud = cloudLineLyrics ?: return lyrics
    val translatedLines = cloud.lines.filterIsInstance<SyncedLine>()
        .filter { it.translation != null }.associateBy { it.start }
    return lyrics.copy(lines = lyrics.lines.map { line ->
        val translated = translatedLines[line.start]
        if (translated != null && line is KaraokeLine.MainKaraokeLine && line.duration > 1 &&
            line.syllables.joinToString("") { it.content }.trim() == translated.content
        ) {
            line.copy(translation = translated.translation)
        } else line
    })
}

fun mergeLyrics(
    sources: List<LyricSourceData>,
    isPureMusic: Boolean = false,
    durationMs: Long = 0,
    nativeSource: LyricSource? = null,
    priorityOrder: List<LyricVariant>? = null,
): LyricData = selectAutomaticLyric(buildLyricVariants(sources, isPureMusic), durationMs, nativeSource, priorityOrder)
    ?: createDefaultLyricData(
        if (isPureMusic) "纯音乐，请欣赏" else "没有歌词",
        isPureMusic = isPureMusic,
    )


fun String.parseAsTime(): Int {
    // A one-, two-, or three-digit fraction represents tenths, hundredths, or milliseconds.
    fun fractionMillis(part: String): Int = part.padEnd(3, '0').take(3).toIntOrNull() ?: 0

    fun parseSecondsAndMillis(part: String): Int {
        val timeParts = part.split('.', limit = 2)
        val secondsMs = timeParts[0].toIntOrNull()?.times(1_000) ?: 0
        return secondsMs + fractionMillis(timeParts.getOrElse(1) { "" })
    }

    return try {
        val parts = this.split(":")
        when (parts.size) {
            3 -> {
                if (parts[2].contains('.')) {
                    // Format: HH:MM:SS.ms (TTML)
                    val hours = parts[0].toIntOrNull()?.times(3600 * 1000) ?: 0
                    val minutes = parts[1].toIntOrNull()?.times(60 * 1000) ?: 0
                    val secondsAndMillis = parseSecondsAndMillis(parts[2])
                    hours + minutes + secondsAndMillis
                } else {
                    // Format: MM:SS:ff or MM:SS:fff (LRC with a colon-delimited fraction)
                    val minutes = parts[0].toIntOrNull()?.times(60 * 1000) ?: 0
                    val seconds = parts[1].toIntOrNull()?.times(1000) ?: 0
                    minutes + seconds + fractionMillis(parts[2])
                }
            }

            2 -> { // Format: MM:SS.ms
                val minutes = parts[0].toIntOrNull()?.times(60 * 1000) ?: 0
                val secondsAndMillis = parseSecondsAndMillis(parts[1])
                minutes + secondsAndMillis
            }

            1 -> { // Format: SS.ms
                parseSecondsAndMillis(parts[0])
            }

            else -> 0
        }
    } catch (_: Exception) {
        0
    }
}
