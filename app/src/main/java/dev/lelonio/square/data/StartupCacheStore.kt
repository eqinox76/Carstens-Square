package dev.lelonio.square.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Disk snapshots of startup lists (home shelves, saved albums, saved shows,
 * followed artists) so cold starts render real content and cached covers
 * immediately while refreshing in the background.
 */
class StartupCacheStore(
    private val dir: File,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(File(context.applicationContext.cacheDir, DIR_NAME))

    @Serializable
    private data class Snapshot<T>(
        val savedAt: Long,
        val items: List<T>,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    suspend fun readHomeShelves(): List<HomeShelf>? =
        read(FILE_HOME_SHELVES, HomeShelf.serializer())

    suspend fun writeHomeShelves(items: List<HomeShelf>) =
        write(FILE_HOME_SHELVES, HomeShelf.serializer(), items)

    suspend fun readSavedAlbums(): List<CatalogPlaylist>? =
        read(FILE_SAVED_ALBUMS, CatalogPlaylist.serializer())

    suspend fun writeSavedAlbums(items: List<CatalogPlaylist>) =
        write(FILE_SAVED_ALBUMS, CatalogPlaylist.serializer(), items)

    suspend fun readSavedShows(): List<CatalogPlaylist>? =
        read(FILE_SAVED_SHOWS, CatalogPlaylist.serializer())

    suspend fun writeSavedShows(items: List<CatalogPlaylist>) =
        write(FILE_SAVED_SHOWS, CatalogPlaylist.serializer(), items)

    suspend fun readFollowedArtists(): List<SearchItem>? =
        read(FILE_FOLLOWED_ARTISTS, SearchItem.serializer())

    suspend fun writeFollowedArtists(items: List<SearchItem>) =
        write(FILE_FOLLOWED_ARTISTS, SearchItem.serializer(), items)

    suspend fun clear() = mutex.withLock {
        withContext(Dispatchers.IO) {
            dir.deleteRecursively()
            Unit
        }
    }

    private suspend fun <T> read(fileName: String, itemSerializer: KSerializer<T>): List<T>? =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val file = File(dir, fileName)
                if (!file.exists()) return@withContext null
                val snapshot = runCatching {
                    json.decodeFromString(
                        Snapshot.serializer(itemSerializer),
                        file.readText(),
                    )
                }.onFailure { file.delete() }.getOrNull() ?: return@withContext null

                if (snapshot.savedAt <= nowMs() - MAX_AGE_MS || snapshot.items.isEmpty()) {
                    file.delete()
                    return@withContext null
                }
                snapshot.items
            }
        }

    private suspend fun <T> write(
        fileName: String,
        itemSerializer: KSerializer<T>,
        items: List<T>,
    ) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val target = File(dir, fileName)
            if (items.isEmpty()) {
                target.delete()
                return@withContext
            }
            dir.mkdirs()
            val tmp = File(dir, "$fileName.tmp")
            val encoded = json.encodeToString(
                Snapshot.serializer(itemSerializer),
                Snapshot(savedAt = nowMs(), items = items),
            )
            runCatching {
                tmp.writeText(encoded)
                if (!tmp.renameTo(target)) {
                    target.writeText(encoded)
                    tmp.delete()
                }
            }.onFailure { tmp.delete() }
        }
    }

    companion object {
        const val DIR_NAME = "startup"
        const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
        private const val FILE_HOME_SHELVES = "home-shelves.json"
        private const val FILE_SAVED_ALBUMS = "saved-albums.json"
        private const val FILE_SAVED_SHOWS = "saved-shows.json"
        private const val FILE_FOLLOWED_ARTISTS = "followed-artists.json"
    }
}
