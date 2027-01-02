package jp.linkserver.yajudrop

import jp.linkserver.yajudrop.data.safeName
import jp.linkserver.yajudrop.data.aliasInput
import jp.linkserver.yajudrop.data.displayFileName
import jp.linkserver.yajudrop.session.Action
import jp.linkserver.yajudrop.session.deviceAlias
import jp.linkserver.yajudrop.session.releaseChannel
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.tap.Tap
import jp.linkserver.yajudrop.ui.fileExtension
import jp.linkserver.yajudrop.ui.flight
import jp.linkserver.yajudrop.ui.tileTime
import org.junit.Assert.*
import org.junit.Test

class SafetyTest {
    @Test fun onlyTheInternalChannelEnablesDeveloperSettings() {
        assertEquals("IntDev", releaseChannel("1.2.3-IntDev"))
        for (suffix in listOf("", "-Release", "-Stable", "-Beta", "-PreRelease", "-IntDevPreview")) {
            assertNotEquals("IntDev", releaseChannel("1.2.3$suffix"))
        }
    }

    @Test fun deviceNamePrefersSavedAliasThenAndroidNameThenModel() {
        assertEquals("自分の端末", deviceAlias("自分の端末", "Model") { "Android" })
        assertEquals("仕事用", deviceAlias(null, "Model") { " 仕事\n用 " })
        assertEquals("a".repeat(31), deviceAlias(null, "Model") { "a".repeat(31) + "🌐" })
        assertEquals("Model", deviceAlias(null, "Model") { null })
        assertEquals("Model", deviceAlias(null, "Model") { " \u200b\n" })
        assertEquals("Model", deviceAlias(null, "Model") { throw SecurityException() })
    }

    @Test fun deviceNamesKeepOneLineAndWholeEmojiBesideTheVerificationCode() {
        val family = "👨‍👩‍👧"
        assertEquals("端末$family", " \u061c端\u200e末\u2028$family\u2066 ".displayName())
        assertEquals("", "\u200b\u200f\u2069".displayName())
        assertEquals("a".repeat(31), ("a".repeat(31) + "🌐").aliasInput())
        assertEquals("a".repeat(79), ("a".repeat(79) + "🌐").displayName())
        assertEquals("a".repeat(78) + "🌐", ("a".repeat(78) + "🌐").displayName())
    }

    @Test fun fileTypeUsesTheLastExtensionOrAPlainLabel() {
        assertEquals("XLSX", fileExtension("売上.12月.xLsX"))
        assertEquals("7Z", fileExtension("資料.7z"))
        assertEquals("SQLITE", fileExtension("data.sqlite"))
        for (name in listOf("README", ".env", "名前.", "報告.2026 年", "test.x\nls")) {
            assertNull(name, fileExtension(name))
        }
    }

    @Test fun uniqueSafeDownloadNames() {
        val used = mutableSetOf<String>()
        assertEquals("x.pdf", safeName("x.pdf", used))
        assertEquals("X (1).PDF", safeName("X.PDF", used))
        assertEquals("x (2).pdf", safeName("x.pdf", used))
        assertEquals("x (3).pdf", safeName("x (1).pdf", used))
        val long = safeName("📁".repeat(100) + ".zip", used)
        assertTrue(long.toByteArray().size <= 210 && long.endsWith(".zip"))
        assertEquals(long, String(long.toByteArray()))
        assertEquals("x_gnp.exe", safeName("x\u202egnp.exe", used))
        assertFalse(safeName("../x", used).contains('/'))
    }

    @Test fun incomingFileLabelsRetainTheRealExtensionAndRemoveDirectionalOverrides() {
        val name = "旅行".repeat(65) + "📁.pdf\u202egnp.apk"
        val label = name.displayFileName()
        assertEquals("旅行".repeat(65) + "📁.pdf_gnp.apk", label)
        assertTrue(safeName(name, mutableSetOf()).endsWith(".apk"))
        val short = "試験\u2066\u2028\u200f.xlsx"
        assertEquals("試験___.xlsx", short.displayFileName())
        assertEquals(safeName(short, mutableSetOf()), short.displayFileName())
    }

    @Test fun nfcRequiresExactApplicationAndAReceiver() {
        val select = byteArrayOf(0, 0xa4.toByte(), 4, 0, 10, 0xf0.toByte(), 89, 65, 74, 85, 68, 82, 79, 80, 1, 0)
        val peer = Peer(Route.LAN, "YajuDrop", "192.168.1.1", 53317, "ABCDEF01".repeat(8))
        assertEquals(2, Tap.respond(select).size)
        val id = "A".repeat(22)
        val radio = Peer(Route.NEARBY, "device", "ble-$id", direct = true, discoveryId = id)
        try {
            for (lan in listOf(peer, null)) {
                Tap.listen(Tap.Target(lan, id, peer.fingerprint))
                val target = Tap.parse(Tap.respond(select))
                assertEquals(lan, target.lan)
                assertEquals(peer.fingerprint, target.nearby(listOf(radio))?.fingerprint)
                assertNull(target.nearby(listOf(radio.copy(discoveryId = "B".repeat(22)))))
            }
            Tap.listen(Tap.Target(peer, null, peer.fingerprint))
            assertEquals(peer, Tap.parse(Tap.respond(select)).lan)
            assertEquals(2, Tap.respond(select.copyOf(7)).size)
            assertThrows(IllegalArgumentException::class.java) { Tap.parse(ByteArray(41)) }
        } finally { Tap.listen(null) }
    }

    @Test fun movementAndMosaicOrder() {
        for (step in 0..4) {
            val p = step / 4f
            assertEquals(-p, flight(Action.SEND, p), .0001f)
            assertEquals(p - 1, flight(Action.RECEIVE, p), .0001f)
        }
        val starts = (0..8).flatMap { y -> (0..12).map { x -> tileTime(x, y, 13, 9) } }
        assertTrue(starts.all { it in 0f..0.77f })
        assertTrue(starts.distinct().size > 95)
    }
}
