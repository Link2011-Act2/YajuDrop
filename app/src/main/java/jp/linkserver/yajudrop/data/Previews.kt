package jp.linkserver.yajudrop.data

import android.content.Context
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Size
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import jp.linkserver.yajudrop.container.OpenYjtp
import jp.linkserver.yajudrop.container.Part
import jp.linkserver.yajudrop.container.pump
import java.io.*

private const val EDGE = 640

class Previews(private val context: Context) {
    private val resolver = context.contentResolver

    fun source(src: Source): Bitmap {
        if (src.mime == "image/png" || src.name.endsWith(".png", ignoreCase = true)) {
            // ImageDecoder can map the entire provider file. For our PNGs only read the display plane.
            val cover = runCatching {
                resolver.openInputStream(src.uri)?.buffered()?.use { input ->
                    val prefix = ByteArray(41)
                    input.mark(prefix.size)
                    DataInputStream(input).readFully(prefix)
                    input.reset()
                    if (OpenYjtp.marked(prefix)) actual(input) else null
                }
            }.getOrElse { return tile(src.name) }
            if (cover != null) return cover
        }
        return generate(src.name, src.mime, src.uri, null)
    }
    fun part(part: Part): Bitmap = generate(part.entry.name, part.entry.mime, null, part.file)

    fun actual(png: File): Bitmap = png.inputStream().buffered().use { actual(it) }

    private fun actual(input: InputStream): Bitmap {
        val display = ByteArrayOutputStream()
        OpenYjtp.display(input, display)
        val bytes = display.toByteArray()
        return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    private fun generate(name: String, mime: String, uri: Uri?, file: File?): Bitmap {
        val ext = name.substringAfterLast('.', "").lowercase()
        return try {
            when {
                ext == "apk" || mime == "application/vnd.android.package-archive" -> apk(uri, file)
                mime == "application/pdf" || ext == "pdf" -> pdf(uri, file)
                mime.startsWith("image/") || ext in setOf("jpg","jpeg","png","webp","gif","heic") -> {
                    val src = if (uri != null) ImageDecoder.createSource(resolver, uri)
                        else ImageDecoder.createSource(file!!)
                    ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        val size = info.size
                        val max = maxOf(size.width, size.height)
                        if (max > 65535 || size.width.toLong() * size.height > 200000000) throw IOException()
                        if (max > EDGE) decoder.setTargetSize(
                            maxOf(1, size.width * EDGE / max), maxOf(1, size.height * EDGE / max))
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }
                mime.startsWith("video/") || mime.startsWith("audio/") -> media(mime, uri, file)
                else -> null
            }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } ?: tile(name)
    }

    private fun descriptor(uri: Uri?, file: File?) =
        if (uri == null) ParcelFileDescriptor.open(file!!, ParcelFileDescriptor.MODE_READ_ONLY)
        else resolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException()

    private fun pdf(uri: Uri?, file: File?) = descriptor(uri, file).use { fd ->
        PdfRenderer(fd).use { renderer ->
            renderer.openPage(0).use { page ->
                val scale = EDGE.toFloat() / maxOf(page.width, page.height)
                createBitmap((page.width * scale).toInt(), (page.height * scale).toInt()).apply {
                    eraseColor(Color.WHITE)
                    page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    private fun media(mime: String, uri: Uri?, file: File?): Bitmap? {
        if (uri != null) runCatching { resolver.loadThumbnail(uri, Size(EDGE, EDGE), null) }
            .getOrNull()?.let { return it }
        val retriever = MediaMetadataRetriever()
        try {
            if (uri != null) retriever.setDataSource(context, uri) else retriever.setDataSource(file!!.path)
            if (mime.startsWith("video/")) return retriever.getScaledFrameAtTime(
                -1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, EDGE, EDGE)
            val art = retriever.embeddedPicture ?: return null
            if (art.size > 8 * 1024 * 1024) return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(art, 0, art.size, options)
            options.inJustDecodeBounds = false
            options.inSampleSize = maxOf(1, maxOf(options.outWidth, options.outHeight) / EDGE)
            return BitmapFactory.decodeByteArray(art, 0, art.size, options)
        } finally { retriever.release() }
    }

    @Suppress("DEPRECATION")
    private fun apk(uri: Uri?, file: File?): Bitmap? {
        val tmp = file ?: File.createTempFile("icon-", ".apk", context.cacheDir)
        try {
            if (file == null) {
                resolver.openInputStream(uri!!)?.use { source ->
                    tmp.outputStream().use { dest ->
                        source.pump(minOf(1024L * 1024 * 1024, tmp.usableSpace / 2)) { b, n, _ ->
                            dest.write(b, 0, n)
                        }
                    }
                }
            }
            val pm = context.packageManager
            val info = pm.getPackageArchiveInfo(tmp.path, 0)?.applicationInfo ?: return null
            info.sourceDir = tmp.path
            info.publicSourceDir = tmp.path
            return info.loadIcon(pm).toBitmap(288, 288)
        } finally {
            if (file == null) tmp.delete()
        }
    }

    fun tile(name: String): Bitmap {
        val label = name.substringAfterLast('.', "").take(5).uppercase().ifBlank { "FILE" }
        val result = createBitmap(420, 420)
        val canvas = Canvas(result)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawColor(0xffdadbff.toInt())
        ink.color = Color.WHITE
        canvas.drawRoundRect(100f, 62f, 320f, 358f, 32f, 32f, ink)
        ink.color = 0xff4540a0.toInt()
        canvas.drawRoundRect(130f, 110f, 216f, 124f, 7f, 7f, ink)
        canvas.drawRoundRect(130f, 146f, 272f, 160f, 7f, 7f, ink)
        canvas.drawRoundRect(76f, 215f, 344f, 310f, 27f, 27f, ink)
        ink.color = Color.WHITE
        ink.typeface = Typeface.DEFAULT_BOLD
        ink.textSize = 54f
        ink.textAlign = Paint.Align.CENTER
        canvas.drawText(label, 210f, 280f, ink)
        return result
    }
}
