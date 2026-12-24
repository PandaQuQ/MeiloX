package com.ljyh.mei.source.lyrics

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.ljyh.mei.data.model.qq.u.GetLyricData
import com.ljyh.mei.data.model.qq.u.GetSearchData
import com.ljyh.mei.data.model.qq.u.LyricResult
import com.ljyh.mei.data.model.qq.u.SearchResult
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.data.network.QQMusicUApiService
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.data.network.safeApiCall
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Existing QQ lyric matching is an extension, not an advertised QQ audio provider. */
class QQLyricsExtension(private val api: QQMusicUApiService) {
    private val gson = Gson()

    data class BatchLyricRequest(
        val key: String,
        val song: QQSong,
        val songId: Long,
        val wordTimed: Boolean,
    )

    suspend fun search(keyword: String): Resource<SearchResult> = withContext(Dispatchers.IO) {
        safeApiCall {
            api.search(
                GetSearchData(
                    comm = GetSearchData.Comm(),
                    req = GetSearchData.Req(param = GetSearchData.Req.Param(query = keyword)),
                ),
            )
        }
    }

    /**
     * Executes multiple QQ search queries in a single `musicu.fcg` HTTP round-trip.
     * Returns one [Resource] per keyword in the same order.
     */
    suspend fun searchBatch(keywords: List<String>): List<Resource<SearchResult>> = withContext(Dispatchers.IO) {
        if (keywords.isEmpty()) return@withContext emptyList()
        if (keywords.size == 1) return@withContext listOf(search(keywords.first()))
        val payload = JsonObject().apply {
            add("comm", gson.toJsonTree(GetSearchData.Comm()))
            keywords.forEachIndexed { index, keyword ->
                add(
                    "s$index",
                    gson.toJsonTree(GetSearchData.Req(param = GetSearchData.Req.Param(query = keyword))),
                )
            }
        }
        val response = try {
            api.batch(payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withContext keywords.map { search(it) }
        }
        val rootCode = response.get("code")?.takeIf { it.isJsonPrimitive }?.asLong ?: -1L
        val ts = response.get("ts")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        val startTs = response.get("start_ts")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        val traceId = response.get("traceid")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        keywords.indices.map { index ->
            val sub = response.get("s$index")?.takeIf { it.isJsonObject }
            if (sub == null) {
                Resource.Error("Missing QQ batch search response")
            } else {
                runCatching {
                    val req = gson.fromJson(sub, SearchResult.Request::class.java)
                    Resource.Success(SearchResult(rootCode, ts, startTs, traceId, req))
                }.getOrElse { Resource.Error("Invalid QQ batch search response") }
            }
        }
    }

    suspend fun getLyrics(
        title: String,
        album: String,
        artist: String,
        duration: Long,
        id: Long,
        wordTimed: Boolean,
    ): Resource<LyricResult> = withContext(Dispatchers.IO) {
        safeApiCall {
            api.getLyric(
                GetLyricData(
                    comm = GetLyricData.Comm(),
                    getPlayLyricInfo = GetLyricData.GetPlayLyricInfo(
                        param = buildLyricParam(title, album, artist, duration, id, wordTimed),
                    ),
                ),
            )
        }
    }

    /**
     * Executes multiple `GetPlayLyricInfo` requests in a single `musicu.fcg` HTTP round-trip (~140ms
     * for 10 songs vs ~1.4s sequentially). Maps each request key to its parsed [Resource].
     */
    suspend fun getLyricsBatch(requests: List<BatchLyricRequest>): Map<String, Resource<LyricResult>> =
        withContext(Dispatchers.IO) {
            if (requests.isEmpty()) return@withContext emptyMap()
            if (requests.size == 1) {
                val req = requests.first()
                return@withContext mapOf(
                    req.key to getLyrics(
                        req.song.title, req.song.album, req.song.artist, req.song.duration, req.songId, req.wordTimed,
                    ),
                )
            }
            val payload = JsonObject().apply {
                add("comm", gson.toJsonTree(GetLyricData.Comm()))
                for (req in requests) {
                    val call = GetLyricData.GetPlayLyricInfo(
                        param = buildLyricParam(
                            req.song.title, req.song.album, req.song.artist, req.song.duration, req.songId, req.wordTimed,
                        ),
                    )
                    add(req.key, gson.toJsonTree(call))
                }
            }
            val response = try {
                api.batch(payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withContext requests.associate { req ->
                    req.key to getLyrics(
                        req.song.title, req.song.album, req.song.artist, req.song.duration, req.songId, req.wordTimed,
                    )
                }
            }
            val rootCode = response.get("code")?.takeIf { it.isJsonPrimitive }?.asInt ?: -1
            val ts = response.get("ts")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            val startTs = response.get("start_ts")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            val traceId = response.get("traceid")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            requests.associate { req ->
                val sub = response.get(req.key)?.takeIf { it.isJsonObject }
                val res = if (sub == null) {
                    Resource.Error("Missing QQ batch lyric response")
                } else {
                    runCatching {
                        val info = gson.fromJson(
                            sub,
                            LyricResult.MusicMusichallSongPlayLyricInfoGetPlayLyricInfo::class.java,
                        )
                        Resource.Success(LyricResult(rootCode, ts, startTs, traceId, info))
                    }.getOrElse { Resource.Error("Invalid QQ batch lyric response") }
                }
                req.key to res
            }
        }

    private fun buildLyricParam(
        title: String,
        album: String,
        artist: String,
        duration: Long,
        id: Long,
        wordTimed: Boolean,
    ): GetLyricData.GetPlayLyricInfo.GetLyric = if (wordTimed) {
        GetLyricData.GetPlayLyricInfo.GetLyric(
            singerName = encode(artist),
            songName = encode(title),
            albumName = encode(album),
            interval = duration,
            songID = id,
        )
    } else {
        GetLyricData.GetPlayLyricInfo.GetLyric(
            singerName = encode(artist),
            songName = encode(title),
            albumName = encode(album),
            interval = duration,
            songID = id,
            qrc = 0,
            qrcT = 0,
        )
    }

    private fun encode(value: String): String = Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
}
