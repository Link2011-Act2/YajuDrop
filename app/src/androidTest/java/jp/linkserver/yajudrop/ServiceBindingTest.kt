package jp.linkserver.yajudrop

import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.data.pdfThumbnail
import jp.linkserver.yajudrop.transfer.TransferStopped
import jp.linkserver.yajudrop.transfer.quickshare.QuickShareTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServiceBindingTest {
    private val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        var registration: ServiceConnection? = null
        var released = 0

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            assertNull(registration)
            registration = conn
            return false
        }

        override fun unbindService(conn: ServiceConnection) {
            assertSame(registration, conn)
            registration = null
            released++
        }
    }

    @Test fun unavailableRadioIsReleasedOnce() {
        val radio = QuickShareTransport(context, "Test", {}, {}, { false }, {}, {}, {})
        try {
            runBlocking { radio.start() }
            fail("Unexpected connection")
        } catch (_: TransferStopped) {
            assertNull(context.registration)
        } finally {
            radio.close()
        }
        assertEquals(1, context.released)
    }

    @Test fun unavailableRendererIsReleasedAndReturnsNoImage() {
        val pipe = ParcelFileDescriptor.createPipe()
        pipe[1].close()
        pipe[0].use { assertNull(pdfThumbnail(context, it)) }
        assertNull(context.registration)
        assertEquals(1, context.released)
    }
}
