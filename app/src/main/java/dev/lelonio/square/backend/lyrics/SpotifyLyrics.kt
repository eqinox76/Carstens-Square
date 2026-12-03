package dev.lelonio.square.backend.lyrics

import android.util.LruCache
import dev.lelonio.square.data.Catalog
import dev.lelonio.square.data.Lyrics
import dev.lelonio.square.download.DownloadExtras
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Spotify lyrics for a track, cached in memory for the session and persisted
 * beside downloaded tracks via [DownloadExtras].
 */
object SpotifyLyrics {

    private val json = Json { ignoreUnknownKeys = true }
    private val memory = LruCache<String, Lyrics>(64)

    /**
     * @param allowNetwork false offline, where only cached or downloaded lyrics are returned.
     */
    suspend fun lyrics(uri: String, allowNetwork: Boolean = true): Lyrics? {
        if (!uri.startsWith("spotify:track:")) return null

        memory.get(uri)?.let { return it }
        kept(uri)?.let { downloaded ->
            memory.put(uri, downloaded)
            return downloaded
        }
        if (!allowNetwork) return null

        val found = Catalog.lyrics(uri)

        return withContext(Dispatchers.IO) {
            if (found == null) {
                DownloadExtras.note("lyrics", uri)
                return@withContext null
            }
            memory.put(uri, found)
            runCatching { DownloadExtras.rememberLyrics(uri, json.encodeToString(found)) }
            found
        }
    }

    /** What was written down for this track beside a download, if anything. */
    suspend fun kept(uri: String): Lyrics? = withContext(Dispatchers.IO) {
        val raw = DownloadExtras.lyrics(uri) ?: return@withContext null
        runCatching { json.decodeFromString<Lyrics>(raw) }.getOrNull()
    }
}
