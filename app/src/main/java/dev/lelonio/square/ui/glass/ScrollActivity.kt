package dev.lelonio.square.ui.glass

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity

/**
 * Tracks whether a page is being scrolled right now so glass surfaces can freeze
 * backdrop re-sampling during motion; see [LocalGlassFrozen].
 *
 * Deliberately consumes nothing. Every callback reports what it saw and returns
 * zero, so the list scrolls exactly as it would with nothing attached.
 */
class ScrollActivity : NestedScrollConnection {

    /**
     * Read during draw, so it is a plain field rather than a state.
     *
     * Nothing recomposes when it changes — the surfaces that care call it back
     * on their own frame — which is the point: a scroll would otherwise
     * recompose the whole window twice, once to say it started and once to say
     * it stopped.
     */
    var scrolling: Boolean = false
        private set

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available.y != 0f) scrolling = true
        return Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        scrolling = true
        return Velocity.Zero
    }

    /**
     * A fling ends here, and so does a drag that never became one.
     *
     * The frames right after are the ones worth having sharp again: the page has
     * stopped and the glass is being looked at rather than moved.
     */
    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        scrolling = false
        return Velocity.Zero
    }
}
