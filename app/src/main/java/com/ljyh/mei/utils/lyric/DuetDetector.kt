package com.ljyh.mei.utils.lyric

import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import com.mocharealm.accompanist.lyrics.core.model.SyncedLyrics
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeAlignment
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DuetDetector @Inject constructor() {

    data class DuetSegment(
        val role: String,
        val startLine: Int,
        val endLine: Int
    )

    fun mergeWithDuet(
        netease: LyricSourceData.NetEase,
        qq: LyricSourceData.QQMusic
    ): LyricData? {
        val netVerbatim = netease.lyric.yrc?.lyric?.takeIf { it.isNotBlank() }
        val qqVerbatim = qq.lyric.lyric.takeIf { qq.lyric.qrcT != 0 && it.isNotBlank() }
        val netLine = netease.lyric.lrc?.lyric?.takeIf { it.isNotBlank() }
        val qqLine = qq.lrcContent?.takeIf { it.isNotBlank() }
            ?: qq.lyric.lyric.takeIf { it.isNotBlank() }

        val qqTranslation = qq.lyric.trans.takeIf { it.isNotBlank() }

        val winner = determineWinner(netVerbatim, qqVerbatim, netLine, qqLine) ?: return null

        val duet = if (netLine != null && isDuetLikely(netLine)) {
            detectDuetLocally(netLine)
        } else null

        return when (winner) {
            "netease" -> buildOutput(
                netVerbatim, netLine, duet, LyricSource.NetEaseCloudMusic,
                netease = netease.lyric,
            )
            "qq" -> buildOutput(
                qqVerbatim, qqLine, duet, LyricSource.QQMusic,
                translation = qqTranslation,
                duetLrc = netLine,
            )
            else -> null
        }
    }

    fun singleDuet(source: LyricSourceData.NetEase): LyricData? {
        val verbatim = source.lyric.yrc?.lyric?.takeIf { it.isNotBlank() }
        val line = source.lyric.lrc?.lyric?.takeIf { it.isNotBlank() } ?: return null
        val duet = if (isDuetLikely(line)) detectDuetLocally(line) else null
        return buildOutput(
            verbatim, line, duet, LyricSource.NetEaseCloudMusic,
            netease = source.lyric,
        )
    }

    fun isDuetLikely(lrc: String): Boolean {
        return hasStandaloneRoles(lrc) || hasRolePrefixes(lrc)
    }

    /** Retain an explicitly selected format and its phonetics while assigning singer roles. */
    internal fun alignExisting(data: LyricData, lrc: String): LyricData {
        if (data.source == LyricSource.AM || !isDuetLikely(lrc)) return data
        val roles = detectDuetLocally(lrc) ?: return data
        return data.copy(lyricLine = applyDuetAlignment(data.lyricLine, roles, lrc))
    }

    private fun detectDuetLocally(lrc: String): List<DuetSegment>? {
        if (hasStandaloneRoles(lrc)) {
            detectStandaloneSegments(lrc)?.let { return it }
        }
        if (hasRolePrefixes(lrc)) {
            detectPrefixSegments(lrc)?.let { return it }
        }
        return null
    }

    private fun buildOutput(
        verbatim: String?,
        line: String?,
        duet: List<DuetSegment>?,
        source: LyricSource,
        translation: String? = null,
        duetLrc: String? = line,
        netease: Lyric? = null,
    ): LyricData? {
        if (verbatim != null) {
            val parsed = netease?.parseNetEaseYrc(verbatim) ?: QRCParser.parse(verbatim, translation)
            val lyrics = if (duet != null) applyDuetAlignment(parsed, duet, duetLrc) else parsed
            if (lyrics.lines.isNotEmpty()) {
                return LyricData(
                    isVerbatim = true, isPureMusic = false,
                    source = source,
                    lyricLine = lyrics
                )
            }
        }
        if (line != null) {
            val parsed = netease?.parseNetEaseLrc(line) ?: LRCParser.parse(line, translation)
            val lyrics = if (duet != null) applyDuetAlignment(parsed, duet, duetLrc) else parsed
            if (lyrics.lines.isNotEmpty()) {
                return LyricData(
                    isVerbatim = false, isPureMusic = false,
                    source = source,
                    lyricLine = lyrics
                )
            }
        }
        return null
    }

    private fun determineWinner(
        netVerbatim: String?, qqVerbatim: String?,
        netLine: String?, qqLine: String?
    ): String? {
        val hasNetVerb = netVerbatim != null
        val hasQqVerb = qqVerbatim != null
        if (hasNetVerb || hasQqVerb) return if (hasNetVerb) "netease" else "qq"
        val hasNetLine = netLine != null
        val hasQqLine = qqLine != null
        if (hasNetLine || hasQqLine) return if (hasNetLine) "netease" else "qq"
        return null
    }

    private fun hasStandaloneRoles(lrc: String): Boolean {
        val lines = lrc.lines()
        return lines.indices.asSequence().mapNotNull { standaloneRole(lines, it) }.distinct().take(2).count() == 2
    }

    private fun hasRolePrefixes(lrc: String): Boolean {
        val roles = mutableSetOf<String>()
        for (line in lrc.lines()) {
            prefixRole(line)?.let(roles::add)
        }
        return roles.size >= 2
    }

    private fun prefixRole(line: String): String? {
        val match = ROLE_PREFIX_REGEX.find(line.trim()) ?: return null
        return singerRole(match.groupValues[1].ifBlank { match.groupValues[2] })
    }

    private fun standaloneRole(lines: List<String>, index: Int): String? {
        val match = STANDALONE_ROLE_REGEX.find(lines[index].trim()) ?: return null
        val role = singerRole(match.groupValues[2]) ?: return null
        val marker = match.groupValues[1].parseAsTime()
        val next = lines.getOrNull(index + 1)?.let { extractTimestampMs(it) } ?: return null
        return role.takeIf { role.length <= 15 && next - marker in 1L..1_000L }
    }

    private fun singerRole(label: String): String? {
        val role = label.trim().lowercase()
        if (role.isEmpty()) return null
        val labels = role.split(CREDIT_SEPARATOR_REGEX).filter { it.isNotEmpty() }
        // Song credits use the same punctuation as singer labels, but never define a voice.
        if (labels.isNotEmpty() && labels.all { it.replace(" ", "") in CREDIT_LABELS }) return null
        return role
    }

    private fun detectStandaloneSegments(lrc: String): List<DuetSegment>? {
        val lines = lrc.lines()
        val segments = mutableListOf<DuetSegment>()
        var currentRole: String? = null
        var currentStart = -1

        for (i in lines.indices) {
            val role = standaloneRole(lines, i) ?: continue
            if (currentRole != null && currentStart >= 0) {
                segments.add(DuetSegment(currentRole, currentStart, i))
            }
            currentRole = role
            currentStart = i + 1
        }
        if (currentRole != null && currentStart >= 0) {
            segments.add(DuetSegment(currentRole, currentStart, lines.size))
        }
        return if (segments.size >= 2) segments else null
    }

    private fun detectPrefixSegments(lrc: String): List<DuetSegment>? {
        val segments = mutableListOf<DuetSegment>()
        var currentRole: String? = null
        var currentStart = -1

        for ((i, line) in lrc.lines().withIndex()) {
            val role = prefixRole(line)
            if (role != null) {
                if (currentRole != null && currentRole != role.lowercase() && currentStart >= 0) {
                    segments.add(DuetSegment(currentRole, currentStart, i))
                }
                if (currentRole == null || currentRole != role.lowercase()) {
                    currentStart = i
                }
                currentRole = role.lowercase()
            }
        }
        if (currentRole != null && currentStart >= 0) {
            segments.add(DuetSegment(currentRole, currentStart, lrc.lines().size))
        }
        return if (segments.size >= 2) segments else null
    }

    private fun applyDuetAlignment(
        lyrics: SyncedLyrics,
        duet: List<DuetSegment>?,
        lrcForTimestamps: String? = null
    ): SyncedLyrics {
        if (duet.isNullOrEmpty()) return lyrics
        val roleAlign = mutableMapOf<String, KaraokeAlignment>()
        var lastAlign = KaraokeAlignment.End

        val cleared = lyrics.lines.map { line ->
            if (line is KaraokeLine.MainKaraokeLine) line.copy(alignment = KaraokeAlignment.Unspecified) else line
        }

        val timeRanges = lrcForTimestamps?.let { lrc ->
            val lrcLines = lrc.lines()
            val offset = extractLyricHeaderOffsetMs(lrcLines)
            duet.mapIndexedNotNull { i, seg ->
                val startTs = extractTimestampMs(lrcLines.getOrNull(seg.startLine) ?: "", offset)
                    ?: return@mapIndexedNotNull null
                val endTs = duet.getOrNull(i + 1)?.let { next ->
                    extractTimestampMs(lrcLines.getOrNull(next.startLine) ?: "", offset)
                } ?: Long.MAX_VALUE
                // The final singer remains active to the end; the next singer owns the boundary.
                seg to (startTs until endTs)
            }
        }

        val roleMarkerRegex = Regex("""^[A-Za-z0-9]+[:：]\s*$""")
        val newLines = cleared.mapIndexed { idx, line ->
            val fallbackSeg = duet.firstOrNull { idx in it.startLine until it.endLine }
            val seg = if (timeRanges != null) {
                val start = (line as? KaraokeLine)?.start?.toLong() ?: return@mapIndexed line
                timeRanges.firstOrNull { (_, range) -> start in range }?.first
                    ?: return@mapIndexed line
            } else {
                fallbackSeg ?: return@mapIndexed line
            }
            if (line !is KaraokeLine.MainKaraokeLine) return@mapIndexed line
            val name = seg.role.lowercase()
            val align = roleAlign.getOrPut(name) {
                lastAlign = if (lastAlign == KaraokeAlignment.Start) KaraokeAlignment.End else KaraokeAlignment.Start
                lastAlign
            }
            line.copy(alignment = align)
        }

        val filtered = newLines.filter { line ->
            if (line is KaraokeLine.MainKaraokeLine) {
                val text = line.syllables.joinToString("") { it.content }.trim()
                !roleMarkerRegex.matches(text)
            } else true
        }

        return SyncedLyrics(lines = filtered)
    }

    private fun extractTimestampMs(line: String, offset: Int = 0): Long? =
        TIMESTAMP_REGEX.find(line.trim())?.groupValues?.get(1)?.let {
            shiftHeaderTimestamp(it.parseAsTime(), offset).toLong()
        }

    companion object {
        private const val TAG = "DuetDetector"
        private const val ROLE_TIMESTAMP = """\d{1,2}:\d{1,2}(?:[.:]\d{1,3})?"""
        private val TIMESTAMP_REGEX = Regex("""^\[($ROLE_TIMESTAMP)]""")
        private val STANDALONE_ROLE_REGEX = Regex("""^\[($ROLE_TIMESTAMP)]\s*([A-Za-z0-9]+)[:：]\s*$""")
        private val ROLE_PREFIX_REGEX =
            Regex("""^\[$ROLE_TIMESTAMP]\s*(?:【([^】]+)】|(\S{1,8})[：:])\s*""")
        private val CREDIT_SEPARATOR_REGEX = Regex("""[/／&＆+、]""")
        private val CREDIT_LABELS = setOf(
            "词", "曲", "词曲", "作词", "填词", "作曲", "编曲", "演唱", "原唱", "翻唱",
            "制作", "制作人", "监制", "录音", "录制", "混音", "母带", "和声", "和声编写",
            "吉他", "贝斯", "钢琴", "鼓", "弦乐", "绘图", "题字", "出品", "发行", "版权",
            "lyric", "lyrics", "lyricist", "words", "writtenby", "songwriter",
            "music", "composer", "composition", "arrange", "arranger", "arrangement", "arrangedby",
            "album", "original",
            "vocal", "vocals", "singer", "sungby", "producer", "producedby",
            "recording", "recordedby", "mix", "mixing", "mixedby", "mastering", "masteredby"
        )
    }
}
