package jp.linkserver.yajudrop

import jp.linkserver.yajudrop.container.MAX_FILES
import jp.linkserver.yajudrop.data.COLLAGE_PAGE_SIZE
import jp.linkserver.yajudrop.data.collagePageCount
import jp.linkserver.yajudrop.data.collageRange
import org.junit.Assert.*
import org.junit.Test

class CollageTest {
    @Test fun everySelectionIsPagedInOrderWithoutEmptyOrDuplicateTiles() {
        for (size in 2..MAX_FILES) {
            val pages = List(collagePageCount(size)) { collageRange(size, it) }
            assertTrue(pages.all { it.count() in 1..COLLAGE_PAGE_SIZE })
            assertEquals((0 until size).toList(), pages.flatten())
        }
        assertEquals(6..6, collageRange(7, 1))
        assertThrows(IllegalArgumentException::class.java) { collageRange(6, 1) }
    }
}
