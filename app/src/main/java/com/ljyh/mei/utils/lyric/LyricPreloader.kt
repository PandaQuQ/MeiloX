package com.ljyh.mei.utils.lyric

import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.availableLrc
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.di.repository.QQSongRepository
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.source.core.SourceRouter
import com.ljyh.mei.source.lyrics.LyricRepository
import com.ljyh.mei.source.lyrics.nativeLyricIdentity
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import com.ljyh.mei.ui.model.LyricVariant
import com.ljyh.mei.utils.DownloadLyrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private const val DownloadLyricTimeoutMillis = 8_000L
private const val DownloadSourceTimeoutMillis = 7_000L
private const val PreloadSourceTimeoutMillis = 8_000L
private const val QQCacheReadTimeoutMillis = 250L
private const val QQDecodeAllowanceMillis = 250L

/**
 * 歌词预加载器
 *
 * 独立于 [LyricManager] 运行，提前拉取下一首歌曲的歌词到内存缓存。
 * 所有网络请求使用私有方法，绝不更新共享 StateFlow，因此不会干扰当前歌词展示。
 */
@Singleton
class LyricPreloader @Inject constructor(
    private val repository: LyricRepository,
    private val qqSongRepository: QQSongRepository,
    private val sourceRouter: SourceRouter,
    private val duetDetector: DuetDetector,
    private val prioritySettingsStore: LyricPrioritySettingsStore,
) {
    private val TAG = "LyricPreloader"

    /**
     * 预加载指定歌曲的歌词
     *
     * @param metadata 歌曲元数据
     * @return 合并后的歌词数据，失败或无需预加载时返回 null
     */
    suspend fun preload(
        metadata: MediaMetadata,
        preferredSource: LyricSource? = null,
        preferredVariant: LyricVariant? = null,
        preferredQQSong: QQSong? = null,
    ): LyricData? = fetch(metadata, LyricRequest.Preload, preferredSource, preferredVariant, preferredQQSong)

    /** Download tags use the same lyric sources without populating the shared preload cache. */
    suspend fun downloadLyrics(metadata: MediaMetadata): String? = withTimeoutOrNull(DownloadLyricTimeoutMillis) {
        fetch(metadata, LyricRequest.Download)?.let(DownloadLyrics::forTag)
    }

    private suspend fun fetch(
        metadata: MediaMetadata,
        request: LyricRequest,
        preferredSource: LyricSource? = null,
        preferredVariant: LyricVariant? = null,
        preferredQQSong: QQSong? = null,
    ): LyricData? = try {
        fetchAndMerge(metadata, request, preferredSource, preferredVariant, preferredQQSong)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        Timber.tag(TAG).w(error, "Unable to preload lyrics for %s", metadata.lyricStorageKey())
        null
    }

    private suspend fun fetchAndMerge(
        metadata: MediaMetadata,
        request: LyricRequest,
        preferredSource: LyricSource?,
        preferredVariant: LyricVariant?,
        preferredQQSong: QQSong?,
    ): LyricData? {
        val allowPrivate = request.allowsPrivate(metadata.trackRef)
        // Keep completed source results available for ranking before the download deadline.
        val timeout = if (request == LyricRequest.Download) DownloadSourceTimeoutMillis else PreloadSourceTimeoutMillis
        val songId = metadata.lyricStorageKey()
        val pin = preferredQQSong?.takeIf { preferredSource == LyricSource.QQMusic && it.id == songId }
        val nativeNetEaseId = nativeLyricIdentity(metadata)
        val selectNetEase = preferredSource == null || preferredSource == LyricSource.NetEaseCloudMusic
        suspend fun fetchNetEase(id: String, allowPrivate: Boolean): Pair<Lyric, List<LyricData>>? {
            val raw = (repository.getLyricV1(id, allowPrivate) as? Resource.Success)?.data ?: return null
            val variants = withContext(Dispatchers.Default) {
                buildLyricVariants(listOf(LyricSourceData.NetEase(raw)))
            }
            return raw to variants
        }

        val (legacy, provider) = coroutineScope {
            val identity = async {
                if (selectNetEase || preferredSource == LyricSource.AM) {
                    sourceOrNull("NetEase lyric identity", timeout) { repository.neteaseId(metadata) }
                } else null
            }
            val netDeferred = async {
                if (selectNetEase) {
                    sourceOrNull("NetEase lyrics", timeout) {
                        identity.await()?.let { fetchNetEase(it, allowPrivate) }
                    }
                } else null
            }
            val amDeferred = async {
                if (preferredSource == null || preferredSource == LyricSource.AM) {
                    sourceOrNull("AM lyrics", timeout) {
                        identity.await()?.let { (repository.getAMLLyric(it) as? Resource.Success)?.data }
                    }
                } else null
            }
            val providerDeferred = async {
                if ((preferredSource == null || preferredSource == LyricSource.Provider) &&
                    metadata.trackRef.providerId !in setOf(ProviderIds.NETEASE, ProviderIds.LOCAL) &&
                    (metadata.trackRef.providerId != "qqmusic" || preferredSource == LyricSource.Provider)
                ) {
                    sourceOrNull("provider lyrics", timeout) { sourceRouter.lyrics(metadata.trackRef) }
                } else null
            }
            val qqDeferred = async {
                if (preferredSource == null || preferredSource == LyricSource.QQMusic) {
                    sourceOrNull("QQ lyrics", timeout) {
                        val requestTimeout = timeout - QQDecodeAllowanceMillis
                        if (pin != null) {
                            repository.fetchQQLyrics(pin, requestTimeout)
                        } else {
                            val fallback = sourceOrNull("QQ lyric cache", QQCacheReadTimeoutMillis) {
                                qqSongRepository.getQQSong(songId).firstOrNull()
                            }
                            repository.findQQLyrics(
                                metadata, requestTimeout - QQCacheReadTimeoutMillis, fallback,
                                nativeLineReference = reference@{
                                    if (nativeNetEaseId != null) {
                                        val prepared = if (selectNetEase) netDeferred.await() else {
                                            fetchNetEase(nativeNetEaseId, allowPrivate = false)
                                        }
                                        val (raw, variants) = prepared ?: return@reference null
                                        if (raw.privateSession != null) return@reference null
                                        return@reference variants.firstOrNull { lyricVariantOf(it) == LyricVariant.NeteaseLrc }
                                            ?: variants.firstOrNull { lyricVariantOf(it) == LyricVariant.NeteaseYrc }
                                    }
                                    val providerId = metadata.trackRef.providerId
                                    if (providerId != ProviderIds.LOCAL && providerId != "qqmusic") {
                                        val providerLyrics = providerDeferred.await()
                                        if (providerLyrics != null) {
                                            val variants = withContext(Dispatchers.Default) {
                                                buildLyricVariants(listOf(LyricSourceData.Provider(providerLyrics)))
                                            }
                                            variants.firstOrNull { !it.isVerbatim }
                                                ?.takeIf(LyricData::hasUsableNativeLyricTimeline)
                                                ?.let { return@reference it }
                                            variants.firstOrNull { it.isVerbatim }
                                                ?.takeIf(LyricData::hasUsableNativeLyricTimeline)
                                                ?.let { return@reference it }
                                        }
                                        val nePrepared = if (selectNetEase) netDeferred.await() else null
                                        if (nePrepared != null && nePrepared.first.privateSession == null) {
                                            return@reference nePrepared.second.firstOrNull { lyricVariantOf(it) == LyricVariant.NeteaseLrc }
                                                ?: nePrepared.second.firstOrNull { lyricVariantOf(it) == LyricVariant.NeteaseYrc }
                                        }
                                    }
                                    null
                                },
                            )
                        }
                    }
                } else null
            }
            Triple(netDeferred.await(), amDeferred.await(), qqDeferred.await()) to providerDeferred.await()
        }
        val (netResult, ttml, qqMatch) = legacy
        val netEase = netResult?.first

        suspend fun resolveLyric(netease: Lyric?) = withContext(Dispatchers.Default) {
            val sources = buildList {
                provider?.let { add(LyricSourceData.Provider(it)) }
                ttml?.let { add(LyricSourceData.AM(it)) }
            }
            val roleTimeline = netease?.availableLrc
            val netVariants = if (netease != null) netResult?.second.orEmpty() else emptyList()
            val variants = (buildLyricVariants(sources) + netVariants + qqMatch?.variants.orEmpty())
                .filter { it.matchesLyricPreference(preferredSource, preferredVariant) }
            val durationMs = if (preferredSource == LyricSource.QQMusic) {
                qqMatch?.song?.duration?.takeIf { it > 0 }?.times(1_000L) ?: metadata.duration
            } else metadata.duration
            val selected = if (preferredVariant == null) {
                selectAutomaticLyric(
                    variants,
                    durationMs,
                    metadata.nativeLyricSource(),
                    prioritySettingsStore.settings.value.orderFor(metadata.trackRef.providerId),
                )
            } else variants.firstOrNull()
            when {
                selected != null && !roleTimeline.isNullOrBlank() &&
                    (selected.source == LyricSource.NetEaseCloudMusic || selected.source == LyricSource.QQMusic) ->
                    duetDetector.alignExisting(selected, roleTimeline)
                selected != null -> selected
                netease?.pureMusic == true && request == LyricRequest.Download ->
                    createDefaultLyricData("纯音乐，请欣赏", isPureMusic = true)
                else -> null
            }
        }
        val privateSession = netEase?.privateSession ?: return resolveLyric(netEase)
        if (allowPrivate && privateSession.isCurrentLyricSession()) {
            val merged = resolveLyric(netEase)
            if (privateSession.isCurrentLyricSession()) return merged?.forLyricSession(privateSession)
        }
        return resolveLyric(null)
    }

    private suspend fun <T> sourceOrNull(source: String, timeout: Long, load: suspend () -> T?): T? = try {
        withTimeoutOrNull(timeout) { load() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Timber.tag(TAG).w(error, "Unable to load %s", source)
        null
    }
}

internal enum class LyricRequest {
    Playback, Preload, Download;

    fun allowsPrivate(track: TrackRef): Boolean = this != Preload && track.providerId == ProviderIds.NETEASE
}
