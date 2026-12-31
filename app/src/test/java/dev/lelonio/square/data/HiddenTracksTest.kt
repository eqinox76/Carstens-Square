package dev.lelonio.square.data

import dev.lelonio.square.ui.applyHiddenTrack
import dev.lelonio.square.ui.library.playableIndexFor
import dev.lelonio.square.ui.library.playableTracksFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenTracksTest {

    private fun track(uri: String) = CatalogTrack(
        uri = uri,
        name = uri,
        artist = "Artist",
    )

    @Test
    fun parseHiddenTracksGroupsAndDeduplicates() {
        val raw = """
            [
              {"contextUri":"spotify:playlist:p1","trackUri":"spotify:track:a"},
              {"contextUri":"spotify:playlist:p1","trackUri":"spotify:track:b"},
              {"contextUri":"spotify:playlist:p1","trackUri":"spotify:track:a"},
              {"contextUri":"spotify:playlist:p2","trackUri":"spotify:track:c"},
              {"contextUri":"","trackUri":"spotify:track:ignored"},
              {"contextUri":"spotify:playlist:p2"}
            ]
        """.trimIndent()

        val parsed = parseHiddenTracks(raw)
        assertEquals(
            mapOf(
                "spotify:playlist:p1" to setOf("spotify:track:a", "spotify:track:b"),
                "spotify:playlist:p2" to setOf("spotify:track:c"),
            ),
            parsed,
        )
    }

    @Test
    fun parseHiddenTracksHandlesEmptyAndMalformedJson() {
        assertTrue(parseHiddenTracks("[]").isEmpty())
        assertTrue(parseHiddenTracks("not json").isEmpty())
        assertTrue(parseHiddenTracks("{}").isEmpty())
    }

    @Test
    fun applyHiddenTrackAddsRemovesAndDropsEmptyPlaylists() {
        val start = emptyMap<String, Set<String>>()
        val withFirst = applyHiddenTrack(start, "spotify:playlist:p1", "spotify:track:a", true)
        assertEquals(mapOf("spotify:playlist:p1" to setOf("spotify:track:a")), withFirst)

        val withSecond = applyHiddenTrack(withFirst, "spotify:playlist:p1", "spotify:track:b", true)
        assertEquals(
            mapOf("spotify:playlist:p1" to setOf("spotify:track:a", "spotify:track:b")),
            withSecond,
        )

        val withoutFirst = applyHiddenTrack(withSecond, "spotify:playlist:p1", "spotify:track:a", false)
        assertEquals(mapOf("spotify:playlist:p1" to setOf("spotify:track:b")), withoutFirst)

        val empty = applyHiddenTrack(withoutFirst, "spotify:playlist:p1", "spotify:track:b", false)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun playableHelpersExcludeHiddenTracksAndMapDuplicateIndices() {
        val visible = listOf(
            track("spotify:track:1"),
            track("spotify:track:hidden"),
            track("spotify:track:2"),
            track("spotify:track:hidden"),
            track("spotify:track:2"),
        )
        val hidden = setOf("spotify:track:hidden")

        val playable = playableTracksFor(visible, hidden)
        assertEquals(
            listOf("spotify:track:1", "spotify:track:2", "spotify:track:2"),
            playable.map { it.uri },
        )
        assertEquals(0, playableIndexFor(visible, 0, hidden))
        assertEquals(1, playableIndexFor(visible, 2, hidden))
        assertEquals(2, playableIndexFor(visible, 4, hidden))
    }
}
