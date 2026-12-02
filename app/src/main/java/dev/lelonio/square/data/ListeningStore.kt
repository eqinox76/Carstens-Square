package dev.lelonio.square.data

import android.content.Context
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

/**
 * What was listened to, kept apart per source.
 *
 * One history for the signed-in Spotify account and one for YouTube Music.
 * There used to be a single history, for Spotify alone: YouTube Music was not
 * recorded at all, and a history that belonged to one account at a time could
 * only have been shared by throwing the other's away at every switch.
 * [events] is the history of the source on screen; see [show].
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
class ListeningStore(context: Context) {
    enum class Source { SPOTIFY }

    private val prefs = context.getSharedPreferences("square_listening", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(ListeningEvent.serializer())
    private val lock = Mutex()
    private val cache = HashMap<String, List<ListeningEvent>>()
    private var source = Source.SPOTIFY

    private val directory = File(context.filesDir, "listening")
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val unwritten = HashSet<String>()
    private var writing: Job? = null

    init {
        val legacy = prefs.getString("events", null)
        val owner = account
        if (legacy != null) {
            prefs.edit().apply { if (owner != null) putString(key(owner), legacy) }.remove("events").apply()
        }
    }

    /** The Spotify account whose history is kept. */
    val account get() = prefs.getString("account", null)

    private val mutable = MutableStateFlow(account?.let(::read).orEmpty())
    val events = mutable.asStateFlow()

    /** Who a source's listens are filed under; null while Spotify has no account. */
    fun ownerOf(source: Source): String? = when (source) {
        Source.SPOTIFY -> account
    }

    /** Puts this source's history in [events]. */
    suspend fun show(source: Source) = withContext(Dispatchers.IO) { lock.withLock {
        this@ListeningStore.source = source
        mutable.value = ownerOf(source)?.let(::read).orEmpty()
    } }

    /** A different Spotify account signed in: the last one's history goes. */
    suspend fun useAccount(id: String) = withContext(Dispatchers.IO) { lock.withLock {
        val old = account
        if (old == id) return@withLock
        prefs.edit().putString("account", id).apply { if (old != null) remove(key(old)) }.apply()
        old?.let(::forget)
        if (source == Source.SPOTIFY) mutable.value = read(id)
    } }

    suspend fun record(event: ListeningEvent, owner: String) = withContext(Dispatchers.IO) { lock.withLock {
        if (!known(owner)) return@withLock
        save(owner, ListeningHistory.record(read(owner), event))
    } }

    suspend fun import(plays: List<Pair<CatalogTrack, Long>>, owner: String) = withContext(Dispatchers.IO) { lock.withLock {
        if (!known(owner)) return@withLock
        save(owner, plays.fold(read(owner)) { events, (track, at) -> ListeningHistory.merge(events, track, at) })
    } }

    /** Signing out of Spotify: its history goes. */
    suspend fun clear() = withContext(Dispatchers.IO) { lock.withLock {
        val old = account
        prefs.edit().remove("account").apply { if (old != null) remove(key(old)) }.apply()
        old?.let(::forget)
        if (source == Source.SPOTIFY) mutable.value = emptyList()
    } }

    /** Writes what has not been written yet, now; when the player stops. */
    suspend fun flush() = withContext(Dispatchers.IO) { lock.withLock { writeUnwritten() } }

    private fun known(owner: String) = owner == account

    private fun key(owner: String) = "events:$owner"

    private fun file(owner: String) = File(directory, java.net.URLEncoder.encode(owner, "UTF-8") + ".json")

    private fun read(owner: String): List<ListeningEvent> = cache.getOrPut(owner) {
        val kept = file(owner)
        if (kept.exists()) {
            runCatching { kept.inputStream().buffered().use { json.decodeFromStream(serializer, it) } }
                .getOrDefault(emptyList())
        } else {
            val legacy = prefs.getString(key(owner), null)
            val events = runCatching { json.decodeFromString(serializer, legacy ?: "[]") }.getOrDefault(emptyList())
            if (legacy != null) {
                write(owner, events)
                prefs.edit().remove(key(owner)).apply()
            }
            events
        }
    }

    private fun save(owner: String, events: List<ListeningEvent>) {
        if (events == read(owner)) return
        cache[owner] = events
        if (ownerOf(source) == owner) mutable.value = events
        unwritten += owner
        if (writing?.isActive != true) {
            writing = writer.launch {
                delay(WRITE_DELAY_MS)
                lock.withLock { writeUnwritten() }
            }
        }
    }

    private fun writeUnwritten() {
        unwritten.forEach { owner -> cache[owner]?.let { write(owner, it) } }
        unwritten.clear()
    }

    private fun write(owner: String, events: List<ListeningEvent>) {
        runCatching {
            directory.mkdirs()
            val target = file(owner)
            val partial = File(directory, target.name + ".part")
            partial.outputStream().buffered().use { json.encodeToStream(serializer, events, it) }
            if (!partial.renameTo(target)) error("could not replace ${target.name}")
        }.onFailure { android.util.Log.w("ListeningStore", "history not written: $it") }
    }

    private fun forget(owner: String) {
        cache.remove(owner)
        unwritten.remove(owner)
        file(owner).delete()
    }

    companion object {
        private const val WRITE_DELAY_MS = 30_000L
    }
}
