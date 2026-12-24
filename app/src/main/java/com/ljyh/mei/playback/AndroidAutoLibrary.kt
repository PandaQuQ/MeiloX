package com.ljyh.mei.playback

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.ljyh.mei.R
import com.ljyh.mei.data.model.MediaMetadata as MeiMediaMetadata
import com.ljyh.mei.data.model.room.SourceType
import com.ljyh.mei.data.model.toMediaItem
import com.ljyh.mei.data.model.toMediaMetadata
import com.ljyh.mei.di.repository.HistoryRepository
import com.ljyh.mei.di.repository.SongRepository
import com.ljyh.mei.source.api.AlbumRef
import com.ljyh.mei.source.api.ArtistRef
import com.ljyh.mei.source.api.FeedKind
import com.ljyh.mei.source.api.LibraryCollection
import com.ljyh.mei.source.api.PageRequest
import com.ljyh.mei.source.api.PlaylistRef
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.api.SourceAlbumInfo
import com.ljyh.mei.source.api.SourceArtistInfo
import com.ljyh.mei.source.api.SourceCapability
import com.ljyh.mei.source.api.SourceErrorCode
import com.ljyh.mei.source.api.SourceException
import com.ljyh.mei.source.api.SourceFeedCard
import com.ljyh.mei.source.api.SourceFeedLayout
import com.ljyh.mei.source.api.SourceFeedPage
import com.ljyh.mei.source.api.SourceFeedSection
import com.ljyh.mei.source.api.SourceFeedTarget
import com.ljyh.mei.source.api.SourceItem
import com.ljyh.mei.source.api.SourcePlaylist
import com.ljyh.mei.source.api.Track
import com.ljyh.mei.source.api.TrackRefCodec
import com.ljyh.mei.source.core.SourcePreferences
import com.ljyh.mei.source.core.SourceRouter
import com.ljyh.mei.utils.aaBrowseCoverUrl
import com.ljyh.mei.utils.aaNowPlayingCoverUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Android Auto / Media3 [androidx.media3.session.MediaLibraryService] browse tree backed by
 * MeiloX's v2 multi-source router and local Room repositories.
 *
 * Hierarchy (<= 3 levels):
 * - Root: Home, Explore, Library, History
 * - Home: active source's HOME feed sections (cards, playlists, albums, tracks)
 * - Explore: active source's DISCOVER feed sections + categories
 * - Library: flat shortcuts (Liked Songs, Local/Downloads) + Created/Saved Playlists + Saved Albums
 * - History: recent local playback history (also returned for AA `isRecent` resumption)
 */
@UnstableApi
class AndroidAutoLibrary(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sourceRouter: SourceRouter,
    private val sourcePreferences: SourcePreferences,
    private val historyRepository: HistoryRepository,
    private val songRepository: SongRepository,
) {
    private val childrenCache = ConcurrentHashMap<String, List<MediaItem>>()
    private val trackCache = ConcurrentHashMap<String, MeiMediaMetadata>()

    @Volatile
    private var lastBrowserPackage: String? = null

    fun onGetLibraryRoot(
        controller: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        lastBrowserPackage = controller.packageName
        return try {
            val rootExtras = Bundle().apply {
                putBoolean(EXTRAS_KEY_CONTENT_STYLE_SUPPORTED, true)
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                )
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
                )
            }
            val resultParams = LibraryParams.Builder()
                .setRecent(params?.isRecent == true)
                .setOffline(params?.isOffline == true)
                .setSuggested(params?.isSuggested == true)
                .setExtras(rootExtras)
                .build()
            if (params?.isRecent == true) {
                val recent = browsableItem(
                    mediaId = HISTORY,
                    title = context.getString(R.string.app_tab_library_history),
                )
                Futures.immediateFuture(LibraryResult.ofItem(recent, resultParams))
            } else {
                val root = browsableItem(
                    mediaId = ROOT,
                    title = context.getString(R.string.app_name),
                    extras = rootExtras,
                )
                Futures.immediateFuture(LibraryResult.ofItem(root, resultParams))
            }
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "onGetLibraryRoot failed (isRecent=%s)", params?.isRecent)
            val fallbackId = if (params?.isRecent == true) HISTORY else ROOT
            val fallbackTitle = if (params?.isRecent == true) {
                context.getString(R.string.app_tab_library_history)
            } else {
                context.getString(R.string.app_name)
            }
            Futures.immediateFuture(
                LibraryResult.ofItem(browsableItem(fallbackId, fallbackTitle), params),
            )
        }
    }

    fun onGetChildren(
        controller: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        lastBrowserPackage = controller.packageName
        val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
        scope.launch {
            try {
                val items = loadChildren(parentId)
                val pageItems = paginate(items, page, pageSize)
                ArtworkContentProvider.prefetchBrowseFromItems(context, pageItems)
                future.set(LibraryResult.ofItemList(pageItems, params))
            } catch (error: Exception) {
                Timber.tag(TAG).e(error, "onGetChildren failed for %s", parentId)
                future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
            }
        }
        return future
    }

    fun onGetItem(
        controller: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        lastBrowserPackage = controller.packageName
        val future = SettableFuture.create<LibraryResult<MediaItem>>()
        scope.launch {
            try {
                val item = resolveItem(mediaId)
                if (item != null) {
                    future.set(LibraryResult.ofItem(item, /* params= */ null))
                } else {
                    future.set(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                }
            } catch (error: Exception) {
                Timber.tag(TAG).e(error, "onGetItem failed for %s", mediaId)
                future.set(LibraryResult.ofError(SessionError.ERROR_UNKNOWN))
            }
        }
        return future
    }

    fun onSearch(
        controller: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> =
        Futures.immediateFuture(LibraryResult.ofVoid(params))

    fun onGetSearchResult(
        controller: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(), params))

    fun resolvePlayableItems(mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
        val future = SettableFuture.create<List<MediaItem>>()
        scope.launch {
            try {
                future.set(mediaItems.map { item -> resolvePlayable(item) })
            } catch (error: Exception) {
                Timber.tag(TAG).e(error, "resolvePlayableItems failed")
                future.setException(error)
            }
        }
        return future
    }

    fun resolveSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        scope.launch {
            try {
                future.set(expandBrowseToQueue(mediaItems, startIndex, startPositionMs))
            } catch (error: Exception) {
                Timber.tag(TAG).e(error, "resolveSetMediaItems failed")
                future.setException(error)
            }
        }
        return future
    }

    private suspend fun expandBrowseToQueue(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): MediaSession.MediaItemsWithStartPosition {
        if (mediaItems.size != 1) {
            val resolved = mediaItems.map { resolvePlayable(it) }
            val index = startIndex.coerceIn(0, (resolved.size - 1).coerceAtLeast(0))
            return MediaSession.MediaItemsWithStartPosition(resolved, index, startPositionMs)
        }
        val requested = mediaItems.single()
        val (parentId, songId) = parseTrackMediaId(requested.mediaId)
        val expanded = if (!parentId.isNullOrBlank()) {
            queueFromParent(parentId, songId, requested)
        } else {
            queueFromCachedParents(songId, requested)
        }
        if (expanded != null) {
            return MediaSession.MediaItemsWithStartPosition(
                expanded.first,
                expanded.second,
                /* startPositionMs= */ 0L,
            )
        }
        val single = resolvePlayable(requested)
        return MediaSession.MediaItemsWithStartPosition(listOf(single), 0, startPositionMs)
    }

    private suspend fun queueFromParent(
        parentId: String,
        songId: String,
        requested: MediaItem,
    ): Pair<List<MediaItem>, Int>? {
        val browseItems = loadChildrenCached(parentId)
        val sourceItems = if (parentId == HOME || parentId == EXPLORE || parentId == LIBRARY || parentId.startsWith(EXPLORE_CAT_PREFIX)) {
            val match = browseItems.firstOrNull {
                it.mediaMetadata.isPlayable == true && songIdFromMediaId(it.mediaId) == songId
            } ?: return null
            val group = match.mediaMetadata.extras
                ?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE)
            browseItems.filter {
                it.mediaMetadata.isPlayable == true &&
                    (group == null || group == it.mediaMetadata.extras
                        ?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE))
            }
        } else {
            browseItems
        }
        val playables = playableQueueItems(sourceItems, requested)
        if (playables.isEmpty()) return null
        val index = playables.indexOfFirst { it.mediaId == songId }.takeIf { it >= 0 }
            ?: playables.indexOfFirst { songIdFromMediaId(it.mediaId) == songId }.takeIf { it >= 0 }
            ?: 0
        return playables to index
    }

    private suspend fun queueFromCachedParents(
        songId: String,
        requested: MediaItem,
    ): Pair<List<MediaItem>, Int>? {
        val entries = childrenCache.entries.toList().asReversed()
        for ((parentId, children) in entries) {
            if (parentId == ROOT || parentId == HOME || parentId == EXPLORE || parentId == LIBRARY || parentId.startsWith(EXPLORE_CAT_PREFIX)) {
                val match = children.firstOrNull {
                    it.mediaMetadata.isPlayable == true && songIdFromMediaId(it.mediaId) == songId
                } ?: continue
                val group = match.mediaMetadata.extras
                    ?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE)
                val siblings = children.filter {
                    it.mediaMetadata.isPlayable == true &&
                        (group == null || group == it.mediaMetadata.extras
                            ?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE))
                }
                val playables = playableQueueItems(siblings, requested)
                val index = playables.indexOfFirst { it.mediaId == songId }.takeIf { it >= 0 } ?: 0
                if (playables.isNotEmpty()) return playables to index
            } else {
                val hasSong = children.any {
                    it.mediaMetadata.isPlayable == true && songIdFromMediaId(it.mediaId) == songId
                }
                if (!hasSong) continue
                val playables = playableQueueItems(children, requested)
                val index = playables.indexOfFirst { it.mediaId == songId }.takeIf { it >= 0 } ?: 0
                if (playables.isNotEmpty()) return playables to index
            }
        }
        return null
    }

    private suspend fun playableQueueItems(
        browseItems: List<MediaItem>,
        requested: MediaItem,
    ): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        for (item in browseItems) {
            if (item.mediaMetadata.isPlayable != true) continue
            if (item.mediaId == LOGIN_ID || item.mediaId == EMPTY_ID || item.mediaId == ERROR_ID) continue
            out += resolvePlayable(item)
        }
        val reqSong = songIdFromMediaId(requested.mediaId)
        if (out.none { it.mediaId == reqSong }) {
            out.add(0, resolvePlayable(requested))
        }
        return out
    }

    private suspend fun loadChildrenCached(parentId: String): List<MediaItem> {
        childrenCache[parentId]?.let { return it }
        return loadChildren(parentId)
    }

    private suspend fun loadChildren(parentId: String): List<MediaItem> {
        val items = when {
            parentId == ROOT || parentId.isEmpty() -> rootTabs()
            parentId == HOME -> homeChildren()
            parentId == EXPLORE -> exploreChildren()
            parentId == LIBRARY -> libraryFlatChildren()
            parentId == HISTORY -> recentTracks(parentId = HISTORY)
            parentId == LIB_SONGS -> likedTracks(parentId = LIB_SONGS, providerId = null)
            parentId.startsWith(LIB_SONGS_PREFIX) ->
                likedTracks(parentId = parentId, providerId = parentId.removePrefix(LIB_SONGS_PREFIX))
            parentId == LIB_DOWNLOADS -> downloadTracks(parentId = LIB_DOWNLOADS)
            parentId.startsWith(PLAYLIST_PREFIX) -> {
                val ref = parseContentRef(parentId.removePrefix(PLAYLIST_PREFIX))
                if (ref != null) playlistTracks(parentId, PlaylistRef(ref.first, ref.second)) else listOf(emptyItem())
            }
            parentId.startsWith(ALBUM_PREFIX) -> {
                val ref = parseContentRef(parentId.removePrefix(ALBUM_PREFIX))
                if (ref != null) albumTracks(parentId, AlbumRef(ref.first, ref.second)) else listOf(emptyItem())
            }
            parentId.startsWith(ARTIST_PREFIX) -> {
                val ref = parseContentRef(parentId.removePrefix(ARTIST_PREFIX))
                if (ref != null) artistTracks(parentId, ArtistRef(ref.first, ref.second)) else listOf(emptyItem())
            }
            parentId.startsWith(EXPLORE_CAT_PREFIX) -> {
                val parsed = parseContentRef(parentId.removePrefix(EXPLORE_CAT_PREFIX))
                if (parsed != null) exploreCategoryChildren(parentId, parsed.first, parsed.second) else listOf(emptyItem())
            }
            else -> emptyList()
        }
        if (items.isNotEmpty() && items.none { it.mediaId == ERROR_ID }) {
            childrenCache[parentId] = items
        }
        return items
    }

    private fun rootTabs(): List<MediaItem> = listOf(
        rootTab(HOME, R.string.app_tab_home, R.drawable.ic_aa_tab_home),
        rootTab(EXPLORE, R.string.app_tab_explore, R.drawable.ic_aa_tab_explore),
        rootTab(LIBRARY, R.string.app_tab_library, R.drawable.ic_aa_tab_library),
        rootTab(HISTORY, R.string.app_tab_library_history, R.drawable.ic_aa_tab_history),
    )

    private fun rootTab(
        mediaId: String,
        @StringRes titleRes: Int,
        @DrawableRes iconRes: Int,
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            )
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
        }
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(context.getString(titleRes))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setArtworkUri(resourceUri(iconRes))
                    .setExtras(extras)
                    .build(),
            )
            .build()
    }

    private suspend fun activeBrowseProviderId(): String? {
        sourceRouter.registry.awaitInitialized()
        val preferred = sourcePreferences.snapshot().preferredBrowseProvider
        val providers = sourceRouter.registry.providers.value
        val preferredProvider = providers.firstOrNull { it.id == preferred }
        if (preferredProvider != null) return preferredProvider.id
        return providers.firstOrNull { it.id != ProviderIds.LOCAL }?.id
            ?: providers.firstOrNull()?.id
    }

    private suspend fun homeChildren(): List<MediaItem> {
        val providerId = activeBrowseProviderId() ?: return listOf(emptyItem())
        return try {
            val page = sourceRouter.getFeed(providerId, FeedKind.HOME)
            val items = feedPageToMediaItems(HOME, page)
            items.ifEmpty { listOf(emptyItem()) }
        } catch (error: SourceException) {
            handleSourceError("homeChildren", error)
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "homeChildren failed")
            listOf(errorItem())
        }
    }

    private suspend fun exploreChildren(): List<MediaItem> {
        val providerId = activeBrowseProviderId() ?: return listOf(emptyItem())
        return try {
            val page = sourceRouter.getFeed(providerId, FeedKind.DISCOVER)
            val items = ArrayList<MediaItem>()
            items += feedPageToMediaItems(EXPLORE, page)
            if (page.categories.isNotEmpty()) {
                val catGroup = context.getString(R.string.app_tab_explore)
                for (category in page.categories) {
                    val extras = Bundle().apply {
                        putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, catGroup)
                    }
                    items += browsableItem(
                        mediaId = "$EXPLORE_CAT_PREFIX${encodeContentRef(providerId, category.id)}",
                        title = category.title,
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                        extras = extras,
                    )
                }
            }
            items.ifEmpty { listOf(emptyItem()) }
        } catch (error: SourceException) {
            handleSourceError("exploreChildren", error)
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "exploreChildren failed")
            listOf(errorItem())
        }
    }

    private suspend fun exploreCategoryChildren(
        parentId: String,
        providerId: String,
        categoryId: String,
    ): List<MediaItem> {
        return try {
            sourceRouter.registry.awaitInitialized()
            val page = sourceRouter.getFeed(providerId, FeedKind.DISCOVER, categoryId = categoryId)
            feedPageToMediaItems(parentId, page).ifEmpty { listOf(emptyItem()) }
        } catch (error: SourceException) {
            handleSourceError("exploreCategoryChildren", error)
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "exploreCategoryChildren failed")
            listOf(errorItem())
        }
    }

    private fun feedPageToMediaItems(parentId: String, page: SourceFeedPage): List<MediaItem> {
        val items = ArrayList<MediaItem>()
        for (section in page.sections) {
            items += feedSectionToMediaItems(parentId, section)
        }
        return items
    }

    private fun feedSectionToMediaItems(parentId: String, section: SourceFeedSection): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        val groupTitle = section.title.takeIf { it.isNotBlank() }
        for (card in section.cards) {
            feedCardToMediaItem(card, groupTitle)?.let { out += it }
        }
        for (item in section.items) {
            sourceItemToMediaItem(parentId, item, groupTitle, section.layout)?.let { out += it }
        }
        return out
    }

    private fun feedCardToMediaItem(card: SourceFeedCard, groupTitle: String?): MediaItem? {
        val target = card.target as? SourceFeedTarget.Content ?: return null
        val extras = Bundle().apply {
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        return when (val ref = target.ref) {
            is PlaylistRef -> browsableItem(
                mediaId = "$PLAYLIST_PREFIX${encodeContentRef(ref.providerId, ref.playlistId)}",
                title = card.title,
                subtitle = card.subtitle.takeIf { it.isNotBlank() },
                artworkUri = browseArtworkUri(card.artworkUrl),
                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                extras = extras,
            )
            is AlbumRef -> browsableItem(
                mediaId = "$ALBUM_PREFIX${encodeContentRef(ref.providerId, ref.albumId)}",
                title = card.title,
                subtitle = card.subtitle.takeIf { it.isNotBlank() },
                artworkUri = browseArtworkUri(card.artworkUrl),
                mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
                extras = extras,
            )
            is ArtistRef -> browsableItem(
                mediaId = "$ARTIST_PREFIX${encodeContentRef(ref.providerId, ref.artistId)}",
                title = card.title,
                subtitle = card.subtitle.takeIf { it.isNotBlank() },
                artworkUri = browseArtworkUri(card.artworkUrl),
                mediaType = MediaMetadata.MEDIA_TYPE_ARTIST,
                extras = extras,
            )
            else -> null
        }
    }

    private fun sourceItemToMediaItem(
        parentId: String,
        item: SourceItem,
        groupTitle: String?,
        layout: SourceFeedLayout? = null,
    ): MediaItem? = when (item) {
        is SourceItem.TrackItem -> trackBrowseItem(parentId, item.track, groupTitle)
        is SourceItem.PlaylistItem -> playlistBrowseItem(item.playlist, groupTitle)
        is SourceItem.AlbumItem -> albumBrowseItem(item.album, groupTitle)
        is SourceItem.ArtistItem -> artistBrowseItem(item.artist, groupTitle)
    }

    private suspend fun libraryFlatChildren(): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        val providerId = activeBrowseProviderId()
        val shortcutsGroup = context.getString(R.string.app_tab_library)

        if (providerId != null) {
            out += browsableItem(
                mediaId = "$LIB_SONGS_PREFIX$providerId",
                title = context.getString(R.string.app_tab_library_songs),
                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                extras = Bundle().apply {
                    putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, shortcutsGroup)
                },
            )
        }
        out += browsableItem(
            mediaId = LIB_DOWNLOADS,
            title = context.getString(R.string.app_tab_library_downloads),
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            extras = Bundle().apply {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, shortcutsGroup)
            },
        )

        if (providerId == null) return out

        val provider = sourceRouter.registry.provider(providerId)
        val hasLibrary = provider != null && SourceCapability.LIBRARY in provider.capabilities
        if (!hasLibrary) return out

        val createdGroup = context.getString(R.string.library_created_playlists)
        val savedGroup = context.getString(R.string.library_collected_playlists)
        val albumGroup = context.getString(R.string.library_collected_albums)

        var authError = false

        runCatching {
            sourceRouter.library(providerId, LibraryCollection.CREATED_PLAYLISTS, PageRequest(limit = 50))
        }.onSuccess { page ->
            for (item in page.items) {
                sourceItemToMediaItem(LIBRARY, item, createdGroup)?.let { out += it }
            }
        }.onFailure { error ->
            if (isAuthError(error)) authError = true
            else Timber.tag(TAG).w(error, "library CREATED_PLAYLISTS failed")
        }

        if (!authError) {
            runCatching {
                sourceRouter.library(providerId, LibraryCollection.SAVED_PLAYLISTS, PageRequest(limit = 50))
            }.onSuccess { page ->
                for (item in page.items) {
                    sourceItemToMediaItem(LIBRARY, item, savedGroup)?.let { out += it }
                }
            }.onFailure { error ->
                if (isAuthError(error)) authError = true
                else Timber.tag(TAG).w(error, "library SAVED_PLAYLISTS failed")
            }
        }

        if (!authError) {
            runCatching {
                sourceRouter.library(providerId, LibraryCollection.SAVED_ALBUMS, PageRequest(limit = 50))
            }.onSuccess { page ->
                for (item in page.items) {
                    sourceItemToMediaItem(LIBRARY, item, albumGroup)?.let { out += it }
                }
            }.onFailure { error ->
                if (isAuthError(error)) authError = true
                else Timber.tag(TAG).w(error, "library SAVED_ALBUMS failed")
            }
        }

        if (authError && out.size <= 2) {
            out.add(0, loginItem())
        }
        return out
    }

    private suspend fun likedTracks(parentId: String, providerId: String?): List<MediaItem> {
        val pid = providerId ?: activeBrowseProviderId() ?: return listOf(emptyItem())
        return try {
            sourceRouter.registry.awaitInitialized()
            val page = sourceRouter.library(pid, LibraryCollection.LIKED_TRACKS, PageRequest(limit = 100))
            val tracks = page.items.filterIsInstance<SourceItem.TrackItem>().map { it.track }
            if (tracks.isEmpty()) listOf(emptyItem())
            else tracks.map { trackBrowseItem(parentId, it) }
        } catch (error: SourceException) {
            handleSourceError("likedTracks", error)
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "likedTracks failed")
            listOf(errorItem())
        }
    }

    private suspend fun playlistTracks(parentId: String, ref: PlaylistRef): List<MediaItem> {
        return try {
            sourceRouter.registry.awaitInitialized()
            val page = sourceRouter.playlistTracks(ref, PageRequest(limit = 100))
            if (page.items.isEmpty()) listOf(emptyItem())
            else page.items.map { trackBrowseItem(parentId, it) }
        } catch (error: SourceException) {
            handleSourceError("playlistTracks", error)
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "playlistTracks failed for %s", ref)
            listOf(errorItem())
        }
    }

    private suspend fun albumTracks(parentId: String, ref: AlbumRef): List<MediaItem> {
        return try {
            sourceRouter.registry.awaitInitialized()
            val page = sourceRouter.albumTracks(ref, PageRequest(limit = 100))
            if (page.items.isEmpty()) listOf(emptyItem())
            else page.items.map { trackBrowseItem(parentId, it) }
        } catch (error: SourceException) {
            handleSourceError("albumTracks", error)
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "albumTracks failed for %s", ref)
            listOf(errorItem())
        }
    }

    private suspend fun artistTracks(parentId: String, ref: ArtistRef): List<MediaItem> {
        return try {
            sourceRouter.registry.awaitInitialized()
            val page = sourceRouter.artistTracks(ref, PageRequest(limit = 100))
            if (page.items.isEmpty()) listOf(emptyItem())
            else page.items.map { trackBrowseItem(parentId, it) }
        } catch (error: SourceException) {
            handleSourceError("artistTracks", error)
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "artistTracks failed for %s", ref)
            listOf(errorItem())
        }
    }

    private suspend fun downloadTracks(parentId: String): List<MediaItem> {
        return try {
            val local = songRepository.getLocalSongs().first()
            val downloaded = songRepository.getSongsBySource(SourceType.DOWNLOAD).first()
            val seen = HashSet<String>()
            val combined = ArrayList<MeiMediaMetadata>()
            for (song in downloaded + local) {
                val meta = song.toMediaMetadata()
                val mediaId = TrackRefCodec.mediaId(meta.trackRef)
                if (seen.add(mediaId)) combined += meta
            }
            if (combined.isEmpty()) listOf(emptyItem())
            else combined.map { metadataBrowseItem(parentId, it) }
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "downloadTracks failed")
            listOf(errorItem())
        }
    }

    private suspend fun recentTracks(parentId: String): List<MediaItem> {
        return try {
            val recent = historyRepository.getRecentSongs(limit = 50)
            if (recent.isEmpty()) listOf(emptyItem())
            else recent.map { metadataBrowseItem(parentId, it.song.toMediaMetadata()) }
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "recentTracks failed")
            listOf(errorItem())
        }
    }

    private fun playlistBrowseItem(playlist: SourcePlaylist, groupTitle: String?): MediaItem {
        val subtitle = playlist.subtitle?.takeIf { it.isNotBlank() }
            ?: playlist.trackCount.takeIf { it > 0 }?.let {
                context.getString(R.string.android_auto_track_count, it)
            }
            ?: playlist.creatorName.takeIf { it.isNotBlank() }
        val extras = Bundle().apply {
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        return browsableItem(
            mediaId = "$PLAYLIST_PREFIX${encodeContentRef(playlist.ref.providerId, playlist.ref.playlistId)}",
            title = playlist.title,
            subtitle = subtitle,
            artworkUri = browseArtworkUri(playlist.artworkUrl),
            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
            extras = extras,
        )
    }

    private fun albumBrowseItem(album: SourceAlbumInfo, groupTitle: String?): MediaItem {
        val subtitle = album.artists.joinToString(" / ") { it.name }.takeIf { it.isNotBlank() }
            ?: album.trackCount.takeIf { it > 0 }?.let {
                context.getString(R.string.android_auto_track_count, it)
            }
        val extras = Bundle().apply {
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        return browsableItem(
            mediaId = "$ALBUM_PREFIX${encodeContentRef(album.ref.providerId, album.ref.albumId)}",
            title = album.title,
            subtitle = subtitle,
            artworkUri = browseArtworkUri(album.artworkUrl),
            mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
            extras = extras,
        )
    }

    private fun artistBrowseItem(artist: SourceArtistInfo, groupTitle: String?): MediaItem {
        val extras = Bundle().apply {
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        return browsableItem(
            mediaId = "$ARTIST_PREFIX${encodeContentRef(artist.ref.providerId, artist.ref.artistId)}",
            title = artist.name,
            artworkUri = browseArtworkUri(artist.artworkUrl),
            mediaType = MediaMetadata.MEDIA_TYPE_ARTIST,
            extras = extras,
        )
    }

    private fun trackBrowseItem(
        parentId: String,
        track: Track,
        groupTitle: String? = null,
    ): MediaItem = metadataBrowseItem(parentId, track.toMediaMetadata(), groupTitle)

    private fun metadataBrowseItem(
        parentId: String,
        meta: MeiMediaMetadata,
        groupTitle: String? = null,
    ): MediaItem {
        val songId = TrackRefCodec.mediaId(meta.trackRef)
        trackCache[songId] = meta
        val artistText = meta.artists.joinToString(" / ") { it.name }
        val extras = Bundle().apply {
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        return MediaItem.Builder()
            .setMediaId(encodeTrackMediaId(parentId, songId))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(meta.title)
                    .setArtist(artistText)
                    .setSubtitle(artistText)
                    .setAlbumTitle(meta.album.title)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setArtworkUri(browseArtworkUri(meta.coverUrl))
                    .setExtras(extras)
                    .build(),
            )
            .build()
    }

    private suspend fun resolveItem(mediaId: String): MediaItem? {
        if (mediaId == ROOT) {
            return browsableItem(ROOT, context.getString(R.string.app_name))
        }
        val songId = songIdFromMediaId(mediaId)
        trackCache[songId]?.let { return it.toMediaItem() }
        val local = songRepository.getSong(songId).first()
        if (local != null) return local.toMediaMetadata().toMediaItem()
        val ref = TrackRefCodec.decode(songId) ?: return null
        return runCatching {
            sourceRouter.registry.awaitInitialized()
            sourceRouter.getTrack(ref)?.toMediaMetadata()?.also { trackCache[songId] = it }?.toMediaItem()
        }.getOrNull()
    }

    private suspend fun resolvePlayable(item: MediaItem): MediaItem {
        if (item.localConfiguration?.tag is MeiMediaMetadata) return item
        val songId = songIdFromMediaId(item.mediaId)
        trackCache[songId]?.let { return it.toMediaItem() }
        val local = songRepository.getSong(songId).first()
        if (local != null) {
            val meta = local.toMediaMetadata()
            trackCache[songId] = meta
            return meta.toMediaItem()
        }
        val ref = TrackRefCodec.decode(songId)
        if (ref != null) {
            val remote = runCatching {
                sourceRouter.registry.awaitInitialized()
                sourceRouter.getTrack(ref)
            }.getOrNull()
            if (remote != null) {
                val meta = remote.toMediaMetadata()
                trackCache[songId] = meta
                return meta.toMediaItem()
            }
        }
        return item.buildUpon()
            .setMediaId(songId)
            .setUri(songId)
            .setCustomCacheKey(songId)
            .build()
    }

    private fun browsableItem(
        mediaId: String,
        title: String,
        subtitle: String? = null,
        artworkUri: Uri? = null,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        extras: Bundle? = null,
    ): MediaItem = MediaItem.Builder()
        .setMediaId(mediaId)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(mediaType)
                .setArtworkUri(artworkUri)
                .apply { if (extras != null) setExtras(extras) }
                .build(),
        )
        .build()

    private fun loginItem(): MediaItem = infoItem(LOGIN_ID, R.string.android_auto_login_required)
    private fun emptyItem(): MediaItem = infoItem(EMPTY_ID, R.string.android_auto_empty)
    private fun errorItem(): MediaItem = infoItem(ERROR_ID, R.string.android_auto_error)

    private fun infoItem(mediaId: String, @StringRes titleRes: Int): MediaItem = MediaItem.Builder()
        .setMediaId(mediaId)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(context.getString(titleRes))
                .setIsBrowsable(false)
                .setIsPlayable(false)
                .build(),
        )
        .build()

    private fun browseArtworkUri(rawUrl: String?): Uri? {
        val url = rawUrl?.takeIf { it.isNotBlank() } ?: return null
        if (url.startsWith("/") || url.startsWith("content://") || url.startsWith("file://")) {
            return url.toUri()
        }
        val resized = url.aaBrowseCoverUrl()
        val uri = ArtworkContentProvider.browseUri(context, resized)
        ArtworkContentProvider.grantReadForCar(context, uri, lastBrowserPackage)
        return uri
    }

    private fun resourceUri(@DrawableRes resId: Int): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(context.resources.getResourcePackageName(resId))
        .appendPath(context.resources.getResourceTypeName(resId))
        .appendPath(context.resources.getResourceEntryName(resId))
        .build()

    private fun isAuthError(error: Throwable): Boolean =
        error is SourceException &&
            (error.code == SourceErrorCode.AUTH_REQUIRED || error.code == SourceErrorCode.AUTH_EXPIRED)

    private fun handleSourceError(where: String, error: SourceException): List<MediaItem> {
        Timber.tag(TAG).w(error, "%s source error: %s", where, error.code)
        return when (error.code) {
            SourceErrorCode.AUTH_REQUIRED, SourceErrorCode.AUTH_EXPIRED -> listOf(loginItem())
            SourceErrorCode.UNSUPPORTED -> listOf(emptyItem())
            else -> listOf(errorItem())
        }
    }

    private fun paginate(items: List<MediaItem>, page: Int, pageSize: Int): ImmutableList<MediaItem> {
        if (items.isEmpty() || page < 0 || pageSize <= 0) return ImmutableList.of()
        val from = (page.toLong() * pageSize.toLong()).coerceAtMost(items.size.toLong()).toInt()
        if (from >= items.size) return ImmutableList.of()
        val to = (from + pageSize).coerceAtMost(items.size)
        return ImmutableList.copyOf(items.subList(from, to))
    }

    companion object {
        private const val TAG = "AndroidAutoLibrary"
        private const val EXTRAS_KEY_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"

        const val TRACK_SEP = "/track:"

        fun encodeTrackMediaId(parentId: String, songId: String): String = "$parentId$TRACK_SEP$songId"

        fun parseTrackMediaId(mediaId: String): Pair<String?, String> {
            val idx = mediaId.indexOf(TRACK_SEP)
            if (idx <= 0) return null to mediaId
            val parent = mediaId.substring(0, idx)
            val song = mediaId.substring(idx + TRACK_SEP.length)
            if (parent.isBlank() || song.isBlank()) return null to mediaId
            return parent to song
        }

        fun songIdFromMediaId(mediaId: String): String = parseTrackMediaId(mediaId).second

        private fun encodeContentRef(providerId: String, contentId: String): String =
            "${Uri.encode(providerId)}|${Uri.encode(contentId)}"

        private fun parseContentRef(encoded: String): Pair<String, String>? {
            val sep = encoded.indexOf('|')
            if (sep <= 0 || sep >= encoded.lastIndex) return null
            val providerId = Uri.decode(encoded.substring(0, sep))
            val contentId = Uri.decode(encoded.substring(sep + 1))
            if (providerId.isBlank() || contentId.isBlank()) return null
            return providerId to contentId
        }

        const val ROOT = "aa_root"
        const val HOME = "aa_home"
        const val EXPLORE = "aa_explore"
        const val LIBRARY = "aa_library"
        const val HISTORY = "aa_history"
        const val LIB_SONGS = "aa_lib_songs"
        const val LIB_SONGS_PREFIX = "aa_lib_songs:"
        const val LIB_DOWNLOADS = "aa_lib_downloads"
        const val EXPLORE_CAT_PREFIX = "aa_explore_cat:"
        const val PLAYLIST_PREFIX = "aa_playlist:"
        const val ALBUM_PREFIX = "aa_album:"
        const val ARTIST_PREFIX = "aa_artist:"
        private const val LOGIN_ID = "aa_login_required"
        private const val EMPTY_ID = "aa_empty"
        private const val ERROR_ID = "aa_error"

        val ALLOWED_PACKAGES = setOf(
            "com.google.android.projection.gearhead",
            "com.google.android.gms",
            "com.android.systemui",
            "com.google.android.carassistant",
            "com.google.android.googlequicksearchbox",
        )

        fun allowsSensitiveCommands(controller: MediaSession.ControllerInfo, appPackage: String): Boolean {
            if (controller.isTrusted || controller.packageName == appPackage) return true
            return controller.packageName in ALLOWED_PACKAGES
        }
    }
}
