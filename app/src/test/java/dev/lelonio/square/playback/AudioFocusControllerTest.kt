package dev.lelonio.square.playback

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFocusControllerTest {

    private class Harness(
        var grantFocus: Boolean = true,
        var pauseOnLoss: Boolean = true,
        var playing: Boolean = false,
    ) {
        var nowMs = 1_000L
        var requestCount = 0
        var abandonCount = 0
        var registerNoisyCount = 0
        var unregisterNoisyCount = 0
        var pauseCount = 0
        var resumeCount = 0
        var scheduledDelayMs: Long? = null
        var cancelTimeoutCount = 0
        val duckEvents = mutableListOf<Boolean>()

        val state = AudioFocusState(
            requestSystemFocus = {
                requestCount++
                grantFocus
            },
            abandonSystemFocus = { abandonCount++ },
            registerNoisyReceiver = { registerNoisyCount++ },
            unregisterNoisyReceiver = { unregisterNoisyCount++ },
            onPause = { pauseCount++ },
            onResume = { resumeCount++ },
            onDuck = { duckEvents += it },
            pauseOnLoss = { pauseOnLoss },
            isPlaying = { playing },
            nowMs = { nowMs },
            scheduleNoisyTimeout = { delayMs -> scheduledDelayMs = delayMs },
            cancelNoisyTimeout = {
                scheduledDelayMs = null
                cancelTimeoutCount++
            },
        )
    }

    @Test fun transientFocusLossWhilePlayingPausesAndResumesOnGain() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1, h.pauseCount)
        assertEquals(0, h.abandonCount)

        // Engine asynchronously confirms pause.
        h.playing = false
        h.state.onPlaybackPaused()
        assertEquals(0, h.abandonCount)

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, h.resumeCount)
        assertEquals(listOf(false), h.duckEvents)
    }

    @Test fun transientFocusLossWhileAlreadyPausedAbandonsFocusAndDoesNotResume() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())
        h.playing = false

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(0, h.pauseCount)
        assertEquals(1, h.abandonCount)
        assertEquals(1, h.unregisterNoisyCount)

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, h.resumeCount)
    }

    @Test fun noisyDisconnectAbandonsFocusAfterTimeout() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.state.onBecomingNoisy()
        assertEquals(1, h.pauseCount)
        assertEquals(AudioFocusController.HEADPHONES_BACK_MS, h.scheduledDelayMs)

        h.playing = false
        h.state.onPlaybackPaused()
        assertEquals(0, h.abandonCount)

        h.nowMs += AudioFocusController.HEADPHONES_BACK_MS + 1
        h.state.onNoisyTimeout()
        assertEquals(1, h.abandonCount)
        assertEquals(1, h.unregisterNoisyCount)

        // Subsequent transient focus loss/gain cannot resume playback.
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, h.resumeCount)
    }

    @Test fun transientFocusLossWithinNoisyWindowAfterAsyncPauseAbandonsFocus() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.state.onBecomingNoisy()
        h.playing = false
        h.state.onPlaybackPaused()

        h.nowMs += 5_000L
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1, h.pauseCount)
        assertEquals(1, h.abandonCount)
        assertNull(h.scheduledDelayMs)

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        h.state.onHeadphonesAdded()
        assertEquals(0, h.resumeCount)
    }

    @Test fun transientFocusLossWithinNoisyWindowBeforeAsyncPauseAbandonsFocus() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.state.onBecomingNoisy()
        // Engine has not yet reported paused, so playing is still true.
        h.nowMs += 2_000L
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1, h.pauseCount)
        assertEquals(1, h.abandonCount)
        assertNull(h.scheduledDelayMs)

        h.playing = false
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        h.state.onHeadphonesAdded()
        assertEquals(0, h.resumeCount)
    }

    @Test fun headphonesAddedWithinWindowCancelsTimeoutAndResumes() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.state.onBecomingNoisy()
        h.playing = false
        h.state.onPlaybackPaused()
        assertEquals(AudioFocusController.HEADPHONES_BACK_MS, h.scheduledDelayMs)

        h.nowMs += 5_000L
        h.state.onHeadphonesAdded()
        assertNull(h.scheduledDelayMs)
        assertEquals(1, h.resumeCount)
        assertEquals(0, h.abandonCount)
    }

    @Test fun externalPauseAbandonsFocusImmediately() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.playing = false
        h.state.onPlaybackPaused()
        assertEquals(1, h.abandonCount)
        assertEquals(1, h.unregisterNoisyCount)
    }

    @Test fun repeatedTransientFocusLossStaysArmedAndResumesOnGain() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1, h.pauseCount)
        h.playing = false
        h.state.onPlaybackPaused()

        // Second transient loss during the same call must not cancel auto-resume.
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1, h.pauseCount)
        assertEquals(0, h.abandonCount)

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, h.resumeCount)
    }

    @Test fun becomingNoisyDuringTransientLossBeforeAsyncPauseAbandonsFocus() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1, h.pauseCount)
        // Engine has not yet reported paused.
        h.state.onBecomingNoisy()
        assertEquals(1, h.pauseCount)
        assertEquals(1, h.abandonCount)
        assertNull(h.scheduledDelayMs)

        h.playing = false
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        h.state.onHeadphonesAdded()
        assertEquals(0, h.resumeCount)
    }

    @Test fun becomingNoisyDuringTransientLossAfterAsyncPauseAbandonsFocus() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        h.playing = false
        h.state.onPlaybackPaused()

        h.state.onBecomingNoisy()
        assertEquals(1, h.pauseCount)
        assertEquals(1, h.abandonCount)
        assertNull(h.scheduledDelayMs)

        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        h.state.onHeadphonesAdded()
        assertEquals(0, h.resumeCount)
    }

    @Test fun permanentFocusLossRespectsPauseOnLossAndAlwaysAbandonsFocus() {
        val hPause = Harness(pauseOnLoss = true, playing = true)
        assertTrue(hPause.state.requestFocus())
        hPause.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1, hPause.pauseCount)
        assertEquals(1, hPause.abandonCount)

        val hAlreadyPaused = Harness(pauseOnLoss = true, playing = true)
        assertTrue(hAlreadyPaused.state.requestFocus())
        hAlreadyPaused.playing = false
        hAlreadyPaused.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(0, hAlreadyPaused.pauseCount)
        assertEquals(1, hAlreadyPaused.abandonCount)

        val hKeepPlaying = Harness(pauseOnLoss = false, playing = true)
        assertTrue(hKeepPlaying.state.requestFocus())
        hKeepPlaying.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(0, hKeepPlaying.pauseCount)
        assertEquals(1, hKeepPlaying.abandonCount)
    }

    @Test fun requestFocusReRequestsWhenPausedByTransientLossAndCancelsNoisyWait() {
        val h = Harness(playing = true)
        assertTrue(h.state.requestFocus())
        assertEquals(1, h.requestCount)

        // While paused by transient loss, requestFocus re-requests system focus.
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(h.state.requestFocus())
        assertEquals(2, h.requestCount)
        // Pending auto-resume was cleared when user took focus back.
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, h.resumeCount)

        // If focus request is refused while paused by transient loss, return false.
        h.state.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        h.grantFocus = false
        assertFalse(h.state.requestFocus())
        assertEquals(3, h.requestCount)

        // Re-grant and enter noisy window; requestFocus keeps focus and cancels timeout.
        h.grantFocus = true
        assertTrue(h.state.requestFocus())
        assertEquals(4, h.requestCount)
        h.state.onBecomingNoisy()
        assertEquals(AudioFocusController.HEADPHONES_BACK_MS, h.scheduledDelayMs)

        assertTrue(h.state.requestFocus())
        assertEquals(4, h.requestCount)
        assertNull(h.scheduledDelayMs)
    }
}
