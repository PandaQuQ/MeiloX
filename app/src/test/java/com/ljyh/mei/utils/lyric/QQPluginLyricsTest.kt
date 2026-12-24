package com.ljyh.mei.utils.lyric

import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.source.lyrics.verifiedQQTrack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QQPluginLyricsTest {
    private val mid = "SampleTrack"
    private val pinned = QQSong("local", stableQQPluginSongId(mid).toString(), "Title", "Artist", "", 180, mid)

    @Test
    fun legacyPluginBindingResolvesBeforeUsingTheBuiltInApi() = runBlocking {
        assertEquals(42L, pinned.builtInId { assertEquals(mid, it); 42L })
        assertNull(pinned.builtInId { null })
        assertNull(pinned.builtInId { -1L })
        assertEquals(42L, pinned.copy(qid = "42").builtInId { error("already resolved") })
    }

    @Test
    fun detailMustIdentifyTheRequestedRecording() {
        val json = """{"code":0,"req":{"code":0,"data":{"track_info":{"mid":"SampleTrack","id":42}}}}"""
        assertEquals(42L, verifiedQQTrack(json, mid)?.get("id")?.asLong)
        assertNull(verifiedQQTrack(json, "Other"))
        assertNull(verifiedQQTrack(json.replace("42", "0"), mid))
        assertNull(verifiedQQTrack("{broken", mid))
    }

    @Test
    fun normalAndShortRequestsReserveFallbackTime() {
        for (total in listOf(300L, 900L, 3500L, 8000L, 15000L)) {
            assertTrue(qqPluginBudget(total) in 1 until total)
        }
    }

    @Test
    fun unexpectedErrorsDoNotExposeProviderDetails() {
        assertEquals("QQ Music source error", IllegalStateException("internal detail").toQQPluginFailureMessage())
    }
}
