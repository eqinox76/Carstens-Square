package dev.lelonio.square.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StartupCacheStoreTest {

    @Test
    fun roundTripsAllStartupLists() = runBlocking {
        val dir = Files.createTempDirectory("startup-cache-test").toFile()
        try {
            var now = 1_000_000L
            val store = StartupCacheStore(dir) { now }

            val shelves = listOf(
                HomeShelf(
                    title = "Made for you",
                    items = listOf(CatalogPlaylist("spotify:playlist:1", "Daily Mix 1", "https://i.scdn.co/image/1")),
                    sectionUri = "spotify:section:1",
                ),
            )
            val albums = listOf(CatalogPlaylist("spotify:album:1", "Album 1", "https://i.scdn.co/image/2"))
            val shows = listOf(CatalogPlaylist("spotify:show:1", "Show 1", "https://i.scdn.co/image/3"))
            val artists = listOf(SearchItem("spotify:artist:1", "Artist 1", "", "https://i.scdn.co/image/4"))

            store.writeHomeShelves(shelves)
            store.writeSavedAlbums(albums)
            store.writeSavedShows(shows)
            store.writeFollowedArtists(artists)

            assertEquals(shelves, store.readHomeShelves())
            assertEquals(albums, store.readSavedAlbums())
            assertEquals(shows, store.readSavedShows())
            assertEquals(artists, store.readFollowedArtists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun expiresAfterThirtyDaysAndDeletesFile() = runBlocking {
        val dir = Files.createTempDirectory("startup-cache-ttl").toFile()
        try {
            var now = 1_000_000L
            val store = StartupCacheStore(dir) { now }
            val albums = listOf(CatalogPlaylist("spotify:album:1", "Album 1", null))

            store.writeSavedAlbums(albums)
            assertEquals(albums, store.readSavedAlbums())

            now += StartupCacheStore.MAX_AGE_MS - 1
            assertEquals(albums, store.readSavedAlbums())

            now += 1
            assertNull(store.readSavedAlbums())
            assertFalse(File(dir, "saved-albums.json").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dropsCorruptFileAndClearsAll() = runBlocking {
        val dir = Files.createTempDirectory("startup-cache-corrupt").toFile()
        try {
            val store = StartupCacheStore(dir)
            dir.mkdirs()
            val corrupt = File(dir, "home-shelves.json").apply { writeText("{not valid json") }
            assertTrue(corrupt.exists())

            assertNull(store.readHomeShelves())
            assertFalse(corrupt.exists())

            store.writeSavedShows(listOf(CatalogPlaylist("spotify:show:1", "Show 1", null)))
            assertTrue(File(dir, "saved-shows.json").exists())

            store.writeSavedShows(emptyList())
            assertFalse(File(dir, "saved-shows.json").exists())
            assertNull(store.readSavedShows())

            store.writeSavedAlbums(listOf(CatalogPlaylist("spotify:album:1", "Album 1", null)))
            assertTrue(dir.listFiles()?.isNotEmpty() == true)

            store.clear()
            assertFalse(dir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
