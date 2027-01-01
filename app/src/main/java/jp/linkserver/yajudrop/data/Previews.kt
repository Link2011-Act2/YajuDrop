package jp.linkserver.yajudrop.data

import android.content.Context
import android.graphics.*
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Size
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.scale
import jp.linkserver.yajudrop.container.OpenINMU
import jp.linkserver.yajudrop.container.Part
import jp.linkserver.yajudrop.container.pump
import kotlinx.coroutines.CancellationException
import java.io.*

internal const val PREVIEW_EDGE = 640
internal const val COLLAGE_PAGE_SIZE = 6
private const val TILE_EDGE = PREVIEW_EDGE / 2

internal fun collagePageCount(count: Int) = (count + COLLAGE_PAGE_SIZE - 1) / COLLAGE_PAGE_SIZE

internal fun collageRange(count: Int, page: Int): IntRange {
    require(page in 0 until collagePageCount(count))
    val start = page * COLLAGE_PAGE_SIZE
    return start until minOf(start + COLLAGE_PAGE_SIZE, count)
}

sealed interface FilePreview {
    data class Image(val bitmap: Bitmap) : FilePreview
    class Clipboard(val text: String) : FilePreview
    data object Generic : FilePreview
    class Collage(val tiles: List<Tile>) : FilePreview {
        data class Tile(val name: String, val preview: FilePreview)
    }
}

class Previews(private val context: Context, private val checkActive: () -> Unit = {}) {
    private val resolver = context.contentResolver

    internal fun sources(items: List<Source>): FilePreview =
        if (items.size == 1) source(items.single()) else sourcePage(items, 0)

    internal fun sourcePage(items: List<Source>, page: Int): FilePreview.Collage =
        collage(items, page, Source::name, ::source)

    internal fun parts(items: List<Part>): FilePreview =
        if (items.size == 1) part(items.single())
        else collage(items, 0, { it.entry.name }, ::part)

    // Decode one item at a time. Only retain small thumbnails, including for PDF and video.
    private fun <T> collage(items: List<T>, page: Int, name: (T) -> String, load: (T) -> FilePreview) =
        FilePreview.Collage(collageRange(items.size, page).map { i ->
            checkActive()
            val item = items[i]
            val preview = try {
                val raw = load(item)
                if (raw is FilePreview.Image) thumbnail(raw) else raw
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                FilePreview.Generic
            } catch (_: OutOfMemoryError) {
                FilePreview.Generic
            }
            FilePreview.Collage.Tile(name(item), preview)
        })

    private fun thumbnail(image: FilePreview.Image): FilePreview.Image {
        val bitmap = image.bitmap
        val edge = maxOf(bitmap.width, bitmap.height)
        if (edge <= TILE_EDGE) return image
        return FilePreview.Image(bitmap.scale(
            maxOf(1, bitmap.width * TILE_EDGE / edge), maxOf(1, bitmap.height * TILE_EDGE / edge), true))
    }

    fun source(src: Source): FilePreview = src.pastedText?.let { FilePreview.Clipboard(it.decodeToString()) }
        ?: generate(src.name, src.mime, src.uri, null, src.size)
    fun part(part: Part): FilePreview = if (part.entry.mime == jp.linkserver.yajudrop.transfer.CLIP_MIME &&
        part.entry.size in 1L..jp.linkserver.yajudrop.transfer.CLIP_LIMIT.toLong()) {
        FilePreview.Clipboard(part.file.readText())
    } else generate(part.entry.name, part.entry.mime, null, part.file)

    fun actual(png: File): Bitmap = png.inputStream().buffered().use { actual(it) }

    private fun actual(input: InputStream): Bitmap {
        val display = ByteArrayOutputStream()
        OpenINMU.display(input, display)
        val bytes = display.toByteArray()
        return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    private fun generate(name: String, mime: String, uri: Uri?, file: File?, sizeHint: Long? = null): FilePreview {
        val ext = name.substringAfterLast('.', "").lowercase()
        val bitmap = try {
            // ImageDecoder can map the entire file. A restored original can itself
            // be a multi-gigabyte OpenINMU PNG. Only decode its display plane.
            if (mime == "image/png" || ext == "png") {
                val stream = if (file == null) resolver.openInputStream(checkNotNull(uri)) else file.inputStream()
                stream?.buffered()?.use { input ->
                    if (OpenINMU.marked(input)) return FilePreview.Image(actual(input))
                }
            }
            when {
                ext == "apk" || mime == "application/vnd.android.package-archive" -> apk(uri, file, sizeHint)
                mime == "application/pdf" || ext == "pdf" -> pdf(uri, file)
                mime.startsWith("image/") || ext in setOf("jpg","jpeg","png","webp","gif","heic") -> {
                    val src = if (uri != null) ImageDecoder.createSource(resolver, uri)
                        else ImageDecoder.createSource(file!!)
                    ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        val size = info.size
                        val max = maxOf(size.width, size.height)
                        if (max > 65535 || size.width.toLong() * size.height > 200000000) throw IOException()
                        if (max > PREVIEW_EDGE) decoder.setTargetSize(
                            maxOf(1, size.width * PREVIEW_EDGE / max), maxOf(1, size.height * PREVIEW_EDGE / max))
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }
                mime.startsWith("video/") || mime.startsWith("audio/") -> media(mime, uri, file)
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } ?: return FilePreview.Generic
        return FilePreview.Image(bitmap)
    }

    private fun descriptor(uri: Uri?, file: File?) =
        if (uri == null) ParcelFileDescriptor.open(file!!, ParcelFileDescriptor.MODE_READ_ONLY)
        else resolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException()

    private fun pdf(uri: Uri?, file: File?) = descriptor(uri, file).use { fd ->
        pdfThumbnail(context, fd)
    }

    private fun media(mime: String, uri: Uri?, file: File?): Bitmap? {
        if (uri != null) runCatching { resolver.loadThumbnail(uri, Size(PREVIEW_EDGE, PREVIEW_EDGE), null) }
            .getOrNull()?.let { return it }
        val retriever = MediaMetadataRetriever()
        try {
            if (uri != null) retriever.setDataSource(context, uri) else retriever.setDataSource(file!!.path)
            if (mime.startsWith("video/")) return retriever.getScaledFrameAtTime(
                -1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, PREVIEW_EDGE, PREVIEW_EDGE)
            val art = retriever.embeddedPicture ?: return null
            if (art.size > 8 * 1024 * 1024) return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(art, 0, art.size, options)
            options.inJustDecodeBounds = false
            options.inSampleSize = maxOf(1, maxOf(options.outWidth, options.outHeight) / PREVIEW_EDGE)
            return BitmapFactory.decodeByteArray(art, 0, art.size, options)
        } finally { retriever.release() }
    }

    @Suppress("DEPRECATION")
    private fun apk(uri: Uri?, file: File?, sizeHint: Long?): Bitmap? {
        val tmp = file ?: File.createTempFile("icon-", ".apk", context.cacheDir)
        try {
            if (file == null) {
                val limit = minOf(1024L * 1024 * 1024, tmp.transferSpace() / 2)
                if (sizeHint != null && sizeHint > limit) return null
                // A new selection or a transfer owns the input now. Do not finish a
                // second, potentially very large provider copy just to read an icon.
                resolver.openInputStream(uri!!)?.use { source ->
                    tmp.outputStream().use { dest ->
                        source.pump(limit) { b, n, _ ->
                            checkActive()
                            dest.write(b, 0, n)
                        }
                    }
                }
            }
            checkActive()
            val pm = context.packageManager
            val info = pm.getPackageArchiveInfo(tmp.path, 0)?.applicationInfo ?: return null
            info.sourceDir = tmp.path
            info.publicSourceDir = tmp.path
            return info.loadIcon(pm).toBitmap(288, 288)
        } finally {
            if (file == null) tmp.delete()
        }
    }
}
