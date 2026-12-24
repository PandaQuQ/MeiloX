package com.ljyh.mei.utils.lyric

import com.mocharealm.accompanist.lyrics.core.model.SyncedLyrics
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.synced.UncheckedSyncedLine
import com.mocharealm.accompanist.lyrics.core.parser.ILyricsParser
import com.mocharealm.accompanist.lyrics.core.utils.LrcMetadataHelper

object LRCParser : ILyricsParser {
    private val timeStampRegex = Regex("\\[(\\d{1,2}:\\d{1,2}[.:]\\d{2,3})]")


    /**
     * 【推荐使用】解析 LRC 主歌词并合并一个可选的、独立的 LRC 翻译文件。
     *
     * @param mainLrc LRC 格式的主歌词文本。
     * @param translationLrc 可选的、LRC 格式的翻译文本。
     * @return 包含合并后歌词的 SyncedLyrics 对象。
     */
    fun parse(mainLrc: String, translationLrc: String?): SyncedLyrics {
        val rawLines = mainLrc.lines()
        val mainOffsetMs = extractLyricHeaderOffsetMs(rawLines)
        val lyricsLines = LrcMetadataHelper.removeAttributes(rawLines)

        val data = lyricsLines
            .flatMap { line -> parseLine(line, mainOffsetMs) }
            .sortedBy { it.start }

        val finalLines = TranslationHelper.mergeLRC(data, translationLrc)
            .rearrangeTime()
            .map { it.toSyncedLine() }
            .filter { it.content.isNotBlank() }

        return SyncedLyrics(lines = finalLines)
    }

    internal fun parseCloudWithWordTiming(mainLrc: String, wordLyrics: SyncedLyrics): SyncedLyrics? {
        val rawLines = mainLrc.lines()
        val offset = extractLyricHeaderOffsetMs(rawLines)
        val linesByStart = LrcMetadataHelper.removeAttributes(rawLines)
            .flatMap { parseLine(it) }
            .groupBy { it.start }
        // YRC credits are synthetic one-millisecond rows.
        val wordsByStart = wordLyrics.lines.filterIsInstance<KaraokeLine.MainKaraokeLine>()
            .filter { it.duration > 1 }
            .groupBy { it.start }
        val adjustedStartCounts = linesByStart.keys
            .groupingBy { shiftHeaderTimestamp(it, offset) }.eachCount()

        var foundPair = false
        val merged = linesByStart.entries.sortedBy { it.key }.flatMap { (rawStart, lines) ->
            val start = shiftHeaderTimestamp(rawStart, offset)
            val words = wordsByStart[start]?.singleOrNull()
            val mainText = words?.syllables?.joinToString("") { it.content }?.trim()
            val main = lines.singleOrNull { it.content == mainText }
            // The word-timed track is the independent evidence for which text is sung.
            if (main != null && adjustedStartCounts[start] == 1 && lines.size == 2 &&
                lines.all { it.content.isNotBlank() && !it.content.startsWith("//") }
            ) {
                foundPair = true
                val translation = lines.first { it !== main }
                listOf(main.copy(start = start, translation = translation.content))
            } else {
                lines.map { it.copy(start = start) }
            }
        }
        return if (foundPair) {
            SyncedLyrics(lines = merged.rearrangeTime().map { it.toSyncedLine() }.filter { it.content.isNotBlank() })
        } else {
            null
        }
    }

    override fun canParse(content: String): Boolean {
        return true;
    }

    /**
     * 【接口实现】解析一个字符串列表。
     * 这个实现保留了原始功能：处理元数据和在同一文件中交错的翻译行。
     */
    override fun parse(lines: List<String>): SyncedLyrics {
        val mainOffsetMs = extractLyricHeaderOffsetMs(lines)
        val lyricsLines = LrcMetadataHelper.removeAttributes(lines)
        val data = lyricsLines
            .flatMap { line -> parseLine(line, mainOffsetMs) }
            .combineRawWithTranslation()
            .rearrangeTime()
            .map { it.toSyncedLine() }
            .filter { it.content.isNotBlank() }
            .sortedBy { it.start }
        return SyncedLyrics(lines = data)
    }


    private fun parseLine(content: String, headerOffsetMs: Int = 0): List<UncheckedSyncedLine> {
        val line = content.trim()

        // 查找所有时间戳
        val timeStamps = timeStampRegex.findAll(line).toList()
        if (timeStamps.isEmpty()) {
            return emptyList()
        }

        // 提取歌词文本
        val lastTimeStampEnd = timeStamps.last().range.last + 1
        val lyricText = if (lastTimeStampEnd < line.length) {
            line.substring(lastTimeStampEnd).trim()
        } else {
            ""
        }

        return timeStamps.map { match ->
            val time = match.groups[1]?.value ?: ""
            UncheckedSyncedLine(
                start = shiftHeaderTimestamp(time.parseAsTime(), headerOffsetMs),
                end = 0,
                content = lyricText,
                translation = null
            )
        }
    }
    /**
     * 原始方法：用于处理在同一文件中、时间戳完全相同的交错翻译。
     */
    private fun List<UncheckedSyncedLine>.combineRawWithTranslation(): List<UncheckedSyncedLine> {
        val sortedList = this.sortedBy { it.start } // Ensure sorting before combining
        val list = mutableListOf<UncheckedSyncedLine>()
        var i = 0
        while (i < sortedList.size) {
            val line = sortedList[i]
            val nextLine = sortedList.getOrNull(i + 1)
            if (nextLine != null && line.start == nextLine.start) {
                list.add(line.copy(translation = nextLine.content))
                i += 2
            } else {
                list.add(line)
                i++
            }
        }
        return list
    }

    private fun List<UncheckedSyncedLine>.rearrangeTime(): List<UncheckedSyncedLine> =
        this.mapIndexed { index, line ->
            val end = this.getOrNull(index + 1)?.start ?: (line.start + 5000) // Or a default duration
            line.copy(end = end)
        }
}
