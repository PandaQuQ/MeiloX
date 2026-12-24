package com.ljyh.mei.utils.lyric

import com.mocharealm.accompanist.lyrics.core.model.ISyncedLine
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.karaoke.copy
import com.mocharealm.accompanist.lyrics.core.model.synced.UncheckedSyncedLine
import java.util.PriorityQueue
import java.util.TreeMap
import kotlin.math.abs

internal object TranslationHelper {

    private data class TranslationLine(val time: Int, val text: String)
    private data class ApproximateMatch(val index: Int, val distance: Long)

    private const val MaxTranslationDelayMs = 3_000
    private val lrcTimestampRegex = Regex("""\G\s*\[(\d{1,2}:\d{1,2}[.:]\d{2,3})]""")
    private val creditKeywords = listOf(
        "著作权", "QQ音乐", "腾讯音乐", "未经许可", "不得转载",
        "Provided by", "字幕", "制作", "出品", "TME",
    )

    private fun parseTranslation(translationLrc: String, filterCredits: Boolean = true): List<TranslationLine> {
        val headerOffsetMs = extractLyricHeaderOffsetMs(translationLrc)
        return buildList {
            for (row in translationLrc.lineSequence()) {
                val timestamps = lrcTimestampRegex.findAll(row).toList()
                val lastTag = timestamps.lastOrNull() ?: continue
                val text = row.substring(lastTag.range.last + 1).trim()
                if (text.isEmpty() || text.startsWith("//") ||
                    filterCredits && creditKeywords.any { text.contains(it, ignoreCase = true) }
                ) continue
                for (timestamp in timestamps) {
                    val time = timestamp.groupValues[1].parseAsTime()
                    add(TranslationLine(shiftHeaderTimestamp(time, headerOffsetMs), text))
                }
            }
        }
    }

    fun merge(karaokeLines: List<KaraokeLine>, translationLrc: String?): List<ISyncedLine> {
        if (translationLrc.isNullOrBlank()) return karaokeLines
        return attachTranslations(
            karaokeLines,
            parseTranslation(translationLrc),
            text = { line ->
                // NetEase YRC represents credits as synthetic one-millisecond karaoke rows.
                line.syllables.joinToString("") { it.content }.takeIf { line.duration > 1 && it.isNotBlank() }
            },
            attach = { line, translation -> line.copy(translation = translation) },
        )
    }

    fun mergeLRC(lrcLines: List<UncheckedSyncedLine>, translationLrc: String?): List<UncheckedSyncedLine> {
        if (translationLrc.isNullOrBlank()) return lrcLines
        return attachTranslations(
            lrcLines,
            parseTranslation(translationLrc, filterCredits = false),
            text = { line -> line.content.takeIf(String::isNotBlank) },
            attach = { line, translation -> line.copy(translation = translation) },
        )
    }

    private fun <T : ISyncedLine> attachTranslations(
        lines: List<T>,
        translations: List<TranslationLine>,
        text: (T) -> String?,
        attach: (T, String) -> T,
    ): List<T> {
        if (translations.isEmpty()) return lines
        val contentLengths = IntArray(lines.size) { text(lines[it])?.length ?: 0 }
        val available = TreeMap<Int, ArrayDeque<Int>>()
        lines.indices.filter { contentLengths[it] > 0 }.sortedByDescending { contentLengths[it] }
            .forEach { index -> available.getOrPut(lines[index].start, ::ArrayDeque).addLast(index) }
        val result = lines.toMutableList()

        fun applyAt(at: Int, translation: String) {
            val rows = available.getValue(at)
            val index = rows.removeFirst()
            if (rows.isEmpty()) available.remove(at)
            result[index] = attach(result[index], translation)
        }

        val unmatched = mutableListOf<TranslationLine>()
        for (translation in translations) {
            if (translation.time in available) applyAt(translation.time, translation.text)
            else unmatched.add(translation)
        }
        fun closest(time: Int): Int? {
            val before = available.floorKey(time) ?: return available.ceilingKey(time)
            val after = available.ceilingKey(time) ?: return before
            val earlierDistance = time.toLong() - before
            val laterDistance = after.toLong() - time
            return when {
                earlierDistance < laterDistance -> before
                earlierDistance > laterDistance -> after
                contentLengths[available.getValue(after).first()] > contentLengths[available.getValue(before).first()] -> after
                else -> before
            }
        }

        // A closest row may have been consumed. Requeue at its new distance so a looser
        // fallback cannot displace a closer pending translation for that row.
        val pending = PriorityQueue(compareBy(ApproximateMatch::distance, ApproximateMatch::index))
        unmatched.forEachIndexed { index, translation ->
            val at = closest(translation.time) ?: return@forEachIndexed
            val distance = abs(at.toLong() - translation.time)
            if (distance <= MaxTranslationDelayMs) pending.add(ApproximateMatch(index, distance))
        }
        while (pending.isNotEmpty()) {
            val match = pending.remove()
            val translation = unmatched[match.index]
            val at = closest(translation.time) ?: break
            val distance = abs(at.toLong() - translation.time)
            if (distance > MaxTranslationDelayMs) continue
            if (distance > match.distance) pending.add(match.copy(distance = distance))
            else applyAt(at, translation.text)
        }
        return result
    }
}
