package jp.linkserver.yajudrop

import android.content.res.Configuration
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.session.Action
import jp.linkserver.yajudrop.session.Frame
import jp.linkserver.yajudrop.session.Phase
import jp.linkserver.yajudrop.transfer.Route
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class StringsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
        .createConfigurationContext(Configuration().apply { setLocale(Locale.JAPAN) })

    @Test fun japaneseLabelsAndArguments() {
        assertEquals("男優", context.getString(R.string.actor))
        assertEquals("PIN: 0321", context.getString(R.string.pin_display, "0321"))
        assertEquals("資料%1.pdf ほか2個",
            context.resources.getQuantityString(R.plurals.title_more, 2, "資料%1.pdf", 2))
        assertEquals("残り約3分", context.resources.getQuantityString(R.plurals.remaining_minutes, 3, 3L))
    }

    @Test fun notificationUsesRouteAndWholePercentWithoutFileName() {
        val frame = Frame(Action.SEND, Phase.TRANSFER, "private", route = Route.QUICK_SHARE, bytes = 798, total = 1000)
        assertEquals("Quick Share · 79%", TransferNotice(frame).detail(context))
        assertEquals("79%", TransferNotice(frame.copy(route = null)).detail(context))
    }
}
