package com.ljyh.mei.source.lyrics

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.data.model.isNeteasePlaceholderLrc
import com.ljyh.mei.source.script.ScriptNetworkPolicy
import com.ljyh.mei.utils.lyric.LRCParser
import com.ljyh.mei.utils.lyric.YRCParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

internal class NeteaseCloudLyricClient(private val policy: ScriptNetworkPolicy) {
    private companion object {
        const val MAX_RESPONSE_BYTES = 1_048_576L
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }

    private class Session(val ensureCurrent: () -> Unit)

    private val client = policy.client.newBuilder().followRedirects(false).addNetworkInterceptor { chain ->
        policy.guardExchange {
            checkNotNull(chain.request().tag(Session::class.java)).ensureCurrent()
            chain.proceed(chain.request())
        }
    }.build()

    suspend fun fetch(songId: String, userId: String, ensureCurrent: () -> Unit): Lyric? {
        if (!positiveLyricId(songId) || !positiveLyricId(userId)) return null
        val url = "https://interface.music.163.com/api/cloud/lyric/get".toHttpUrl().newBuilder()
            .addQueryParameter("songId", songId).addQueryParameter("userId", userId)
            .addQueryParameter("kv", "0").addQueryParameter("lv", "0").build()
        val request = Request.Builder().url(url).tag(Session::class.java, Session(ensureCurrent))
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://music.163.com/").build()
        ensureCurrent()
        return policy.exchange(client.newCall(request), ensureCurrent) { response, _ ->
            if (!response.isSuccessful) return@exchange null
            val source = response.body.source()
            if (source.request(MAX_RESPONSE_BYTES + 1L)) return@exchange null
            parseCloudLyric(source.readUtf8())
        }
    }
}

internal fun parseCloudLyric(text: String): Lyric? {
    val json = try {
        JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject ?: return null
    } catch (_: JsonParseException) { return null }
    if (json.get("code")?.takeIf { it.isJsonPrimitive }?.asString != "200") return null

    fun field(name: String): String? {
        val node = json.get(name) ?: return null
        val value = if (node.isJsonObject) node.asJsonObject.get("lyric") else node
        return value?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString?.takeIf(String::isNotBlank)
    }

    fun parseLrc(value: String?) = value?.takeUnless(::isNeteasePlaceholderLrc)
        ?.takeIf { LRCParser.parse(it, null).lines.isNotEmpty() }

    val karaoke = field("krc")
    val wordLyrics = karaoke?.let {
        try {
            it.takeIf(YRCParser::canParse)?.let { yrc ->
                YRCParser.parse(yrc, null).takeIf { lyrics -> lyrics.lines.isNotEmpty() }
            }
        } catch (_: RuntimeException) { null }
    }

    val lineTimed = parseLrc(field("lrc")) ?: if (wordLyrics == null) parseLrc(karaoke) else null
    if (lineTimed == null && wordLyrics == null) return null

    return Lyric(
        code = 200, klyric = null, lrc = lineTimed?.let { Lyric.Lrc(it, 0) },
        qfy = false, romalrc = null, sfy = false, sgc = false, tlyric = null, ytlrc = null,
        yrc = karaoke?.takeIf { wordLyrics != null }?.let { Lyric.Yrc(it, 0) }, pureMusic = false,
    ).also { lyric ->
        if (lineTimed != null && wordLyrics != null) {
            lyric.cloudLineLyrics = LRCParser.parseCloudWithWordTiming(lineTimed, wordLyrics)
        }
    }
}
