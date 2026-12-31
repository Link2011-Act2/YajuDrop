package jp.linkserver.yajudrop

import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.data.Preset
import jp.linkserver.yajudrop.ui.loadOssEntries
import org.junit.Assert.*
import org.junit.Test

class OssLicensesTest {
    @Test fun packagedIndexHasUniqueKeysAndCompleteOfflineTexts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val entries = loadOssEntries(context.assets)
        assertEquals(entries.size, entries.distinctBy { it.key }.size)
        assertEquals(entries.sortedBy { it.title.lowercase() }, entries)
        val samples = mapOf(
            "com.squareup.okhttp3:okhttp:" to "END OF TERMS AND CONDITIONS",
            "com.atlassian.commonmark:commonmark:" to "Atlassian Pty Ltd",
            "com.google.protobuf:protobuf-javalite:" to "Copyright 2008 Google Inc."
        )
        for ((prefix, notice) in samples) {
            assertTrue(entries.single { it.coordinate.startsWith(prefix) }.body.contains(notice))
        }
        val motion = entries.single { it.url == "https://android.googlesource.com/platform/frameworks/base/" }
        assertEquals("Apache-2.0", motion.license)
        val excluded = Preset.entries.map { context.getString(it.titleRes) } +
            listOf("Goldy", "Pyrite", "Trickuild", "NITTC Scheduler")
        for (entry in entries) {
            assertTrue(entry.title.isNotBlank() && entry.url.startsWith("https://"))
            assertTrue(entry.body.length > 1000)
            assertFalse(entry.coordinate.startsWith("com.google.android.gms:"))
            assertTrue(excluded.none { it in entry.title || it in entry.body })
        }
    }
}
