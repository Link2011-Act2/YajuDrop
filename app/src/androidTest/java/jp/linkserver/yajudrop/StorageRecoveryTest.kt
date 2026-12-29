package jp.linkserver.yajudrop

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.data.BINARY
import jp.linkserver.yajudrop.data.Output
import jp.linkserver.yajudrop.data.Storage
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class StorageRecoveryTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val token = "recovery-" + UUID.randomUUID()
    private val dir = File(app.cacheDir, token).apply { check(mkdir()) }
    private val media = app.contentResolver
    private val journal = app.getSharedPreferences(token, Context.MODE_PRIVATE)
    private val owned = mutableListOf<Uri>()

    // Never run recovery against the app's real workspace, even when a test is interrupted.
    private fun storage(resolver: ContentResolver = media) = Storage(object : ContextWrapper(app) {
        override fun getContentResolver() = resolver
        override fun getNoBackupFilesDir() = dir
        override fun getCacheDir() = dir
        override fun getSharedPreferences(name: String, mode: Int) = journal
    })

    @After fun clean() {
        owned.forEach { media.delete(it, null, null) }
        app.deleteSharedPreferences(token)
        dir.deleteRecursively()
    }

    private fun createPending(): Uri {
        val values = ContentValues().apply {
            put(DISPLAY_NAME, "$token-${owned.size}.bin")
            put(RELATIVE_PATH, "Download/YajuDrop/Received/")
            put(MIME_TYPE, BINARY)
            put(IS_PENDING, 1)
        }
        return checkNotNull(media.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)).also { owned += it }
    }

    private fun remember(vararg items: Uri) {
        assertTrue(journal.edit().putStringSet("uris", items.map(Uri::toString).toSet()).commit())
    }

    private fun pending() = journal.getStringSet("uris", emptySet()).orEmpty()
    private fun output() = Output(File(dir, "data").apply { writeText(token) }, "$token.bin", BINARY, false)

    @Test fun restartCleansOnlyInterruptedApkPreviewCopies() {
        val tmp = File.createTempFile("icon-", ".apk", dir).apply { writeText(token) }
        val others = listOf("icon-sample.apk", "icon-1.png", "user.apk").map { name ->
            File(dir, name).apply { writeText(token) }
        }
        val folder = File(dir, "icon-1.apk").apply { check(mkdir()) }
        storage().recover()
        assertFalse(tmp.exists())
        others.forEach { assertEquals(token, it.readText()) }
        assertTrue(folder.isDirectory)
    }

    @Test fun restartDiscardsOnlyUnpublishedFiles() {
        val storage = storage()
        val complete = storage.save(listOf(output()), { _, _ -> }, {}).single().uri
        owned += complete
        val partial = createPending()
        val missing = createPending()
        assertEquals(1, media.delete(missing, null, null))
        remember(complete, partial, missing)
        storage.recover()
        assertTrue(pending().isEmpty())
        media.query(partial, arrayOf(_ID), null, null, null)!!.use { assertFalse(it.moveToFirst()) }
        assertEquals(token, media.openInputStream(complete)!!.bufferedReader().use { it.readText() })
    }

    @Test fun temporaryProviderFailureIsRetriedAcrossSaves() {
        val partial = createPending()
        remember(partial)
        val unavailable = storage(ContentResolver.wrap(OfflineDownloads()))
        unavailable.recover()
        assertEquals(setOf(partial.toString()), pending())
        assertThrows(IOException::class.java) {
            unavailable.save(listOf(output()), { _, _ -> }, {})
        }
        assertEquals(setOf(partial.toString()), pending())
        val success = storage().save(listOf(output()), { _, _ -> }, {}).single().uri
        owned += success
        assertTrue(pending().isEmpty())
        media.query(partial, arrayOf(_ID), null, null, null)!!.use { assertFalse(it.moveToFirst()) }
        assertEquals(token, media.openInputStream(success)!!.bufferedReader().use { it.readText() })
    }

    private class OfflineDownloads : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, columns: Array<out String>?, where: String?,
            args: Array<out String>?, order: String?): Cursor? = null
        override fun getType(uri: Uri) = BINARY
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0
    }
}
