package com.ljyh.mei.ui.screen.local

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore.Audio.Media
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ljyh.mei.di.AppDatabase
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalLibraryScannerInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
    private val context = object : ContextWrapper(app) {
        private val resolver = ContentResolver.wrap(IndexedAudio())
        override fun getContentResolver(): ContentResolver = resolver
    }

    @After fun close() = db.close()

    @Test fun inaccessibleRowsDoNotBlockValidAudioOrCreateDuplicates() = runBlocking {
        val wav = File.createTempFile("scanner", ".wav", app.cacheDir)
        try {
            wav.writeBytes(silentWave())
            val opened = mutableListOf<java.io.FileDescriptor>()
            val scanner = LocalLibraryScanner(context, db) { uri ->
                when (ContentUris.parseId(uri)) {
                    1L -> throw FileNotFoundException()
                    2L -> null
                    3L -> throw IOException()
                    4L -> throw SecurityException()
                    5L -> ParcelFileDescriptor.open(wav, ParcelFileDescriptor.MODE_READ_ONLY)
                        .also { opened.add(it.fileDescriptor) }
                    else -> error("Unexpected media ID")
                }
            }
            repeat(2) { pass ->
                val result = scanner.scan {}
                assertEquals(5, result.scanned)
                assertEquals(4, result.skipped)
                assertNotNull(result.error)
                assertEquals(1 - pass, result.added)
                assertEquals(pass, result.updated)
                for (id in 1..4) assertNull(db.songDao().getById("local_$id"))
                val song = checkNotNull(db.songDao().getById("local_5"))
                assertEquals(8000, song.sampleRate)
                assertTrue(song.duration in 990L..1010L)
                assertEquals(pass + 1, opened.size)
                assertFalse(opened.last().valid())
            }
        } finally {
            wav.delete()
        }
    }

    @Test fun cancellationStopsBeforeTheNextRow() = runBlocking {
        var attempts = 0
        val cancellation = CancellationException("cancel scan")
        val scanner = LocalLibraryScanner(context, db) {
            attempts++
            throw cancellation
        }
        try {
            scanner.scan {}
            fail("Scanner swallowed cancellation")
        } catch (error: CancellationException) {
            assertEquals(cancellation.message, error.message)
        }
        assertEquals(1, attempts)
        assertNull(db.songDao().getById("local_1"))
    }

    // All five rows remain indexed, even when the opener cannot access the file.
    private class IndexedAudio : ContentProvider() {
        override fun onCreate() = true
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?,
        ): MatrixCursor {
            val columns = requireNotNull(projection)
            val id = uri.lastPathSegment?.toIntOrNull()
            return MatrixCursor(columns).apply {
                for (row in 1..5) {
                    if (id != null && id != row) continue
                    addRow(columns.map {
                        when (it) {
                            Media._ID -> row
                            Media.DISPLAY_NAME -> "$row.wav"
                            Media.DURATION -> 500
                            Media.SIZE -> 16044
                            else -> null
                        }
                    })
                }
            }
        }
        override fun getType(uri: Uri) = "audio/wav"
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("Read only")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Read only")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read only")
    }

    // One second of mono PCM. The indexed duration is deliberately inaccurate.
    private fun silentWave() = ByteBuffer.allocate(16044).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(16036).put("WAVEfmt ".toByteArray())
        putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
        put("data".toByteArray()).putInt(16000)
    }.array()
}
