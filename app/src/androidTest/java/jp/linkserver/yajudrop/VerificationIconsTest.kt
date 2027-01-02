package jp.linkserver.yajudrop

import android.graphics.Paint
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.transfer.lan.verificationIcons
import org.junit.Assert.*
import org.junit.Test

class VerificationIconsTest {
    @Test fun packagedFontCanRenderEveryVerificationIcon() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val paint = Paint().apply { typeface = context.resources.getFont(R.font.verification_icons) }
        val glyphs = mutableSetOf<String>()
        repeat(256) {
            val icons = verificationIcons(it.toString(16).uppercase().padStart(128, '0'))
            assertEquals(16, icons.size)
            glyphs.addAll(icons)
        }
        assertEquals(260, glyphs.size)
        glyphs.forEach { assertTrue(it.codePointAt(0).toString(16), paint.hasGlyph(it)) }
    }
}
