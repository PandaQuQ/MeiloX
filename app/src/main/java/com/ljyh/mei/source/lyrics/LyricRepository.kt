package com.ljyh.mei.source.lyrics

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.isNeteasePlaceholder
import com.ljyh.mei.data.model.qq.u.LyricResult
import com.ljyh.mei.data.model.qq.u.SearchResult
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.data.model.toSourceTrack
import com.ljyh.mei.data.network.QQMusicUApiService
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.playback.readDownloadResponse
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.api.ContentType
import com.ljyh.mei.source.api.PageRequest
import com.ljyh.mei.source.api.SourceAlbum
import com.ljyh.mei.source.api.SourceArtist
import com.ljyh.mei.source.api.SourceCapability
import com.ljyh.mei.source.api.SourceItem
import com.ljyh.mei.source.api.SourceLyrics
import com.ljyh.mei.source.api.SourcePage
import com.ljyh.mei.source.api.Track
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.source.core.SourceFeatureClient
import com.ljyh.mei.source.core.SourceRouter
import com.ljyh.mei.source.core.normalizeIsrc
import com.ljyh.mei.source.script.ScriptMusicProvider
import com.ljyh.mei.source.shared.whileCurrent
import com.ljyh.mei.utils.lyric.QQLyricMatcher
import com.ljyh.mei.utils.lyric.TTMLParser
import com.ljyh.mei.utils.lyric.lyricStorageKey
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

private const val MaxLyricResponseBytes = 1_048_576L
private const val AmlMirrorTimeoutMillis = 3_000L
private const val NeteaseLyricSearchTimeoutMillis = 3_500L
private const val NeteaseLyricSearchQueries = 4
private const val NeteaseRecordingScoreMargin = 4

/** Public lyrics are available across sources. Private lyrics belong to the active NetEase account. */
@Singleton
class LyricRepository @Inject constructor(
    qqApi: QQMusicUApiService,
    private val sourceRouter: SourceRouter,
    private val features: SourceFeatureClient,
) {
    private val qq = QQLyricsExtension(qqApi)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private val matches = LinkedHashMap<TrackRef, Pair<LyricCatalogTrack, String>>()
    private val matchMutex = Mutex()

    suspend fun searchNew(keyword: String): Resource<SearchResult> = qq.search(keyword)
    suspend fun searchNewBatch(keywords: List<String>): List<Resource<SearchResult>> = qq.searchBatch(keywords)
    suspend fun getLyricNew(title: String, album: String, artist: String, duration: Long, id: Long): Resource<LyricResult> =
        qq.getLyrics(title, album, artist, duration, id, wordTimed = true)
    suspend fun getLyricLrc(title: String, album: String, artist: String, duration: Long, id: Long): Resource<LyricResult> =
        qq.getLyrics(title, album, artist, duration, id, wordTimed = false)
    internal suspend fun getLyricsBatch(
        requests: List<QQLyricsExtension.BatchLyricRequest>,
    ): Map<String, Resource<LyricResult>> = qq.getLyricsBatch(requests)

    internal suspend fun nativeQQSong(metadata: MediaMetadata): QQSong? {
        val ref = metadata.trackRef
        if (ref.providerId != "qqmusic") return null
        if (positiveLyricId(ref.trackId)) {
            return QQSong(
                id = metadata.lyricStorageKey(),
                qid = ref.trackId,
                title = metadata.title,
                artist = metadata.artists.joinToString(",") { it.name },
                album = metadata.album.title,
                duration = metadata.duration / 1_000L,
            )
        }
        return qqDetail(ref.trackId)?.let { parseNativeQQSong(it, metadata) }
    }

    internal suspend fun resolveQQSongId(mid: String): Long? =
        qqDetail(mid)?.let { verifiedQQTrack(it, mid)?.get("id")?.asString?.toLongOrNull() }

    private suspend fun qqDetail(mid: String): String? {
        if (!QQSongMid.matches(mid)) return null
        val query = JsonObject().apply {
            add("req", JsonObject().apply {
                addProperty("module", "music.pf_song_detail_svr")
                addProperty("method", "get_song_detail_yqq")
                add("param", JsonObject().apply { addProperty("song_mid", mid) })
            })
        }
        val url = "https://u.y.qq.com/cgi-bin/musicu.fcg".toHttpUrl().newBuilder()
            .addQueryParameter("data", query.toString())
            .build()
        val response = request(Request.Builder().url(url).header("Referer", "https://y.qq.com/").build())
        return (response as? Resource.Success)?.data
    }

    internal fun qqPluginReady(): Boolean =
        sourceRouter.registry.provider("qqmusic") != null

    internal fun qqPluginSearchAvailable(): Boolean =
        qqPluginReady() && sourceRouter.searchTypes("qqmusic").contains(ContentType.TRACK)

    internal fun qqPluginLyricsAvailable(): Boolean =
        qqPluginReady() &&
            SourceCapability.LYRICS in (sourceRouter.registry.provider("qqmusic")?.capabilities.orEmpty())

    internal suspend fun searchQQPlugin(query: String): SourcePage<SourceItem> =
        sourceRouter.search("qqmusic", query, ContentType.TRACK, PageRequest(limit = 20))

    internal suspend fun fetchQQPluginLyrics(ref: TrackRef): SourceLyrics? =
        sourceRouter.lyrics(ref)

    /** Foreign numeric IDs are never sent to a lyric service as NetEase IDs. */
    suspend fun neteaseId(metadata: MediaMetadata): String? {
        nativeLyricIdentity(metadata)?.let { return it }
        val track = metadata.toSourceTrack()
        if (track.title.isBlank() || track.durationMs <= 0 || track.artists.none { it.name.isNotBlank() }) return null
        val origin = LyricCatalogTrack(track, listOfNotNull(metadata.tns), metadata.artists.map { it.alias.orEmpty() })
        matchMutex.withLock {
            matches[track.ref]?.takeIf { it.first == origin }?.let { return it.second }
        }
        val queries = QQLyricMatcher.searchKeywords(metadata).take(NeteaseLyricSearchQueries)
        val queryMatches = coroutineScope {
            queries.map { query ->
                async {
                    val response = withTimeoutOrNull(NeteaseLyricSearchTimeoutMillis) {
                        request(Request.Builder().url("https://interface.music.163.com/api/search/get/")
                            .post(FormBody.Builder().add("s", query).add("type", "1").add("limit", "30").add("offset", "0").build())
                            .header("Referer", "https://music.163.com/").build())
                    }
                    (response as? Resource.Success)?.let { parseLyricSearchResponse(it.data) }
                }
            }.awaitAll()
        }
        val result = withContext(Dispatchers.Default) {
            matchingLyricIdentity(origin, queryMatches.filterNotNull().flatten())
        } ?: return null
        // A later search should reconsider evidence missing from a failed query.
        if (queryMatches.none { it == null }) {
            matchMutex.withLock {
                matches[track.ref] = origin to result
                while (matches.size > 32) matches.remove(matches.entries.first().key)
            }
        }
        return result
    }

    suspend fun getLyricV1(id: String, allowPrivate: Boolean): Resource<Lyric> {
        if (!positiveLyricId(id)) return Resource.Error("No lyric identity")
        val body = FormBody.Builder().add("id", id).add("cp", "false").add("tv", "0")
            .add("lv", "0").add("rv", "0").add("kv", "0").add("yv", "0").add("ytv", "0").add("yrv", "0").build()
        return when (val response = request(Request.Builder().url("https://interface.music.163.com/api/song/lyric/v1")
            .post(body).header("Referer", "https://music.163.com/").build())) {
            is Resource.Success -> {
                val lyric = try { gson.fromJson(response.data, Lyric::class.java) } catch (_: Exception) { null }
                if (lyric == null) Resource.Error("Invalid lyric response")
                else if (lyric.code != 200) Resource.Error("Lyrics unavailable")
                else if (allowPrivate && lyric.isNeteasePlaceholder()) Resource.Success(privateCloudLyric(id) ?: lyric)
                else Resource.Success(lyric)
            }
            is Resource.Error -> response
            Resource.Loading -> Resource.Loading
        }
    }

    private suspend fun privateCloudLyric(id: String): Lyric? {
        return try {
            sourceRouter.registry.awaitInitialized()
            val provider = sourceRouter.registry.provider(ProviderIds.NETEASE) as? ScriptMusicProvider ?: return null
            val revision = provider.accountRevision.value
            val bound = features.bind(provider.id, "cloud-lyrics:$id", expectedProvider = provider,
                expectedAccountRevision = revision)
            bound.whileCurrent {
                // accountId 可能为空：交给 provider 用 storage["userId"] 兜底，不在这里直接放弃
                val uid = sourceRouter.account(provider.id)?.ref?.accountId?.value.orEmpty()
                provider.cloudLyric(id, uid, revision)?.also { it.privateSession = bound }
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getAMLLyric(id: String): Resource<String> = fetchAmlLyric(id, client)

    private suspend fun request(request: Request): Resource<String> = requestLyricText(client, request)
}

private val QQSongMid = Regex("[A-Za-z0-9]{1,80}")

internal fun verifiedQQTrack(json: String, mid: String): JsonObject? = runCatching {
    val response = JsonParser.parseString(json).asJsonObject
    val detail = response.getAsJsonObject("req") ?: return@runCatching null
    if (response.get("code")?.asInt != 0 || detail.get("code")?.asInt != 0) return@runCatching null
    val track = detail.getAsJsonObject("data")?.getAsJsonObject("track_info") ?: return@runCatching null
    if (track.get("mid")?.asString != mid) return@runCatching null
    track.takeIf { it.get("id")?.asString?.let(::positiveLyricId) == true }
}.getOrNull()

internal fun parseNativeQQSong(json: String, metadata: MediaMetadata): QQSong? = runCatching {
    if (metadata.trackRef.providerId != "qqmusic") return@runCatching null
    val mid = metadata.trackRef.trackId
    val track = verifiedQQTrack(json, mid) ?: return@runCatching null
    val songId = track.get("id").asString
    val album = track.getAsJsonObject("album")
    val performers = track.getAsJsonArray("singer")?.mapNotNull { singer ->
        singer.asJsonObject.get("name")?.asString?.takeIf(String::isNotBlank)
    }.orEmpty()
    QQSong(
        id = metadata.lyricStorageKey(),
        qid = songId,
        title = track.get("title")?.asString.orEmpty().ifBlank { metadata.title },
        artist = performers.joinToString(",").ifBlank { metadata.artists.joinToString(",") { it.name } },
        album = album?.get("title")?.asString.orEmpty().ifBlank {
            album?.get("name")?.asString.orEmpty().ifBlank { metadata.album.title }
        },
        duration = track.get("interval")?.asLong?.takeIf { it > 0 } ?: metadata.duration / 1_000L,
        mid = mid,
    )
}.getOrNull()

internal suspend fun fetchAmlLyric(id: String, client: OkHttpClient): Resource<String> {
    if (!positiveLyricId(id)) return Resource.Error("No lyric identity")
    suspend fun fetch(url: String): Resource<String> {
        val response = requestLyricText(client, Request.Builder().url(url).build())
        if (response !is Resource.Success) return response
        return withContext(Dispatchers.Default) {
            val parser = TTMLParser()
            val valid = parser.canParse(response.data) && runCatching {
                parser.parse(response.data).lines.any { it.end > it.start }
            }.getOrDefault(false)
            if (valid) response else Resource.Error("Invalid TTML lyric response")
        }
    }

    // Leave time for the upstream request on the preloader's shorter deadline.
    val mirror = withTimeoutOrNull(AmlMirrorTimeoutMillis) {
        fetch("https://amlldb.bikonoo.com/ncm-lyrics/$id.ttml")
    }
    return if (mirror is Resource.Success) mirror
    else fetch("https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/ncm-lyrics/$id.ttml")
}

private suspend fun requestLyricText(client: OkHttpClient, request: Request): Resource<String> =
    withContext(Dispatchers.IO) {
        try {
            readDownloadResponse(client, request) { response ->
                if (!response.isSuccessful) Resource.Error("Lyrics unavailable")
                else {
                    val source = response.body.source()
                    source.request(MaxLyricResponseBytes + 1L)
                    if (source.buffer.size > MaxLyricResponseBytes) Resource.Error("Invalid lyric response")
                    else Resource.Success(source.readUtf8())
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { Resource.Error("Lyric request failed") }
    }

internal fun positiveLyricId(id: String): Boolean = id.toLongOrNull()?.let { it > 0 } == true
internal fun nativeLyricIdentity(metadata: MediaMetadata): String? = metadata.trackRef
    .takeIf { it.providerId == ProviderIds.NETEASE && positiveLyricId(it.trackId) }?.trackId

internal data class LyricCatalogTrack(
    val track: Track,
    val titleAliases: List<String> = emptyList(),
    val artistAliases: List<List<String>> = emptyList(),
)

internal fun matchingLyricIdentity(origin: LyricCatalogTrack, candidates: List<LyricCatalogTrack>): String? {
    val playing = origin.track
    if (playing.title.isBlank() || playing.artists.none { it.name.isNotBlank() } || playing.durationMs <= 0) return null
    val isrc = normalizeIsrc(playing.isrc)
    val eligible = candidates.filter { (track) ->
        track.ref.providerId == ProviderIds.NETEASE && positiveLyricId(track.ref.trackId) &&
            track.durationMs > 0 && track.explicit == playing.explicit &&
            abs(playing.durationMs - track.durationMs) <= minOf(3_000L, playing.durationMs / 50)
    }
    val ranked = eligible.mapNotNull { candidate ->
        val catalog = candidate.track
        val candidateIsrc = normalizeIsrc(catalog.isrc)
        if (isrc != null && candidateIsrc != null && isrc != candidateIsrc) return@mapNotNull null
        val score = QQLyricMatcher.recordingScore(
            playing, catalog, origin.titleAliases.firstOrNull(), origin.artistAliases,
            candidate.titleAliases, candidate.artistAliases,
            verifiedIsrc = isrc != null && isrc == candidateIsrc,
        ) ?: return@mapNotNull null
        catalog.ref to score
    }.sortedByDescending { it.second }.distinctBy { it.first }
    val best = ranked.firstOrNull() ?: return null
    val nextScore = ranked.getOrNull(1)?.second
    return best.first.trackId.takeIf { nextScore == null || best.second - nextScore >= NeteaseRecordingScoreMargin }
}

private fun JsonObject.namesIn(vararg keys: String): List<String> = keys.flatMap { key ->
    get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull {
        it.takeIf { value -> value.isJsonPrimitive && value.asJsonPrimitive.isString }
            ?.asString?.takeIf(String::isNotBlank)
    }.orEmpty()
}.distinct()

/** Only the public fields needed to identify a recording cross the lyric boundary. */
internal fun parseLyricSearchResponse(json: String): List<LyricCatalogTrack>? = runCatching {
    val response = JsonParser.parseString(json).asJsonObject
    if (response.get("code")?.asInt != 200) return@runCatching null
    val result = response.getAsJsonObject("result") ?: return@runCatching null
    result.getAsJsonArray("songs")?.take(30).orEmpty().mapNotNull { element ->
        runCatching {
            val song = element.asJsonObject
            val id = song.get("id").asString.takeIf(::positiveLyricId) ?: return@runCatching null
            val credits = (song.getAsJsonArray("artists") ?: song.getAsJsonArray("ar"))?.mapNotNull credit@{ value ->
                val artist = value.takeIf { it.isJsonObject }?.asJsonObject ?: return@credit null
                val name = artist.get("name")?.asString?.takeIf(String::isNotBlank) ?: return@credit null
                SourceArtist(name) to artist.namesIn("alias", "alia", "transNames", "tns")
            }.orEmpty()
            val title = song.get("name").asString.takeIf(String::isNotBlank) ?: return@runCatching null
            val duration = sequenceOf(song.get("duration"), song.get("dt")).mapNotNull {
                it?.takeIf { item -> item.isJsonPrimitive }?.asString?.toLongOrNull()?.takeIf { millis -> millis > 0 }
            }.firstOrNull() ?: 0L
            LyricCatalogTrack(
                Track(TrackRef(ProviderIds.NETEASE, id), title, credits.map { it.first },
                    SourceAlbum((song.getAsJsonObject("album") ?: song.getAsJsonObject("al"))?.get("name")?.asString.orEmpty()),
                    durationMs = duration,
                    isrc = song.get("isrc")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf(String::isNotBlank),
                    version = song.get("version")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString?.takeIf(String::isNotBlank),
                ),
                titleAliases = song.namesIn("alias", "alia", "transNames", "tns"),
                artistAliases = credits.map { it.second },
            )
        }.getOrNull()
    }
}.getOrNull()
