package jp.linkserver.yajudrop

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test

class ShareIntentTest {
    private val first = Uri.parse("content://test/1")
    private val second = Uri.parse("content://test/2")

    @Test fun streamWinsOverCaptionAndMirroredClip() {
        val intent = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, first)
            .putExtra(Intent.EXTRA_TEXT, "caption")
        intent.clipData = ClipData.newRawUri(null, first)
        val items = requireNotNull(intent.sharedItems())
        assertEquals(1, items.itemCount)
        assertEquals(first, items.getItemAt(0).uri)
    }

    @Test fun multipleStreamsKeepOrder() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(second, first))
        val items = requireNotNull(intent.sharedItems())
        assertEquals(second, items.getItemAt(0).uri)
        assertEquals(first, items.getItemAt(1).uri)
    }

    @Test fun textAndClipOnly() {
        val intent = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "共有")
        assertEquals("共有", intent.sharedItems()?.getItemAt(0)?.text)
        intent.clipData = ClipData.newRawUri(null, second)
        assertEquals(second, intent.sharedItems()?.getItemAt(0)?.uri)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsFilePaths() {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///private")).sharedItems()
    }
}
