package com.ljyh.mei.utils.lyric

import com.google.gson.Gson
import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.qq.u.LyricResult
import com.ljyh.mei.data.model.qq.u.SearchResult
import com.ljyh.mei.data.model.qq.u.SearchResult.Request.Data.Body.ItemSong
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.source.lyrics.parseCloudLyric
import com.ljyh.mei.source.lyrics.parseNativeQQSong
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.synced.SyncedLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricNullResponseTest {
    private fun source(json: String) =
        LyricSourceData.NetEase(Gson().fromJson(json, Lyric::class.java))

    @Test fun privateCloudResponsePreservesUsableLyricFormats() {
        val lrc = "[00:01.00]line"
        val yrc = "[1000,900](1000,900,0)word"
        assertNull(parseCloudLyric("{"))
        for (empty in listOf("null", "123", "{}", "\"\"", "\"[00:00.00]暂无歌词\"")) {
            assertNull(parseCloudLyric("""{"code":200,"lrc":$empty,"krc":null}"""))
        }
        assertNull(parseCloudLyric("""{"code":404,"lrc":"$lrc"}"""))
        assertEquals(lrc, parseCloudLyric("""{"code":200,"lrc":null,"krc":"$lrc"}""")?.lrc?.lyric)
        val words = parseCloudLyric("""{"code":200,"lrc":null,"krc":"$yrc"}""")
        assertEquals(yrc, words?.yrc?.lyric)
        assertNull(words?.lrc)
        assertEquals(lrc, parseCloudLyric("""{"code":200,"lrc":"$lrc","krc":"$yrc"}""")?.lrc?.lyric)
        val malformed = parseCloudLyric("""{"code":200,"lrc":"$lrc","krc":"[999999999999,5](0,5,0)word"}""")
        assertEquals(lrc, malformed?.lrc?.lyric)
        assertNull(malformed?.yrc)
    }

    @Test fun privateCloudPairsOnlyTranslationsWithMatchingWordTiming() {
        val lrc = """
            [offset:500]
            [0:1.00]The stars lit up
            [0:1.00][0:4.00]星星亮了
            [00:06.00]One
            [00:06.00]Two
            [00:06.00]Three
            [999999999999999999999:00.00]invalid timestamp
        """.trimIndent()
        val krc = """
            [500,900](500,900,0)星星亮了
            [3500,900](3500,900,0)星星亮了
            [5500,900](5500,900,0)One
        """.trimIndent()
        val response = Gson().toJson(mapOf("code" to 200, "lrc" to lrc, "krc" to krc))
        val lyric = requireNotNull(parseCloudLyric(response))
        assertEquals(lrc, lyric.lrc?.lyric)
        val source = LyricSourceData.NetEase(lyric)
        val variants = buildLyricVariants(listOf(source))
        val lineTimed = variants.single { !it.isVerbatim }.lyricLine.lines.filterIsInstance<SyncedLine>()
        assertEquals(listOf(500, 3500, 5500, 5500, 5500), lineTimed.map { it.start })
        assertEquals(listOf("星星亮了", "星星亮了", "One", "Two", "Three"), lineTimed.map { it.content })
        assertEquals(listOf("The stars lit up", null, null, null, null), lineTimed.map { it.translation })

        val wordTimed = variants.single { it.isVerbatim }
        val expectedTranslations = listOf("The stars lit up", null, null)
        for (data in listOf(wordTimed, mergeLyrics(listOf(source)), requireNotNull(DuetDetector().singleDuet(source)))) {
            assertEquals(expectedTranslations, data.lyricLine.lines.filterIsInstance<KaraokeLine.MainKaraokeLine>()
                .map { it.translation })
        }
    }

    @Test fun privateCloudPreservesMixedLyricsWhenTheSungTextIsUnknown() {
        val lrc = "[00:01.00]星星亮了\n[00:01.00]The stars lit up"
        for (krc in listOf(null, "[1000,900](1000,900,0)different text")) {
            val response = Gson().toJson(mapOf("code" to 200, "lrc" to mapOf("lyric" to lrc), "krc" to krc))
            val lyric = requireNotNull(parseCloudLyric(response))
            assertEquals(lrc, lyric.lrc?.lyric)
            val lines = buildLyricVariants(listOf(LyricSourceData.NetEase(lyric)))
                .single { !it.isVerbatim }.lyricLine.lines.filterIsInstance<SyncedLine>()
            assertEquals(listOf("星星亮了", "The stars lit up"), lines.map { it.content })
            assertTrue(lines.all { it.translation == null })
        }
    }

    @Test
    fun nullOrMissingYrcTextFallsBackToLrc() {
        for (yrc in listOf("null", "{}", """{"lyric":null}""", """{"lyric":""}""")) {
            val result = mergeLyrics(listOf(source(
                """{"code":200,"yrc":$yrc,"lrc":{"lyric":"[00:01.00]hello"}}"""
            )))
            assertEquals(LyricSource.NetEaseCloudMusic, result.source)
            assertFalse(result.isVerbatim)
            assertEquals(1, result.lyricLine.lines.size)
            assertEquals(1000, result.lyricLine.lines.single().start)
        }
    }

    @Test
    fun absentLyricsFallBackToEmptyLyrics() {
        for (json in listOf(
            """{"code":200}""",
            """{"code":200,"yrc":null,"lrc":null}""",
            """{"code":200,"yrc":{},"lrc":{}}""",
            """{"code":200,"yrc":{"lyric":null},"lrc":{"lyric":null}}"""
        )) {
            val netease = source(json)
            val result = mergeLyrics(listOf(netease))
            assertEquals(LyricSource.Empty, result.source)
            assertFalse(result.isVerbatim)
            assertNull(DuetDetector().singleDuet(netease))
        }
    }

    @Test
    fun pureMusicWithoutLyricsKeepsPureMusicState() {
        val result = mergeLyrics(
            listOf(source("""{"code":200,"pureMusic":true,"yrc":{},"lrc":null}""")),
            isPureMusic = true
        )
        assertTrue(result.isPureMusic)
        assertEquals(LyricSource.Empty, result.source)
    }

    @Test
    fun nullVerbatimTranslationFallsBackToRegularTranslation() {
        val result = mergeLyrics(listOf(source(
            """{"code":200,"yrc":{"lyric":"[1000,1000](1000,1000,0)hello"},"ytlrc":{"lyric":null},"tlyric":{"lyric":"[00:01.00]translation"}}"""
        )))
        assertTrue(result.isVerbatim)
        assertEquals(LyricSource.NetEaseCloudMusic, result.source)
        assertTrue(result.lyricLine.lines.isNotEmpty())
    }

    @Test
    fun qqLookupPreservesLineResponseAndRejectsAnExplicitlyDifferentRecording() {
        val words = qqResponse(42, "[1000,1000]First(1000,500) line(1500,500)", "[00:01.00]Word translation")
        val lines = qqResponse(42, "[00:01.00]First line", "[00:01.00]Line translation")
        val selected = requireNotNull(selectQQLyricResponses(words, lines, 42, 180_000))
        assertTrue(selected.isQRC)
        assertEquals("[00:01.00]Line translation", selected.lineLyric?.trans)
        assertEquals("[00:01.00]Word translation", selected.lyric.trans)

        val wrongRecording = qqResponse(99, "[1000,1000]Other(1000,1000)")
        val fallback = requireNotNull(selectQQLyricResponses(wrongRecording, lines, 42, 180_000))
        assertFalse(fallback.isQRC)
        assertNull(selectQQLyricResponses(wrongRecording, null, 42, 180_000))
        assertNull(selectQQLyricResponses(qqResponse(0, "[00:01.00]Unknown recording"), null, 42, 180_000))
        assertNull(selectQQLyricResponses(qqResponse(42, "[999900,1000]Late(999900,1000)"), null, 42, 180_000))
    }

    @Test
    fun qqResponsesRankByParsedFormatAndShareOnlyVerifiedAnnotations() {
        val timedText = "[1000,1000]First(1000,500) line(1500,500)"
        val completeLines = "[00:01.00]First line\n[00:30.00]Second line\n[01:00.00]Third line"
        val translation = "[00:01.00]Translated first line"
        val songId = 3_000_000_042L
        val paired = requireNotNull(selectQQLyricResponses(
            qqResponse(songId, completeLines, translation),
            qqResponse(songId, timedText),
            songId,
            180_000,
        ))
        assertTrue(paired.isQRC)
        assertEquals(timedText, paired.lyric.lyric)
        assertEquals(translation, paired.lyric.trans)
        assertEquals(completeLines, paired.lineLyric?.lyric)

        val wrongSource = qqResponse(99, completeLines, translation)
        val isolated = requireNotNull(selectQQLyricResponses(
            qqResponse(songId, timedText), wrongSource, songId, 180_000,
        ))
        assertEquals("", isolated.lyric.trans)
        assertNull(isolated.lineLyric)

        val poorerLineCopy = qqResponse(songId, "[00:01.00]First line")
        val richerLineCopy = qqResponse(songId, completeLines, translation, idInTrack = true)
        val richer = requireNotNull(selectQQLyricResponses(richerLineCopy, poorerLineCopy, songId, 180_000))
        assertFalse(richer.isQRC)
        assertEquals(completeLines, richer.lyric.lyric)
    }

    @Test
    fun qqNativeDetailRequiresTheRequestedCatalogMid() {
        val metadata = MediaMetadata(
            id = 0, title = "Fallback", coverUrl = "", artists = emptyList(),
            duration = 180_000, album = MediaMetadata.Album(0, "Fallback album"),
            trackRef = TrackRef("qqmusic", "verifiedMid"),
        )
        val result = """
            {"code":0,"req":{"code":0,"data":{"track_info":{
                "mid":"verifiedMid","id":42,"title":"Catalog title","interval":179,
                "album":{"name":"Catalog album"},"singer":[{"name":"First"},{"name":"Second"}]
            }}}}
        """.trimIndent()
        val song = requireNotNull(parseNativeQQSong(result, metadata))
        assertEquals(metadata.lyricStorageKey(), song.id)
        assertEquals("42", song.qid)
        assertEquals("verifiedMid", song.mid)
        assertEquals("First,Second", song.artist)
        assertEquals("Catalog album", song.album)
        assertEquals(179L, song.duration)
        assertNull(parseNativeQQSong(result.replace("verifiedMid", "differentMid"), metadata))
        assertNull(parseNativeQQSong(result, metadata.copy(trackRef = TrackRef("different", "verifiedMid"))))
    }

    @Test
    fun qqSearchPoolsSparseSuccessfulResponsesEvenWhenAnotherQueryFails() {
        fun response(songs: String) = Resource.Success(Gson().fromJson(
            """{"code":0,"request":{"code":0,"data":{"body":{"item_song":$songs}}}}""",
            SearchResult::class.java,
        ))

        val result = mergeQQSearchResults(listOf(
            response("""[{"id":42,"grp":[{"id":45,"mid":"alternate"},{"id":42}]},{"id":0}]"""),
            Resource.Error("QQ lyric search timed out"),
            response("""[{"id":42},{"id":43}]"""),
        ))
        assertEquals(listOf(42L, 45L, 43L), (result as Resource.Success).data.map { it.id })
        assertEquals("alternate", result.data[1].mid)
    }

    @Test
    fun qqQualityComparisonRequiresProofOfTheSameRecording() {
        fun track(id: Int, mediaId: String, artist: Int = 7, duration: Int = 180) = Gson().fromJson(
            """{"id":$id,"title":"Song","interval":$duration,"file":{"media_mid":"$mediaId"},"singer":[{"id":$artist}]}""",
            ItemSong::class.java,
        )

        val original = track(42, "shared")
        assertTrue(original.sharesQQRecordingWith(track(43, "shared", duration = 181)))
        assertFalse(original.sharesQQRecordingWith(track(43, "different")))
        assertFalse(original.sharesQQRecordingWith(track(43, "shared", artist = 8)))
        assertFalse(original.sharesQQRecordingWith(track(43, "shared", duration = 182)))
        assertFalse(track(42, "").sharesQQRecordingWith(track(43, "")))
    }

    private fun qqResponse(songId: Long, lyric: String, translation: String = "", idInTrack: Boolean = false): Resource<LyricResult> {
        val payload = mapOf(
            "songID" to if (idInTrack) 0 else songId,
            "track" to if (idInTrack) mapOf("id" to songId) else null,
            "lyric" to lyric,
            "trans" to translation,
        )
        return Resource.Success(Gson().fromJson(
            """{"code":0,"music.musichallSong.PlayLyricInfo.GetPlayLyricInfo":{"code":0,"data":${Gson().toJson(payload)}}}""",
            LyricResult::class.java,
        ))
    }
}
