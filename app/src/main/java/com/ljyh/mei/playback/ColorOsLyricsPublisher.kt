package com.ljyh.mei.playback

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.Rating
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import androidx.media3.session.MediaSession
import androidx.media3.session.PlatformLyricsSessionAccess
import com.ljyh.mei.R
import timber.log.Timber

internal const val COLOR_OS_TRANSLATION_ACTION =
    "io.github.andrealtb.lockscreenlyrics.action.TOGGLE_TRANSLATION"
private const val TRANSLATION_ACTION_OWNER = "com.ljyh.mei.playback.ColorOsLyricsPublisher"
private const val LYRIC_INFO = "lyricInfo"
private const val XIAOMI_LYRIC = "android.media.metadata.LYRIC"
private const val MAX_METADATA_BYTES = 512 * 1024

/** Overlays platform metadata without replacing the host session or its transport controls. */
internal class ColorOsLyricsPublisher(
    context: Context,
    session: MediaSession,
    private val translationActionEnabled: Boolean = Build.MANUFACTURER.let { manufacturer ->
        listOf("OPPO", "OnePlus", "realme", "OPlus").any { manufacturer.equals(it, ignoreCase = true) }
    },
    private val xiaomiLyricsEnabled: Boolean = listOf(Build.MANUFACTURER, Build.BRAND).any {
        it.equals("Xiaomi", ignoreCase = true) || it.equals("Redmi", ignoreCase = true)
    },
) {
    private val externalPlayer = session.player as? ExternalMediaPlayer
    private val platformSession = PlatformLyricsSessionAccess.get(session)
    private val controller = platformSession.controller
    private val translationAction = PlaybackState.CustomAction.Builder(
        COLOR_OS_TRANSLATION_ACTION,
        context.getString(R.string.lyrics_translation),
        context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_menu_manage,
    ).setExtras(Bundle().apply { putBoolean(TRANSLATION_ACTION_OWNER, true) }).build()
    private var mediaId: String? = null
    private var payload: String? = null
    private var hasTranslation = false
    private var lastPublished: String? = null
    private var xiaomiLrc: String? = null
    private var lastLrc: String? = null
    private var lastLrcMediaId: String? = null
    private var originalDescription: CharSequence? = null
    private var externalMediaId: String? = null
    private var externalLyric: String? = null
    private var lastExternalMediaId: String? = null
    private var lastExternalTitle: String? = null
    private var originalTitle: String? = null
    private var released = false
    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            publishMetadata()
            publishPlaybackState()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) = publishPlaybackState()
    }

    init {
        controller.registerCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun setLyrics(mediaId: String?, payload: String?, hasTranslation: Boolean = false, lrc: String? = null) {
        if (released) return
        this.mediaId = mediaId
        this.payload = payload
        xiaomiLrc = lrc?.takeIf { xiaomiLyricsEnabled && it.isNotEmpty() && it.length <= 128 * 1024 }
        this.hasTranslation = hasTranslation
        publishMetadata()
        publishPlaybackState()
    }

    fun setExternalLyrics(mediaId: String?, lyric: String?) {
        if (released) return
        if (externalPlayer != null) {
            externalPlayer.setExternalLyrics(mediaId, lyric)
            return
        }
        externalMediaId = mediaId
        externalLyric = lyric?.takeIf { it.isNotBlank() }
        publishMetadata()
    }

    private fun currentPayload(metadata: MediaMetadata): String? = payload.takeIf {
        mediaId != null && metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) == mediaId
    }

    private fun publishMetadata() {
        if (released) return
        try {
            val original = controller.metadata ?: return
            val current = original.getString(LYRIC_INFO)
            val currentId = original.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
            val currentLrc = original.getString(XIAOMI_LYRIC)
            val ownsLrc = currentLrc != null && currentLrc == lastLrc && currentId == lastLrcMediaId
            val description = original.getText(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION)
            // Xiaomi reads DISPLAY_DESCRIPTION first. Restore the host text when sharing stops.
            val hostDescription = if (ownsLrc && description.isNullOrEmpty()) originalDescription else description
            val currentTitle = original.getString(MediaMetadata.METADATA_KEY_TITLE)
            val ownsTitle = currentId != null && currentId == lastExternalMediaId && currentTitle == lastExternalTitle
            val lyric = externalLyric.takeIf { currentId != null && currentId == externalMediaId }
            if (lyric != null && !ownsTitle) originalTitle = currentTitle
            val title = lyric ?: if (ownsTitle) originalTitle else currentTitle
            val artwork = original.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: original.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            if (artwork != null) externalPlayer?.setArtwork(currentId, artwork)
            val addArtwork = artwork != null && original.getBitmap(MediaMetadata.METADATA_KEY_ART) == null
            val updateTitle = currentTitle != title
            fun buildCandidate(info: String?, lrc: String?): MediaMetadata? {
                // Only remove fields written by this publisher.
                val updateInfo = current != info && (info != null || (current != null && current == lastPublished))
                val updateLrc = currentLrc != lrc && (lrc != null || ownsLrc)
                val hideDescription = lrc != null && !description.isNullOrEmpty()
                if (!updateInfo && !updateLrc && !hideDescription && !updateTitle && !addArtwork) return null
                return copyMetadata(original, updateInfo, updateLrc, hideDescription).apply {
                    if (updateInfo && info != null) putString(LYRIC_INFO, info)
                    if (updateLrc && lrc != null) putString(XIAOMI_LYRIC, lrc)
                    if (updateLrc && lrc == null && hostDescription != null) {
                        putText(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, hostDescription)
                    }
                    if (updateTitle) putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    // Match the official client's three bitmap fields for legacy external controllers.
                    if (addArtwork) putBitmap(MediaMetadata.METADATA_KEY_ART, artwork)
                }.build()
            }
            var info = currentPayload(original)
            var lrc = xiaomiLrc.takeIf { currentId != null && currentId == mediaId }
            var candidate = buildCandidate(info, lrc) ?: return
            // Prefer the smaller line timeline on Xiaomi when both formats exceed the Binder budget.
            if ((info != null || lrc != null) && !candidate.fitsMetadataBudget()) {
                info = null
                candidate = buildCandidate(null, lrc) ?: return
                if (lrc != null && !candidate.fitsMetadataBudget()) {
                    lrc = null
                    candidate = buildCandidate(null, null) ?: return
                }
            }
            platformSession.setMetadata(candidate)
            lastPublished = info
            lastLrc = lrc
            lastLrcMediaId = currentId.takeIf { lrc != null }
            originalDescription = hostDescription.takeIf { lrc != null }
            lastExternalMediaId = currentId.takeIf { lyric != null }
            lastExternalTitle = lyric
        } catch (error: Exception) {
            Timber.w(error, "Platform lyric metadata publication failed")
        }
    }

    private fun publishPlaybackState() {
        if (released) return
        try {
            val original = controller.playbackState ?: return
            val metadata = controller.metadata
            val showTranslation = translationActionEnabled && hasTranslation && metadata != null &&
                currentPayload(metadata)?.let { it == metadata.getString(LYRIC_INFO) } == true
            val actions = original.customActions.orEmpty()
            val owned = actions.filter {
                it.action == COLOR_OS_TRANSLATION_ACTION && it.extras?.getBoolean(TRANSLATION_ACTION_OWNER) == true
            }
            if (showTranslation && actions.any { it.action == COLOR_OS_TRANSLATION_ACTION }) return
            if (!showTranslation && owned.isEmpty()) return
            val builder = PlaybackState.Builder()
                .setState(original.state, original.position, original.playbackSpeed, original.lastPositionUpdateTime)
                .setBufferedPosition(original.bufferedPosition)
                .setActions(original.actions)
                .setErrorMessage(original.errorMessage)
                .setActiveQueueItemId(original.activeQueueItemId)
                .setExtras(original.extras)
            actions.filterNot { it in owned }.forEach(builder::addCustomAction)
            if (showTranslation) builder.addCustomAction(translationAction)
            platformSession.setPlaybackState(builder.build())
        } catch (error: Exception) {
            Timber.w(error, "ColorOS translation action publication failed")
        }
    }

    fun release() {
        if (released) return
        controller.unregisterCallback(callback)
        setExternalLyrics(null, null)
        setLyrics(null, null)
        released = true
    }

    private fun MediaMetadata.fitsMetadataBudget(): Boolean {
        val parcel = Parcel.obtain()
        return try {
            writeToParcel(parcel, 0)
            parcel.dataSize() <= MAX_METADATA_BYTES
        } finally {
            parcel.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun copyMetadata(
        original: MediaMetadata,
        stripLyrics: Boolean,
        stripLrc: Boolean,
        stripDescription: Boolean,
    ): MediaMetadata.Builder {
        val parcel = Parcel.obtain()
        val values = try {
            original.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            requireNotNull(parcel.readBundle(MediaMetadata::class.java.classLoader))
        } finally {
            parcel.recycle()
        }
        // A fresh typed builder avoids ColorOS losing lazily parcelled bitmap fields.
        // Unknown keys still retain their original public MediaMetadata value types.
        return MediaMetadata.Builder().apply {
            values.keySet().forEach { key ->
                if (stripLyrics && key == LYRIC_INFO) return@forEach
                if (stripLrc && key == XIAOMI_LYRIC) return@forEach
                if (stripDescription && key == MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION) return@forEach
                when (val value = values.get(key)) {
                    is Bitmap -> putBitmap(key, value)
                    is Rating -> putRating(key, value)
                    is Long -> putLong(key, value)
                    is CharSequence -> putText(key, value)
                    null -> when (key) {
                        MediaMetadata.METADATA_KEY_ART,
                        MediaMetadata.METADATA_KEY_ALBUM_ART,
                        MediaMetadata.METADATA_KEY_DISPLAY_ICON -> putBitmap(key, null)
                        MediaMetadata.METADATA_KEY_RATING,
                        MediaMetadata.METADATA_KEY_USER_RATING -> putRating(key, null)
                        else -> putText(key, null)
                    }
                    // Leave unusual vendor metadata untouched instead of dropping its fields.
                    else -> error("Unsupported media metadata value type")
                }
            }
        }
    }
}
