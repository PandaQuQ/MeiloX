package com.ljyh.mei.source.core

import com.ljyh.mei.source.api.*
import com.ljyh.mei.source.script.SourceCatalogInvalidatedException
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class OwnedSourceLink internal constructor(internal val owner: MusicProvider, val target: SourceLinkTarget, internal val accountRevision: String?) {
    val providerId get() = owner.id
    override fun toString() = "OwnedSourceLink(<redacted>)"
}

/** Only a matching declared owner receives the URL, never the rest of a private clipboard. */
@Singleton
class SourceLinkRouter @Inject constructor(private val sources: SourceRouter, private val preferences: SourcePreferences) {
    private val registry get() = sources.registry

    suspend fun resolve(text: String): OwnedSourceLink? = sourceLinkUrls(text).firstNotNullOfOrNull { resolveUrl(it) }

    /** Route one URL as-is. Only clipboard text needs candidate extraction. */
    suspend fun resolveUrl(url: String): OwnedSourceLink? {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return null
        registry.awaitInitialized()
        val preferred = preferences.snapshot().preferredBrowseProvider
        val owners = registry.providers.value.filter {
            it.status == SourceStatus.READY && SourceCapability.LINKS in it.capabilities &&
                it is SourceLinkCapability && host in it.linkHosts
        }
        // An ambiguous host is handled only by the source the user explicitly selected.
        val owner = owners.firstOrNull { it.id == preferred } ?: owners.singleOrNull() ?: return null
        val revision = (owner as? AccountRevisionCapability)?.accountRevision?.first()
        val target = try { (owner as SourceLinkCapability).resolveLink(url) }
            catch (cancelled: CancellationException) { throw cancelled } catch (_: SourceException) { null }
        return target?.let { OwnedSourceLink(owner, it, revision) }?.takeIf { isCurrent(it) }
    }

    suspend fun isCurrent(link: OwnedSourceLink): Boolean = registry.provider(link.providerId) === link.owner &&
        (link.owner as? AccountRevisionCapability)?.accountRevision?.first() == link.accountRevision

    internal suspend fun loadTrack(link: OwnedSourceLink): Track? {
        val ref = (link.target as? SourceLinkTarget.Content)?.ref as? TrackRef ?: return null
        if (ref.providerId != link.providerId || !isCurrent(link)) return null
        val track = try {
            sources.getTrack(ref)
        } catch (changed: SourceCatalogInvalidatedException) {
            withContext(changed.retryContext) {
                if (!isCurrent(link)) return@withContext null
                try {
                    sources.getTrack(ref)
                } catch (_: SourceCatalogInvalidatedException) {
                    null
                }
            }
        }
        return track?.takeIf { isCurrent(link) }
    }
}

internal fun sourceLinkUrls(text: String): List<String> = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE)
    .findAll(text.take(16_384)).map { it.value.trimEnd('。', '，', '；', '）', '】', '”', '」') }
    .filter { it.length <= 8192 }.distinct().take(5).toList()
