package com.ljyh.mei.utils.lyric

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.ljyh.mei.constants.QqTimeout
import com.ljyh.mei.constants.QqTimeoutKey
import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.availableLrc
import com.ljyh.mei.data.model.isNeteasePlaceholderLrc
import com.ljyh.mei.data.model.qq.u.SearchResult
import com.ljyh.mei.data.model.room.CachedLyric
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.data.model.wordTimedRomanization
import com.ljyh.mei.data.model.wordTimedTranslation
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.source.lyrics.LyricRepository
import com.ljyh.mei.source.lyrics.nativeLyricIdentity
import com.ljyh.mei.di.repository.CachedLyricRepository
import com.ljyh.mei.di.repository.QQSongRepository
import com.ljyh.mei.ui.model.LyricCandidate
import com.ljyh.mei.ui.model.LyricData
import com.ljyh.mei.ui.model.LyricSource
import com.ljyh.mei.ui.model.LyricSourceData
import com.ljyh.mei.ui.model.LyricVariant
import com.ljyh.mei.utils.dataStore
import com.ljyh.mei.source.api.AccountRevisionCapability
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.api.TrackRefCodec
import com.ljyh.mei.source.core.BoundSourceFeatures
import com.ljyh.mei.source.core.SourceRouter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private const val LyricSourceTimeoutMs = 8_000L

/** Selects lyrics for the current recording as cached and online sources become available. */
@Singleton
class LyricManager @Inject constructor(
    private val repository: LyricRepository,
    private val qqSongRepository: QQSongRepository,
    private val cachedLyricRepository: CachedLyricRepository,
    private val duetDetector: DuetDetector,
    private val preloader: LyricPreloader,
    @ApplicationContext private val context: Context,
    private val sourceRouter: SourceRouter,
    private val prioritySettingsStore: LyricPrioritySettingsStore,
) {

    private val TAG = "LyricManager"
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // ==================== 状态暴露 ====================

    /** 当前歌词数据，UI 层通过 collectAsState 消费 */
    private val _lyricData =
        MutableStateFlow(createDefaultLyricData("歌词加载中", source = LyricSource.Loading))
    val lyricData: StateFlow<LyricData> = _lyricData.asStateFlow()

    /** QQ 音乐搜索结果，供手动选歌 sheet 使用 */
    private val _qqSearchResult = MutableStateFlow<Resource<List<SearchResult.Request.Data.Body.ItemSong>>>(Resource.Loading)
    val qqSearchResult = _qqSearchResult.asStateFlow()
    private var qqCatalogRanking: QQRecordingMatches? = null
    private val qqWordTimedRecordings = mutableSetOf<String>()
    private val probedQQCandidates = mutableMapOf<String, QQProbedCandidate>()

    private val _lyricCandidates = MutableStateFlow<List<LyricCandidate>>(emptyList())
    val lyricCandidates: StateFlow<List<LyricCandidate>> = _lyricCandidates.asStateFlow()

    private val _lyricOffsetMs = MutableStateFlow(0)
    val lyricOffsetMs: StateFlow<Int> = _lyricOffsetMs.asStateFlow()

    // Raw snapshots and caches never contain the display offset.
    private var rawLyricData = _lyricData.value
    private data class AvailableLyric(val data: LyricData, val quality: LyricQuality?)

    private val availableLyrics = mutableMapOf<LyricVariant, AvailableLyric>()
    private var preferredSource: LyricSource? = null
    private var preferredVariant: LyricVariant? = null
    private var settingsReady = false
    private val settingsMutex = Mutex()
    private val cacheMutex = Mutex()
    private val settingsCache = object : LinkedHashMap<String, SongLyricSettings>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SongLyricSettings>?): Boolean =
            size > 128
    }
    private var sourceSelectionGeneration = 0L
    private var searchGeneration = 0L
    private var qqRequestGeneration = 0L
    // A completed user search still owns the catalog rows for the current track.
    private var searchJob: Job? = null

    private data class SongLyricSettings(
        val offsetMs: Int = 0,
        val source: LyricSource? = null,
        val variant: LyricVariant? = null,
        val qqSong: QQSong? = null,
        val hasRecordingPreference: Boolean = false,
    ) {
        fun accepts(lyrics: LyricData): Boolean =
            lyrics.matchesLyricPreference(source, variant) &&
                (qqSong == null || lyrics.qqSongId == qqSong.qid)
    }

    // ==================== 当前歌曲状态 ====================

    /** 当前正在加载歌词的歌曲 ID，用于防止重复加载 */
    private var currentSongId: String? = null

    val songId: String? get() = currentSongId

    /** 当前歌词拉取协程 Job，切歌时 cancel */
    private var fetchJob: Job? = null

    /** Current QQ lyric request, including manually selected songs. */
    private var qqFetchJob: Job? = null

    /** Reject suspended merges from an earlier load, including an A -> B -> A switch. */
    private var loadGeneration = 0L

    // ==================== 歌词缓存 ====================

    /** 内存缓存，FIFO 淘汰，最多 5 首 */
    private val lyricCache = MutableStateFlow<Map<String, LyricData>>(emptyMap())
    private var lastPersistedLyric: CachedLyric? = null

    /** 预加载协程 Job */
    private var preloadJob: Job? = null
    private var preloadingSongId: String? = null

    private data class PreparedLyrics(val raw: LyricSourceData, val variants: List<LyricData>)

    private data class SourceResults(
        val generation: Long = 0,
        val selection: Long = 0,
        val netease: Resource<PreparedLyrics> = Resource.Loading,
        val qq: Resource<PreparedLyrics> = Resource.Loading,
        val apple: Resource<PreparedLyrics> = Resource.Loading,
        val provider: Resource<PreparedLyrics> = Resource.Loading,
        val qqIdentityConflict: Boolean = false,
        val ruleRevision: Long = 0,
    ) {
        val neteaseLyric: Lyric?
            get() = ((netease as? Resource.Success)?.data?.raw as? LyricSourceData.NetEase)?.lyric
    }

    private val sourceResults = MutableStateFlow(SourceResults())

    init {
        scope.launch {
            // A QQ account change invalidates in-flight results and the open search sheet.
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            sourceRouter.registry.providers.map { providers ->
                providers.firstOrNull { it.id == "qqmusic" }
            }.distinctUntilChanged().transformLatest { provider ->
                val revisions = (provider as? AccountRevisionCapability)?.accountRevision ?: flowOf(null)
                revisions.collect { emit(provider to it) }
            }.distinctUntilChanged().drop(1).collect {
                preloadJob?.cancel()
                lyricCache.update { cache -> cache.filterValues { !it.fromQQPlugin } }
                val metadata = lastMetadata ?: return@collect
                if (currentSongId == null) return@collect
                searchJob?.cancel()
                searchJob = null
                loadLyrics(metadata, forceReload = true)
            }
        }
        scope.launch {
            var previous: LyricPrioritySettingsState? = null
            prioritySettingsStore.settings.collect { settings ->
                val prior = previous
                previous = settings
                val id = lastMetadata?.trackRef?.providerId
                val currentRuleChanged = id != null && prior?.orderFor(id) != settings.orderFor(id)
                if (prior != null && prior != settings) {
                    preloadJob?.cancel()
                    lyricCache.update { cache ->
                        val activeId = currentSongId
                        if (activeId != null && !currentRuleChanged) {
                            cache[activeId]?.let { mapOf(activeId to it) }.orEmpty()
                        } else emptyMap()
                    }
                }
                if (currentRuleChanged) {
                    sourceResults.update { it.copy(ruleRevision = it.ruleRevision + 1) }
                }
            }
        }
        scope.launch {
            sourceResults.collectLatest { results ->
                try {
                    mergeAndApply(results)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w(error, "Unable to update lyric selection")
                }
            }
        }
    }

    // ==================== 公开 API ====================

    /**
     * 为指定歌曲加载歌词
     *
     * 流程：
     * 1. 检查缓存（内存 → Room）
     * 2. 并行拉取网易云、AM、QQ 三源
     * 3. 通过 combine → mergeAndApply 渐进式更新歌词
     *
     * @param metadata 歌曲元数据
     * @param forceReload 是否强制重新拉取，true 时跳过缓存和 currentSongId 拦截
     */
    fun loadLyrics(metadata: MediaMetadata, forceReload: Boolean = false) {
        val songId = metadata.lyricStorageKey()
        val previous = lastMetadata
        val metadataHydrated = previous != null && (
            previous.duration <= 0 && metadata.duration > 0 ||
                previous.artists.all { it.name.isBlank() } && metadata.artists.any { it.name.isNotBlank() } ||
                previous.title.isBlank() && metadata.title.isNotBlank()
            )
        if (!forceReload && currentSongId == songId && !metadataHydrated) return

        val keepCatalogSearch = currentSongId == songId && searchJob != null
        if (!keepCatalogSearch) {
            searchJob?.cancel()
            searchJob = null
            searchGeneration++
            _qqSearchResult.value = Resource.Loading
            qqCatalogRanking = null
        }
        currentSongId = songId
        lastMetadata = metadata
        fetchJob?.cancel()
        qqFetchJob?.cancel()
        qqFetchJob = null
        if (preloadingSongId == songId) preloadJob?.cancel()
        val generation = ++loadGeneration
        lastPersistedLyric = null
        val initialSelection = ++sourceSelectionGeneration
        qqRequestGeneration++
        sourceResults.value = SourceResults(generation, initialSelection)
        currentQQSong = null
        automaticQQRecordingId = null
        availableLyrics.clear()
        if (!keepCatalogSearch) {
            qqWordTimedRecordings.clear()
            probedQQCandidates.clear()
        }
        _lyricCandidates.value = emptyList()

        val knownSettings = settingsCache[songId]
        settingsReady = knownSettings != null
        preferredSource = knownSettings?.source
        preferredVariant = knownSettings?.variant
        _lyricOffsetMs.value = knownSettings?.offsetMs ?: 0
        val memory = if (!forceReload) lyricCache.value[songId] else null
        publishRawLyricData(memory?.takeIf { knownSettings?.accepts(it) == true }
            ?: createDefaultLyricData("歌词加载中", source = LyricSource.Loading))

        fetchJob = scope.launch {
            val settings = settingsMutex.withLock { readSettings(songId) }
            if (!isCurrentLoad(songId, generation)) return@launch
            settingsReady = true
            preferredSource = settings.source
            preferredVariant = settings.variant
            currentQQSong = settings.qqSong
            _lyricOffsetMs.value = settings.offsetMs
            val usableMemory = memory?.takeIf(settings::accepts)
            publishRawLyricData(usableMemory ?: createDefaultLyricData("歌词加载中", source = LyricSource.Loading))
            rememberLoadedCandidate(metadata, usableMemory, generation, initialSelection)

            if (!forceReload) {
                val cached = readCachedLyrics(metadata, settings)
                if (!isCurrentLoad(songId, generation)) return@launch
                lastPersistedLyric = cached?.row
                cached?.data?.takeIf { initialSelection == sourceSelectionGeneration }?.let { data ->
                    if (settings.accepts(data)) {
                        if (data.source == LyricSource.QQMusic) currentQQSong = cached.recording
                        val selected = selectPreferredLyricUpdate(
                            rawLyricData, data, preferredSource,
                            sourcesFinished = false, alignmentFinished = false,
                            preferredVariant = preferredVariant,
                            durationMs = metadata.duration, nativeSource = metadata.nativeLyricSource(),
                            priorityOrder = priorityOrderFor(metadata),
                        )
                        if (selected !== rawLyricData) {
                            publishRawLyricData(selected)
                            cacheLyrics(songId, selected)
                        }
                        rememberLoadedCandidate(metadata, data, generation, initialSelection)
                    }
                }
            }

            if (!isCurrentLoad(songId, generation)) return@launch
            launch nativeLyrics@ {
                val identity = repository.neteaseId(metadata)
                if (!isCurrentLoad(songId, generation)) return@nativeLyrics
                if (identity != null) {
                    launch { fetchNetEaseLyric(identity, songId, generation, LyricRequest.Playback.allowsPrivate(metadata.trackRef)) }
                    launch { fetchAMLLyric(identity, songId, generation) }
                } else {
                    val unavailable = Resource.Error("No matching lyric identity")
                    sourceResults.update { it.copy(netease = unavailable, apple = unavailable) }
                }
            }
            if (metadata.trackRef.providerId != ProviderIds.NETEASE && metadata.trackRef.providerId != ProviderIds.LOCAL &&
                (metadata.trackRef.providerId != "qqmusic" || preferredSource == LyricSource.Provider)
            ) {
                launch { loadProviderLyrics(metadata, songId, generation) }
            } else sourceResults.update { it.copy(provider = Resource.Error("No additional provider lyric")) }

            if (isCurrentLoad(songId, generation) && qqFetchJob == null) {
                loadQQLyrics(metadata, settingsCache[songId]?.qqSong)
            }
        }
    }

    private fun isCurrentLoad(songId: String, generation: Long): Boolean =
        currentSongId == songId && loadGeneration == generation

    private data class RestoredLyrics(val row: CachedLyric, val recording: QQSong?, val data: LyricData?)

    private suspend fun readCachedLyrics(metadata: MediaMetadata, settings: SongLyricSettings): RestoredLyrics? = try {
        val songId = metadata.lyricStorageKey()
        val row = cachedLyricRepository.get(songId).first()
        if (row == null) null else {
            val recording = if (row.sourceName == LyricSource.QQMusic.name) {
                settings.qqSong ?: qqSongRepository.getQQSong(songId).first()
            } else null
            val data = withContext(Dispatchers.Default) {
                row.restoreForTrack(metadata, recording, settings.qqSong != null,
                    allowLegacyQQ = !settings.hasRecordingPreference)
            }
            RestoredLyrics(row, recording, data)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Timber.tag(TAG).w(error, "Unable to read cached lyrics")
        null
    }

    private suspend fun LyricSourceData.prepare(): PreparedLyrics = withContext(Dispatchers.Default) {
        PreparedLyrics(this@prepare, buildLyricVariants(listOf(this@prepare)))
    }

    private suspend fun <T> Resource<T>.prepare(convert: (T) -> LyricSourceData): Resource<PreparedLyrics> =
        when (this) {
            Resource.Loading -> Resource.Loading
            is Resource.Error -> this
            is Resource.Success -> Resource.Success(convert(data).prepare())
        }

    private suspend fun loadProviderLyrics(metadata: MediaMetadata, songId: String, generation: Long) {
        val result = try {
            withTimeoutOrNull(LyricSourceTimeoutMs) { sourceRouter.lyrics(metadata.trackRef) }
                ?.let { Resource.Success(LyricSourceData.Provider(it).prepare()) }
                ?: Resource.Error("No provider lyrics")
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { Resource.Error("Provider lyrics unavailable") }
        if (isCurrentLoad(songId, generation)) sourceResults.update { it.copy(provider = result) }
    }

    /**
     * 拉取网易云歌词
     *
     */
    private suspend fun fetchNetEaseLyric(id: String, songId: String, generation: Long, allowPrivate: Boolean) {
        try {
            val response = withTimeoutOrNull(LyricSourceTimeoutMs) { repository.getLyricV1(id, allowPrivate) }
                ?: Resource.Error("NetEase lyrics timed out")
            val result = response.prepare { LyricSourceData.NetEase(it) }
            currentCoroutineContext().ensureActive()
            if (!isCurrentLoad(songId, generation)) return
            sourceResults.update { it.copy(netease = result) }
            val session = sourceResults.value.neteaseLyric?.privateSession ?: return
            try {
                session.awaitInvalidation()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (isCurrentLoad(songId, generation)) lastMetadata?.let { loadLyrics(it, forceReload = true) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "NetEase fetch error")
            if (isCurrentLoad(songId, generation)) {
                sourceResults.update { it.copy(netease = Resource.Error("NetEase fetch failed")) }
            }
        }
    }

    /**
     * 拉取 Apple Music TTML 逐字歌词
     *
     */
    private suspend fun fetchAMLLyric(id: String, songId: String, generation: Long) {
        try {
            val response = withTimeoutOrNull(LyricSourceTimeoutMs) { repository.getAMLLyric(id) }
                ?: Resource.Error("AML lyrics timed out")
            val result = response.prepare { LyricSourceData.AM(it) }
            currentCoroutineContext().ensureActive()
            if (isCurrentLoad(songId, generation)) sourceResults.update { it.copy(apple = result) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "AML fetch error")
            if (isCurrentLoad(songId, generation)) sourceResults.update { it.copy(apple = Resource.Error("AML fetch failed")) }
        }
    }

    private var currentQQSong: QQSong? = null
    private var automaticQQRecordingId: String? = null

    private fun loadQQLyrics(metadata: MediaMetadata, pinned: QQSong?) {
        val songId = metadata.lyricStorageKey()
        qqFetchJob?.cancel()
        val generation = loadGeneration
        val requestGeneration = ++qqRequestGeneration
        val searchToken = searchGeneration
        if (pinned != null) setQQRecording(metadata, pinned)
        sourceResults.update { it.copy(qq = Resource.Loading, qqIdentityConflict = false) }
        qqFetchJob = scope.launch {
            fun isCurrentRequest() = isCurrentLoad(songId, generation) &&
                requestGeneration == qqRequestGeneration
            fun canPublishCatalogSearch() = isCurrentRequest() && searchToken == searchGeneration && searchJob == null
            try {
                val timeout = (context.dataStore.data.first()[QqTimeoutKey]
                    ?.let { value -> QqTimeout.entries.firstOrNull { it.name == value } }
                    ?: QqTimeout.Sec8).seconds * 1_000L
                var identityConflict = false
                val result = if (pinned != null) {
                    if (canPublishCatalogSearch() && _qqSearchResult.value is Resource.Loading) {
                        launch {
                            val plugin = QQLyricMatcher.searchKeywords(metadata).firstOrNull()
                                ?.let { repository.searchQQPluginCandidates(it) }
                            val search = if (plugin is Resource.Success && plugin.data.isNotEmpty()) plugin
                            else repository.searchQQLyricCandidates(metadata)
                            val ranking = rankCatalogSearch(metadata, search)
                            if (canPublishCatalogSearch()) {
                                publishSearchResult(search, ranking)
                                val songs = (search as? Resource.Success)?.data.orEmpty()
                                val toProbe = orderQQCatalogCandidates(
                                    songs, ranking, automaticQQRecordingId, qqWordTimedRecordings,
                                ).filter { it.id.toString() !in probedQQCandidates }.take(10)
                                if (toProbe.isNotEmpty()) {
                                    val probed = repository.probeQQLyricCandidates(metadata, toProbe)
                                    if (canPublishCatalogSearch() && probed.isNotEmpty()) {
                                        for (item in probed) {
                                            probedQQCandidates[item.song.qid] = item
                                            if (item.hasWordTiming) qqWordTimedRecordings.add(item.song.qid)
                                        }
                                        updateLyricCandidates(metadata)
                                    }
                                }
                            }
                        }
                    }
                    repository.fetchQQLyrics(pinned, timeout)
                } else {
                    val stored = qqSongRepository.getQQSong(songId).firstOrNull()
                    repository.findQQLyrics(
                        metadata, timeout, stored,
                        nativeLineReference = reference@{
                            if (!isCurrentRequest()) return@reference null
                            val providerId = metadata.trackRef.providerId
                            if (nativeLyricIdentity(metadata) != null) {
                                val results = sourceResults.first {
                                    it.generation != generation || it.netease !is Resource.Loading
                                }
                                if (results.generation != generation || !isCurrentRequest() ||
                                    results.neteaseLyric?.privateSession != null
                                ) return@reference null
                                val variants = (results.netease as? Resource.Success)?.data?.variants.orEmpty()
                                return@reference variants.firstOrNull { lyricVariantOf(it) == LyricVariant.NeteaseLrc }
                                    ?: variants.firstOrNull { lyricVariantOf(it) == LyricVariant.NeteaseYrc }
                            }
                            if (providerId != ProviderIds.LOCAL && providerId != "qqmusic") {
                                val results = sourceResults.first {
                                    it.generation != generation || it.provider !is Resource.Loading
                                }
                                if (results.generation != generation || !isCurrentRequest()) return@reference null
                                val providerVariants = (results.provider as? Resource.Success)?.data?.variants.orEmpty()
                                providerVariants.firstOrNull { !it.isVerbatim }
                                    ?.takeIf(LyricData::hasUsableNativeLyricTimeline)
                                    ?.let { return@reference it }
                                providerVariants.firstOrNull { it.isVerbatim }
                                    ?.takeIf(LyricData::hasUsableNativeLyricTimeline)
                                    ?.let { return@reference it }
                                val fallbackResults = sourceResults.first {
                                    it.generation != generation || it.netease !is Resource.Loading
                                }
                                if (fallbackResults.generation != generation || !isCurrentRequest() ||
                                    fallbackResults.neteaseLyric?.privateSession != null
                                ) return@reference null
                                val neVariants = (fallbackResults.netease as? Resource.Success)?.data?.variants.orEmpty()
                                return@reference neVariants.firstOrNull { lyricVariantOf(it) == LyricVariant.NeteaseLrc }
                                    ?: neVariants.firstOrNull { lyricVariantOf(it) == LyricVariant.NeteaseYrc }
                            }
                            null
                        },
                        onIdentityConflict = { identityConflict = true },
                        onWordTimingResolved = { qqId ->
                            if (isCurrentRequest() && qqWordTimedRecordings.add(qqId)) {
                                updateLyricCandidates(metadata)
                            }
                        },
                        onCandidatesProbed = { probed ->
                            if (isCurrentRequest()) {
                                var changed = false
                                for (item in probed) {
                                    probedQQCandidates[item.song.qid] = item
                                    if (item.hasWordTiming) qqWordTimedRecordings.add(item.song.qid)
                                    changed = true
                                }
                                if (changed) updateLyricCandidates(metadata)
                            }
                        },
                    ) { search, ranking ->
                        if (canPublishCatalogSearch()) publishSearchResult(search, ranking)
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!isCurrentRequest()) return@launch
                if (result == null) {
                    val discardAutomaticQQ = identityConflict && settingsCache[songId]?.qqSong == null
                    if (discardAutomaticQQ) {
                        currentQQSong = null
                        automaticQQRecordingId = null
                        availableLyrics.keys.removeAll { it.source == LyricSource.QQMusic }
                        updateLyricCandidates(metadata)
                    }
                    sourceResults.update {
                        it.copy(qq = Resource.Error("No usable QQ lyrics"), qqIdentityConflict = discardAutomaticQQ)
                    }
                    if (discardAutomaticQQ) discardAutomaticQQCache(songId, ::isCurrentRequest)
                    return@launch
                }
                val prepared = PreparedLyrics(result.lyrics, result.variants)
                if (result.variants.any(LyricData::hasWordTiming)) qqWordTimedRecordings.add(result.song.qid)
                if (pinned == null) automaticQQRecordingId = result.song.qid
                setQQRecording(metadata, result.song)
                sourceResults.update { it.copy(qq = Resource.Success(prepared)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "QQ fetch error")
                if (isCurrentRequest()) sourceResults.update { it.copy(qq = Resource.Error("QQ fetch failed")) }
            }
        }
    }

    private suspend fun discardAutomaticQQCache(songId: String, isCurrentRequest: () -> Boolean) {
        settingsMutex.withLock {
            if (!isCurrentRequest() || readSettings(songId).qqSong != null) return
            cacheMutex.withLock {
                if (!isCurrentRequest()) return
                lyricCache.update { cache ->
                    if (cache[songId]?.hasStaleQQRecording(identityConflict = true) == true) cache - songId else cache
                }
                qqSongRepository.deleteSongById(songId)
                if (cachedLyricRepository.get(songId).first()?.sourceName == LyricSource.QQMusic.name) {
                    cachedLyricRepository.delete(songId)
                }
                if (isCurrentRequest() && lastPersistedLyric?.sourceName == LyricSource.QQMusic.name) {
                    lastPersistedLyric = null
                }
            }
        }
    }

    private fun setQQRecording(metadata: MediaMetadata, song: QQSong) {
        currentQQSong = song
        availableLyrics.entries.removeAll { (variant, available) ->
            variant.source == LyricSource.QQMusic && available.data.qqSongId != song.qid
        }
        updateLyricCandidates(metadata)
    }

    private fun remergeLyrics() {
        sourceResults.update { it.copy(selection = sourceSelectionGeneration) }
    }

    private fun priorityOrderFor(metadata: MediaMetadata): List<LyricVariant>? =
        prioritySettingsStore.settings.value.orderFor(metadata.trackRef.providerId)

    /** Score prepared candidates off the main thread, then align only the selected lyric. */
    private suspend fun mergeAndApply(results: SourceResults) {
        val songIdAtStart = currentSongId ?: return
        val metadata = lastMetadata ?: return
        val selectedSource = preferredSource
        val selectedVariant = preferredVariant
        val recording = currentQQSong
        val qqSongId = recording?.qid
        val pinnedRecording = settingsCache[songIdAtStart]?.qqSong
        val duration = if (selectedSource == LyricSource.QQMusic) {
            recording?.duration?.takeIf { it > 0 }?.times(1_000L) ?: metadata.duration
        } else metadata.duration
        val nativeSource = metadata.nativeLyricSource()
        fun isCurrentSnapshot() = settingsReady && results.generation == loadGeneration &&
            results.selection == sourceSelectionGeneration && sourceResults.value === results &&
            currentSongId == songIdAtStart && qqSongId == currentQQSong?.qid
        if (!isCurrentSnapshot()) return

        val stateBySource = mapOf(
            LyricSource.NetEaseCloudMusic to results.netease,
            LyricSource.QQMusic to results.qq,
            LyricSource.AM to results.apple,
            LyricSource.Provider to results.provider,
        )
        val sourcesFinished = if (selectedSource == null) stateBySource.values.none { it is Resource.Loading }
        else stateBySource[selectedSource] !is Resource.Loading
        val netease = results.neteaseLyric
        val privateSession = netease?.privateSession
        val current = rawLyricData
        val compatible = if (current.hasStaleQQRecording(
                verifiedQQId = qqSongId.takeIf { results.qq is Resource.Success },
                identityConflict = results.qqIdentityConflict,
                pinned = pinnedRecording != null,
            )) {
            createDefaultLyricData("歌词加载中", source = LyricSource.Loading)
        } else current

        data class MergeResult(
            val selected: LyricData,
            val cacheInfo: Triple<String?, String?, String>?,
            val variants: List<AvailableLyric>,
        )

        val priorityOrder = priorityOrderFor(metadata)
        val merge = withContext(Dispatchers.Default) {
            val prepared = stateBySource.values.mapNotNull { (it as? Resource.Success)?.data }
            val variants = prepared.flatMap { it.variants }.map { data ->
                if (data.source == LyricSource.NetEaseCloudMusic) data.forLyricSession(privateSession) else data
            }
            val matching = variants.filter { it.matchesLyricPreference(selectedSource, selectedVariant) }
            val candidate = if (selectedVariant == null) {
                selectAutomaticLyric(matching, duration, nativeSource, priorityOrder)
            } else matching.firstOrNull()
            val roleTimeline = netease?.availableLrc
            val aligned = candidate?.let { data ->
                val canUseRoles = when (data.source) {
                    LyricSource.NetEaseCloudMusic -> true
                    LyricSource.QQMusic ->
                        pinnedRecording == null || QQLyricMatcher.isStoredSongCompatible(metadata, pinnedRecording)
                    else -> false
                }
                if (!canUseRoles || roleTimeline.isNullOrBlank()) data else {
                    val withRoles = duetDetector.alignExisting(data, roleTimeline)
                    if (withRoles == data) data else withRoles.forLyricSession(privateSession)
                }
            }
            val pureMusic = netease?.pureMusic == true
            val resolved = aligned ?: createDefaultLyricData(
                if (pureMusic) "纯音乐，请欣赏" else "没有歌词", isPureMusic = pureMusic,
            )
            // Once all sources finish, the complete set has already been ranked under the active
            // rule. While sources are still loading, keep selectPreferredLyricUpdate so a
            // lower-ranked response cannot flash over a higher-ranked cached lyric.
            val selected = if (sourcesFinished && aligned != null && selectedSource == null &&
                (results.ruleRevision > 0 || priorityOrder != null)
            ) aligned else selectPreferredLyricUpdate(
                compatible, resolved, selectedSource, sourcesFinished,
                alignmentFinished = results.netease !is Resource.Loading ||
                    aligned?.source == LyricSource.AM || aligned?.source == LyricSource.Provider,
                preferredVariant = selectedVariant, durationMs = duration, nativeSource = nativeSource,
                priorityOrder = priorityOrder,
            )
            val info = if (sourcesFinished && aligned != null && selected == aligned && selected.canCacheLyric()) {
                buildCacheInfo(prepared.map { it.raw }, selected)
            } else null
            val available = variants.map {
                AvailableLyric(if (it === candidate && aligned != null) aligned else it,
                    it.lyricQuality(metadata.duration, nativeSource))
            }
            MergeResult(selected, info, available)
        }

        if (privateSession?.isCurrentLyricSession() == false || !isCurrentSnapshot()) return
        merge.variants.forEach { available -> lyricVariantOf(available.data)?.let { availableLyrics[it] = available } }
        val selected = merge.selected
        if (selected !== current) publishRawLyricData(selected)
        updateLyricCandidates(metadata)
        if (lyricVariantOf(selected) == null) return
        if (lyricCache.value[songIdAtStart] != selected) cacheLyrics(songIdAtStart, selected)
        val cacheInfo = merge.cacheInfo ?: return
        cacheMutex.withLock {
            if (!isCurrentSnapshot()) return
            val update = buildLyricCacheUpdate(songIdAtStart, selected, cacheInfo, lastPersistedLyric) ?: return
            val stored = update.copy(updatedAt = System.currentTimeMillis())
            val autoRecording = recording?.takeIf {
                selectedSource != LyricSource.QQMusic && selected.source == LyricSource.QQMusic &&
                    selected.qqSongId == it.qid
            }
            try {
                if (autoRecording == null) cachedLyricRepository.insert(stored)
                else cachedLyricRepository.insertWithRecording(stored, autoRecording)
                if (isCurrentSnapshot()) lastPersistedLyric = stored
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w(error, "Unable to cache lyrics")
            }
        }
    }

    private var lastMetadata: MediaMetadata? = null

    private suspend fun readSettings(songId: String): SongLyricSettings {
        return settingsCache[songId] ?: context.dataStore.data.first().let { preferences ->
            val source = preferences[stringPreferencesKey("lyric_source_$songId")]?.let { name ->
                LyricSource.entries.firstOrNull {
                    it.name == name && it != LyricSource.Empty && it != LyricSource.Loading
                }
            }
            SongLyricSettings(
                offsetMs = preferences[intPreferencesKey("lyric_offset_ms_$songId")] ?: 0,
                source = source,
                variant = lyricVariantPreference(source, preferences[stringPreferencesKey("lyric_variant_$songId")]),
                qqSong = if (source == LyricSource.QQMusic) {
                    preferences.qqLyricRecording(songId) { qqSongRepository.getQQSong(songId).firstOrNull() }
                } else null,
                hasRecordingPreference = source == LyricSource.QQMusic && preferences[qqRecordingKey(songId)] != null,
            ).also { settingsCache[songId] = it }
        }
    }

    private fun publishRawLyricData(data: LyricData) {
        rawLyricData = data
        val offsetMs = _lyricOffsetMs.value
        if (data.source == LyricSource.Empty || data.source == LyricSource.Loading) {
            _lyricData.value = data
            return
        }
        try {
            _lyricData.value = data.withTimingOffset(offsetMs)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Discarding an unsupported lyric timing offset")
            _lyricOffsetMs.value = 0
            _lyricData.value = data
            val songId = currentSongId ?: return
            scope.launch {
                settingsMutex.withLock {
                    val settings = readSettings(songId)
                    if (settings.offsetMs == offsetMs) {
                        context.dataStore.edit { it.remove(intPreferencesKey("lyric_offset_ms_$songId")) }
                        settingsCache[songId] = settings.copy(offsetMs = 0)
                    }
                }
            }
        }
    }

    private suspend fun rememberLoadedCandidate(
        metadata: MediaMetadata,
        data: LyricData?,
        generation: Long,
        selection: Long,
    ) {
        if (data == null || data.lyricLine.lines.isEmpty()) return
        val variant = lyricVariantOf(data) ?: return
        val quality = withContext(Dispatchers.Default) {
            data.lyricQuality(metadata.duration, metadata.nativeLyricSource())
        }
        if (!isCurrentLoad(metadata.lyricStorageKey(), generation) || selection != sourceSelectionGeneration) return
        availableLyrics[variant] = AvailableLyric(data, quality)
        updateLyricCandidates(metadata)
    }

    private fun updateLyricCandidates(metadata: MediaMetadata) {
        val recording = currentQQSong
        val loaded = loadedLyricCandidates(
            metadata,
            availableLyrics.values.map { it.data }.filter {
                it.source != LyricSource.QQMusic || recording?.qid?.let { id -> it.qqSongId == id } == true
            },
            recording,
            priorityOrderFor(metadata),
        ) { data -> lyricVariantOf(data)?.let { availableLyrics[it]?.quality } }
        val catalog = (_qqSearchResult.value as? Resource.Success)?.data.orEmpty()
        val qq = orderQQCatalogCandidates(catalog, qqCatalogRanking, automaticQQRecordingId, qqWordTimedRecordings).map {
            val id = it.id.toString()
            val probed = probedQQCandidates[id]
            it.toLyricCandidate(
                isWordTimed = id in qqWordTimedRecordings || probed?.hasWordTiming == true,
                preview = probed?.preview.orEmpty(),
            )
        }
        _lyricCandidates.value = (loaded + qq).distinctBy { it.source to it.key }
            .resolveLyricCandidateRows(rawLyricData, recording?.qid)
    }

    private fun publishSearchResult(
        result: Resource<List<SearchResult.Request.Data.Body.ItemSong>>,
        ranking: QQRecordingMatches? = null,
    ) {
        qqCatalogRanking = ranking
        _qqSearchResult.value = result
        lastMetadata?.let { updateLyricCandidates(it) }
    }

    private suspend fun rankCatalogSearch(
        metadata: MediaMetadata,
        result: Resource<List<SearchResult.Request.Data.Body.ItemSong>>,
    ): QQRecordingMatches? = (result as? Resource.Success)?.data?.takeIf { it.isNotEmpty() }?.let {
        withContext(Dispatchers.Default) { QQLyricMatcher.rankRecordings(metadata, it) }
    }

    fun searchQQSong(metadata: MediaMetadata, keyword: String) {
        val songId = metadata.lyricStorageKey()
        if (songId != currentSongId) return
        val searchToken = ++searchGeneration
        searchJob?.cancel()
        if (keyword.isNotBlank()) publishSearchResult(Resource.Loading)
        searchJob = scope.launch {
            fun active() = songId == currentSongId && searchToken == searchGeneration
            suspend fun publishAndProbe(result: Resource<List<SearchResult.Request.Data.Body.ItemSong>>): Boolean {
                val ranking = rankCatalogSearch(metadata, result)
                currentCoroutineContext().ensureActive()
                if (!active()) return false
                publishSearchResult(result, ranking)
                val songs = (result as? Resource.Success)?.data.orEmpty()
                val ordered = orderQQCatalogCandidates(songs, ranking, automaticQQRecordingId, qqWordTimedRecordings)
                val toProbe = ordered.filter { it.id.toString() !in probedQQCandidates }.take(10)
                if (toProbe.isNotEmpty()) {
                    val probed = repository.probeQQLyricCandidates(metadata, toProbe)
                    currentCoroutineContext().ensureActive()
                    if (!active()) return false
                    for (item in probed) {
                        probedQQCandidates[item.song.qid] = item
                        if (item.hasWordTiming) qqWordTimedRecordings.add(item.song.qid)
                    }
                    updateLyricCandidates(metadata)
                }
                return ordered.any { probedQQCandidates[it.id.toString()]?.match != null }
            }

            if (keyword.isBlank()) {
                publishSearchResult(Resource.Success(emptyList()))
                return@launch
            }
            val plugin = repository.searchQQPluginCandidates(keyword)
            val hasPluginRows = plugin is Resource.Success && plugin.data.isNotEmpty()
            if (hasPluginRows && publishAndProbe(plugin)) return@launch
            if (!active()) return@launch
            val fallback = withTimeoutOrNull(LyricSourceTimeoutMs) {
                repository.searchNew(keyword).toQQSearchCandidates()
            } ?: Resource.Error("QQ Music search timed out")
            // Keep selectable plugin rows if the fallback also has nothing to offer.
            if (!hasPluginRows || fallback is Resource.Success && fallback.data.isNotEmpty()) {
                publishAndProbe(fallback)
            }
        }
    }

    fun selectQQSongForLyric(metadata: MediaMetadata, song: SearchResult.Request.Data.Body.ItemSong) {
        selectLyricCandidate(metadata, song.toLyricCandidate())
    }

    fun selectLyricCandidate(metadata: MediaMetadata, candidate: LyricCandidate) {
        val songId = metadata.lyricStorageKey()
        if (songId != currentSongId) return
        val catalogQQId = candidate.qqSong?.id?.toString()
        val stillSelectable = _lyricCandidates.value.any { current ->
            current.source == candidate.source && (current.key == candidate.key ||
                // A catalog row can resolve into format rows while the sheet closes.
                catalogQQId != null && catalogQQId == currentQQSong?.qid && current.variant != null)
        }
        if (!stillSelectable) return
        val selectedVariantData = candidate.variant?.let(availableLyrics::get)?.data
        val privateChoice = selectedVariantData?.takeIf { it.source == LyricSource.NetEaseCloudMusic }?.privateSession
        val pinnedQQ = if (candidate.source == LyricSource.QQMusic) {
            candidate.qqSong?.toQQSong(songId) ?: currentQQSong ?: return
        } else null
        val generation = loadGeneration
        val selectionGeneration = ++sourceSelectionGeneration
        scope.launch {
            try {
                if (privateChoice == null) {
                    settingsMutex.withLock {
                        val settings = readSettings(songId)
                        context.dataStore.edit {
                            it.setLyricPreference(songId, candidate.source, candidate.variant, pinnedQQ)
                        }
                        settingsCache[songId] = settings.copy(
                            source = candidate.source, variant = candidate.variant, qqSong = pinnedQQ,
                            hasRecordingPreference = pinnedQQ != null,
                        )
                    }
                }
                val switchingQQRecording = pinnedQQ != null &&
                    (pinnedQQ.qid != currentQQSong?.qid || sourceResults.value.qq !is Resource.Success)
                val probedMatch = if (switchingQQRecording) {
                    pinnedQQ?.qid?.let { probedQQCandidates[it]?.match }
                } else null
                val probedBest = probedMatch?.variants?.let { variants ->
                    if (candidate.variant != null) variants.firstOrNull { lyricVariantOf(it) == candidate.variant }
                    else selectAutomaticLyric(
                        variants,
                        metadata.duration,
                        metadata.nativeLyricSource(),
                        priorityOrderFor(metadata),
                    ) ?: variants.firstOrNull()
                }
                val snapshot = selectedVariantData ?: probedBest ?: rawLyricData.takeIf {
                    it.source == candidate.source && it.qqSongId == pinnedQQ?.qid
                } ?: createDefaultLyricData("歌词加载中", source = LyricSource.Loading)
                if ((privateChoice ?: snapshot.privateSession)?.isCurrentLyricSession() == false ||
                    !isCurrentLoad(songId, generation) || selectionGeneration != sourceSelectionGeneration) return@launch
                preferredSource = candidate.source
                preferredVariant = candidate.variant
                if (switchingQQRecording && pinnedQQ != null && probedMatch != null) {
                    setQQRecording(metadata, pinnedQQ)
                    val prepared = PreparedLyrics(probedMatch.lyrics, probedMatch.variants)
                    probedMatch.variants.forEach { variantData ->
                        lyricVariantOf(variantData)?.let { v ->
                            availableLyrics[v] = AvailableLyric(
                                variantData,
                                variantData.lyricQuality(metadata.duration, metadata.nativeLyricSource()),
                            )
                        }
                    }
                    sourceResults.update { it.copy(qq = Resource.Success(prepared), qqIdentityConflict = false) }
                }
                publishRawLyricData(snapshot)
                updateLyricCandidates(metadata)
                val preparedQQ = (sourceResults.value.qq as? Resource.Success)?.data
                val needsFullFetch = pinnedQQ != null && (
                    pinnedQQ.qid != currentQQSong?.qid || preparedQQ == null ||
                        (probedMatch != null && probedMatch.lyrics.isQRC && probedMatch.lyrics.lineLyric == null)
                    )
                if (needsFullFetch) {
                    loadQQLyrics(metadata, pinnedQQ)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w(error, "Unable to save lyric selection")
            } finally {
                if (isCurrentLoad(songId, generation) && selectionGeneration == sourceSelectionGeneration) {
                    remergeLyrics()
                }
            }
        }
    }

    fun adjustLyricOffset(metadata: MediaMetadata, deltaMs: Int) {
        updateLyricOffset(metadata) { old ->
            (old.toLong() + deltaMs).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        }
    }

    fun resetLyricOffset(metadata: MediaMetadata) {
        updateLyricOffset(metadata) { 0 }
    }

    private fun updateLyricOffset(metadata: MediaMetadata, transform: (Int) -> Int) {
        val songId = metadata.lyricStorageKey()
        if (songId != currentSongId) return
        val generation = loadGeneration
        scope.launch {
            settingsMutex.withLock {
                val settings = readSettings(songId)
                val offsetMs = transform(settings.offsetMs)
                if (isCurrentLoad(songId, generation) && rawLyricData.source != LyricSource.Loading &&
                    rawLyricData.source != LyricSource.Empty
                ) {
                    try {
                        rawLyricData.withTimingOffset(offsetMs)
                    } catch (e: IllegalArgumentException) {
                        Timber.w(e, "Ignoring an unsupported lyric timing adjustment")
                        return@withLock
                    }
                }
                context.dataStore.edit {
                    val key = intPreferencesKey("lyric_offset_ms_$songId")
                    if (offsetMs == 0) it.remove(key) else it[key] = offsetMs
                }
                settingsCache[songId] = settings.copy(offsetMs = offsetMs)
                if (isCurrentLoad(songId, generation)) {
                    _lyricOffsetMs.value = offsetMs
                    publishRawLyricData(rawLyricData)
                }
            }
        }
    }

    fun resetLyricSource(metadata: MediaMetadata) {
        val songId = metadata.lyricStorageKey()
        if (songId != currentSongId) return
        val generation = loadGeneration
        val selectionGeneration = ++sourceSelectionGeneration
        preloadJob?.cancel()
        scope.launch {
            val reset = try {
                settingsMutex.withLock {
                    val settings = readSettings(songId)
                    context.dataStore.edit { it.setLyricPreference(songId, null, null, null) }
                    settingsCache[songId] = SongLyricSettings(offsetMs = settings.offsetMs)
                    cacheMutex.withLock {
                        lyricCache.update { it - songId }
                        try {
                            qqSongRepository.deleteSongById(songId)
                            cachedLyricRepository.delete(songId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Timber.w(error, "Unable to clear cached lyrics")
                        }
                    }
                }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w(error, "Unable to reset lyric selection")
                false
            }
            if (isCurrentLoad(songId, generation) && selectionGeneration == sourceSelectionGeneration) {
                if (reset) loadLyrics(metadata, forceReload = true) else remergeLyrics()
            }
        }
    }

    /**
     * 取消当前所有拉取和预加载任务
     */
    fun cancelAll() {
        fetchJob?.cancel()
        qqFetchJob?.cancel()
        preloadJob?.cancel()
        preloadingSongId = null
        searchJob?.cancel()
        searchJob = null
        currentSongId = null
        automaticQQRecordingId = null
        availableLyrics.clear()
        qqWordTimedRecordings.clear()
        probedQQCandidates.clear()
        _lyricCandidates.value = emptyList()
        if (rawLyricData.privateSession != null || sourceResults.value.neteaseLyric?.privateSession != null) {
            publishRawLyricData(createDefaultLyricData("没有歌词"))
        }
        settingsReady = false
        loadGeneration++
        sourceSelectionGeneration++
        searchGeneration++
        qqRequestGeneration++
        sourceResults.value = SourceResults(loadGeneration, sourceSelectionGeneration)
    }

    // ==================== 歌词预加载 ====================

    /**
     * 预加载指定歌曲的歌词到内存缓存
     *
     * 由 [PlayerStateContainer] 在切歌时调用，提前拉取下一首。
     * 委托给 [LyricPreloader] 执行，不干扰当前歌词展示。
     */
    fun preloadLyrics(metadata: MediaMetadata) {
        val songId = metadata.lyricStorageKey()
        if (currentSongId == songId) return
        val knownSettings = settingsCache[songId]
        if (lyricCache.value[songId]?.let { knownSettings?.accepts(it) } == true) return
        if (preloadJob?.isActive == true && preloadingSongId == songId) return

        preloadJob?.cancel()
        preloadingSongId = songId
        preloadJob = scope.launch {
            try {
                val settings = settingsMutex.withLock { readSettings(songId) }
                if (lyricCache.value[songId]?.let(settings::accepts) == true) return@launch
                val persisted = readCachedLyrics(metadata, settings)?.data?.takeIf(settings::accepts)
                val result = persisted ?: preloader.preload(metadata, settings.source, settings.variant, settings.qqSong)
                currentCoroutineContext().ensureActive()
                val currentSettings = settingsMutex.withLock { readSettings(songId) }
                if (result != null && lyricVariantOf(result) != null && result.lyricLine.lines.isNotEmpty() &&
                    currentSettings.accepts(result) && currentSongId != songId) {
                    // A late preload must not replace an already aligned foreground cache.
                    val compatible = lyricCache.value[songId]?.takeIf(currentSettings::accepts)
                    val selected = compatible?.let { existing ->
                        selectLyricUpdate(
                            existing, result, sourcesFinished = false, alignmentFinished = false,
                            durationMs = metadata.duration, nativeSource = metadata.nativeLyricSource(),
                            priorityOrder = priorityOrderFor(metadata),
                        )
                    } ?: result
                    cacheLyrics(songId, selected)
                }
            } finally {
                if (preloadingSongId == songId) preloadingSongId = null
            }
        }
    }

    internal fun preloadedLyrics(metadata: MediaMetadata): Flow<LyricData?> = flow {
        val songId = metadata.lyricStorageKey()
        val settings = settingsMutex.withLock { readSettings(songId) }
        val cached = lyricCache.value[songId]
        if (cached == null || !settings.accepts(cached)) {
            preloadLyrics(metadata)
        }
        emitAll(
            lyricCache.map { it[songId] }
                .distinctUntilChanged()
                .map { entry ->
                    entry?.takeIf(settings::accepts)
                        ?.let { lyrics ->
                            withContext(Dispatchers.Default) {
                                try {
                                    lyrics.withTimingOffset(settings.offsetMs)
                                } catch (_: IllegalArgumentException) {
                                    lyrics
                                }
                            }
                        }
                },
        )
    }

    private fun cacheLyrics(songId: String, lyrics: LyricData) {
        lyricCache.update { it.withSharedLyric(songId, lyrics) }
    }

}

internal fun LyricData.hasStaleQQRecording(
    verifiedQQId: String? = null,
    identityConflict: Boolean = false,
    pinned: Boolean = false,
): Boolean = source == LyricSource.QQMusic && (
    verifiedQQId != null && qqSongId != verifiedQQId || identityConflict && !pinned
)

internal fun Map<String, LyricData>.withSharedLyric(songId: String, lyrics: LyricData): Map<String, LyricData> {
    if (!lyrics.canCacheLyric()) return this
    val updated = this + (songId to lyrics)
    return if (updated.size > 5) updated - updated.keys.first() else updated
}

/** Public lyrics (including timeline-verified QQ word lyrics) can be cached; private session lyrics cannot. */
private fun LyricData.canCacheLyric(): Boolean = privateSession == null

/** Store the explicit recording alongside the source and format in one DataStore edit. */
private fun qqRecordingKey(songId: String) = stringPreferencesKey("lyric_qq_recording_$songId")

internal fun MutablePreferences.setLyricPreference(
    songId: String,
    source: LyricSource?,
    variant: LyricVariant?,
    recording: QQSong?,
) {
    require(variant == null || variant.source == source)
    require(recording == null || (source == LyricSource.QQMusic && recording.id == songId))
    val sourceKey = stringPreferencesKey("lyric_source_$songId")
    val variantKey = stringPreferencesKey("lyric_variant_$songId")
    val recordingKey = qqRecordingKey(songId)
    if (source == null) remove(sourceKey) else this[sourceKey] = source.name
    if (variant == null) remove(variantKey) else this[variantKey] = variant.name
    if (recording == null) remove(recordingKey) else this[recordingKey] = JsonObject().apply {
        addProperty("qid", recording.qid)
        addProperty("title", recording.title)
        addProperty("artist", recording.artist)
        addProperty("album", recording.album)
        addProperty("duration", recording.duration)
        addProperty("mid", recording.mid)
    }.toString()
}

internal suspend fun Preferences.qqLyricRecording(songId: String, legacy: suspend () -> QQSong?): QQSong? {
    val raw = this[qqRecordingKey(songId)] ?: return legacy()
    return runCatching {
        val recording = JsonParser.parseString(raw).asJsonObject
        val qid = recording.get("qid").asString
        require(qid.toLongOrNull()?.let { it > 0 } == true)
        QQSong(songId, qid, recording.get("title").asString, recording.get("artist").asString,
            recording.get("album").asString, recording.get("duration").asLong,
            mid = recording.get("mid")?.takeIf { it.isJsonPrimitive }?.asString)
    }.getOrNull()
}

/** Compare stored content independently of whether the selected lyric changed the UI. */
internal fun buildLyricCacheUpdate(
    songId: String,
    selected: LyricData,
    cacheInfo: Triple<String?, String?, String>,
    previous: CachedLyric?,
): CachedLyric? {
    if (!selected.canCacheLyric() || selected.fromQQPlugin) return null
    val content = cacheInfo.first ?: return null
    val entry = CachedLyric(
        songId = songId,
        content = content,
        translation = cacheInfo.second,
        isVerbatim = selected.isVerbatim,
        isPureMusic = selected.isPureMusic,
        sourceName = selected.source.name,
        parserType = cacheInfo.third,
        updatedAt = previous?.updatedAt ?: 0,
        qqSongId = selected.qqSongId,
    )
    return entry.takeUnless { it == previous }
}

internal fun loadedLyricCandidates(
    metadata: MediaMetadata,
    lyrics: List<LyricData>,
    qqSong: QQSong? = null,
    priorityOrder: List<LyricVariant>? = null,
    quality: (LyricData) -> LyricQuality? = { it.lyricQuality(metadata.duration, metadata.nativeLyricSource()) },
): List<LyricCandidate> = lyrics.filter {
    lyricVariantOf(it) != null && it.lyricLine.lines.isNotEmpty()
}.distinctBy(::lyricVariantOf).map { it to quality(it) }.let { candidates ->
    val bestCoverage = candidates.maxOfOrNull { it.second?.coverageMs ?: 0L } ?: 0L
    candidates.sortedWith(Comparator { first, second ->
        val firstQuality = first.second
        val secondQuality = second.second
        when {
            firstQuality == null && secondQuality == null -> 0
            firstQuality == null -> 1
            secondQuality == null -> -1
            else -> {
                val byPriority = compareLyricChoices(
                    first.first, firstQuality, second.first, secondQuality, priorityOrder, bestCoverage,
                )
                if (byPriority != 0) -byPriority
                else compareValues(
                    lyricVariantOf(first.first)?.ordinal,
                    lyricVariantOf(second.first)?.ordinal,
                )
            }
        }
    })
}.map { (data, _) ->
        val variant = requireNotNull(lyricVariantOf(data))
        val match = qqSong?.takeIf { data.source == LyricSource.QQMusic }
        LyricCandidate(
            key = "${variant.name}:${metadata.lyricStorageKey()}${match?.qid?.let { ":$it" }.orEmpty()}",
            source = data.source,
            title = match?.title ?: metadata.title,
            artist = match?.artist ?: metadata.artists.joinToString(", ") { it.name },
            album = match?.album ?: metadata.album.title,
            coverUrl = metadata.coverUrl,
            durationMs = match?.duration?.times(1_000L) ?: metadata.duration,
            variant = variant,
            preview = lyricPreview(data),
            isWordTimed = data.hasWordTiming(),
        )
    }

/** Use automatic recording evidence, continuous relevance scores, and resolved word timing to order catalog rows. */
internal fun orderQQCatalogCandidates(
    candidates: List<SearchResult.Request.Data.Body.ItemSong>,
    ranking: QQRecordingMatches?,
    automaticRecordingId: String? = null,
    wordTimedIds: Set<String> = emptySet(),
): List<SearchResult.Request.Data.Body.ItemSong> {
    val automaticRanks = ranking?.ranked.orEmpty().mapIndexed { index, song -> song.id to index }.toMap()
    val shortlist = ranking?.needsTimeline.orEmpty().map { it.id }.toSet()
    val wordRanks = ranking?.timelineWordAlternatives.orEmpty().mapIndexed { index, song -> song.id to index }.toMap()
    val scores = ranking?.catalogScores.orEmpty()
    return candidates.sortedWith(
        compareByDescending<SearchResult.Request.Data.Body.ItemSong> { it.id.toString() == automaticRecordingId }
            .thenBy { automaticRanks[it.id] ?: if (it.id in shortlist) 0 else Int.MAX_VALUE }
            .thenByDescending { song ->
                val base = scores[song.id]
                if (base == null) Double.NEGATIVE_INFINITY
                else base + if (song.id.toString() in wordTimedIds) 8.0 else 0.0
            }
            .thenBy { wordRanks[it.id] ?: Int.MAX_VALUE },
    )
}

/** Replace a catalog recording with its resolved formats and mark the one currently displayed. */
internal fun List<LyricCandidate>.resolveLyricCandidateRows(
    active: LyricData,
    loadedQQId: String?,
): List<LyricCandidate> {
    val variant = lyricVariantOf(active)?.takeIf { active.lyricLine.lines.isNotEmpty() }
    val qqId = active.qqSongId?.takeIf { active.source == LyricSource.QQMusic && variant != null }
    val loaded = variant?.let { activeVariant ->
        firstOrNull { candidate ->
            candidate.variant == activeVariant && candidate.source == active.source &&
                (candidate.source != LyricSource.QQMusic || qqId != null && qqId == loadedQQId)
        }
    }
    val hasLoadedQQ = loadedQQId != null && any { it.source == LyricSource.QQMusic && it.variant != null }
    val rows = if (hasLoadedQQ) filterNot { candidate ->
        candidate.variant == null && candidate.source == LyricSource.QQMusic &&
            candidate.qqSong?.id?.toString() == loadedQQId
    } else this
    val catalog = qqId?.let { activeQQId ->
        rows.firstOrNull { candidate ->
            candidate.variant == null && candidate.source == LyricSource.QQMusic &&
                candidate.qqSong?.id?.toString() == activeQQId
        }
    }
    val checked = loaded ?: catalog
    val activeHasWordTiming = loaded == null && catalog != null && active.hasWordTiming()
    return rows.map { candidate ->
        val selected = candidate === checked
        val wordTimed = candidate.isWordTimed || selected && activeHasWordTiming
        if (candidate.isSelected == selected && candidate.isWordTimed == wordTimed) candidate
        else candidate.copy(isSelected = selected, isWordTimed = wordTimed)
    }
}

private fun SearchResult.Request.Data.Body.ItemSong.toLyricCandidate(
    isWordTimed: Boolean = false,
    preview: String = "",
): LyricCandidate {
    val catalogAlbum: SearchResult.Request.Data.Body.ItemSong.Album? = album
    return LyricCandidate(
        key = "${LyricSource.QQMusic.name}:$id",
        source = LyricSource.QQMusic,
        title = LyricTextNormalizer.stripHtml(name.orEmpty().ifBlank { title.orEmpty() }),
        artist = singer.orEmpty().filterNotNull().joinToString(", ") { LyricTextNormalizer.stripHtml(it.name.orEmpty()) },
        album = LyricTextNormalizer.stripHtml(catalogAlbum?.name.orEmpty()),
        coverUrl = catalogAlbum?.pmid?.takeIf(String::isNotBlank)
            ?.let { "https://y.qq.com/music/photo_new/T002R300x300M000$it.jpg" }.orEmpty(),
        durationMs = interval * 1_000L,
        qqSong = this,
        preview = preview,
        isWordTimed = isWordTimed,
    )
}

/** Returns raw text and its matching parser for persistent lyric caching. */
internal fun buildCacheInfo(
    sources: List<LyricSourceData>,
    lyricData: LyricData
): Triple<String?, String?, String> {
    return when (lyricData.source) {
        LyricSource.AM -> Triple(sources.filterIsInstance<LyricSourceData.AM>().firstOrNull()?.lyric, null, "TTML")
        LyricSource.NetEaseCloudMusic -> {
            val lyric = sources.filterIsInstance<LyricSourceData.NetEase>().firstOrNull()?.lyric
            if (lyricData.isVerbatim) {
                lyricCacheText(lyric?.yrc?.lyric, lyric?.wordTimedTranslation, lyric?.wordTimedRomanization, "YRC")
            } else {
                lyricCacheText(lyric?.availableLrc, lyric?.tlyric?.lyric, lyric?.romalrc?.lyric, "LRC")
            }
        }

        LyricSource.QQMusic -> {
            val qq = sources.filterIsInstance<LyricSourceData.QQMusic>().firstOrNull()
            val verified = lyricData.isTimelineVerifiedWordFallback
            if (lyricData.isVerbatim) {
                lyricCacheText(qq?.lyric?.lyric, qq?.lyric?.trans, qq?.lyric?.roma, "QRC", timelineVerified = verified)
            } else if (qq?.lineLyric != null) {
                val line = qq.lineLyric
                val translation = line.trans.takeIf(String::isNotBlank) ?: qq.lyric.trans
                val romanization = line.roma.takeIf(String::isNotBlank) ?: qq.lyric.roma
                lyricCacheText(line.lyric, translation, romanization, "LRC")
            } else {
                val lrc = qq?.lrcContent?.takeIf(String::isNotBlank) ?: qq?.lyric?.lyric?.takeIf { !qq.isQRC }
                lyricCacheText(lrc, qq?.lyric?.trans, qq?.lyric?.roma, "LRC")
            }
        }

        LyricSource.Provider -> sources.filterIsInstance<LyricSourceData.Provider>().firstOrNull()?.lyric?.let {
            val content = if (lyricData.isVerbatim) it.wordTimed else it.text
            lyricCacheText(content, it.translation, it.romanization, if (lyricData.isVerbatim) "QRC" else "LRC")
        } ?: Triple(null, null, "LRC")
        else -> Triple(null, null, "LRC")
    }
}

private fun lyricCacheText(
    text: String?,
    translation: String?,
    romanization: String?,
    parser: String,
    timelineVerified: Boolean = false,
): Triple<String?, String?, String> {
    val content = text?.takeIf(String::isNotBlank)
    val translated = translation?.takeIf(String::isNotBlank)
    val hasRoma = !romanization.isNullOrBlank()
    if (content == null || (!hasRoma && !timelineVerified)) return Triple(content, translated, parser)
    val annotated = com.google.gson.JsonObject().apply {
        addProperty("text", content)
        if (hasRoma) addProperty("romanization", romanization)
        if (timelineVerified) addProperty("verified", true)
    }
    val suffix = if (hasRoma) "+roma" else "+meta"
    return Triple(annotated.toString(), translated, "$parser$suffix")
}

private fun CachedLyric.isTimelineVerifiedCacheEntry(): Boolean {
    if (!parserType.endsWith("+meta") && !parserType.endsWith("+roma")) return false
    return runCatching {
        JsonParser.parseString(content).asJsonObject
            .get("verified")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
    }.getOrDefault(false)
}

/** Old QQ rows had no recording ID. Validate their catalog metadata before reuse. */
internal fun CachedLyric.restoreForTrack(
    metadata: MediaMetadata,
    binding: QQSong?,
    pinned: Boolean,
    allowLegacyQQ: Boolean = true,
): LyricData? {
    if (sourceName != LyricSource.QQMusic.name) return toLyricData()
    if (binding == null || (qqSongId != null && qqSongId != binding.qid)) return null
    // Legacy plugin rows carry no account identity. Keep the binding and refetch.
    if (binding.mid?.let { stableQQPluginSongId(it).toString() == binding.qid } == true) return null
    if (qqSongId == null && !allowLegacyQQ) return null
    val verified = qqSongId != null && isTimelineVerifiedCacheEntry()
    if ((!pinned || qqSongId == null) && !verified && !QQLyricMatcher.isStoredSongCompatible(metadata, binding)) return null
    return toLyricData()?.copy(qqSongId = binding.qid)
}

/** Restores cached lyrics, including legacy LRC entries incorrectly tagged as QRC. */
internal fun CachedLyric.toLyricData(): LyricData? = runCatching { parseCachedLyric() }.getOrNull()

private fun CachedLyric.parseCachedLyric(): LyricData? {
    if (sourceName == LyricSource.NetEaseCloudMusic.name && parserType == "LRC" && isNeteasePlaceholderLrc(content)) {
        return null
    }
    var restoredVerbatim = isVerbatim
    var restoredTimelineVerified = false
    val lyrics = when (parserType) {
        "QRC+roma", "LRC+roma", "YRC+roma", "QRC+meta" -> {
            val stored = runCatching { com.google.gson.JsonParser.parseString(content).asJsonObject }.getOrNull() ?: return null
            val text = stored.get("text")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
            restoredTimelineVerified = stored.get("verified")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
            val parsed = when (parserType) {
                "QRC+roma", "QRC+meta" -> QRCParser.parse(text, translation)
                "YRC+roma" -> YRCParser.parse(text, translation)
                else -> LRCParser.parse(text, translation)
            }
            attachPhonetics(parsed, stored.get("romanization")?.takeIf { it.isJsonPrimitive }?.asString)
        }
        "TTML" -> TTMLParser().parse(content)
        "YRC" -> YRCParser.parse(content, translation)
        "QRC" -> {
            // Cache text and translation have already been decoded before insertion.
            val qrc = QRCParser.parse(content, translation)
            if (qrc.lines.isNotEmpty()) {
                qrc
            } else {
                restoredVerbatim = false
                LRCParser.parse(content, translation)
            }
        }
        else -> LRCParser.parse(content, translation)
    }
    if (lyrics.lines.isEmpty()) return null
    return LyricData(
        isVerbatim = restoredVerbatim,
        isPureMusic = isPureMusic,
        source = try {
            LyricSource.valueOf(sourceName)
        } catch (_: IllegalArgumentException) {
            LyricSource.Empty
        },
        lyricLine = lyrics,
        qqSongId = qqSongId,
        isTimelineVerifiedWordFallback = restoredTimelineVerified,
    )
}

/** Keep old native/local lyric keys readable while namespacing all third-party identities. */
internal fun MediaMetadata.lyricStorageKey(): String =
    if (trackRef.providerId == ProviderIds.LOCAL && id < 0L) id.toString()
    else TrackRefCodec.storageKey(trackRef)

internal fun LyricData.forLyricSession(session: BoundSourceFeatures?): LyricData =
    if (session == null || privateSession === session) this else copy(privateSession = session)

internal suspend fun BoundSourceFeatures.isCurrentLyricSession(): Boolean = try {
    ensureCurrent()
    true
} catch (_: CancellationException) {
    currentCoroutineContext().ensureActive()
    false
}
