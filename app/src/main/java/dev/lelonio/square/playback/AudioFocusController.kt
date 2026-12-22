package dev.lelonio.square.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.core.content.ContextCompat

/**
 * Audio focus and the "becoming noisy" broadcast.
 *
 * ExoPlayer does this for you; [SimpleBasePlayer][androidx.media3.common.SimpleBasePlayer]
 * does not, so a custom engine has to handle it or it will talk over phone calls
 * and keep playing out loud after the headphones are unplugged.
 *
 * Everything here runs on the main thread, which is where the player lives.
 */
class AudioFocusController(
    context: Context,
    private val onPause: () -> Unit,
    private val onResume: () -> Unit,
    private val onDuck: (ducked: Boolean) -> Unit,
    /** Whether to stop for another app taking the sound for good; see PreferencesStore. */
    private val pauseOnLoss: () -> Boolean = { true },
    private val isPlaying: () -> Boolean = { true },
) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var noisyReceiverRegistered = false

    private val request: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        // Told rather than ducked. The app still ducks rather than pauses for
        // a notification (onDuck, not onPause, on CAN_DUCK), but does it
        // itself: the reverb is an auxiliary effect on the output mix, which
        // the system's own ducking does not reach, so a song ducked by the
        // system came back as mostly room. Ducking here lowers both.
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change -> state.onFocusChange(change) }
        .build()

    private val noisyTimeout = Runnable { state.onNoisyTimeout() }

    private val state: AudioFocusState = AudioFocusState(
        requestSystemFocus = {
            audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        },
        abandonSystemFocus = { audioManager.abandonAudioFocusRequest(request) },
        registerNoisyReceiver = ::registerNoisyReceiver,
        unregisterNoisyReceiver = ::unregisterNoisyReceiver,
        onPause = onPause,
        onResume = onResume,
        onDuck = onDuck,
        pauseOnLoss = pauseOnLoss,
        isPlaying = isPlaying,
        nowMs = android.os.SystemClock::elapsedRealtime,
        scheduleNoisyTimeout = { delayMs ->
            mainHandler.removeCallbacks(noisyTimeout)
            mainHandler.postDelayed(noisyTimeout, delayMs)
        },
        cancelNoisyTimeout = { mainHandler.removeCallbacks(noisyTimeout) },
        log = { android.util.Log.i("SquareFocus", it) },
    )

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            state.onBecomingNoisy()
        }
    }

    /**
     * Headphones that come back a moment after they went play on. Bluetooth
     * earphones drop off for a few seconds now and then, more with the screen
     * off and the phone in a pocket, and the music stayed paused on their
     * return, as if the listener had taken them off.
     */
    private val headphonesBack = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) {
            if (added.none { it.isSink && it.type in HEADPHONES }) return
            state.onHeadphonesAdded()
        }
    }

    init {
        audioManager.registerAudioDeviceCallback(headphonesBack, mainHandler)
    }

    /**
     * Ask for focus before starting playback.
     *
     * @return false when the system refuses, in which case playback must not
     *   start — something else owns the output.
     */
    fun requestFocus(): Boolean = state.requestFocus()

    /** Release focus when playback stops or the user pauses. */
    fun abandonFocus() = state.abandonFocus()

    /** Release focus when playback pauses or stops outside a local pause/stop command. */
    fun onPlaybackPaused() = state.onPlaybackPaused()

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        ContextCompat.registerReceiver(
            appContext,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        noisyReceiverRegistered = true
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(noisyReceiver) }
        noisyReceiverRegistered = false
    }

    /** Call from the service's onDestroy. */
    fun release() {
        abandonFocus()
        audioManager.unregisterAudioDeviceCallback(headphonesBack)
    }

    internal companion object {
        /** How soon headphones must come back for the music to play on; see [headphonesBack]. */
        internal const val HEADPHONES_BACK_MS = 20_000L

        private val HEADPHONES = setOf(
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
        )
    }
}

internal class AudioFocusState(
    private val requestSystemFocus: () -> Boolean,
    private val abandonSystemFocus: () -> Unit,
    private val registerNoisyReceiver: () -> Unit,
    private val unregisterNoisyReceiver: () -> Unit,
    private val onPause: () -> Unit,
    private val onResume: () -> Unit,
    private val onDuck: (ducked: Boolean) -> Unit,
    private val pauseOnLoss: () -> Boolean = { true },
    private val isPlaying: () -> Boolean = { true },
    private val nowMs: () -> Long,
    private val scheduleNoisyTimeout: (delayMs: Long) -> Unit,
    private val cancelNoisyTimeout: () -> Unit,
    private val log: (String) -> Unit = {},
) {
    /** True when we paused ourselves and should resume once focus returns. */
    private var pausedByFocusLoss = false
    private var holdsFocus = false

    /** When the headphones last went, for [onHeadphonesAdded]; null when not waiting. */
    private var noisyAt: Long? = null

    private fun clearNoisyWait() {
        noisyAt = null
        cancelNoisyTimeout()
    }

    fun requestFocus(): Boolean {
        if (holdsFocus && !pausedByFocusLoss) {
            clearNoisyWait()
            return true
        }

        val granted = requestSystemFocus()
        if (granted) {
            holdsFocus = true
            pausedByFocusLoss = false
            clearNoisyWait()
            registerNoisyReceiver()
        }
        return granted
    }

    fun abandonFocus() {
        if (!holdsFocus) return
        abandonSystemFocus()
        holdsFocus = false
        pausedByFocusLoss = false
        clearNoisyWait()
        unregisterNoisyReceiver()
    }

    fun onPlaybackPaused() {
        if (!holdsFocus || pausedByFocusLoss || noisyAt != null) return
        abandonFocus()
    }

    fun onBecomingNoisy() {
        val alreadyPausedByFocus = pausedByFocusLoss
        // A deliberate disconnect: do not resume when focus comes back.
        pausedByFocusLoss = false
        if (alreadyPausedByFocus || !isPlaying()) {
            log("headphones gone while paused: abandoning focus")
            abandonFocus()
            return
        }
        log("headphones gone: paused")
        noisyAt = nowMs()
        scheduleNoisyTimeout(AudioFocusController.HEADPHONES_BACK_MS)
        onPause()
    }

    fun onNoisyTimeout() {
        if (noisyAt == null) return
        noisyAt = null
        if (!isPlaying() && !pausedByFocusLoss) {
            log("headphones stayed gone: abandoning focus")
            abandonFocus()
        }
    }

    fun onHeadphonesAdded() {
        val at = noisyAt ?: return
        if (!holdsFocus) return
        if (nowMs() - at > AudioFocusController.HEADPHONES_BACK_MS) {
            clearNoisyWait()
            if (!isPlaying() && !pausedByFocusLoss) abandonFocus()
            return
        }
        clearNoisyWait()
        log("headphones back: playing on")
        onResume()
    }

    fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                onDuck(false)
                if (pausedByFocusLoss) {
                    pausedByFocusLoss = false
                    onResume()
                }
            }

            // Someone took the output for good — a different player started.
            // Give up focus entirely rather than waiting for a return.
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Unless the listener has said not to. The focus is gone either
                // way, so it is let go of; the next play asks for it again.
                if (pauseOnLoss()) {
                    if (isPlaying()) onPause()
                } else {
                    log("focus lost for good, playing on as asked")
                }
                pausedByFocusLoss = false
                abandonFocus()
            }

            // A call, or another app that will hand focus back.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (isPlaying() && noisyAt == null) {
                    log("focus lost for a while: paused")
                    pausedByFocusLoss = true
                    onPause()
                } else if (!pausedByFocusLoss) {
                    log("focus lost while already paused: abandoning focus")
                    abandonFocus()
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> onDuck(true)
        }
    }
}
