package com.ljyh.mei.source.core

import android.content.Intent
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest

/** A click is a request, not just a URL: even two clicks on the same URL supersede one another. */
internal class ExternalMusicLinks {
    sealed interface Request {
        class View(val url: String) : Request {
            var queued = false
        }
        class Clipboard(val link: OwnedSourceLink) : Request
    }

    private val latest = MutableStateFlow<Request?>(null)
    val pendingViewUrl get() = (latest.value as? Request.View)?.takeUnless { it.queued }?.url
    private val received = MutableStateFlow(false)
    val receivedView = received.asStateFlow()

    fun receive(action: String?, url: String?, flags: Int = 0) {
        if (action != Intent.ACTION_VIEW || flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 ||
            url == null || url.length > 8192) return
        // Explicit intents bypass the manifest filter. Compare the parsed origin, not a string prefix.
        val uri = runCatching { URI(url) }.getOrNull() ?: return
        val scheme = uri.scheme?.lowercase()
        val defaultPort = when (scheme) { "https" -> 443; "http" -> 80; else -> return }
        val host = uri.host?.lowercase() ?: return
        if (uri.rawUserInfo != null || uri.rawAuthority.endsWith(':') ||
            (uri.port != -1 && uri.port != defaultPort)) return
        val path = uri.rawPath.orEmpty()
        val supported = when (host) {
            "music.163.com", "y.music.163.com" -> contentPath.matches(path) ||
                ((path.isEmpty() || path == "/") && contentFragment.matches(uri.rawFragment.orEmpty()))
            "st.music.163.com" -> path.startsWith("/listen-together/")
            else -> false
        }
        if (!supported) return
        val normalized = buildString {
            append(scheme).append("://").append(host).append(path)
            uri.rawQuery?.let { append('?').append(it) }
            uri.rawFragment?.let { append('#').append(it) }
        }
        received.value = true // Sticky even if a fast resolver finishes before the next UI frame.
        latest.value = Request.View(normalized)
    }

    fun confirmClipboard(link: OwnedSourceLink) {
        if (!received.value) latest.value = Request.Clipboard(link)
    }

    suspend fun collectPending(open: suspend (Request, isCurrent: () -> Boolean) -> Unit) {
        latest.collectLatest { request ->
            if (request != null) {
                if (request !is Request.View || !request.queued) open(request) { latest.value === request }
                // Keep pending work on lifecycle cancellation; never clear a newer click.
                latest.compareAndSet(request, null)
            }
        }
    }

    private companion object {
        const val CONTENT = "(?:song|playlist|album|artist)"
        val contentPath = Regex("/(?:m/)?$CONTENT/?")
        val contentFragment = Regex("/?$CONTENT\\?.+")
    }
}
