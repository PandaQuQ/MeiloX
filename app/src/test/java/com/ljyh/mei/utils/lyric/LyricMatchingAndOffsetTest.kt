package com.ljyh.mei.utils.lyric

import com.google.gson.Gson
import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.qq.u.SearchResult
import com.ljyh.mei.data.model.qq.u.emptyData
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.ui.model.LyricCandidate
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import com.ljyh.mei.ui.model.LyricVariant
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.synced.SyncedLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricMatchingAndOffsetTest {
    @Test
    fun neteaseYrcWithoutTranslationWinsOverMismatchedOrLowerPrioritySources() {
        val neteaseYrcOnly = Gson().fromJson(
            """{"code":200,"yrc":{"lyric":"[1000,800](1000,400,0)中文(1400,400,0)逐字"},"lrc":{"lyric":"[00:01.00]中文逐字"}}""",
            Lyric::class.java,
        )
        val qqQrc = LyricSourceData.QQMusic(
            emptyData.copy(lyric = "[1000,800]Other(1000,800)", qrcT = 1),
            isQRC = true,
        )

        val merged = mergeLyrics(listOf(LyricSourceData.NetEase(neteaseYrcOnly), qqQrc))
        assertEquals(LyricSource.NetEaseCloudMusic, merged.source)
        assertTrue(merged.isVerbatim)
        val line = merged.lyricLine.lines.single() as KaraokeLine.MainKaraokeLine
        assertEquals("中文逐字", line.syllables.joinToString("") { it.content })
    }

    @Test
    fun qqMatcherPrioritizesTitleWithArtistAndRejectsSameTitleDifferentArtist() {
        val metadata = MediaMetadata(
            id = 100L,
            title = "笼中爱 (Love in a Cage)",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "歌手A")),
            duration = 210_000L,
            album = MediaMetadata.Album(1, "专辑A"),
        )

        val keywords = QQLyricMatcher.searchKeywords(metadata)
        assertEquals("笼中爱 (Love in a Cage) 歌手A", keywords.first())
        assertEquals("笼中爱 歌手A", keywords[1])

        val wrongArtistSameTitle = qqItem(id = 1, title = "笼中爱", singer = "热门歌手B", interval = 210)
        val liveVersionSameArtist = qqItem(id = 2, title = "笼中爱 (Live)", singer = "歌手A", interval = 210)
        val rightArtistTranslatedSubtitle = qqItem(
            id = 3,
            title = "Love in a Cage",
            subtitle = "笼中爱",
            singer = "歌手A",
            album = "专辑A",
            interval = 211,
        )

        assertNull(QQLyricMatcher.selectBestMatch(metadata, listOf(wrongArtistSameTitle, liveVersionSameArtist)))
        val matched = QQLyricMatcher.selectBestMatch(
            metadata,
            listOf(wrongArtistSameTitle, liveVersionSameArtist, rightArtistTranslatedSubtitle),
        )
        assertNotNull(matched)
        assertEquals(3L, matched!!.id)

        assertFalse(
            QQLyricMatcher.isStoredSongCompatible(
                metadata,
                QQSong("100", "1", "笼中爱", "热门歌手B", "其他专辑", 210),
            ),
        )
        assertTrue(
            QQLyricMatcher.isStoredSongCompatible(
                metadata,
                QQSong("100", "3", "Love in a Cage", "歌手A", "专辑A", 211),
            ),
        )
    }

    @Test
    fun qqMatcherIgnoresCosmeticTitleDifferencesWithIndependentRecordingEvidence() {
        val metadata = MediaMetadata(
            id = 101L,
            title = "Ｎｉｇｈｔ　Ｔｒａｉｎ！",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "Ａｌｉｎａ　Ｇｒａｙ")),
            duration = 181_000L,
            album = MediaMetadata.Album(1, "Departure Hall"),
        )
        val sameRecording = qqItem(1, "NightTrain", "Alina Gray", 181, album = "Departure Hall")
        val nearArtist = qqItem(2, "NightTrain", "Alena Gray", 181, album = "Departure Hall")
        val liveRecording = qqItem(3, "NightTrain (Live)", "Alina Gray", 181, album = "Departure Hall")

        assertEquals(listOf(sameRecording), QQLyricMatcher.rankMatches(
            metadata, listOf(nearArtist, liveRecording, sameRecording),
        ))
    }

    @Test
    fun qqMatcherUsesABoundedTitleTypoOnlyWithMatchingPerformerReleaseAndTiming() {
        val metadata = MediaMetadata(
            id = 102L,
            title = "Under Quiet Lanterns",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "Alina Gray")),
            duration = 181_000L,
            album = MediaMetadata.Album(1, "Departure Hall"),
        )
        val typo = qqItem(1, "Under Quyet Lanterns", "Alina Gray", 182, album = "Departure Hall")
        val literal = qqItem(2, metadata.title, "Alina Gray", 182, album = "Departure Hall")
        val badAlternates = listOf(
            qqItem(3, "Under Quyet Lanterns", "Alena Gray", 182, album = "Departure Hall"),
            qqItem(4, "Under Quyet Lanterns", "Alina Gray", 184, album = "Departure Hall"),
            qqItem(5, "Under Quyet Lanterns (Live)", "Alina Gray", 182, album = "Departure Hall"),
            qqItem(6, "Under Broken Lanterns", "Alina Gray", 182, album = "Departure Hall"),
            qqItem(7, "Under Quyet Lanterns", "Alina Gray", 182, album = "The Returning Tide"),
        )

        assertEquals(typo, QQLyricMatcher.selectBestMatch(metadata, listOf(typo)))
        assertEquals(literal, QQLyricMatcher.selectBestMatch(metadata, listOf(typo, literal)))
        val rejected = QQLyricMatcher.rankRecordings(metadata, badAlternates)
        assertTrue(rejected.ranked?.isEmpty() == true)
        assertTrue(rejected.needsTimeline.isEmpty())

        val numberedTrack = metadata.copy(title = "Under Quiet Lanterns Part 1")
        val sequel = qqItem(8, "Under Quiet Lanterns Part 2", "Alina Gray", 182, album = "Departure Hall")
        assertNull(QQLyricMatcher.selectBestMatch(numberedTrack, listOf(sequel)))

        val duet = metadata.copy(artists = metadata.artists + MediaMetadata.Artist(2, "Cedar Lane"))
        val swappedCredits = qqItem(
            9, "Under Quyet Lanterns", "Cedar Lane", 182, album = "Departure Hall", guest = "Alina Gray",
        )
        val differentDuet = qqItem(
            10, "Under Quyet Lanterns", "Alina Gray", 182, album = "Departure Hall", guest = "Jasper Reed",
        )
        val exactTitleDifferentDuet = qqItem(
            11, metadata.title, "Alina Gray", 182, album = "Departure Hall", guest = "Jasper Reed",
        )
        assertEquals(listOf(swappedCredits), QQLyricMatcher.rankMatches(
            duet, listOf(differentDuet, exactTitleDifferentDuet, swappedCredits),
        ))
    }

    @Test
    fun qqMatcherChecksCatalogTitleDiscrepanciesThroughTimelineWithoutRelaxingRecordingIdentity() {
        val metadata = MediaMetadata(
            id = 830515L,
            title = "Road to Departure",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(0L, "愛原圭織")),
            duration = 246_000L,
            album = MediaMetadata.Album(0L, "CLAUDIA"),
        )
        val sameRelease = qqItem(
            4952712, "Road of Departure", "愛原圭織", 246, subtitle = "原曲：デザイアドライブ", album = "CLAUDIA",
        )
        val literalOtherArtist = qqItem(659171326, metadata.title, "SYNC ART'S", 246)
        val missingRelease = qqItem(1, "Road of Departure", "愛原圭織", 246)
        val renamedSameRelease = qqItem(2, "A Completely Different Catalog Title", "愛原圭織", 246, album = "CLAUDIA")
        val ineligible = listOf(
            qqItem(3, "A Completely Different Catalog Title", "愛原圭織", 246, album = "Different Release"),
            qqItem(4, "A Completely Different Catalog Title", "愛原圭織", 246, album = "CLAUDIA", guest = "別の歌手"),
            qqItem(5, "Road of Departure (Live)", "愛原圭織", 246, album = "CLAUDIA"),
            qqItem(6, "Road of Departure", "愛原圭織", 249, album = "CLAUDIA"),
        )
        val ranked = QQLyricMatcher.rankRecordings(
            metadata, ineligible + listOf(literalOtherArtist, missingRelease, renamedSameRelease, sameRelease),
        )
        assertTrue(ranked.ranked?.isEmpty() == true)
        assertTrue(ranked.needsTimeline.isEmpty())
        assertEquals(listOf(sameRelease, missingRelease, literalOtherArtist), ranked.timelineWordAlternatives)
        assertEquals(listOf(renamedSameRelease), QQLyricMatcher.rankRecordings(
            metadata, ineligible + renamedSameRelease,
        ).timelineWordAlternatives)
        assertTrue(QQLyricMatcher.rankRecordings(
            metadata.copy(title = "Road to Departure 1"),
            listOf(qqItem(7, "Road of Departure 2", "愛原圭織", 246, album = "CLAUDIA")),
        ).timelineWordAlternatives.isEmpty())

        val alias = metadata.copy(
            title = "Road to Departure (Original Title)",
            tns = "Route du départ",
            artists = listOf(MediaMetadata.Artist(0L, "愛原圭織", alias = listOf("Kaori Aihara"))),
        )
        val keywords = QQLyricMatcher.searchKeywords(alias).take(4)
        assertTrue("Road to Departure 愛原圭織" in keywords)
        assertTrue("Road to Departure Kaori Aihara" in keywords)
        assertTrue("Route du départ 愛原圭織" in keywords)
        assertTrue("Road to Departure" in keywords)
    }

    @Test
    fun qqMatcherComparesExplicitCollaboratorCreditsWithoutUsingTheirOrderAsIdentity() {
        val metadata = MediaMetadata(
            id = 103L,
            title = "Early Morning Windows (feat. Cedar Lane & Rowan Pike)",
            coverUrl = "",
            artists = listOf("Alina Gray", "Cedar Lane", "Rowan Pike").mapIndexed { index, name ->
                MediaMetadata.Artist(index + 1L, name)
            },
            duration = 181_000L,
            album = MediaMetadata.Album(1, "Departure Hall"),
        )
        val reordered = qqItem(
            1, "Early Morning Windows (feat. Rowan Pike & Cedar Lane)", "Rowan Pike", 181,
            album = "Departure Hall", guest = "Alina Gray", additionalGuests = listOf("Cedar Lane"),
        )
        val differentGuest = qqItem(
            2, "Early Morning Windows (feat. Rowan Pike & Jasper Reed)", "Alina Gray", 181,
            album = "Departure Hall", guest = "Rowan Pike", additionalGuests = listOf("Jasper Reed"),
        )

        assertEquals(listOf(reordered), QQLyricMatcher.rankMatches(metadata, listOf(differentGuest, reordered)))
    }

    @Test
    fun qqMatcherChecksStoredTitleAndRequiresExactArtistCredit() {
        val metadata = MediaMetadata(
            id = 3423233475,
            title = "きゃぴ",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "宝鐘マリン")),
            duration = 198_000L,
            album = MediaMetadata.Album(1, "きゃぴ"),
        )
        val wrongTitle = QQSong("3423233475", "804891", "キミじゃなきゃ", "MAY'S", "Cruising", 198)
        val unrelatedArtist = qqItem(1, "きゃぴ", "宝鐘マリン応援団", 198, album = "きゃぴ")
        val original = qqItem(2, "きゃぴ", "宝鐘マリン", 198, album = "きゃぴ")

        assertFalse(QQLyricMatcher.isStoredSongCompatible(metadata, wrongTitle))
        val sharedArtist = metadata.copy(
            title = "Fly：From Mountain Top",
            artists = listOf(MediaMetadata.Artist(1, "瑶山百霊"), MediaMetadata.Artist(2, "Yonder Voice")),
            duration = 0L,
            album = MediaMetadata.Album(1, "迷走パラダイス"),
        )
        val unrelatedRecording = QQSong(
            "29724807", "104310919", "夜降り萃夢郷 ~ A Reverie of Dolls and Stellula", "流月,瑶山百霊", "蜃景", 359,
        )
        assertFalse(QQLyricMatcher.isStoredSongCompatible(sharedArtist, unrelatedRecording))
        assertEquals(
            listOf(original),
            QQLyricMatcher.rankMatches(metadata, listOf(unrelatedArtist, original, original)),
        )
        val cover = qqItem(3, "KING", "Kanaria", 135)
        val coverMetadata = metadata.copy(
            title = "KING",
            artists = listOf(MediaMetadata.Artist(1, "Hanser")),
            duration = 135_000L,
        )
        assertNull(QQLyricMatcher.selectBestMatch(coverMetadata, listOf(cover)))
    }

    @Test
    fun qqMatcherRecognizesArtistAliasesAndEditionQualifiers() {
        val metadata = MediaMetadata(
            id = 26343056,
            title = "Only One (Japanese Ver.)",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "BoA", alias = listOf("보아"))),
            duration = 220_000L,
            album = MediaMetadata.Album(1, "Only One(Japanese Ver.)"),
        )
        val japanese = qqItem(1, "Only One (日本語版)", "보아", 220)
        val korean = qqItem(2, "Only One (Korean Ver.)", "BoA", 220)
        val tooLong = qqItem(3, "Only One (日本語版)", "BoA", 227)
        assertTrue("Only One 보아" in QQLyricMatcher.searchKeywords(metadata).take(4))
        assertEquals(listOf(japanese), QQLyricMatcher.rankMatches(metadata, listOf(korean, tooLong, japanese)))

        val liveInTitle = metadata.copy(
            title = "Live and Let Die",
            album = MediaMetadata.Album(1, "Live and Let Die"),
        )
        val studio = qqItem(4, "Live and Let Die", "BoA", 220)
        val concert = qqItem(5, "Live and Let Die (Live)", "BoA", 220)
        assertEquals(listOf(studio), QQLyricMatcher.rankMatches(liveInTitle, listOf(concert, studio)))
    }

    @Test
    fun qqMatcherMatchesTranslatedCreditsAndKeepsExplicitRecordingVariants() {
        val metadata = MediaMetadata(
            id = 28547527,
            title = "泡沫、哀のまほろば",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "Senya", alias = listOf("森永真由美"))),
            duration = 234_000L,
            album = MediaMetadata.Album(1, "幻-MABOROSHI- Singles Best Vol.2"),
        )
        val withVocal = qqItem(
            1,
            "泡沫、哀のまほろば(with senya)<幻想万華鏡 主題歌> (Utakata (with senya))",
            "幽闭星光",
            234,
        )
        val differentVocal = qqItem(2, "泡沫、哀のまほろば", "幽闭星光", 234)
        val creditedVocal = qqItem(3, "泡沫、哀のまほろば", "森永真由美", 234)
        assertEquals(
            listOf(creditedVocal, withVocal),
            QQLyricMatcher.rankMatches(metadata, listOf(differentVocal, withVocal, creditedVocal)),
        )

        val remix = "スカイクラッドの観測者"
        val remixMetadata = metadata.copy(
            title = "$remix (REMIXER:ゆうゆ)",
            artists = listOf(MediaMetadata.Artist(1, "いとうかなこ", alias = listOf("伊藤加奈子"))),
            duration = 285_000L,
        )
        val translated = qqItem(4, "$remix (世界线的观测者) (REMIXER:ゆうゆ)", "伊藤加奈子", 285)
        val studio = qqItem(5, remix, "伊藤加奈子", 285)
        val differentRemix = qqItem(6, "$remix (REMIXER:すい)", "伊藤加奈子", 285)
        assertEquals(
            listOf(translated),
            QQLyricMatcher.rankMatches(remixMetadata, listOf(differentRemix, studio, translated)),
        )
    }

    @Test
    fun qqMatcherPrefersNativeMidForDjCutWithoutTrustingForeignId() {
        val metadata = MediaMetadata(
            id = 109325479,
            title = "恋は渾沌の隷也 (恋爱乃混沌之奴隶也)",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "後ろから這いより隊G")),
            duration = 100_000L,
            album = MediaMetadata.Album(1, "J-アニソン神曲祭り [DJ和 in No.1 胸熱MIX]"),
            trackRef = TrackRef("qqmusic", "003nzAv70LOGwR"),
        )
        val native = qqItem(109325479, "恋は渾沌の隷也", "DJ和", 100, mid = "003nzAv70LOGwR", mediaMid = "dj-cut")
        val otherCut = qqItem(2, metadata.title, "後ろから這いより隊G", 100, album = metadata.album.title)
        val fullLength = qqItem(3, "恋は渾沌の隷也", "後ろから這いより隊G", 236)
        val sameRecording = qqItem(4, "恋は渾沌の隷也", "DJ和", 100, mediaMid = "dj-cut")

        assertEquals(
            listOf(native, sameRecording),
            QQLyricMatcher.rankMatches(metadata, listOf(fullLength, otherCut, sameRecording, native)),
        )
        assertFalse(QQLyricMatcher.isNativeTrackMatch(metadata.copy(trackRef = TrackRef("netease", "109325479")), native))
        val stored = QQSong("109325479", "109325479", "", "", "", 0, mid = "003nzAv70LOGwR")
        assertTrue(QQLyricMatcher.isStoredSongCompatible(metadata, stored))
        assertFalse(QQLyricMatcher.isStoredSongCompatible(metadata, stored.copy(mid = "other-recording")))
        assertFalse(QQLyricMatcher.isStoredSongCompatible(metadata.copy(trackRef = TrackRef("netease", "109325479")), stored))
    }

    @Test
    fun qqMatcherRequiresRecordingEvidenceWhenDurationOrTitleIsUncertain() {
        val metadata = MediaMetadata(
            id = 5L,
            title = "Opening Night",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "The Band")),
            duration = 0L,
            album = MediaMetadata.Album(1, "First Album"),
        )
        val otherAlbum = qqItem(7, metadata.title, "The Band", 200, album = "Second Album")
        val albumMatch = qqItem(8, metadata.title, "The Band", 200, album = "First Album (通常盤)")
        val reRecording = qqItem(9, "${metadata.title} (Re-recorded)", "The Band", 200, album = "First Album")
        assertEquals(
            listOf(albumMatch),
            QQLyricMatcher.rankMatches(metadata, listOf(otherAlbum, albumMatch, reRecording)),
        )

        val soundtrack = qqItem(10, "A different song <Opening Night>", "The Band", 200, album = "First Album")
        val theme = qqItem(11, "A different song (Opening Night)", "The Band", 200, album = "Second Album")
        val creditedRole = qqItem(12, metadata.title, "Another Artist (former The Band)", 200, album = "First Album")
        assertEquals(
            emptyList<SearchResult.Request.Data.Body.ItemSong>(),
            QQLyricMatcher.rankMatches(metadata.copy(duration = 200_000L), listOf(soundtrack, theme, creditedRole)),
        )
    }

    @Test
    fun qqMatcherOnlyTreatsAmbiguousCatalogRowsAsAlternatesWithSharedRecordingEvidence() {
        val first = qqItem(1, "Song", "Artist", 200, album = "First Release", mediaMid = "first")
        val distinctTake = qqItem(2, "Song", "Artist", 200, album = "Another Release", mediaMid = "different")
        val reissue = qqItem(3, "Song", "Artist", 200, album = "Greatest Hits", mediaMid = "first")
        val metadata = MediaMetadata(
            id = 6L,
            title = "Song",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(1, "Artist")),
            duration = 200_000L,
            album = MediaMetadata.Album(1, "Unknown Album"),
        )

        assertNull(QQLyricMatcher.rankMatches(metadata, listOf(first, distinctTake, reissue)))
        assertEquals(
            listOf(first, distinctTake, reissue),
            QQLyricMatcher.rankRecordings(metadata, listOf(distinctTake, reissue, first)).needsTimeline,
        )
        assertEquals(listOf(first, reissue), QQLyricMatcher.rankMatches(metadata, listOf(reissue, first)))
        val release = metadata.copy(album = MediaMetadata.Album(1, "First Release"))
        assertEquals(listOf(first), QQLyricMatcher.rankMatches(release, listOf(distinctTake, first, reissue)))

        val unknownDuration = release.copy(duration = 0L)
        val sameAlbumAlternate = qqItem(2, "Song", "Artist", 200, album = "First Release", mediaMid = "different")
        val withoutTiming = QQLyricMatcher.rankRecordings(unknownDuration, listOf(first, sameAlbumAlternate))
        assertNull(withoutTiming.ranked)
        assertTrue(withoutTiming.needsTimeline.isEmpty())

        val live = qqItem(4, "Song (Live)", "Artist", 200, mediaMid = "live")
        val cover = qqItem(5, "Song", "Another Artist", 200, mediaMid = "cover")
        val wrongDuration = qqItem(6, "Song", "Artist", 215, mediaMid = "wrong-cut")
        val shortlist = QQLyricMatcher.rankRecordings(metadata, listOf(wrongDuration, cover, distinctTake, live, first))
        assertEquals(listOf(first, distinctTake), shortlist.needsTimeline)
    }

    @Test
    fun qqMatcherSeparatesFeaturedCreditFromTitleWhenRecordingEvidenceAgrees() {
        val metadata = MediaMetadata(
            id = 2033877061L,
            title = "深淵 feat.花譜",
            coverUrl = "",
            artists = listOf("ヰ世界情緒", "花譜").map { MediaMetadata.Artist(0L, it) },
            duration = 196_845L,
            album = MediaMetadata.Album(0L, "深淵"),
        )
        val original = qqItem(402951845, "深淵", "ヰ世界情緒", 196, album = "深淵", guest = "花譜")
        val trial = qqItem(331354691, "深淵 (试听版)", "ヰ世界情緒", 196, album = "深淵", guest = "花譜")
        val singleCover = qqItem(395901831, "深淵 (Single Version)", "神楽七奈", 195, guest = "花譜")
        val differentGuest = qqItem(1, "深淵 feat.理芽", "ヰ世界情緒", 196, album = "深淵", guest = "理芽")
        assertEquals(listOf(original), QQLyricMatcher.rankMatches(metadata, listOf(trial, singleCover, differentGuest, original)))
        assertTrue("深淵 ヰ世界情緒 花譜" in QQLyricMatcher.searchKeywords(metadata))
        assertTrue(QQLyricMatcher.isStoredSongCompatible(
            metadata, QQSong("2033877061", "402951845", "深淵", "ヰ世界情緒,花譜", "深淵", 196),
        ))

        val phrase = metadata.copy(title = "A feat of strength")
        val truncated = qqItem(2, "A", "ヰ世界情緒", 196, album = "深淵", guest = "花譜")
        assertNull(QQLyricMatcher.selectBestMatch(phrase, listOf(truncated)))
        val withoutGuestEvidence = qqItem(3, "深淵", "ヰ世界情緒", 196, album = "Another release")
        assertNull(QQLyricMatcher.selectBestMatch(metadata, listOf(withoutGuestEvidence)))
        val live = qqItem(4, "深淵 (Live)", "ヰ世界情緒", 196, album = "深淵", guest = "花譜")
        for (title in listOf("深淵 (Live) feat.花譜", "深淵 feat.花譜 (Live)", "深淵 feat.花譜 - Live")) {
            assertEquals(listOf(live), QQLyricMatcher.rankMatches(metadata.copy(title = title), listOf(original, live)))
        }
    }

    @Test
    fun qqMatcherFindsCreditedVocalistVersionsWithoutSubstitutingOtherPerformances() {
        val metadata = MediaMetadata(
            id = 2155738161L,
            title = "無意識レクイエム あやぽんず*ver",
            coverUrl = "",
            artists = listOf(MediaMetadata.Artist(0L, "あやぽんず*")),
            duration = 277_253L,
            album = MediaMetadata.Album(0L, "第21回博麗神社例大祭会場限定おまけCD"),
        )
        val theOtherVocalist = qqItem(
            258340935, "無意識レクイエム (Unconscious Requiem)", "森羅万象", 279, album = "シンクロ2 (Synchro2)",
        )
        val sameVocalist = qqItem(1, "無意識レクイエム", "あやぽんず*", 278)
        val duet = qqItem(2, "無意識レクイエム", "あやぽんず*", 278, guest = "あよ")
        val differentVersion = qqItem(3, "無意識レクイエム (あよ ver.)", "あよ", 278, guest = "あやぽんず*")
        val ambiguousCredit = qqItem(4, "無意識レクイエム (あよ ver.)", "あやぽんず*", 278)
        val alternateCut = qqItem(5, "無意識レクイエム", "あやぽんず*", 281)
        val cover = qqItem(6, "無意識レクイエム (Cover)", "あやぽんず*", 278)
        val wrongRecordings = listOf(theOtherVocalist, duet, differentVersion, ambiguousCredit, alternateCut, cover)

        assertEquals("無意識レクイエム あやぽんず*", QQLyricMatcher.searchKeywords(metadata)[1])
        assertNull(QQLyricMatcher.selectBestMatch(metadata, wrongRecordings))
        assertEquals(listOf(sameVocalist), QQLyricMatcher.rankMatches(metadata, wrongRecordings + sameVocalist))
        assertFalse(QQLyricMatcher.isStoredSongCompatible(
            metadata,
            QQSong("2155738161", "258340935", "無意識レクイエム (Unconscious Requiem)", "森羅万象", "シンクロ2", 279),
        ))

        val reissue = qqItem(485532266, "無意識レクイエム", "森羅万象", 279, album = "エモ")
        val compatibleCover = qqItem(10, "無意識 レクイエム (Cover)", "あよ", 279)
        val incompatible = listOf("Live", "cosmobsp rmx", "Japanese Ver.", "Instrumental", "试听版").mapIndexed { index, label ->
            qqItem(20L + index, "無意識レクイエム ($label)", "森羅万象", 279)
        } + listOf(
            qqItem(30, "無意識レクイエム", "森羅万象", 0),
            alternateCut,
            qqItem(31, "Another composition (無意識レクイエム)", "森羅万象", 279),
        )
        val alternatives = incompatible + listOf(compatibleCover, theOtherVocalist, theOtherVocalist, reissue)
        val recordings = QQLyricMatcher.rankRecordings(metadata, alternatives)
        assertEquals(emptyList<SearchResult.Request.Data.Body.ItemSong>(), recordings.ranked)
        assertEquals(listOf(theOtherVocalist, reissue, compatibleCover), recordings.timelineWordAlternatives)
        val withSameVocalist = QQLyricMatcher.rankRecordings(metadata, alternatives + sameVocalist)
        assertEquals(listOf(sameVocalist), withSameVocalist.ranked)
        assertEquals(listOf(theOtherVocalist, reissue, compatibleCover), withSameVocalist.timelineWordAlternatives)
        assertTrue(QQLyricMatcher.rankRecordings(metadata.copy(duration = 0), alternatives).timelineWordAlternatives.isEmpty())

        val live = qqItem(7, "無意識レクイエム (Live)", "あやぽんず*", 278)
        val liveDuet = qqItem(9, "無意識レクイエム (Live)", "あやぽんず*", 278, guest = "あよ")
        for (title in listOf(
            "無意識レクイエム (Live) あやぽんず* ver.",
            "無意識レクイエム (あやぽんず* Version) (Live)",
            "無意識レクイエム - あやぽんず* Version - Live",
        )) {
            assertEquals(
                listOf(live), QQLyricMatcher.rankMatches(metadata.copy(title = title), listOf(sameVocalist, liveDuet, live)),
            )
        }
        val namedVersion = qqItem(8, "無意識レクイエム (あやぽんず* ver.)", "あやぽんず*", 278)
        assertEquals(listOf(namedVersion), QQLyricMatcher.rankMatches(
            metadata.copy(title = "無意識レクイエム"), listOf(namedVersion),
        ))
    }

    @Test
    fun lyricSheetRanksLoadedFormatsWithAutomaticQualityBeforeMarkingTheActiveChoice() {
        val metadata = MediaMetadata(6, "Song", "", emptyList(), 90_000, MediaMetadata.Album(1, "Album"))
        val netEase = LyricData(
            source = LyricSource.NetEaseCloudMusic,
            lyricLine = LRCParser.parse("[00:05.00]First verse\n[00:30.00]Second verse\n[01:10.00]Chorus", null),
        )
        val recording = QQSong(metadata.lyricStorageKey(), "42", "Song", "Artist", "Album", 90)
        val sparseQrc = LyricData(
            isVerbatim = true,
            source = LyricSource.QQMusic,
            lyricLine = QRCParser.parse("[1000,900]First(1000,450) line(1450,450)", null),
            qqSongId = recording.qid,
        )
        val lateAppleLine = LyricData(
            source = LyricSource.AM,
            lyricLine = LRCParser.parse("[03:00.00]Different recording\n[03:30.00]Second verse", null),
        )
        val variants = listOf(lateAppleLine, sparseQrc, netEase)
        val winner = selectAutomaticLyric(variants, metadata.duration, metadata.nativeLyricSource())
        val rows = loadedLyricCandidates(metadata, variants, recording).resolveLyricCandidateRows(sparseQrc, recording.qid)

        assertEquals(lyricVariantOf(requireNotNull(winner)), rows.first().variant)
        assertEquals(listOf(LyricVariant.NeteaseLrc, LyricVariant.QqQrc, LyricVariant.AppleMusic), rows.map { it.variant })
        assertEquals(listOf(false, true, false), rows.map { it.isWordTimed })
        assertEquals(LyricVariant.QqQrc, rows.single { it.isSelected }.variant)
    }

    @Test
    fun lyricSheetCatalogPromotesTheVerifiedRecordingAndKeepsUnresolvedSearchOrder() {
        val unrelated = qqItem(1, "Other", "Another Artist", 180)
        val first = qqItem(2, "Song", "Artist", 180)
        val second = qqItem(3, "Song", "Artist", 180)
        val other = qqItem(4, "Another", "Artist", 180)
        val catalog = listOf(unrelated, second, other, first)

        val ambiguous = QQRecordingMatches(ranked = null, needsTimeline = listOf(first, second))
        assertEquals(listOf(second, first, unrelated, other), orderQQCatalogCandidates(catalog, ambiguous))
        assertEquals(listOf(first, second, unrelated, other), orderQQCatalogCandidates(catalog, ambiguous, "2"))

        val ranked = QQRecordingMatches(ranked = listOf(first, second))
        assertEquals(listOf(first, second, unrelated, other), orderQQCatalogCandidates(catalog, ranked))
        assertEquals(listOf(second, first, unrelated, other), orderQQCatalogCandidates(catalog, ranked, "3"))
        assertEquals(catalog, orderQQCatalogCandidates(catalog, QQRecordingMatches(ranked = null)))
    }

    @Test
    fun resolvedQqFormatsReplaceTheirCatalogRowAndTheCheckFollowsTheActiveFormat() {
        val metadata = MediaMetadata(6, "Song", "", emptyList(), 180_000, MediaMetadata.Album(1, "Album"))
        val line = LyricData(
            source = LyricSource.NetEaseCloudMusic,
            lyricLine = LRCParser.parse("[00:01.00]First line", null),
        )
        val recording = QQSong(metadata.lyricStorageKey(), "42", "Song", "Artist", "Album", 180)
        val qqLine = line.copy(source = LyricSource.QQMusic, qqSongId = recording.qid)
        val qqWords = qqLine.copy(
            isVerbatim = true,
            lyricLine = QRCParser.parse("[1000,900]First(1000,450) line(1450,450)", null),
        )
        fun catalog(id: Long) = LyricCandidate(
            key = "catalog:$id",
            source = LyricSource.QQMusic,
            title = "Song",
            artist = "Artist",
            album = "Album",
            coverUrl = "",
            durationMs = 180_000,
            qqSong = qqItem(id, "Song", "Artist", 180),
        )

        val matchingCatalog = catalog(42)
        val otherCatalog = catalog(99)
        val candidates = loadedLyricCandidates(metadata, listOf(line, qqLine, qqWords), recording) +
            listOf(matchingCatalog, otherCatalog)
        val netEaseSelected = candidates.resolveLyricCandidateRows(line, recording.qid)
        assertEquals(listOf(otherCatalog), netEaseSelected.filter { it.qqSong != null })
        assertEquals(setOf(LyricVariant.NeteaseLrc, LyricVariant.QqLrc, LyricVariant.QqQrc),
            netEaseSelected.mapNotNull { it.variant }.toSet())
        assertEquals(LyricVariant.NeteaseLrc, netEaseSelected.single { it.isSelected }.variant)
        val qqSelected = candidates.resolveLyricCandidateRows(qqWords, recording.qid)
        assertEquals(LyricVariant.QqQrc, qqSelected.single { it.isSelected }.variant)
        assertEquals(LyricVariant.QqLrc, candidates.resolveLyricCandidateRows(qqLine, recording.qid)
            .single { it.isSelected }.variant)

        val catalog = listOf(matchingCatalog, otherCatalog)
        val catalogSelected = catalog.resolveLyricCandidateRows(qqWords, recording.qid)
        assertEquals(matchingCatalog.key, catalogSelected.single { it.isSelected }.key)
        assertTrue(catalogSelected.single { it.isSelected }.isWordTimed)
        assertFalse(catalogSelected.single { it.key == otherCatalog.key }.isWordTimed)
        assertFalse(catalog.resolveLyricCandidateRows(qqLine, recording.qid)
            .single { it.isSelected }.isWordTimed)
        val withVerifiedCatalog = (candidates.filter { it.variant == LyricVariant.NeteaseLrc } +
            otherCatalog.copy(isWordTimed = true)).resolveLyricCandidateRows(line, recording.qid)
        assertEquals(LyricVariant.NeteaseLrc, withVerifiedCatalog.single { it.isSelected }.variant)
        assertTrue(withVerifiedCatalog.single { it.key == otherCatalog.key }.isWordTimed)
        assertEquals(otherCatalog.key, candidates.resolveLyricCandidateRows(qqWords.copy(qqSongId = "99"), recording.qid)
            .single { it.isSelected }.key)
        assertTrue(candidates.resolveLyricCandidateRows(qqWords.copy(qqSongId = null), recording.qid).none { it.isSelected })
        assertTrue(catalog.resolveLyricCandidateRows(createDefaultLyricData("Loading", source = LyricSource.Loading),
            recording.qid).none { it.isSelected })
    }

    @Test
    fun headerOffsetTagShiftsLrcYrcQrcAndTranslationsConsistently() {
        val lrc = LRCParser.parse(
            "[offset:500]\n[00:02.00]主歌第一句",
            "[offset:0]\n[00:01.50]First verse",
        )
        val lrcLine = lrc.lines.single() as SyncedLine
        assertEquals(1_500, lrcLine.start)
        assertEquals("First verse", lrcLine.translation)

        val qrc = QRCParser.parse(
            "[offset:-300]\n[1000,600]唱(1000,300)词(1300,300)",
            "[offset:0]\n[00:01.30]Translated",
        )
        val qrcLine = qrc.lines.single() as KaraokeLine.MainKaraokeLine
        assertEquals(1_300, qrcLine.start)
        assertEquals(1_900, qrcLine.end)
        assertEquals("Translated", qrcLine.translation)

        val yrc = YRCParser.parse(
            "[offset:200]\n[1000,500](1000,500,0)字",
            "[00:00.80]Word",
        )
        val yrcLine = yrc.lines.single() as KaraokeLine.MainKaraokeLine
        assertEquals(800, yrcLine.start)
        assertEquals(1_300, yrcLine.end)
        assertEquals("Word", yrcLine.translation)
    }

    private fun qqItem(
        id: Long,
        title: String,
        singer: String,
        interval: Long,
        subtitle: String = "",
        album: String = "",
        mid: String = "mid$id",
        mediaMid: String = "",
        guest: String? = null,
        additionalGuests: List<String> = emptyList(),
    ): SearchResult.Request.Data.Body.ItemSong = Gson().fromJson(
        """{
            "id": $id,
            "mid": ${Gson().toJson(mid)},
            "name": ${Gson().toJson(title)},
            "title": ${Gson().toJson(title)},
            "subtitle": ${Gson().toJson(subtitle)},
            "interval": $interval,
            "file": {"media_mid": ${Gson().toJson(mediaMid)}},
            "singer": ${Gson().toJson((listOfNotNull(singer, guest) + additionalGuests).mapIndexed { index, artist ->
                mapOf("id" to index + 1, "name" to artist)
            })},
            "album": {"id": 1, "mid": "a1", "name": ${Gson().toJson(album)}, "pmid": "", "subtitle": "", "time_public": "", "title": ${Gson().toJson(album)}}
        }""",
        SearchResult.Request.Data.Body.ItemSong::class.java,
    )
}
