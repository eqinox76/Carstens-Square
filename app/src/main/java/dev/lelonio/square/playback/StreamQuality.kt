package dev.lelonio.square.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the song playing is actually heard as, from librespot.
 *
 * librespot reports the bitrate and codec of the song it plays, a stream's or
 * a download's ("OGG 320"). The player shows it where the "switch to video"
 * button sits, as the button that picks the quality.
 */
object StreamQuality {
    private val _shown = MutableStateFlow<String?>(null)
    private val _downloaded = MutableStateFlow(false)

    /** Whether the song on show plays from its download, not a stream. */
    val downloaded: StateFlow<Boolean> = _downloaded.asStateFlow()

    val label: StateFlow<String?> = _shown.asStateFlow()

    /** From librespot: the song playing, in kbit/s; 0 for none yet. */
    fun librespot(kbps: Int, downloaded: Boolean = false, codec: String = "") {
        val format = codec.ifEmpty { "OGG" }
        val text = when {
            // A file of the phone's: its own format and rate, not the nearest
            // of Spotify's.
            downloaded && kbps > 0 -> "$format $kbps"
            downloaded -> format
            kbps > 0 -> "OGG" + kbps(kbps * 1000).orEmpty()
            else -> null
        }
        _shown.value = text
        _downloaded.value = downloaded && text != null
    }

    /** The nearest of Spotify's lossy rates, from an average that wanders. */
    private fun kbps(bitrate: Int?): String? {
        if (bitrate == null || bitrate <= 0) return null
        val nearest = listOf(96, 160, 320).minBy { kotlin.math.abs(it * 1000 - bitrate) }
        return " $nearest"
    }
}
