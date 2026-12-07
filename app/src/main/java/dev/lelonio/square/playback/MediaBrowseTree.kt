package dev.lelonio.square.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.lelonio.square.R
import dev.lelonio.square.SquareApplication
import dev.lelonio.square.data.Catalog
import dev.lelonio.square.data.CatalogTrack
import dev.lelonio.square.data.DownloadStore
import dev.lelonio.square.data.toCatalogTrack
import dev.lelonio.square.nativecore.NativeBridge
import dev.lelonio.square.ui.EXTRA_CONTEXT_LABEL
import dev.lelonio.square.ui.EXTRA_CONTEXT_ORDERED
import dev.lelonio.square.ui.EXTRA_CONTEXT_URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val BROWSE_TRACK_PREFIX = "sq/t/"
internal const val BROWSE_DOWNLOAD_PREFIX = "sq/dl/"

internal fun <T> paginateBrowseItems(items: List<T>, page: Int, pageSize: Int): List<T> {
    if (items.isEmpty() || page < 0 || pageSize <= 0) return emptyList()
    val from = (page.toLong() * pageSize.toLong()).coerceAtMost(items.size.toLong()).toInt()
    val to = (from.toLong() + pageSize.toLong()).coerceAtMost(items.size.toLong()).toInt()
    return items.subList(from, to)
}

internal fun splitBrowseTrackId(mediaId: String): Pair<String, String>? {
    if (!mediaId.startsWith(BROWSE_TRACK_PREFIX)) return null
    val body = mediaId.removePrefix(BROWSE_TRACK_PREFIX)
    val cut = body.lastIndexOf('/')
    if (cut <= 0 || cut >= body.lastIndex) return null
    return body.take(cut) to body.substring(cut + 1)
}

/**
 * The browse tree Android Auto (and any other `MediaBrowser`) reads.
 *
 * Auto never draws the app's own UI: it asks the session for a root, walks the
 * children it answers with, and plays whatever item is tapped. So everything
 * the car can reach has to exist here rather than in Compose.
 *
 * Two things make this more than a listing:
 *
 * - **The engine may not be running.** The car can bind the service with the
 *   app never having been opened, so every read waits for the native session to
 *   finish connecting instead of answering with an empty shelf.
 * - **A tapped track is not a queue.** Auto sends back exactly the one item it
 *   was given, which would play a single song and stop. The id of every track
 *   carries the node it was listed under, and [onSetMediaItems] expands it back
 *   into the whole playlist positioned at that track — which is what tapping
 *   the third song in a playlist means everywhere else.
 */
@UnstableApi
class MediaBrowseTree(
    context: Context,
    private val scope: CoroutineScope,
    /**
     * Puts the right player behind the session for a queue about to be set.
     *
     * The service's own, passed in rather than reached for: this class is the
     * one place every queue goes through, whoever set it — the app, the car,
     * an assistant — and the music on the phone plays through a different
     * player than either streaming service. See PlaybackService.ensurePlayerFor.
     */
    private val ensurePlayerFor: suspend (String?) -> Unit = {},
    /**
     * What to play when something asks to resume with nothing loaded: a media
     * button, a headset, the system's media controls after a restart. Null when
     * there is nothing saved either.
     */
    private val resumption: () -> MediaSession.MediaItemsWithStartPosition? = { null },
) : MediaLibrarySession.Callback {

    /**
     * Play pressed on a player with nothing in it.
     *
     * Without an answer here Media3 has nothing to start, and a service it has
     * already brought to the foreground for the button has to show a playing
     * notification within seconds or Android ends the app. The answer is the
     * session last saved, which is also what the app itself opens on.
     */
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        resumption()?.let { Futures.immediateFuture(it) }
            ?: Futures.immediateFailedFuture(UnsupportedOperationException("nothing to resume"))

    private val app = context.applicationContext as SquareApplication

    private val strings: Context = app

    /** Track lists already resolved, keyed by the node they were listed under. */
    private val trackCache = mutableMapOf<String, List<CatalogTrack>>()

    /** Playlist names, so a queue built from the car is labelled like one built in the app. */
    private val nodeLabels = mutableMapOf<String, String>()

    /** One catalogue read at a time: the car fires children requests in parallel. */
    private val lock = Mutex()

    /**
     * The buttons the car draws beside play and skip.
     *
     * Android Auto shows the transport it knows about and nothing else: shuffle
     * and repeat are the player's own modes, and a session that does not offer
     * them as commands simply has no way to say so. They are declared per
     * controller rather than for everyone, so the phone's notification keeps
     * its own two buttons instead of growing four.
     *
     * The icons say what pressing will show, not what pressing does: this is
     * how every other player behaves, and the alternative is a control whose
     * picture disagrees with the thing it is describing.
     */
    @JvmOverloads
    fun layoutFor(
        player: androidx.media3.common.Player,
        /**
         * The buttons of the system's own session, which two places read.
         *
         * The car does not get a layout of its own: Android Auto connects the
         * old way and draws whatever the platform session carries, and that is
         * the shade's. So this one list serves both. The shade has room for
         * two beside the transport and takes the first two, shuffle and the
         * heart; the car has room for more and gets radio after them, which is
         * where it was before the heart arrived and pushed it out. Repeat is a
         * setting people change once, and stays in the app.
         */
        shadeAndCar: Boolean = false,
        isLiked: Boolean? = null,
    ): ImmutableList<CommandButton> {
        val shuffle = CommandButton.Builder(
            if (player.shuffleModeEnabled) {
                CommandButton.ICON_SHUFFLE_ON
            } else {
                CommandButton.ICON_SHUFFLE_OFF
            },
        )
            .setSessionCommand(SessionCommand(CMD_SHUFFLE, Bundle.EMPTY))
            .setDisplayName(strings.getString(R.string.shuffle))
            // Where each goes, said rather than left to the order. Some
            // phones' media controls (OxygenOS, #84) showed only the transport
            // for a layout that did not say, and Spotify's two beside it.
            .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()

        if (!shadeAndCar) {
            return ImmutableList.of(
                shuffle,
                CommandButton.Builder(
                    when (player.repeatMode) {
                        androidx.media3.common.Player.REPEAT_MODE_ONE ->
                            CommandButton.ICON_REPEAT_ONE
                        androidx.media3.common.Player.REPEAT_MODE_ALL ->
                            CommandButton.ICON_REPEAT_ALL
                        else -> CommandButton.ICON_REPEAT_OFF
                    },
                )
                    .setSessionCommand(SessionCommand(CMD_REPEAT, Bundle.EMPTY))
                    .setDisplayName(strings.getString(R.string.repeat))
                    .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
                    .build(),
            )
        }

        val currentUri = player.currentMediaItem?.mediaId
        val liked = isLiked ?: app.likedStore.isLiked(currentUri)
        val heart = CommandButton.Builder()
            .setIconResId(if (liked) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
            .setSessionCommand(SessionCommand(CMD_LIKE, Bundle.EMPTY))
            .setDisplayName(
                strings.getString(if (liked) R.string.remove_from_liked else R.string.liked_songs),
            )
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()
        val radio = CommandButton.Builder(CommandButton.ICON_RADIO)
            .setSessionCommand(SessionCommand(CMD_RADIO, Bundle.EMPTY))
            .setDisplayName(strings.getString(R.string.radio))
            // Beside the transport where there is no heart to put there.
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()
        // The heart only where it can do something: a button that did nothing
        // was what a YouTube Music listener with no account found here.
        return if (likeable(currentUri)) ImmutableList.of(shuffle, heart, radio) else ImmutableList.of(shuffle, radio)
    }

    private fun likeable(uri: String?): Boolean = uri != null && uri.startsWith("spotify:track:")

    fun isShadeOrCar(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): Boolean = session.isMediaNotificationController(controller) ||
        session.isAutoCompanionController(controller)

    fun redrawControllers(session: MediaSession, isLiked: Boolean? = null) {
        val player = session.player
        session.connectedControllers.forEach { ctrl ->
            session.setMediaButtonPreferences(
                ctrl,
                layoutFor(
                    player,
                    shadeAndCar = isShadeOrCar(session, ctrl),
                    isLiked = isLiked,
                ),
            )
        }
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
            .buildUpon()
            .remove(SessionCommand.COMMAND_CODE_LIBRARY_SEARCH)
            .remove(SessionCommand.COMMAND_CODE_LIBRARY_GET_SEARCH_RESULT)
            .add(SessionCommand(CMD_SHUFFLE, Bundle.EMPTY))
            .add(SessionCommand(dev.lelonio.square.data.SmartShuffle.COMMAND, Bundle.EMPTY))
            .add(SessionCommand(CMD_REPEAT, Bundle.EMPTY))
            .add(SessionCommand(CMD_RADIO, Bundle.EMPTY))
            .add(SessionCommand(CMD_LIKE, Bundle.EMPTY))
            .build()

        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(commands)
            .setMediaButtonPreferences(
                layoutFor(
                    session.player,
                    shadeAndCar = isShadeOrCar(session, controller),
                ),
            )
            .build()
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        val player = session.player
        when (customCommand.customAction) {
            dev.lelonio.square.data.SmartShuffle.COMMAND -> {
                return scope.future {
                    try {
                        if (player is LibrespotPlayer) player.cycleShuffle()
                        else player.shuffleModeEnabled = !player.shuffleModeEnabled
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        android.util.Log.w("SquareSmartShuffle", "cannot enable: ${e.message}")
                        android.widget.Toast.makeText(app, R.string.smart_shuffle_unavailable, android.widget.Toast.LENGTH_LONG).show()
                        SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED)
                    }
                }
            }
            CMD_SHUFFLE -> player.shuffleModeEnabled = !player.shuffleModeEnabled
            CMD_REPEAT -> player.repeatMode = when (player.repeatMode) {
                androidx.media3.common.Player.REPEAT_MODE_OFF ->
                    androidx.media3.common.Player.REPEAT_MODE_ALL
                androidx.media3.common.Player.REPEAT_MODE_ALL ->
                    androidx.media3.common.Player.REPEAT_MODE_ONE
                else -> androidx.media3.common.Player.REPEAT_MODE_OFF
            }
            CMD_RADIO -> {
                startRadio(session)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            CMD_LIKE -> {
                toggleLike(session)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            else -> return Futures.immediateFuture(
                SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED),
            )
        }
        // Redrawn at once on each controller so their layouts (car vs shade) remain distinct.
        redrawControllers(session)
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    private fun toggleLike(session: MediaSession) {
        val player = session.player
        val uri = player.currentMediaItem?.mediaId ?: return
        if (!likeable(uri)) return

        val nowLiked = app.likedStore.toggle(uri)
        val id = uri.substringAfterLast(':')

        // Redraw immediately on all connected controllers so the heart flips without latency
        redrawControllers(session, isLiked = nowLiked)

        scope.launch {
            val callResult = runCatching {
                app.spotifyLibrary.set("spotify:track:$id", keep = nowLiked)
            }
            callResult.onSuccess {
                android.util.Log.i(TAG, "toggleLike remote sync OK for $id (nowLiked=$nowLiked)")
            }.onFailure { ex ->
                android.util.Log.w(TAG, "toggleLike remote sync failed for $id: ${ex.message}", ex)
                app.likedStore.toggle(uri)
                val revertedLiked = !nowLiked
                redrawControllers(session, isLiked = revertedLiked)
            }

            if (callResult.isSuccess && app.downloadSettings.downloadLikedSongs.value) {
                if (nowLiked) {
                    val meta = player.currentMediaItem?.mediaMetadata
                    val track = app.downloads.trackOf(uri) ?: CatalogTrack(
                        uri = uri,
                        name = meta?.title?.toString().orEmpty(),
                        artist = meta?.artist?.toString().orEmpty(),
                        album = meta?.albumTitle?.toString().orEmpty(),
                        durationMs = meta?.durationMs ?: 0L,
                        artworkUrl = meta?.artworkUri?.toString(),
                    )
                    app.downloads.addLiked(track)
                    dev.lelonio.square.download.DownloadService.start(app)
                } else {
                    app.downloads.removeLiked(uri)
                    app.downloads.pruneOrphans().forEach { orphanUri ->
                        dev.lelonio.square.download.DownloadExtras.forget(orphanUri)
                    }
                }
            }
        }
    }

    /**
     * A station from what is playing, without a screen to ask anything of.
     *
     * The same list the player's own radio button builds: the service assembles it
     * and this asks for it. If it will not, the queue is left alone rather than
     * replaced with something nobody chose.
     */
    private fun startRadio(session: MediaSession) {
        val player = session.player
        val uri = player.currentMediaItem?.mediaId ?: return
        if (!uri.startsWith("spotify:track:")) return

        scope.launch {
            val station = "spotify:station:track:${uri.substringAfterLast(':')}"
            val tracks = runCatching {
                Catalog.tracks(Catalog.contextTrackUris(station))
            }
                .onFailure { android.util.Log.w(TAG, "no station for $uri: $it") }
                .getOrDefault(emptyList())
            if (tracks.isEmpty()) return@launch

            player.setMediaItems(tracks.map { queueItem(it, strings.getString(R.string.radio)) })
            player.prepare()
            player.play()
        }
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
        LibraryResult.ofItem(
            browsable(ID_ROOT, strings.getString(R.string.app_name), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
            params,
        ),
    )

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
        val item = when {
            mediaId == ID_ROOT ->
                browsable(ID_ROOT, strings.getString(R.string.app_name), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            mediaId == ID_PLAYLISTS ->
                browsable(ID_PLAYLISTS, strings.getString(R.string.playlists), MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
            mediaId == ID_ALBUMS ->
                browsable(ID_ALBUMS, strings.getString(R.string.albums), MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS)
            mediaId == ID_DOWNLOADS ->
                browsable(ID_DOWNLOADS, strings.getString(R.string.downloads), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            mediaId == ID_RECENT ->
                browsable(ID_RECENT, strings.getString(R.string.play_again), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            mediaId.startsWith(BROWSE_TRACK_PREFIX) -> {
                val (parentId, trackUri) = splitTrackId(mediaId) ?: return@future notFound()
                val track = tracksOf(parentId).firstOrNull { it.uri == trackUri } ?: return@future notFound()
                playable(parentId, track)
            }
            mediaId.startsWith(BROWSE_DOWNLOAD_PREFIX) -> {
                app.downloads.load()
                val ownerUri = mediaId.removePrefix(BROWSE_DOWNLOAD_PREFIX)
                val label = app.downloads.labelOf(ownerUri)
                val isAlbum = label?.kind == DownloadStore.KIND_ALBUM || ownerUri.startsWith("spotify:album:")
                browsable(
                    mediaId,
                    nodeLabels[mediaId] ?: downloadContainerName(ownerUri, label).orEmpty(),
                    if (isAlbum) MediaMetadata.MEDIA_TYPE_ALBUM else MediaMetadata.MEDIA_TYPE_PLAYLIST,
                )
            }
            mediaId.startsWith("spotify:album:") ->
                browsable(mediaId, nodeLabels[mediaId].orEmpty(), MediaMetadata.MEDIA_TYPE_ALBUM)
            else -> browsable(mediaId, nodeLabels[mediaId].orEmpty(), MediaMetadata.MEDIA_TYPE_PLAYLIST)
        }
        LibraryResult.ofItem(item, null)
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
        val children = runCatching { childrenOf(parentId) }
            .onFailure { android.util.Log.w(TAG, "children of $parentId failed: $it") }
            .getOrElse { emptyList() }

        // Media3 hands the page through untouched; a browser that asks for one
        // and gets the whole list shows the first page repeated forever.
        val paged = paginateBrowseItems(children, page, pageSize)
        LibraryResult.ofItemList(ImmutableList.copyOf(paged), params)
    }

    private suspend fun childrenOf(parentId: String): List<MediaItem> = when {
        parentId == ID_ROOT -> listOf(
            browsable(ID_PLAYLISTS, strings.getString(R.string.playlists), MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
            browsable(ID_ALBUMS, strings.getString(R.string.albums), MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
            browsable(ID_DOWNLOADS, strings.getString(R.string.downloads), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
            browsable(ID_RECENT, strings.getString(R.string.play_again), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
        )

        parentId == ID_PLAYLISTS -> {
            val playlists = if (!engineReady()) {
                emptyList()
            } else {
                lock.withLock {
                    runCatching { app.spotifyBackend.playlists() }
                        .getOrDefault(emptyList())
                        .filterNot { it.uri == Catalog.DJ_URI }
                }
            }
            if (playlists.isNotEmpty()) {
                playlists.map { playlist ->
                    nodeLabels[playlist.uri] = playlist.name
                    browsable(
                        playlist.uri,
                        playlist.name,
                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        playlist.artworkUrl?.let(Uri::parse),
                    )
                }
            } else {
                downloadedContainers(includeAlbums = false, includeSingles = false)
            }
        }

        parentId == ID_ALBUMS -> {
            val albums = if (!engineReady()) {
                emptyList()
            } else {
                lock.withLock {
                    runCatching { app.gateway.savedAlbums() }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: app.startupCache.readSavedAlbums().orEmpty()
                }
            }
            if (albums.isNotEmpty()) {
                albums.map { album ->
                    nodeLabels[album.uri] = album.name
                    browsable(
                        album.uri,
                        album.name,
                        MediaMetadata.MEDIA_TYPE_ALBUM,
                        album.artworkUrl?.let(Uri::parse),
                    )
                }
            } else {
                downloadedContainers(
                    includeLiked = false,
                    includePlaylists = false,
                    includeSingles = false,
                )
            }
        }

        parentId == ID_DOWNLOADS -> downloadedContainers()

        // Local, so it answers even with no engine and no network — which is the
        // state the car is in for the first few seconds after it connects.
        parentId == ID_RECENT ->
            app.recentStore.tracks.value.map { playable(ID_RECENT, it) }

        parentId.startsWith(BROWSE_DOWNLOAD_PREFIX) || parentId.startsWith("spotify:") ->
            tracksOf(parentId).map { playable(parentId, it) }

        else -> emptyList()
    }

    private suspend fun downloadedContainers(
        includeLiked: Boolean = true,
        includePlaylists: Boolean = true,
        includeAlbums: Boolean = true,
        includeSingles: Boolean = true,
    ): List<MediaItem> {
        app.downloads.load()
        data class Entry(val rank: Int, val name: String, val item: MediaItem)
        val entries = app.downloads.owners.value.entries.mapNotNull { (ownerUri, trackUris) ->
            val downloaded = trackUris.filter {
                app.downloads.isDownloaded(it) && app.downloads.trackOf(it) != null
            }
            if (downloaded.isEmpty()) return@mapNotNull null

            val label = app.downloads.labelOf(ownerUri)
            val isLiked = ownerUri == DownloadStore.LIKED || ownerUri.endsWith(":collection")
            val isSingles = ownerUri == DownloadStore.SINGLES
            val isAlbum = label?.kind == DownloadStore.KIND_ALBUM || ownerUri.startsWith("spotify:album:")
            val include = when {
                isLiked -> includeLiked
                isSingles -> includeSingles
                isAlbum -> includeAlbums
                else -> includePlaylists
            }
            if (!include) return@mapNotNull null

            val name = downloadContainerName(ownerUri, label) ?: return@mapNotNull null
            val artwork = label?.artworkUrl
                ?: downloaded.firstNotNullOfOrNull { app.downloads.trackOf(it)?.artworkUrl }
            val nodeId = dlNode(ownerUri)
            nodeLabels[nodeId] = name
            val mediaType = if (isAlbum) {
                MediaMetadata.MEDIA_TYPE_ALBUM
            } else {
                MediaMetadata.MEDIA_TYPE_PLAYLIST
            }
            val rank = when {
                isLiked -> 0
                isSingles -> 2
                else -> 1
            }
            Entry(rank, name, browsable(nodeId, name, mediaType, artwork?.let(Uri::parse)))
        }
        return entries
            .sortedWith(compareBy<Entry> { it.rank }.thenBy { it.name.lowercase() })
            .map { it.item }
    }

    private fun downloadContainerName(ownerUri: String, label: DownloadStore.OwnerLabel?): String? =
        label?.name?.takeIf { it.isNotBlank() } ?: when {
            ownerUri == DownloadStore.LIKED || ownerUri.endsWith(":collection") ->
                strings.getString(R.string.liked_songs)
            ownerUri == DownloadStore.SINGLES ->
                strings.getString(R.string.downloaded_tracks)
            else -> null
        }

    private suspend fun downloadedTracksOf(ownerUri: String): List<CatalogTrack> {
        app.downloads.load()
        return app.downloads.owners.value[ownerUri]
            .orEmpty()
            .filter(app.downloads::isDownloaded)
            .mapNotNull(app.downloads::trackOf)
            .take(TRACK_LIMIT)
    }

    private suspend fun offlineDownloadedTracks(parentId: String): List<CatalogTrack> =
        downloadedTracksOf(parentId).ifEmpty {
            if (parentId.endsWith(":collection")) downloadedTracksOf(DownloadStore.LIKED) else emptyList()
        }

    /**
     * The tracks of a node, resolved once.
     *
     * Capped so a car screen only loads a bounded slice rather than thousands of
     * tracks, and falls back to downloaded or cached tracks when offline.
     */
    private suspend fun tracksOf(parentId: String): List<CatalogTrack> {
        if (parentId == ID_RECENT) return app.recentStore.tracks.value
        if (parentId.startsWith(BROWSE_DOWNLOAD_PREFIX)) {
            return downloadedTracksOf(parentId.removePrefix(BROWSE_DOWNLOAD_PREFIX))
        }
        trackCache[parentId]?.let { return it }
        if (!engineReady()) return offlineDownloadedTracks(parentId)

        return lock.withLock {
            trackCache[parentId]?.let { return@withLock it }
            val online = runCatching { fetchOnlineTracks(parentId) }
                .onFailure { android.util.Log.w(TAG, "tracks of $parentId failed: $it") }
                .getOrDefault(emptyList())
            if (online.isNotEmpty()) {
                trackCache[parentId] = online
                return@withLock online
            }
            offlineDownloadedTracks(parentId).ifEmpty {
                app.contextCache.read(parentId)?.tracks?.take(TRACK_LIMIT).orEmpty()
            }
        }
    }

    private suspend fun fetchOnlineTracks(parentId: String): List<CatalogTrack> = when {
        parentId.endsWith(":collection") -> {
            app.pathfinderKeys.refresh()
            app.gateway.savedTracks(0)?.tracks?.take(TRACK_LIMIT)
                ?: if (app.webApi.isReady) {
                    app.api.savedTracks().items.mapNotNull { saved ->
                        saved.track
                            .takeIf { it.isPlayable != false && it.uri.startsWith("spotify:track:") }
                            ?.toCatalogTrack(saved.addedAt)
                    }.take(TRACK_LIMIT)
                } else {
                    emptyList()
                }
        }
        parentId.startsWith("spotify:playlist:") -> {
            app.pathfinderKeys.refresh()
            app.gateway.playlistTracks(parentId, 0)?.tracks?.take(TRACK_LIMIT)
                ?: Catalog.tracks(Catalog.contextTrackUris(parentId).take(TRACK_LIMIT))
        }
        else -> Catalog.tracks(Catalog.contextTrackUris(parentId).take(TRACK_LIMIT))
    }

    // --- Playback -----------------------------------------------------------

    /**
     * Expands the single item a browser plays back into its whole list.
     *
     * Required, not optional, for a second reason too: a session never hands a
     * controller's items to the player directly, and the default implementation
     * rejects every item that carries no playback URI. Ours carry a Spotify URI
     * as their media id and nothing else, so without this the `setMediaItems`
     * call is dropped silently and only the following `play()` reaches the
     * engine — "Player::play called from invalid state: Stopped".
     */
    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
        ensurePlayerFor(
            mediaItems.getOrNull(startIndex.coerceAtLeast(0))?.mediaId
                ?: mediaItems.firstOrNull()?.mediaId,
        )

        val single = mediaItems.singleOrNull()
        val parts = single?.mediaId?.let(::splitTrackId)
            ?: return@future MediaSession.MediaItemsWithStartPosition(
                mediaItems.map(::stripBrowseId).toMutableList(),
                startIndex,
                startPositionMs,
            )

        val (parentId, trackUri) = parts
        val tracks = tracksOf(parentId)
        val index = tracks.indexOfFirst { it.uri == trackUri }
        if (index < 0) {
            return@future MediaSession.MediaItemsWithStartPosition(
                mediaItems.map(::stripBrowseId).toMutableList(),
                startIndex,
                startPositionMs,
            )
        }

        MediaSession.MediaItemsWithStartPosition(
            tracks.map { queueItem(it, parentId) }.toMutableList(),
            index,
            startPositionMs,
        )
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<MutableList<MediaItem>> =
        Futures.immediateFuture(mediaItems.map(::stripBrowseId).toMutableList())

    /** Turns a browse id back into the plain Spotify URI [PlayQueue] insists on. */
    private fun stripBrowseId(item: MediaItem): MediaItem {
        val uri = splitTrackId(item.mediaId)?.second ?: return item
        return item.buildUpon().setMediaId(uri).build()
    }

    private fun queueItem(track: CatalogTrack, parentId: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.uri)
            .setMediaMetadata(
                metadata(track)
                    .setExtras(
                        Bundle().apply {
                            // Only a real context can be handed to the engine as
                            // one; non-Spotify nodes (like recent tracks) are a
                            // loose list.
                            val contextUri = parentId.removePrefix(BROWSE_DOWNLOAD_PREFIX)
                            if (contextUri.startsWith("spotify:")) {
                                putString(EXTRA_CONTEXT_URI, contextUri)
                                putBoolean(EXTRA_CONTEXT_ORDERED, true)
                            } else {
                                putBoolean(EXTRA_CONTEXT_ORDERED, false)
                            }
                            nodeLabels[parentId]?.let { putString(EXTRA_CONTEXT_LABEL, it) }
                        },
                    )
                    .build(),
            )
            .build()

    // --- Items --------------------------------------------------------------

    private fun browsable(
        id: String,
        title: String,
        mediaType: Int,
        artworkUri: Uri? = null,
    ): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(mediaType)
                .setArtworkUri(artworkUri)
                .build(),
        )
        .build()

    private fun playable(parentId: String, track: CatalogTrack): MediaItem =
        MediaItem.Builder()
            .setMediaId(trackId(parentId, track.uri))
            .setMediaMetadata(metadata(track).build())
            .build()

    private fun metadata(track: CatalogTrack): MediaMetadata.Builder =
        MediaMetadata.Builder()
            .setTitle(track.name)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setDurationMs(track.durationMs)
            .setArtworkUri(track.artworkUrl?.let(Uri::parse))
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

    private fun dlNode(ownerUri: String) = "$BROWSE_DOWNLOAD_PREFIX$ownerUri"

    private fun trackId(parentId: String, trackUri: String) = "$BROWSE_TRACK_PREFIX$parentId/$trackUri"

    private fun splitTrackId(mediaId: String): Pair<String, String>? = splitBrowseTrackId(mediaId)

    private fun notFound(): LibraryResult<MediaItem> =
        LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)

    /**
     * Waits for the native session, rather than answering with an empty shelf.
     *
     * The car binds the service cold — the app may not have been opened since
     * the phone booted — and the access-point handshake takes a moment. An empty
     * list at that point is indistinguishable from an empty account, and Auto
     * caches what it is told.
     */
    private suspend fun engineReady(): Boolean {
        if (OfflineMode.active.value) return false
        repeat(CONNECT_TRIES) {
            if (NativeBridge.isConnected) return true
            if (OfflineMode.active.value) return false
            delay(CONNECT_POLL_MS)
        }
        return !OfflineMode.active.value && NativeBridge.isConnected
    }

    private companion object {
        const val TAG = "MediaBrowseTree"

        /** The two modes the car cannot reach through the standard transport. */
        const val CMD_SHUFFLE = "dev.lelonio.square.SHUFFLE"
        const val CMD_REPEAT = "dev.lelonio.square.REPEAT"
        const val CMD_RADIO = "dev.lelonio.square.RADIO"
        const val CMD_LIKE = "dev.lelonio.square.LIKE"

        const val ID_ROOT = "sq/root"
        const val ID_PLAYLISTS = "sq/playlists"
        const val ID_ALBUMS = "sq/albums"
        const val ID_DOWNLOADS = "sq/downloads"
        const val ID_RECENT = "sq/recent"

        const val TRACK_LIMIT = 100

        const val CONNECT_TRIES = 40
        const val CONNECT_POLL_MS = 250L
    }
}
