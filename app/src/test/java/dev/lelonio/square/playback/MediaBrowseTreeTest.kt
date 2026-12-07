package dev.lelonio.square.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaBrowseTreeTest {

    @Test fun paginateBrowseItems_returnsRequestedPageAndPartialFinalPage() {
        val items = (0 until 7).toList()
        assertEquals(listOf(0, 1, 2), paginateBrowseItems(items, page = 0, pageSize = 3))
        assertEquals(listOf(3, 4, 5), paginateBrowseItems(items, page = 1, pageSize = 3))
        assertEquals(listOf(6), paginateBrowseItems(items, page = 2, pageSize = 3))
        assertEquals(emptyList<Int>(), paginateBrowseItems(items, page = 3, pageSize = 3))
    }

    @Test fun paginateBrowseItems_handlesMaxIntPageSizeWithoutOverflow() {
        val items = listOf("a", "b", "c")
        assertEquals(items, paginateBrowseItems(items, page = 0, pageSize = Int.MAX_VALUE))
        assertEquals(emptyList<String>(), paginateBrowseItems(items, page = 1, pageSize = Int.MAX_VALUE))
        assertEquals(emptyList<String>(), paginateBrowseItems(items, page = Int.MAX_VALUE, pageSize = Int.MAX_VALUE))
    }

    @Test fun paginateBrowseItems_handlesInvalidOrEmptyInputs() {
        val items = listOf("a", "b")
        assertEquals(emptyList<String>(), paginateBrowseItems(emptyList<String>(), page = 0, pageSize = 10))
        assertEquals(emptyList<String>(), paginateBrowseItems(items, page = -1, pageSize = 10))
        assertEquals(emptyList<String>(), paginateBrowseItems(items, page = 0, pageSize = 0))
        assertEquals(emptyList<String>(), paginateBrowseItems(items, page = 0, pageSize = -5))
    }

    @Test fun splitBrowseTrackId_parsesAllValidBrowseNodes() {
        assertEquals(
            "spotify:playlist:abc" to "spotify:track:123",
            splitBrowseTrackId("sq/t/spotify:playlist:abc/spotify:track:123"),
        )
        assertEquals(
            "spotify:user:me:collection" to "spotify:track:123",
            splitBrowseTrackId("sq/t/spotify:user:me:collection/spotify:track:123"),
        )
        assertEquals(
            "sq/dl/spotify:playlist:abc" to "spotify:track:123",
            splitBrowseTrackId("sq/t/sq/dl/spotify:playlist:abc/spotify:track:123"),
        )
        assertEquals(
            "sq/dl/downloads:liked" to "spotify:track:123",
            splitBrowseTrackId("sq/t/sq/dl/downloads:liked/spotify:track:123"),
        )
        assertEquals(
            "sq/recent" to "spotify:track:123",
            splitBrowseTrackId("sq/t/sq/recent/spotify:track:123"),
        )
    }

    @Test fun splitBrowseTrackId_rejectsMalformedIds() {
        assertNull(splitBrowseTrackId("spotify:track:123"))
        assertNull(splitBrowseTrackId("sq/t/"))
        assertNull(splitBrowseTrackId("sq/t/onlyparent"))
        assertNull(splitBrowseTrackId("sq/t//spotify:track:123"))
        assertNull(splitBrowseTrackId("sq/t/sq/recent/"))
    }
}
