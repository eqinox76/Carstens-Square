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
    private var configuredEncoding = AudioFormat.ENCODING_PCM_16BIT

    private var writtenFrames = 0L
    private var lastPlaybackHead = 0L
    private var playbackHeadWraps = 0L

    @Volatile
    private var bufferGeneration = 0L

    /** Where the fade currently is, so a new ramp starts from it. */
    @Volatile
    private var currentGain = 1f

    /**
     * How far another app has asked this output to step back (a voice note, a
     * navigation prompt), on top of whatever fade is running: 1 for not at all.
     */
    @Volatile
    private var duckFactor = 1f

    /**
     * Decibels put on what is written as float (Soloist's music, normalised by
     * Soloist to Spotify's target): the listener's normalisation amount, as
     * librespot's pregain is for its own. A limiter keeps the loudest moments
     * from clipping, as librespot's does. 0 leaves the samples untouched.
     */
    @Volatile
    private var floatGain = 1f
    private var limiterGain = 1f

    fun setFloatGainDb(db: Float) {
        floatGain = Math.pow(10.0, db / 20.0).toFloat()
    }

    /** [floatGain] on [samples] floats, in place, held under full scale. */
    private fun applyFloatGain(floats: java.nio.FloatBuffer, samples: Int, channels: Int) {
        val gain = floatGain
        if (gain == 1f && limiterGain == 1f) return
        val step = channels.coerceAtLeast(1)
        var reduction = limiterGain
        var i = 0
        while (i + step <= samples) {
            var peak = 0f
            for (c in 0 until step) peak = maxOf(peak, kotlin.math.abs(floats.get(i + c) * gain))
            // At once on a peak, back over a tenth of a second or so.
            val wanted = if (peak > LIMIT) LIMIT / peak else 1f
            reduction = if (wanted < reduction) wanted else reduction + (1f - reduction) * LIMITER_RELEASE
            for (c in 0 until step) floats.put(i + c, floats.get(i + c) * gain * reduction)
            i += step
        }
        limiterGain = if (reduction > 0.9999f) 1f else reduction
    }

    /**
     * Lowers the output under another app's sound, or brings it back; the
     * reverb's room goes down with it. For a player with no engine volume of
     * its own to lower (Soloist), see AudioFocusController.
     */
    fun duck(factor: Float) {
        val wanted = factor.coerceIn(0f, 1f)
        if (wanted == duckFactor) return
        duckFactor = wanted
        val output = synchronized(this) { track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED } } ?: return
        runCatching { output.setVolume(currentGain * wanted) }
    }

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
     * Takes the reverb off the output mix until playback resumes.
     *
     * Not merely muted: the effect is disabled, because an enabled reverb on the
     * mix processes whatever the phone plays next. Muting the send alone left
     * the tail of the last few seconds ringing on after the pause, and every
     * system sound afterwards arriving through it.
     */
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
        fadeOutThen(SKIP_FADE_OUT_MS, action)
    }

    fun fadeOutThen(durationMs: Long, action: () -> Unit) {
        val output = synchronized(this) {
            track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        }
        if (output == null) {
            action()
            return
        }
        val generation = fadeGeneration.incrementAndGet()
        fadeExecutor.execute {
            ramp(output, 0f, durationMs, generation)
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

    /** Brings the level back up after a load. */
    fun fadeIn() {
        val output = synchronized(this) {
            track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        } ?: return
        val generation = fadeGeneration.incrementAndGet()
        fadeExecutor.execute {
            // Whatever arrived while the gate was closing is still old audio.
            synchronized(this) {
                if (generation != fadeGeneration.get() || output !== track) return@execute
                flushBuffered(output, resume = !held)
                discarding = false
            }
            ramp(output, 1f, FADE_IN_MS, generation)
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

    fun isDiscarding(): Boolean = discarding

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

    /**
     * Media milliseconds currently queued in [AudioTrack] ahead of the speaker.
     *
     * In light-effects mode, [AudioTrack] itself applies [speed], so the queued
     * source frames already represent media time. In Bungee mode, queued frames
     * are stretched real-time output frames, so scaling by [speed] converts them
     * back to media milliseconds.
     */
    fun bufferedMediaLatencyMs(): Long = bufferedLatencyMs()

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
            if (runCatching { output.setVolume(gain * duckFactor) }.isFailure) return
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
    /** Microseconds of music taken in, ever (16-bit and float alike): see [takenMs]. */
    private val takenUs = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * How much of the song has been handed to this output, in milliseconds:
     * a clock that runs at the tempo the music is really played at.
     */
    fun takenMs(): Double = takenUs.get() / 1000.0

    fun write(data: ByteBuffer, sizeInBytes: Int, sampleRate: Int, channels: Int) {
        // Returning rather than blocking: the sink is being told this audio is
        // unwanted, and holding the decoder here would only delay the load that
        // closed the gate in the first place.
        if (discarding) return
        if (!floatIn) {
            takenUs.addAndGet(sizeInBytes * 1_000_000L / (sampleRate.toLong() * channels * 2).coerceAtLeast(1))
            AudioLevel.ofShorts(data.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer(), sizeInBytes / 2)
        }
        // 16-bit through the effects: not what a DAC opened bit-perfect is for.
        HiFi.release()

        val (output, generation) = synchronized(this) {
            val output = ensureTrack(sampleRate, channels) ?: return
            output to bufferGeneration
        }
        if (voice) leaveVoice()

        equalizer.apply(data, sizeInBytes, channels, sampleRate)
        writeAll(output, data, sizeInBytes, generation)
    }

    /** True when the equalizer is inactive so lossless float audio passes untouched. */
    private fun effectsNeutral(): Boolean = !equalizer.isActive

    /**
     * Interleaved little-endian 32-bit float, as Soloist decodes lossless
     * FLAC (up to 24-bit).
     *
     * With every effect neutral it goes out as it is: a float track, or, with
     * a USB DAC that takes it, the format the DAC is opened in bit-perfect
     * ([HiFi]), so Android neither mixes nor resamples it. With any effect on,
     * the sound is reworked anyway and goes through the same 16-bit chain as
     * everything else.
     */
    /** Set while [writeFloat] hands its samples on to [write], so they are counted once. */
    @Volatile
    private var floatIn = false

    fun writeFloat(data: ByteBuffer, sizeInBytes: Int, sampleRate: Int, channels: Int) {
        if (discarding) return
        takenUs.addAndGet(sizeInBytes * 1_000_000L / (sampleRate.toLong() * channels * 4).coerceAtLeast(1))
        val samples = sizeInBytes / 4
        // A view of its own: the caller's buffer keeps the byte order it had.
        val floats = data.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        applyFloatGain(floats, samples, channels)
        AudioLevel.ofFloats(floats, samples)

        val neutral = effectsNeutral()
        if (neutral != wasNeutral) {
            wasNeutral = neutral
            android.util.Log.i(
                TAG,
                if (neutral) "lossless path: as decoded" else "lossless path off: equaliser ${equalizer.isActive}",
            )
        }
        if (!neutral) {
            HiFi.release()
            val out = scratch(samples * 2)
            for (i in 0 until samples) {
                out.putShort((floats.get(i) * 32767f).coerceIn(-32768f, 32767f).toInt().toShort())
            }
            out.flip()
            floatIn = true
            try {
                write(out, samples * 2, sampleRate, channels)
            } finally {
                floatIn = false
            }
            return
        }

        val encoding = HiFi.encodingFor(sampleRate, channels)
        val (output, generation) = synchronized(this) {
            val output = ensureTrack(sampleRate, channels, encoding) ?: return
            output to bufferGeneration
        }
        if (voice) leaveVoice()
        when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> writeAll(output, data, sizeInBytes, generation)
            AudioFormat.ENCODING_PCM_32BIT -> {
                val out = scratch(samples * 4)
                for (i in 0 until samples) {
                    out.putInt((floats.get(i).toDouble() * 2147483647.0).coerceIn(-2147483648.0, 2147483647.0).toInt())
                }
                out.flip()
                writeAll(output, out, samples * 4, generation)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val out = scratch(samples * 3)
                for (i in 0 until samples) {
                    val v = (floats.get(i) * 8388607f).coerceIn(-8388608f, 8388607f).toInt()
                    out.put(v.toByte()).put((v shr 8).toByte()).put((v shr 16).toByte())
                }
                out.flip()
                writeAll(output, out, samples * 3, generation)
            }
            else -> {
                val out = scratch(samples * 2)
                for (i in 0 until samples) {
                    out.putShort((floats.get(i) * 32767f).coerceIn(-32768f, 32767f).toInt().toShort())
                }
                out.flip()
                writeAll(output, out, samples * 2, generation)
            }
        }
    }

    private var wasNeutral: Boolean? = null

    private var scratchBuffer: ByteBuffer? = null

    private fun scratch(bytes: Int): ByteBuffer {
        val current = scratchBuffer
        val buffer = if (current != null && current.capacity() >= bytes) current else {
            ByteBuffer.allocateDirect(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).also { scratchBuffer = it }
        }
        buffer.clear()
        return buffer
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
        if (!voice) enterVoice(output)
        dev.lelonio.square.backend.spotify.SpotifyDj.hear(data, sizeInBytes)
        // The one thing the voice does go through: the curve is about the
        // headphones, not the music, and a voice on them needs it as much.
        equalizer.apply(data, sizeInBytes, channels, sampleRate)
        writeAll(output, data, sizeInBytes, generation)
    }

    /** Whether the packets being written are the DJ's voice; see [writeVoice]. */
    @Volatile
    private var voice = false

    private fun enterVoice(output: AudioTrack) {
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
            configuredChannels * bytesPerSample(configuredEncoding)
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

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        else -> 2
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
    private fun ensureTrack(
        sampleRate: Int,
        channels: Int,
        encoding: Int = AudioFormat.ENCODING_PCM_16BIT,
    ): AudioTrack? {
        val existing = track
        if (existing != null &&
            configuredSampleRate == sampleRate &&
            configuredChannels == channels &&
            configuredEncoding == encoding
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
            encoding,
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
        val bytesPerMs = sampleRate * channels * bytesPerSample(encoding) / 1000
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
                    .setEncoding(encoding)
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
            "AudioTrack ready: $sampleRate Hz, $channels ch, encoding $encoding, buffer ${bufferSize}B " +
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
        configuredEncoding = encoding
        return created
    }

    private companion object {
        /** Where the limiter holds the music: half a decibel under full scale. */
        const val LIMIT = 0.944f

        /** How far back to no reduction each frame: about a tenth of a second at 44.1 kHz. */
        const val LIMITER_RELEASE = 0.0002f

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
