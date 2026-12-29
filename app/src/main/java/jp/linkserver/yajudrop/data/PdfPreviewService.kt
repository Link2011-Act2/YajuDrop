package jp.linkserver.yajudrop.data

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import android.util.Size
import androidx.core.graphics.createBitmap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Render privately on an isolated Binder thread. No path, URI grant or general
 * file access is needed. Return bounded raw pixels, never a parsed document.
 */
class PdfPreviewService : Service() {
    private val binder = object : IPdfPreview.Stub() {
        override fun firstPage(input: ParcelFileDescriptor, pixels: SharedMemory, result: IPdfResult) {
            val size = try {
                input.use {
                    pixels.use {
                        check(Process.isIsolated())
                        PdfRenderer(input).use { renderer ->
                            renderer.openPage(0).use { page -> render(page, pixels) }
                        }
                    }
                }
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            try {
                result.onPage(size?.width ?: 0, size?.height ?: 0)
            } catch (_: RemoteException) {
                // The caller already left.
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    private fun render(page: PdfRenderer.Page, pixels: SharedMemory): Size {
        require(page.width > 0 && page.height > 0)
        val longest = maxOf(page.width, page.height)
        fun fit(n: Int) = (n.toLong() * PREVIEW_EDGE / longest).toInt().coerceAtLeast(1)
        val image = createBitmap(fit(page.width), fit(page.height))
        image.eraseColor(Color.WHITE)
        page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        val buffer = pixels.mapReadWrite()
        try {
            image.copyPixelsToBuffer(buffer)
        } finally {
            SharedMemory.unmap(buffer)
        }
        return Size(image.width, image.height)
    }
}

internal fun pdfThumbnail(context: Context, input: ParcelFileDescriptor): Bitmap? {
    if (Looper.myLooper() == Looper.getMainLooper()) return null
    val intent = Intent(context, PdfPreviewService::class.java)
    val dimensions = CompletableFuture<Size?>()
    val result = object : IPdfResult.Stub() {
        override fun onPage(width: Int, height: Int) {
            dimensions.complete(
                if (width in 1..PREVIEW_EDGE && height in 1..PREVIEW_EDGE) Size(width, height) else null
            )
        }
    }
    SharedMemory.create("pdf", PREVIEW_EDGE * PREVIEW_EDGE * 4).use { pixels ->
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (dimensions.isDone) return
                try {
                    IPdfPreview.Stub.asInterface(service).firstPage(input, pixels, result)
                } catch (_: Exception) {
                    dimensions.complete(null)
                }
            }

            override fun onServiceDisconnected(name: ComponentName) { dimensions.complete(null) }
            override fun onBindingDied(name: ComponentName) { dimensions.complete(null) }
            override fun onNullBinding(name: ComponentName) { dimensions.complete(null) }
        }
        val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        val size = try {
            if (!bound) return null
            dimensions.get(5, TimeUnit.SECONDS) ?: return null
        } finally {
            dimensions.complete(null)
            context.unbindService(connection)
        }
        val buffer = pixels.mapReadOnly()
        try {
            return createBitmap(size.width, size.height).apply { copyPixelsFromBuffer(buffer) }
        } finally {
            SharedMemory.unmap(buffer)
        }
    }
}
