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
import jp.linkserver.yajudrop.data.Preset
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.Output
import jp.linkserver.yajudrop.data.Storage
import jp.linkserver.yajudrop.data.Saved
import jp.linkserver.yajudrop.session.Action
import jp.linkserver.yajudrop.session.Record
import jp.linkserver.yajudrop.session.Preferences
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
            put(RELATIVE_PATH, "Download/YajuDrop/")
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

    @Test fun delayedHistoryLoadPreservesNewEntriesAndClears() {
        val isolated = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = journal
        }
        val first = Record(1, Action.SEND,
            "first, [\"file\"]", 1, null, null,
            listOf(Saved(Uri.parse("content://test/1"), "first.bin", BINARY)), false)
        val second = first.copy(time = 2, title = "second")
        Preferences(isolated).record(first)
        val writer = Preferences(isolated)
        writer.record(second)
        writer.loadHistory()
        assertEquals(listOf(second, first), writer.records.value)
        val reader = Preferences(isolated)
        reader.loadHistory()
        assertEquals(writer.records.value, reader.records.value)
        val cleared = Preferences(isolated)
        cleared.record(null)
        cleared.loadHistory()
        assertTrue(cleared.records.value.isEmpty())
        val reopened = Preferences(isolated)
        reopened.loadHistory()
        assertTrue(reopened.records.value.isEmpty())
    }

    @Test fun onlyRenamingTheDeviceSavesAnAlias() {
        val isolated = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = journal
        }
        val prefs = Preferences(isolated)
        prefs.update(prefs.options.value.copy(history = false))
        assertFalse(journal.contains("alias"))
        val custom = token.take(24)
        prefs.update(prefs.options.value.copy(alias = custom))
        prefs.refreshDeviceName()
        assertEquals(custom, prefs.options.value.alias)
        assertEquals(custom, Preferences(isolated).options.value.alias)
    }

    @Test fun receivedPngSettingStartsOffAndIgnoresOldSendPreference() {
        val isolated = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = journal
        }
        assertFalse(Preferences(isolated).options.value.saveReceivedPng)
        journal.edit().putBoolean("retain", true).apply()
        val prefs = Preferences(isolated)
        assertFalse(prefs.options.value.saveReceivedPng)
        prefs.update(prefs.options.value.copy(saveReceivedPng = true))
        assertTrue(Preferences(isolated).options.value.saveReceivedPng)
        assertFalse(journal.contains("retain"))
        prefs.update(prefs.options.value.copy(saveReceivedPng = false))
        assertFalse(Preferences(isolated).options.value.saveReceivedPng)
    }

    @Test fun incorrectReceivedDigestRollsBackTheEntireBatch() {
        val valid = output().copy(expectedSha256 = sha().digest(token.toByteArray()))
        val broken = valid.copy(name = "$token-second.bin", expectedSha256 = ByteArray(32))
        assertThrows(InvalidContainer::class.java) {
            storage().save(listOf(valid, broken), { _, _ -> }, { fail("Published a damaged batch") })
        }
        assertTrue(pending().isEmpty())
        media.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(_ID),
            "$DISPLAY_NAME LIKE ?", arrayOf("$token%"), null)!!.use { assertEquals(0, it.count) }
    }

    @Test fun downloadRootAndContainerFolderKeepCollisionsSeparate() {
        val store = storage()
        fun publish(outputs: List<Output>) = store.save(outputs, { _, _ -> }, {}).also { rows ->
            owned.addAll(rows.map { it.uri })
            rows.zip(outputs).forEach { (row, source) ->
                media.query(row.uri, arrayOf(RELATIVE_PATH, IS_PENDING), null, null, null)!!.use {
                    assertTrue(it.moveToFirst())
                    assertEquals(if (source.encoded) "Download/YajuDrop/Encoded/" else "Download/YajuDrop/", it.getString(0))
                    assertEquals(0, it.getInt(1))
                }
                assertArrayEquals(source.file.readBytes(), media.openInputStream(row.uri)!!.use { it.readBytes() })
            }
        }
        val original = output()
        val first = publish(listOf(original)).single()
        val parts = listOf("一", "二").mapIndexed { index, text ->
            text.byteInputStream().use { it.stage(File(dir, "src-$index"), original.name, BINARY) }
        }
        val png = File(dir, "container.png")
        Preset.MUR.png(app).use { cover ->
            png.outputStream().use { OpenINMU.encode(cover, Preset.MUR.id, parts, it) }
        }
        val extracted = png.inputStream().use { OpenINMU.decode(it, File(dir, "restored")) }
        assertEquals(2, extracted.size)
        val rows = publish(extracted.map { Output(it.file, it.entry.name, it.entry.mime, false) } +
            Output(png, "$token.png", "image/png", true))
        assertEquals(3, (rows.take(2) + first).map { it.name }.distinct().size)
        assertEquals(token, media.openInputStream(first.uri)!!.bufferedReader().use { it.readText() })
    }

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
