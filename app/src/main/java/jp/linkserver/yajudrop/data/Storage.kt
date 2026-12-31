package jp.linkserver.yajudrop.data

import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns.*
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.transfer.NoSpace
import java.io.*

internal fun downloadFolder(encoded: Boolean) =
    Environment.DIRECTORY_DOWNLOADS + if (encoded) "/YajuDrop/Encoded/" else "/YajuDrop/"

const val BINARY = "application/octet-stream"
data class Source(val uri: Uri, val name: String, val mime: String, val size: Long?, val pastedText: ByteArray? = null)
data class Output(val file: File, val name: String, val mime: String, val encoded: Boolean,
    val expectedSha256: ByteArray? = null)
data class Saved(val uri: Uri, val name: String, val mime: String) {
    fun viewIntent() = android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, mime)
        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

private val validMime = Regex("[A-Za-z0-9.+_-]+/[A-Za-z0-9.+_-]+")
private fun Output.downloadMime(name: String): String {
    if (encoded) return "image/png"
    val type = mime.substringBefore(';').trim().lowercase()
    if (type != BINARY && validMime.matches(type)) return type
    // Some senders only supply application/octet-stream, even for photos and videos.
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: BINARY
}

// Count only space already free to applications on this volume. A remote offer or a
// thumbnail should not cause Android to evict caches to accommodate an incoming file.
internal fun File.transferSpace(): Long {
    val volume = if (isDirectory) this else parentFile ?: return 0
    val free = StatFs(volume.absolutePath).availableBytes
    return (free - 16L * 1024 * 1024).coerceAtLeast(0)
}

class Storage(private val context: Context) {
    private val resolver = context.contentResolver
    private val pending = context.getSharedPreferences("pending", Context.MODE_PRIVATE)
    val work = File(context.noBackupFilesDir, "transfers")
    private val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI

    fun recover() {
        work.deleteRecursively()
        work.mkdirs()
        // A process kill can interrupt a provider copy before the APK icon reader's finally.
        val preview = Regex("icon-[0-9]+[.]apk")
        context.cacheDir.listFiles()?.forEach { file ->
            if (preview.matches(file.name) && file.isFile) file.delete()
        }
        recoverDownloads()
    }

    // A provider can be temporarily unavailable at boot. Keep those rows in the journal
    // even across subsequent saves. Never remove a file already published before a crash.
    private fun recoverDownloads(): Set<String> {
        val outstanding = pending.getStringSet("uris", emptySet()).orEmpty()
        val remaining = outstanding.filterTo(mutableSetOf()) { value ->
            val uri = Uri.parse(value)
            try {
                val unpublished = resolver.query(uri, arrayOf(IS_PENDING), null, null, null)?.use {
                    it.moveToFirst() && it.getInt(0) == 1
                }
                when (unpublished) {
                    false -> false // Missing or already published.
                    true -> resolver.delete(uri, "$IS_PENDING=1", null) != 1
                    null -> true
                }
            } catch (_: Exception) {
                true
            }
        }
        if (remaining.size != outstanding.size) record(remaining)
        return remaining
    }

    private fun record(uris: Set<String>): Boolean {
        val editor = pending.edit()
        if (uris.isEmpty()) editor.remove("uris") else editor.putStringSet("uris", uris.toSet())
        return editor.commit()
    }

    fun source(uri: Uri): Source {
        require(uri.scheme == "content")
        val mime = resolver.getType(uri) ?: BINARY
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use {
                if (!it.moveToFirst()) throw FileNotFoundException()
                val name = it.getString(0)?.takeIf(String::isNotBlank) ?: "file"
                val size = if (it.isNull(1)) null else it.getLong(1).takeIf { n -> n >= 0 }
                return Source(uri, name, mime, size)
            }
        throw FileNotFoundException()
    }

    fun checkSpace(bytes: Long) {
        if (bytes < 0L || bytes > work.transferSpace()) throw NoSpace()
    }

    fun stage(sources: List<Source>, dir: File, progress: Progress): List<Part> {
        require(sources.size in 1..MAX_FILES)
        val total = sources.sumOf { it.size?.coerceAtMost(MAX_CONTENT) ?: 0 }
        val knownSize = sources.all { it.size != null }
        require(total <= MAX_CONTENT)
        checkSpace(total)
        var done = 0L
        return sources.mapIndexed { i, src ->
            val part = (src.pastedText?.inputStream() ?: resolver.openInputStream(src.uri) ?: throw FileNotFoundException()).use { input ->
                input.stage(File(dir, "source-$i"), src.name, src.mime, MAX_CONTENT - done) {
                    progress(done + it, if (knownSize) total else 0L)
                }
            }
            if (src.size != null && part.entry.size != src.size) throw IOException("Provider length changed")
            done += part.entry.size
            part
        }
    }

    private fun existing(path: String): MutableSet<String> {
        val names = mutableSetOf<String>()
        resolver.query(downloads, arrayOf(DISPLAY_NAME), "$RELATIVE_PATH=?", arrayOf(path), null)?.use {
            while (it.moveToNext()) names.add(it.getString(0).lowercase())
        }
        return names
    }

    /** No externally visible output until all files have been written and synced. */
    fun save(outputs: List<Output>, progress: Progress, committing: () -> Unit): List<Saved> {
        val total = outputs.sumOf { it.file.length() }
        checkSpace(total)
        val rows = mutableListOf<Saved>()
        val retained = recoverDownloads()
        val registered = retained.toMutableSet()
        val names = mutableMapOf<String, MutableSet<String>>()
        var done = 0L
        try {
            for (item in outputs) {
                val path = downloadFolder(item.encoded)
                val name = safeName(item.name, names.getOrPut(path) { existing(path) })
                val mime = item.downloadMime(name)
                val values = ContentValues().apply {
                    put(DISPLAY_NAME, name)
                    put(MIME_TYPE, mime)
                    put(RELATIVE_PATH, path)
                    put(IS_PENDING, 1)
                }
                val uri = resolver.insert(downloads, values) ?: throw IOException("Insert failed")
                rows += Saved(uri, name, mime)
                registered.add(uri.toString())
                // A failed journal write must roll the whole group back. KTX edit returns Unit.
                if (!record(registered)) throw IOException("Journal failed")
                val length = item.file.length()
                val descriptor = resolver.openFileDescriptor(uri, "w") ?: throw IOException("Open failed")
                android.os.ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { out ->
                    item.file.inputStream().use { source ->
                        val digest = item.expectedSha256?.let { sha() }
                        val n = source.pump(length) { b, size, _ ->
                            digest?.update(b, 0, size)
                            out.write(b, 0, size)
                            done += size
                            progress(done, total)
                        }
                        if (n != length) throw EOFException()
                        if (digest != null && !digest.digest().contentEquals(item.expectedSha256))
                            throw InvalidContainer()
                    }
                    out.fd.sync()
                }
                resolver.query(uri, arrayOf(DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) rows[rows.lastIndex] = Saved(uri, it.getString(0), mime)
                }
            }
            val operations = ArrayList(rows.map {
                ContentProviderOperation.newUpdate(it.uri).withValue(IS_PENDING, 0).withExpectedCount(1).build()
            })
            committing()
            resolver.applyBatch(MediaStore.AUTHORITY, operations)
        } catch (e: Exception) {
            rows.forEach { row ->
                runCatching {
                    if (resolver.delete(row.uri, null, null) == 1) registered.remove(row.uri.toString())
                }
            }
            record(registered)
            throw e
        }
        // If this final commit fails, the next recovery sees IS_PENDING=0.
        record(retained)
        return rows
    }
}
