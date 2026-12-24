package com.ljyh.mei.utils.lyric

import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LyricPrioritySettingsTest {
    @Test
    fun defaultPriorityOrderIsCompleteAndMatchesProductOrder() {
        assertEquals(
            listOf(
                LyricVariant.AppleMusic,
                LyricVariant.NeteaseYrc,
                LyricVariant.QqQrc,
                LyricVariant.ProviderQrc,
                LyricVariant.NeteaseLrc,
                LyricVariant.QqLrc,
                LyricVariant.ProviderLrc,
            ),
            LyricVariant.DefaultPriorityOrder,
        )
        assertEquals(LyricVariant.entries.toSet(), LyricVariant.DefaultPriorityOrder.toSet())
    }

    @Test
    fun customOrderRoundTripsThroughOverridesEncoding() {
        val custom = listOf(
            LyricVariant.QqQrc,
            LyricVariant.AppleMusic,
            LyricVariant.ProviderQrc,
            LyricVariant.NeteaseYrc,
            LyricVariant.ProviderLrc,
            LyricVariant.NeteaseLrc,
            LyricVariant.QqLrc,
        )

        assertEquals(
            mapOf("netease" to custom),
            decodeLyricVariantOverrides(encodeLyricVariantOverrides(mapOf("netease" to custom))),
        )
        assertEquals(emptyMap<String, List<LyricVariant>>(), decodeLyricVariantOverrides(null))
    }

    @Test
    fun normalizationAlwaysRestoresEveryVariantOnce() {
        val decoded = normalizeLyricVariantOrder(listOf(LyricVariant.QqQrc, LyricVariant.QqQrc))

        assertEquals(LyricVariant.entries.toSet(), decoded.toSet())
        assertEquals(decoded.distinct(), decoded)
        assertEquals(LyricVariant.DefaultPriorityOrder, decoded)
        val fromJson = decodeLyricVariantOverrides("""{"netease":["unknown","QqQrc","QqQrc"]}""")["netease"]
        assertEquals(LyricVariant.DefaultPriorityOrder, fromJson)
    }

    @Test
    fun onlyConfiguredSourcesHaveAnOrder() {
        val global = LyricVariant.DefaultPriorityOrder
        val override = listOf(
            LyricVariant.ProviderQrc,
            LyricVariant.AppleMusic,
            LyricVariant.NeteaseYrc,
            LyricVariant.QqQrc,
            LyricVariant.NeteaseLrc,
            LyricVariant.QqLrc,
            LyricVariant.ProviderLrc,
        )
        val state = LyricPrioritySettingsState(
            sourceOverrides = mapOf("netease" to override),
        )

        assertEquals(override.filterNot { it.source == LyricSource.Provider }, state.orderFor("netease"))
        assertEquals(null, state.orderFor("qqmusic"))
        assertEquals(null, state.orderFor(null))

        val overrides = mapOf("netease" to override, "local" to global)
        assertEquals(overrides, decodeLyricVariantOverrides(encodeLyricVariantOverrides(overrides)))
        assertEquals(emptyMap<String, List<LyricVariant>>(), decodeLyricVariantOverrides("{broken"))
    }

    @Test
    fun nativeRulesHideAliasesAndRetainTheVisibleOrder() {
        for (id in listOf("netease", "qqmusic")) {
            val order = sourceOrder(id)
            assertEquals(5, order.size)
            assertEquals(order, sourceOrder(id, normalizeLyricVariantOrder(order)))
        }
        assertEquals(LyricVariant.QqQrc, sourceOrder("qqmusic").first())
        assertEquals(LyricVariant.ProviderQrc, sourceOrder("other").first())
    }

    @Test
    fun incompleteCandidatesCannotCreateComparisonCycles() {
        fun sample(source: LyricSource, count: Int) = wordTimed(source).copy(
            lyricLine = QRCParser.parse((0 until count).joinToString("\n") {
                val start = it * 7000
                "[$start,1000]First($start,500) line(${start + 500},500)"
            }, null),
        )
        val a = sample(LyricSource.AM, 5)
        val b = sample(LyricSource.NetEaseCloudMusic, 7)
        val c = sample(LyricSource.QQMusic, 10)
        val songs = listOf(a, b, c)
        for (x in songs) for (y in songs - x) {
            val ordered = listOf(x, y) + (songs - x - y)
            assertSame(b, selectAutomaticLyric(ordered, 70_000, priorityOrder = LyricVariant.DefaultPriorityOrder))
        }
    }

    @Test
    fun configuredOrderSelectsAmongEquivalentWordTimedSources() {
        val apple = wordTimed(LyricSource.AM)
        val netease = wordTimed(LyricSource.NetEaseCloudMusic)
        val qq = wordTimed(LyricSource.QQMusic)
        val provider = wordTimed(LyricSource.Provider)
        val candidates = listOf(provider, qq, netease, apple)

        assertSame(apple, selectAutomaticLyric(candidates, 10_000))

        val qqFirst = listOf(
            LyricVariant.QqQrc,
            LyricVariant.NeteaseYrc,
            LyricVariant.ProviderQrc,
            LyricVariant.AppleMusic,
            LyricVariant.QqLrc,
            LyricVariant.NeteaseLrc,
            LyricVariant.ProviderLrc,
        )
        assertSame(qq, selectAutomaticLyric(candidates, 10_000, priorityOrder = qqFirst))

        val providerFirst = listOf(
            LyricVariant.ProviderQrc,
            LyricVariant.QqQrc,
            LyricVariant.NeteaseYrc,
            LyricVariant.AppleMusic,
            LyricVariant.QqLrc,
            LyricVariant.NeteaseLrc,
            LyricVariant.ProviderLrc,
        )
        assertSame(provider, selectAutomaticLyric(candidates, 10_000, priorityOrder = providerFirst))
    }

    @Test
    fun lineFirstRuleWinsUnlessTheSharedLinesAreClearlyOffTime() {
        fun lines(source: LyricSource, shift: Int) = LyricData(
            isVerbatim = false, source = source,
            lyricLine = LRCParser.parse((0..8).joinToString("\n") {
                "[00:%02d.00]A distinct melody number %d".format(java.util.Locale.ROOT, 5 * it + shift, it)
            }, null),
        )
        val native = lines(LyricSource.NetEaseCloudMusic, 1)
        val aligned = lines(LyricSource.QQMusic, 1)
        val late = lines(LyricSource.QQMusic, 4)
        val order = listOf(LyricVariant.QqLrc, LyricVariant.NeteaseLrc)
        assertSame(aligned, selectAutomaticLyric(listOf(native, aligned), 50_000, native.source, order))
        assertSame(native, selectAutomaticLyric(listOf(native, late), 50_000, native.source, order))
        val words = wordTimed(LyricSource.NetEaseCloudMusic)
        val line = aligned.copy(lyricLine = LRCParser.parse("[00:01.00]First line", null))
        assertSame(line, selectAutomaticLyric(listOf(words, line), 8_000, words.source,
            listOf(LyricVariant.QqLrc, LyricVariant.NeteaseYrc)))
    }

    @Test
    fun loadingLowerRankedCandidateDoesNotFlashOverHigherCachedLyric() {
        val apple = wordTimed(LyricSource.AM)
        val netease = wordTimed(LyricSource.NetEaseCloudMusic)
        val order = listOf(
            LyricVariant.AppleMusic,
            LyricVariant.NeteaseYrc,
            LyricVariant.QqQrc,
            LyricVariant.NeteaseLrc,
            LyricVariant.QqLrc,
        )
        assertSame(
            apple,
            selectPreferredLyricUpdate(
                current = apple,
                candidate = netease,
                preferredSource = null,
                sourcesFinished = false,
                alignmentFinished = true,
                durationMs = 10_000,
                nativeSource = LyricSource.NetEaseCloudMusic,
                priorityOrder = order,
            ),
        )
    }

    private fun wordTimed(source: LyricSource): LyricData = LyricData(
        isVerbatim = true,
        source = source,
        lyricLine = QRCParser.parse("[1000,1000]First(1000,500) line(1500,500)", null),
    )
}
