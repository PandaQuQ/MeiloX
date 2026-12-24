package com.ljyh.mei.utils.lyric

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.qq.u.GetLyricData
import com.ljyh.mei.data.model.qq.u.GetSearchData
import com.ljyh.mei.data.model.qq.u.LyricResult
import com.ljyh.mei.data.model.qq.u.SearchResult
import com.ljyh.mei.data.model.qq.u.SearchResult.Request.Data.Body.ItemSong
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.data.network.QQMusicUApiService
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.source.lyrics.QQLyricsExtension
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.mocharealm.accompanist.lyrics.core.model.SyncedLyrics
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeAlignment
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeSyllable
import com.mocharealm.accompanist.lyrics.core.model.synced.SyncedLine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LyricOptimalSelectionTest {

    @Test
    fun textNormalizerFoldsCjkVariantsIterationMarksKanaAndHtmlTags() {
        assertEquals(
            LyricTextNormalizer.normalizeCatalog("水樹奈々"),
            LyricTextNormalizer.normalizeCatalog("水树奈奈"),
        )
        assertEquals(
            LyricTextNormalizer.normalizeCatalog("失楽園"),
            LyricTextNormalizer.normalizeCatalog("失乐园"),
        )
        assertEquals(
            LyricTextNormalizer.normalizeCatalog("<em>當山みれい</em>"),
            LyricTextNormalizer.normalizeCatalog("当山みれい"),
        )
        assertEquals(
            LyricTextNormalizer.lyricAlignmentKey("過去(かこ)は離(はな)れて行(ゆ)き"),
            LyricTextNormalizer.lyricAlignmentKey("过去は离れて行き"),
        )
        assertEquals(
            LyricTextNormalizer.lyricAlignmentKey("明日[あした]と夢《ゆめ》"),
            LyricTextNormalizer.lyricAlignmentKey("明日と梦"),
        )
        assertEquals(
            LyricTextNormalizer.lyricAlignmentKey("アイノカタチ"),
            LyricTextNormalizer.lyricAlignmentKey("あいのかたち"),
        )
        assertFalse(LyricTextNormalizer.isSungLyricText("Vocal：あき"))
        assertFalse(LyricTextNormalizer.isSungLyricText("Arrangement：LAN.na"))
        assertFalse(LyricTextNormalizer.isSungLyricText("原曲：デザイアドライブ"))
        assertTrue(LyricTextNormalizer.isSungLyricText("明日への約束"))
    }

    @Test
    fun alignerVerifiesCjkAndKanaVariantsAndCompensatesConstantLeadingSilenceOffset() {
        val baseCues = listOf(
            15_000 to "蒼い空の下で約束した夢",
            24_000 to "失楽園の扉を開けて",
            33_000 to "涙を拭いて歩き出そう",
            42_000 to "遠い記憶が響き渡る",
            51_000 to "輝く星に願いを込めて",
            60_000 to "終わらない夜の向こう側",
            69_000 to "偽りの私を脱ぎ捨てて",
            78_000 to "真実の声を探し続ける",
            87_000 to "桜の花びらが舞い落ちる",
            96_000 to "永遠の愛を歌い続けよう",
        )
        val reference = lineLyric(baseCues, LyricSource.NetEaseCloudMusic)

        // Traditional/Shinjitai -> Simplified + constant +1250ms leading-silence difference (single vs album master).
        val shiftedSimplified = baseCues.map { (t, text) ->
            val variant = text
                .replace("蒼", "苍").replace("夢", "梦").replace("楽園", "乐园")
                .replace("涙", "泪").replace("響", "响").replace("願", "愿")
                .replace("偽", "伪").replace("桜", "樱").replace("愛", "爱")
            (t + 1_250) to variant
        }
        val candidate = wordLyric(shiftedSimplified)

        // Strict zero-offset check rejects +1250ms uncompensated; constant-offset mode locks cleanly!
        assertNull(LyricTimelineAligner.verifyWordCandidate(candidate, reference, allowConstantOffset = false))
        val verified = requireNotNull(
            LyricTimelineAligner.verifyWordCandidate(candidate, reference, allowConstantOffset = true),
        )
        assertTrue(verified.isOffsetCompensated)
        assertTrue("Expected shift near -1250ms, got ${verified.lyricShiftMs}", abs(verified.lyricShiftMs + 1_250) <= 60)
        assertTrue(verified.offsetMadMs <= 50L)
        assertTrue(verified.driftMs <= 50L)

        // Verify header offset application shifts QRC timestamps back into exact alignment!
        val rawQrc = "[16250,1000]苍(16250,500)い(16750,500)"
        val shiftedRaw = LyricTimelineAligner.applyShiftToRawLyric(rawQrc, verified.lyricShiftMs)
        val parsed = QRCParser.parse(shiftedRaw, null)
        assertEquals(15_000, parsed.lines.single().start)

        // Tempo-drifting recording (5% faster) MUST be rejected even with constant-offset enabled!
        val drifted = wordLyric(baseCues.map { (t, text) -> (t * 95 / 100) to text })
        assertNull(LyricTimelineAligner.verifyWordCandidate(drifted, reference, allowConstantOffset = true))
    }

    @Test
    fun coarseSegmentAlignmentHandlesFourToOnePhraseSplitsAndKanjiHiraganaDifferences() {
        // Simulates root_C / =ALL (4 QRC lines per 1 long LRC line) + +750ms offset.
        val refLongLines = (0 until 10).map { i ->
            val start = 20_000 + i * 12_000
            start to "夜明けに溶ける細い指先あの微笑みと空になった籠$i"
        }
        val reference = lineLyric(refLongLines, LyricSource.NetEaseCloudMusic)
        val qqSplitLines = (0 until 10).flatMap { i ->
            val base = 20_750 + i * 12_000
            listOf(
                base to "夜明けに 溶ける",
                (base + 2_600) to "細い 指先",
                (base + 5_200) to "あの 微笑みと",
                (base + 7_800) to "空になった 籠$i",
            )
        }
        val candidate = wordLyric(qqSplitLines)
        val verified = requireNotNull(
            LyricTimelineAligner.verifyWordCandidate(candidate, reference, allowConstantOffset = true),
        )
        assertTrue(verified.isOffsetCompensated)
        assertTrue("Expected shift near -750ms, got ${verified.lyricShiftMs}", abs(verified.lyricShiftMs + 750) <= 150)

        // Completely different song with same 4:1 structure MUST still be rejected!
        val wrongSong = wordLyric((0 until 10).flatMap { i ->
            val base = 20_750 + i * 12_000
            listOf(
                base to "まったく 別の",
                (base + 2_600) to "歌詞が ここにある",
                (base + 5_200) to "全然 違う",
                (base + 7_800) to "言葉の 並び$i",
            )
        })
        assertNull(LyricTimelineAligner.verifyWordCandidate(wrongSong, reference, allowConstantOffset = true))
    }

    @Test
    fun peerRelativeQualityDemotesHalfSongTruncatedQrcAndPromotesSparseVocalQrc() {
        // Case 1: Half-song truncated QRC (covers 42% of 240s track, 14 lines) vs complete LRC (90% of track, 30 lines).
        val fullLrc = lineLyric((0 until 30).map { i -> (8_000 + i * 7_500) to "Complete song lyric line $i" }, LyricSource.NetEaseCloudMusic)
        val halfQrc = wordLyric((0 until 14).map { i -> (8_000 + i * 7_500) to "Complete song lyric line $i" })
        assertSame(fullLrc, selectAutomaticLyric(listOf(halfQrc, fullLrc), durationMs = 240_000L, nativeSource = LyricSource.NetEaseCloudMusic))

        // Case 2: Sparse-vocal electronic/Touhou track (only 6 vocal lines across 1:00..1:45 of a 240s song).
        val sparseCues = (0 until 6).map { i -> (60_000 + i * 8_000) to "Sparse vocal line $i" }
        val sparseLrc = lineLyric(sparseCues, LyricSource.NetEaseCloudMusic, translation = "稀疏歌词翻译")
        val sparseQrc = wordLyric(sparseCues)
        assertSame(sparseQrc, selectAutomaticLyric(listOf(sparseLrc, sparseQrc), durationMs = 240_000L, nativeSource = LyricSource.NetEaseCloudMusic))
    }

    @Test
    fun matcherHandlesNoSpaceVersionSuffixesCjkArtistsAndUniversalProbePool() {
        val noSpaceVer = MediaMetadata(
            id = 1453415397L,
            title = "幻想コネクト-森羅万象ver.-",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(0L, "あやぽんず*"), MediaMetadata.Artist(0L, "あよ")),
            duration = 295_000L,
            album = MediaMetadata.Album(0L, "幻想コネクト / 貴方と繋ぐ想い"),
        )
        val keywords = QQLyricMatcher.searchKeywords(noSpaceVer).take(4)
        assertTrue("Expected artist-free cleaned title in top 4: $keywords", "幻想コネクト" in keywords)

        val circleTrack = MediaMetadata(
            id = 40915854L,
            title = "偽りの私",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(0L, "Risa Yuzuki")),
            duration = 231_000L,
            album = MediaMetadata.Album(0L, "聖人の調律"),
            trackRef = TrackRef("kugou", "kugou-1"),
        )
        val qqCircle = qqItem(312534585L, "偽りの私[with 柚木梨沙]", "少女フラクタル", 231, album = "3in1CD 聖人の調律")
        val qqInst = qqItem(999L, "偽りの私 (伴奏)", "少女フラクタル", 231, album = "3in1CD 聖人の調律")
        val qqUnrelated = qqItem(888L, "Completely Unrelated", "Other", 231, album = "Other")
        val ranked = QQLyricMatcher.rankRecordings(circleTrack, listOf(qqUnrelated, qqInst, qqCircle))
        assertTrue("Cross-provider circle candidate must enter probeCandidates", qqCircle in ranked.probeCandidates)
        assertFalse("Instrumental candidate must be excluded from probeCandidates", qqInst in ranked.probeCandidates)
        assertFalse("Unrelated candidate must be excluded from probeCandidates", qqUnrelated in ranked.probeCandidates)

        // CJK Han + `々` artist matching works directly in strict matching too!
        val nana = MediaMetadata(
            id = 491295325L,
            title = "TESTAMENT",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(0L, "水樹奈々")),
            duration = 241_000L,
            album = MediaMetadata.Album(0L, "TESTAMENT"),
        )
        val qqNana = qqItem(202820276L, "TESTAMENT", "水树奈奈", 241, album = "TESTAMENT")
        assertEquals(listOf(qqNana), QQLyricMatcher.rankMatches(nana, listOf(qqNana)))
    }

    @Test
    fun catalogOrderingPrioritizesRelevanceAndVerifiedWordTiming() {
        val metadata = MediaMetadata(
            id = 1L,
            title = "Road to Departure",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(0L, "愛原圭織")),
            duration = 246_000L,
            album = MediaMetadata.Album(0L, "CLAUDIA"),
        )
        val unrelated = qqItem(1L, "Random Track", "Nobody", 180)
        val noWords = qqItem(2L, "Road of Departure", "愛原圭織", 246, album = "CLAUDIA")
        val withWords = qqItem(3L, "Road of Departure", "愛原圭織", 246, album = "CLAUDIA")
        val ranking = QQLyricMatcher.rankRecordings(metadata, listOf(unrelated, noWords, withWords))
        val ordered = orderQQCatalogCandidates(
            listOf(unrelated, noWords, withWords),
            ranking,
            wordTimedIds = setOf("3"),
        )
        assertEquals(3L, ordered.first().id)
        assertEquals(1L, ordered.last().id)
    }

    @Test
    fun qqBatchRpcMultiplexesSearchAndLyricsInSingleCall() = runTest {
        var batchCalls = 0
        val fakeApi = object : QQMusicUApiService {
            override suspend fun search(body: GetSearchData): SearchResult = error("Unexpected single search")
            override suspend fun getLyric(body: GetLyricData): LyricResult = error("Unexpected single lyric")
            override suspend fun batch(body: JsonObject): JsonObject {
                batchCalls++
                return if (body.has("s0")) {
                    Gson().fromJson(
                        """{
                            "code": 0, "ts": 1, "start_ts": 1, "traceid": "t",
                            "s0": {"code": 0, "data": {"body": {"item_song": [{"id": 10, "title": "Song A", "interval": 200}]}}},
                            "s1": {"code": 0, "data": {"body": {"item_song": [{"id": 20, "title": "Song B", "interval": 200}]}}}
                        }""",
                        JsonObject::class.java,
                    )
                } else {
                    Gson().fromJson(
                        """{
                            "code": 0, "ts": 1, "start_ts": 1, "traceid": "t",
                            "w_10": {"code": 0, "data": {"songID": 10, "lyric": "[1000,500]A(1000,500)", "trans": "", "roma": "", "qrc_t": 1}},
                            "w_20": {"code": 0, "data": {"songID": 20, "lyric": "[00:01.00]B", "trans": "", "roma": "", "qrc_t": 0}}
                        }""",
                        JsonObject::class.java,
                    )
                }
            }
        }
        val ext = QQLyricsExtension(fakeApi)
        val searchResults = ext.searchBatch(listOf("Song A", "Song B"))
        assertEquals(1, batchCalls)
        val merged = mergeQQSearchResults(searchResults) as Resource.Success
        assertEquals(listOf(10L, 20L), merged.data.map { it.id })

        val lyricResults = ext.getLyricsBatch(
            listOf(
                QQLyricsExtension.BatchLyricRequest("w_10", QQSong("1", "10", "Song A", "", "", 200), 10L, true),
                QQLyricsExtension.BatchLyricRequest("w_20", QQSong("1", "20", "Song B", "", "", 200), 20L, true),
            ),
        )
        assertEquals(2, batchCalls)
        assertEquals(10L, (lyricResults["w_10"] as Resource.Success).data.musicMusichallSongPlayLyricInfoGetPlayLyricInfo.data.songID)
        assertEquals(20L, (lyricResults["w_20"] as Resource.Success).data.musicMusichallSongPlayLyricInfoGetPlayLyricInfo.data.songID)
    }

    private fun lineLyric(
        cues: List<Pair<Int, String>>,
        source: LyricSource,
        translation: String? = null,
    ) = LyricData(
        source = source,
        lyricLine = SyncedLyrics(
            lines = cues.mapIndexed { idx, (start, text) ->
                val end = cues.getOrNull(idx + 1)?.first ?: (start + 4_000)
                SyncedLine(text, translation, start, end)
            },
        ),
    )

    private fun wordLyric(cues: List<Pair<Int, String>>) = LyricData(
        isVerbatim = true,
        source = LyricSource.QQMusic,
        lyricLine = SyncedLyrics(
            lines = cues.map { (start, text) ->
                val split = (text.length / 2).coerceAtLeast(1)
                val syllables = listOf(
                    KaraokeSyllable(text.substring(0, split), start, start + 450),
                    KaraokeSyllable(text.substring(split), start + 450, start + 950),
                )
                KaraokeLine.MainKaraokeLine(syllables, null, KaraokeAlignment.Start, start, start + 950)
            },
        ),
    )

    private fun qqItem(
        id: Long,
        title: String,
        singer: String,
        interval: Long,
        album: String = "",
    ): ItemSong = Gson().fromJson(
        """{
            "id": $id,
            "mid": "mid$id",
            "name": ${Gson().toJson(title)},
            "title": ${Gson().toJson(title)},
            "subtitle": "",
            "interval": $interval,
            "file": {"media_mid": "mm$id"},
            "singer": [{"id": 1, "name": ${Gson().toJson(singer)}}],
            "album": {"id": 1, "mid": "a1", "name": ${Gson().toJson(album)}, "pmid": "", "subtitle": "", "time_public": "", "title": ${Gson().toJson(album)}}
        }""",
        ItemSong::class.java,
    )
}
