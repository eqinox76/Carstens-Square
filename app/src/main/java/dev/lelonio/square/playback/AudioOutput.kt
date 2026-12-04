package dev.lelonio.square.playback

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer

/**
 * PCM output for the native engine.
 *
 * The Rust sink calls [write] from librespot's playback thread with interleaved
 * little-endian 16-bit samples. Writes are blocking, which is deliberate: the
 * track's own buffer is the only queue in the pipeline, and blocking on it is
 * what paces the decoder. Adding a queue here would just move the underrun.
 *
 * Every method is called from native code and must keep its name and signature
 * in step with `native/src/sink.rs`.
 */
class AudioOutput {

    private var track: AudioTrack? = null
    private var configuredSampleRate = 0
    private var configuredChannels = 0

    private var writtenFrames = 0L
    private var lastPlaybackHead = 0L
    private var playbackHeadWraps = 0L

    @Volatile
    private var bufferGeneration = 0L

    /** Where the fade currently is, so a new ramp starts from it. */
    @Volatile
    private var currentGain = 1f

    /**
     * Whether the sink has been told to play.
     *
     * Kept because [start] can arrive before there is an AudioTrack to start —
     * the sink is started when playback begins, and the track is built by the
     * first packet that follows. Without this the track was created silent and
     * nothing ever raised it: the dry signal stayed at zero while the reverb's
     * send, which does not go through the track's volume, carried on at full
     * level. That is the "everything is reverb and muffled until I change
     * track" this fixes — a track change ran start() again, this time with a
     * track present.
     */
    @Volatile
    private var playing = false

    /** Paused by the player while the sink stays open; see [setPlaybackActive]. */
    @Volatile
    private var held = false

    /**
     * Drops incoming PCM instead of writing it.
     *
     * Set while a track change is in flight. Fading the volume down and flushing
     * the buffer is not enough on its own: librespot's decoder keeps pushing the
     * *old* track's packets for as long as it takes the load to take effect on
     * its side, and those land in the freshly emptied buffer and play at full
     * level the moment the fade-in starts. That is the fragment of the previous
     * song heard after the silence. Discarding at the door is the only place
     * that can tell the two apart, because by the time audio is in the track's
     * buffer it is just samples.
     */
    @Volatile
    private var discarding = false

    /**
     * Runs fade-ins off the caller's thread.
     *
     * Fade-*outs* deliberately block instead: they have to finish before the
     * track is flushed.
     */
    private val fadeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "SpotFade").apply { isDaemon = true }
    }

    /** Called by the sink when playback begins. */
    @Suppress("unused")
    fun start() {
        // A gate left closed by a load that never got its fade-in — a track
        // loaded paused, say — would otherwise silence the next play outright.
        synchronized(this) {
            val generation = fadeGeneration.incrementAndGet()
            discarding = false
            playing = true
            held = false
            val output = track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED } ?: return
            runCatching {
                output.setVolume(0f)
                currentGain = 0f
                output.play()
            }
            fadeExecutor.execute { ramp(output, 1f, FADE_IN_MS, generation) }
        }
    }

    /**
     * Called by the sink when playback stops; fades out, then drops anything
     * still buffered.
     *
     * The fade is run here, on the caller's thread, and finishes before the
     * track is flushed — the whole point is that the last samples are quiet
     * before they are thrown away. It is the librespot playback thread, and
     * holding it for the length of a fade is exactly the delay being asked for.
     */
    @Suppress("unused")
    fun stop() {
        val (output, generation) = synchronized(this) {
            playing = false
            if (voice) {
                voice = false
                dev.lelonio.square.backend.spotify.SpotifyDj.setSpeaking(false)
            }
            track to fadeGeneration.incrementAndGet()
        }
        if (output != null && !held && output.playState == AudioTrack.PLAYSTATE_PLAYING) {
            ramp(output, 0f, FADE_OUT_MS, generation)
        }
        synchronized(this) {
            if (generation != fadeGeneration.get() || output !== track) return
            discarding = false
            if (output != null) flushBuffered(output, resume = false)
        }
    }

    /**
     * Called by the player on pause and on resume.
     *
     * The sink's own [start]/[stop] are not enough: librespot keeps the sink
     * open across a pause, so nothing here would run and the reverb would sit on
     * the output mix ringing out and colouring every other sound the phone
     * makes. This is the pause the *player* knows about.
     */
    fun setPlaybackActive(active: Boolean) {
        synchronized(this) {
            val resumed = active && held
            held = !active
            val output = track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
            if (resumed) {
                val generation = fadeGeneration.incrementAndGet()
                if (output != null && !discarding) {
                    fadeExecutor.execute { ramp(output, 1f, FADE_IN_MS, generation) }
                }
            }
            output?.runCatching {
                if (active && playState != AudioTrack.PLAYSTATE_PLAYING) play()
                if (!active && playState == AudioTrack.PLAYSTATE_PLAYING) pause()
            }
        }
    }

    /**
     * Fades out, then runs [action] — used when the player is about to load a
     * different track.
     *
     * librespot does not stop the sink on every transition, so [stop] alone
     * would leave skips as hard cuts. Off the caller's thread because this is
     * called from the main looper.
     */
    fun fadeOutThen(action: () -> Unit) {
        val output = synchronized(this) {
            track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        }
        if (output == null) {
            action()
            return
        }
        val generation = fadeGeneration.incrementAndGet()
        fadeExecutor.execute {
            ramp(output, 0f, SKIP_FADE_OUT_MS, generation)
            // Order matters: the gate closes before the buffer is emptied, so
            // nothing can slip back in between the two.
            synchronized(this) {
                if (generation == fadeGeneration.get() && output === track) {
                    discarding = true
                    flushBuffered(output, resume = !held)
                }
            }
            action()
        }
    }

    /**
     * Which fade is the current one.
     *
     * Fades run one at a time on a single thread, and a fade-in takes a quarter
     * of a second: a skip during one used to wait for it to finish before its
     * own fade could even start, which is a quarter of a second between the tap
     * and the engine hearing about it. A ramp now stops as soon as a later one
     * is asked for, and the later one begins immediately.
     */
    private val fadeGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /** Reopens the PCM gate when the player confirms the replacement track. */
    fun finishTrackChange() {
        synchronized(this) {
            val generation = fadeGeneration.incrementAndGet()
            discarding = false
            val output = track ?: return
            fadeExecutor.execute { ramp(output, 1f, FADE_IN_MS, generation) }
        }
    }

    fun flushForSeek() {
        synchronized(this) {
            track?.let {
                flushBuffered(it, resume = !held && (playing || it.playState == AudioTrack.PLAYSTATE_PLAYING))
            }
        }
    }

    fun bufferedLatencyMs(): Long = synchronized(this) {
        val output = track ?: return@synchronized 0L
        if (output.playState != AudioTrack.PLAYSTATE_PLAYING || configuredSampleRate <= 0) {
            return@synchronized 0L
        }
        val head = output.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (lastPlaybackHead - head > 0x80000000L) playbackHeadWraps++
        lastPlaybackHead = head
        val playedFrames = (playbackHeadWraps shl 32) + head
        ((writtenFrames - playedFrames).coerceAtLeast(0L) * 1000L / configuredSampleRate)
            .coerceAtMost(1500L)
    }

    // The next writer resets the stretcher before processing this generation.
    private fun resetBufferedPosition() {
        bufferGeneration++
        writtenFrames = 0L
        lastPlaybackHead = 0L
        playbackHeadWraps = 0L
    }

    private fun flushBuffered(output: AudioTrack, resume: Boolean) {
        runCatching {
            if (output.playState == AudioTrack.PLAYSTATE_PLAYING) output.pause()
            output.flush()
            resetBufferedPosition()
            if (resume) output.play()
        }
    }

    /**
     * Walks the track's volume to [target].
     *
     * A volume ramp rather than a gain applied to the samples: it costs nothing
     * per frame, and it reaches the audio already queued in the track's buffer —
     * scaling the PCM on the way in would leave whatever is already buffered
     * playing at full level after the fade had supposedly finished.
     */
    private fun ramp(
        output: AudioTrack,
        target: Float,
        durationMs: Long,
        generation: Long,
    ) {
        val steps = (durationMs / FADE_STEP_MS).toInt().coerceAtLeast(1)
        val start = currentGain
        for (step in 1..steps) {
            if (fadeGeneration.get() != generation) return
            val gain = start + (target - start) * step / steps
            currentGain = gain
            if (runCatching { output.setVolume(gain) }.isFailure) return
            try {
                Thread.sleep(durationMs * step / steps - durationMs * (step - 1) / steps)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        if (fadeGeneration.get() == generation) currentGain = target
    }

    /**
     * Writes one packet of PCM.
     *
     * @param data direct buffer owned by the caller, valid only for this call
     * @param sizeInBytes bytes to consume from [data]
     */
    @Suppress("unused")
    fun write(data: ByteBuffer, sizeInBytes: Int, sampleRate: Int, channels: Int) {
        // Returning rather than blocking: the sink is being told this audio is
        // unwanted, and holding the decoder here would only delay the load that
        // closed the gate in the first place.
        if (discarding) return
        AudioLevel.ofShorts(data.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer(), sizeInBytes / 2)

        val (output, generation) = synchronized(this) {
            val output = ensureTrack(sampleRate, channels) ?: return
            output to bufferGeneration
        }
        if (voice) leaveVoice()

        equalizer.apply(data, sizeInBytes, channels, sampleRate)
        writeAll(output, data, sizeInBytes, generation)
    }

    /**
     * Writes one packet of Spotify's DJ talking: as it is, past every effect.
     *
     * Speed, pitch, karaoke and the room are the listener's choices about the
     * music, and the DJ is not the music: slowed and reverbed it was a voice
     * nobody chose to hear that way, and the karaoke took its words out. The
     * effects come back with the next packet of music. See `speaking` in the
     * vendored player for how the engine tells the two apart.
     */
    @Suppress("unused")
    fun writeVoice(data: ByteBuffer, sizeInBytes: Int, sampleRate: Int, channels: Int) {
        if (discarding) return
        val (output, generation) = synchronized(this) {
            val output = ensureTrack(sampleRate, channels) ?: return
            output to bufferGeneration
        }
        if (!voice) enterVoice()
        dev.lelonio.square.backend.spotify.SpotifyDj.hear(data, sizeInBytes)
        // The one thing the voice does go through: the curve is about the
        // headphones, not the music, and a voice on them needs it as much.
        equalizer.apply(data, sizeInBytes, channels, sampleRate)
        writeAll(output, data, sizeInBytes, generation)
    }

    /** Whether the packets being written are the DJ's voice; see [writeVoice]. */
    @Volatile
    private var voice = false

    private fun enterVoice() {
        voice = true
        dev.lelonio.square.backend.spotify.SpotifyDj.setSpeaking(true)
    }

    private fun leaveVoice() {
        voice = false
        dev.lelonio.square.backend.spotify.SpotifyDj.setSpeaking(false)
    }

    /** The listener's curve for whatever is plugged in; see [Equalizer]. */
    private val equalizer = EqualizerFilter()

    private fun writeAll(output: AudioTrack, buffer: ByteBuffer, sizeInBytes: Int, generation: Long) {
        val bytesPerFrame = synchronized(this) {
            if (output !== track || generation != bufferGeneration || discarding) return
            configuredChannels * 2
        }
        var written = 0
        while (written < sizeInBytes && generation == bufferGeneration && !discarding) {
            val result = runCatching {
                output.write(buffer, sizeInBytes - written, AudioTrack.WRITE_BLOCKING)
            }.getOrDefault(-1)
            if (result <= 0) return
            synchronized(this) {
                if (generation != bufferGeneration) return
                writtenFrames += (written + result) / bytesPerFrame - written / bytesPerFrame
            }
            written += result
        }
    }

    fun release() {
        synchronized(this) {
            fadeGeneration.incrementAndGet()
            resetBufferedPosition()
            track?.run {
                runCatching { pause() }
                runCatching { flush() }
                release()
            }
            track = null
            configuredSampleRate = 0
            configuredChannels = 0
        }
    }

    /** Rebuilds the track when the stream format changes, otherwise reuses it. */
    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val existing = track
        if (existing != null &&
            configuredSampleRate == sampleRate &&
            configuredChannels == channels
        ) {
            return existing
        }

        existing?.run {
            runCatching { pause() }
            release()
        }
        resetBufferedPosition()

        val channelMask = if (channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }

        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            android.util.Log.e(TAG, "unsupported output format: $sampleRate Hz, $channels ch")
            track = null
            return null
        }

        // Four times the reported minimum, with a floor of at least 500 ms of audio.
        // The minimum is the point at which the track underruns if anything at all is late,
        // and decoding competes with the UI and the network on a phone. Sizing for at least
        // 500 ms ensures that UI garbage collection (GC) or Compose frame animation bursts
        // will never cause audible dropouts or buffer starvation.
        val bytesPerMs = sampleRate * channels * 2 / 1000
        val minBuffer500ms = bytesPerMs * 500
        val bufferSize = maxOf(minBuffer * BUFFER_MULTIPLIER, minBuffer500ms)

        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (created.state != AudioTrack.STATE_INITIALIZED) {
            android.util.Log.e(TAG, "AudioTrack failed to initialise")
            created.release()
            track = null
            return null
        }

        android.util.Log.i(
            TAG,
            "AudioTrack ready: $sampleRate Hz, $channels ch, buffer ${bufferSize}B " +
                "(min ${minBuffer}B)",
        )

        // Silent until something fades it up, so the first track of a session
        // arrives the same way every later one does — and if playback has
        // already started, that something is here: `start` may well have run
        // before this track existed.
        runCatching { created.setVolume(0f) }
        currentGain = 0f
        if (!held) created.play()
        if (playing && !held) {
            val generation = fadeGeneration.incrementAndGet()
            fadeExecutor.execute { ramp(created, 1f, FADE_IN_MS, generation) }
        }
        track = created
        configuredSampleRate = sampleRate
        configuredChannels = channels
        return created
    }

    private companion object {
        const val TAG = "SpotAudio"
        const val BUFFER_MULTIPLIER = 4

        /**
         * Fade lengths. Long enough to soften the edge, short enough that
         * pressing pause still feels like it happened when you pressed it —
         * past about a quarter of a second the control starts to feel laggy
         * rather than smooth.
         */
        const val FADE_IN_MS = 260L
        const val FADE_OUT_MS = 25L

        /** Default fade for a track change. */
        const val SKIP_FADE_OUT_MS = 70L
        const val FADE_STEP_MS = 10L
    }
}
