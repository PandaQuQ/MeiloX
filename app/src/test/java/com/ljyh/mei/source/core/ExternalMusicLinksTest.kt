package com.ljyh.mei.source.core

import android.content.Intent
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.repeatOnLifecycle
import com.ljyh.mei.source.api.*
import com.ljyh.mei.source.script.PluginManifest
import com.ljyh.mei.source.script.SourceCatalogInvalidatedException
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalMusicLinksTest {
    private val song = "https://y.music.163.com/m/song?id=3334010915&uct2=abc%2F%3D%3D&fx-wechatnew=t1"

    @Test fun acceptsDesktopMobileAndFragmentLinks() {
        for (kind in listOf("song", "playlist", "album", "artist")) {
            for (url in listOf("https://music.163.com/$kind?id=1", "http://y.music.163.com/m/$kind/?id=2",
                "https://music.163.com/#/$kind?id=3", "https://music.163.com#$kind?id=4")) {
                val links = ExternalMusicLinks()
                links.receive(Intent.ACTION_VIEW, url)
                assertEquals(url, links.pendingViewUrl)
            }
        }
    }

    @Test fun normalizedOriginPreservesEncodedPathQueryAndFragment() {
        val links = ExternalMusicLinks()
        val suffix = "/m/song?id=42&empty=&q=a%2Bb+'#/%E6%AD%8C"
        links.receive(Intent.ACTION_VIEW, "HTtPS://Y.MUSIC.163.COM:443$suffix")
        assertEquals("https://y.music.163.com$suffix", links.pendingViewUrl)
        links.receive(Intent.ACTION_VIEW, "HtTp://ST.MUSIC.163.COM:80/listen-together/invite?x=1#")
        assertEquals("http://st.music.163.com/listen-together/invite?x=1#", links.pendingViewUrl)
    }

    @Test fun bundledProviderOwnsEachDeclaredOrigin() {
        ZipFile(File("src/main/assets/music-sources/netease.meisource")).use { archive ->
            val manifest = archive.getInputStream(archive.getEntry("manifest.json")).bufferedReader().use {
                PluginManifest.parse(it.readText())
            }
            assertTrue(manifest.linkHosts.containsAll(listOf("music.163.com", "st.music.163.com", "y.music.163.com")))
        }
    }

    @Test fun explicitIntentsCannotPassOtherActionsOriginsOrClipboardText() {
        val links = ExternalMusicLinks()
        links.receive(Intent.ACTION_SEND, song)
        links.receive(Intent.ACTION_VIEW, song, Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        for (url in listOf(null, "", "file://music.163.com/song?id=1", "https://music.163.com.example.org/song?id=42",
            "https://music.163.com@example.org/song", "https://example.org@music.163.com/song", "https://music.163.com:444/song",
            "http://music.163.com:443/song", "https://music.163.com:80/song", "https://@music.163.com/song", "https://music.163.com:/song",
            "https://music.163.com/", "https://music.163.com/user/home?id=1", "https://music.163.com/st/platform/bind",
            "https://music.163.com/#/user/binding", "https://music.163.com/songlist?id=1", "https://y.music.163.com/m/mv?id=1",
            "https://music.163.com/user/#/song?id=1", "https://st.music.163.com/listen-together-news/share?roomId=1&inviterId=2",
            "https://st.music.163.com/m/song?id=1", "two links: $song $song", "$song%", song + "a".repeat(8192))) {
            links.receive(Intent.ACTION_VIEW, url)
            assertNull(links.pendingViewUrl)
            assertFalse(links.receivedView.value)
        }
    }

    @Test fun stoppingWhileExpandingDoesNotReplayAnAlreadyQueuedTrack() = runTest {
        val links = ExternalMusicLinks()
        links.receive(Intent.ACTION_VIEW, song)
        val collector = launch {
            links.collectPending { request, _ ->
                (request as ExternalMusicLinks.Request.View).queued = true
                awaitCancellation()
            }
        }
        runCurrent()
        assertNull(links.pendingViewUrl)
        collector.cancelAndJoin()
        val opened = mutableListOf<ExternalMusicLinks.Request>()
        backgroundScope.launch { links.collectPending { request, _ -> opened += request } }
        runCurrent()
        assertTrue(opened.isEmpty())
        links.receive(Intent.ACTION_VIEW, song)
        runCurrent()
        assertEquals(1, opened.size)
    }

    private class Owner(override val id: String, host: String) : MusicProvider, SourceLinkCapability {
        override val displayName = id
        override val capabilities = setOf(SourceCapability.LINKS)
        override val linkHosts = setOf(host)
        val calls = mutableListOf<String>()
        override suspend fun resolveLink(url: String): SourceLinkTarget? { calls += url; return null }
    }

    private fun router(vararg providers: MusicProvider) = SourceLinkRouter(
        SourceRouter(ProviderRegistry(providers.toList())),
        SourcePreferences(object : DataStore<Preferences> {
            override val data = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = error("unexpected write")
        }),
    )

    @Test fun linkedTrackRetriesOnlyOneCatalogRefreshAndNeverChangesAccounts() = runTest {
        val ref = TrackRef("music", "42")
        val track = Track(ref, "Song", emptyList())
        var calls = 0
        var invalidate: () -> Unit = {}
        val provider = object : MusicProvider, CatalogCapability, AccountRevisionCapability {
            override val id = ref.providerId
            override val displayName = id
            override val capabilities = setOf(SourceCapability.TRACK)
            override val accountRevision = MutableStateFlow("first")
            override suspend fun search(query: String, page: PageRequest): SourcePage<Track> = error("unexpected search")
            override suspend fun getTrack(ref: TrackRef): Track {
                calls++
                invalidate()
                return track
            }
        }
        val link = OwnedSourceLink(provider, SourceLinkTarget.Content(ref), "first")
        val router = router(provider)
        invalidate = { if (calls == 1) throw SourceCatalogInvalidatedException() }
        assertEquals(track, router.loadTrack(link))
        assertEquals(2, calls)
        invalidate = { throw SourceCatalogInvalidatedException() }
        assertNull(router.loadTrack(link))
        assertEquals(4, calls)
        invalidate = {
            provider.accountRevision.value = "second"
            throw SourceCatalogInvalidatedException()
        }
        assertNull(router.loadTrack(link))
        assertEquals(5, calls)
    }

    @Test fun singleUrlIsNotScannedForMoreCandidates() = runTest {
        val music = Owner("music", "music.163.com")
        val other = Owner("other", "example.org")
        val router = router(music, other)
        val url = "https://music.163.com/song?name=it's&id=42&text='https://example.org/song"
        assertNull(router.resolveUrl(url))
        assertEquals(listOf(url), music.calls)
        assertTrue(other.calls.isEmpty())
        router.resolve("clipboard text $url")
        assertEquals(listOf("https://example.org/song"), other.calls)
    }

    @Test fun sameUrlWarmClickSupersedesColdClickWaitingForPlayer() = runTest {
        val links = ExternalMusicLinks()
        val playerReady = CompletableDeferred<Unit>()
        val active = mutableListOf<() -> Boolean>()
        val played = mutableListOf<String>()
        links.receive(Intent.ACTION_VIEW, song)
        backgroundScope.launch {
            links.collectPending { request, current ->
                active += current
                playerReady.await()
                if (current()) played += (request as ExternalMusicLinks.Request.View).url
            }
        }
        runCurrent()
        assertTrue(active.single()())
        assertTrue(played.isEmpty())
        links.receive(Intent.ACTION_VIEW, song)
        assertFalse(active.single()())
        runCurrent()
        assertEquals(2, active.size)
        playerReady.complete(Unit)
        runCurrent()
        assertEquals(listOf(song), played)
        assertNull(links.pendingViewUrl)
    }

    @Test fun externalClickSupersedesConfirmedClipboardAndDismissesEvenAfterCompletion() = runTest {
        val links = ExternalMusicLinks()
        val target = SourceLinkTarget.Content(TrackRef("music", "123"))
        val clip = OwnedSourceLink(Owner("music", "music.163.com"), target, null)
        val gate = CompletableDeferred<Unit>()
        val opened = mutableListOf<ExternalMusicLinks.Request>()
        links.confirmClipboard(clip)
        backgroundScope.launch {
            links.collectPending { request, current ->
                if (request is ExternalMusicLinks.Request.Clipboard) gate.await()
                if (current()) opened += request
            }
        }
        runCurrent()
        links.receive(Intent.ACTION_VIEW, song)
        runCurrent()
        assertNull(links.pendingViewUrl)
        gate.complete(Unit)
        links.confirmClipboard(clip) // A stale dialog callback cannot take ownership back.
        runCurrent()
        assertTrue(links.receivedView.value)
        assertEquals(song, (opened.single() as ExternalMusicLinks.Request.View).url)
    }

    @Test fun stoppedRequestCannotCompleteAfterSaveAndConsumedRequestDoesNotReplay() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry.createUnsafe(this) }
            val original = ExternalMusicLinks()
            val gate = CompletableDeferred<Unit>()
            val opened = mutableListOf<String>()
            original.receive(Intent.ACTION_VIEW, song)
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            val collector = launch {
                owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    original.collectPending { request, _ -> gate.await(); opened += (request as ExternalMusicLinks.Request.View).url }
                }
            }
            runCurrent()
            val saved = original.pendingViewUrl
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            gate.complete(Unit)
            runCurrent()
            assertTrue(opened.isEmpty())
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            collector.join()
            val restored = ExternalMusicLinks()
            restored.receive(Intent.ACTION_VIEW, saved)
            backgroundScope.launch { restored.collectPending { request, _ -> opened += (request as ExternalMusicLinks.Request.View).url } }
            runCurrent()
            assertEquals(listOf(song), opened)
            val next = ExternalMusicLinks()
            next.receive(Intent.ACTION_VIEW, restored.pendingViewUrl)
            assertNull(next.pendingViewUrl)
        } finally { Dispatchers.resetMain() }
    }
}
