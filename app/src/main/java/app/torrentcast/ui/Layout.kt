package app.torrentcast.ui

import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min

/**
 * How the screen is laid out in a window of a given size: a phone held either way, a small or a large tablet,
 * half of a screen shared with another app, a Chromebook's window. The sizes are the window's, in dp, so a
 * device set to show more (or less) on its display gets the layout its window has room for, and so does a
 * window that is made smaller.
 */
data class ScreenLayout(
    /** Casting and the remote side by side, each moved up and down by itself. */
    val twoPanes: Boolean,
    /** The destinations in a rail at the side; along the bottom otherwise. */
    val rail: Boolean,
) {
    companion object {
        /** From this width on, both panes are on the screen. */
        val TWO_PANES = 840.dp

        /** From this width on, the destinations are at the side. */
        val RAIL = 600.dp

        /** Under this height a window is low: a phone held sideways, a strip of a shared screen. */
        val LOW = 480.dp

        /** A pane that has the screen to itself is no wider than this, and stands in the middle. */
        val PANE = 720.dp

        fun of(width: Dp, height: Dp): ScreenLayout {
            val low = height < LOW
            return ScreenLayout(
                // A low window shows one pane: two would each show a strip of what they hold.
                twoPanes = width >= TWO_PANES && !low,
                // A low window has its height to lose and, held sideways, width to spare: the destinations go
                // to the side there too, unless that would leave a pane narrower than a phone's.
                rail = width >= RAIL || (low && width >= LOW),
            )
        }

        /**
         * The widths of the two panes side by side in [width]: the remote's and the TV's. Past what either can
         * use, the rest is left at the sides.
         */
        fun paneWidths(width: Dp): Pair<Dp, Dp> {
            val remote = (width * 0.444f).coerceIn(340.dp, 480.dp)
            return remote to min(width - remote, 760.dp)
        }
    }
}

/** How the remote's keys are set out. */
enum class RemoteShape {
    /** One block of a remote's width: the arrows with rows of keys above and below. */
    TALL,

    /** For a low window: the arrows beside all the rows of keys. */
    BESIDE,

    /** For a low and wide window: the arrows in the middle, two rows of keys at either side. */
    ACROSS;

    companion object {
        /** The arrows' ring at its full size. */
        val RING = 228.dp

        /** The least three keys in a row take. */
        private val KEYS = 156.dp
        private val GAP = 16.dp

        /** For a box [width] wide inside, in a window [windowHeight] high. */
        fun of(width: Dp, windowHeight: Dp): RemoteShape {
            if (windowHeight >= ScreenLayout.LOW) return TALL
            val ring = ring(width, windowHeight)
            return when {
                width >= ring + (KEYS + GAP) * 2 -> ACROSS
                width >= ring + KEYS + GAP -> BESIDE
                else -> TALL
            }
        }

        /**
         * How large the arrows' ring is: its full size where there is room; in a low window what leaves it
         * on the screen with the box's heading (the box is the first thing in the pane there, see
         * MainScreen); and never wider than the box.
         */
        fun ring(width: Dp, windowHeight: Dp): Dp {
            val fits = if (windowHeight >= ScreenLayout.LOW) RING else (windowHeight - AROUND_RING).coerceIn(160.dp, RING)
            return min(fits, width).coerceIn(120.dp, RING)
        }

        /**
         * What a low window shows above and below the ring: the bars of the system (24 dp each, about), the
         * pane's and the box's own edges (12 and 16, twice) and the box's heading (36).
         */
        private val AROUND_RING = 132.dp
    }
}

/**
 * The room a BoxWithConstraints has across, in dp as the display counts them now. Its own maxWidth is not
 * used: after the display was set to show more or less (its size in pixels the same, its dp other), that
 * still held the width from before the change, and the layout chosen from it was the one for the display
 * as it had been (seen in an emulator: two panes squeezed into 640 dp).
 */
@Composable
fun BoxWithConstraintsScope.roomAcross(): Dp = with(LocalDensity.current) { constraints.maxWidth.toDp() }

/** The same down. */
@Composable
fun BoxWithConstraintsScope.roomDown(): Dp = with(LocalDensity.current) { constraints.maxHeight.toDp() }

/**
 * For a word under an icon (a destination's name, a key's): letters set larger in Android's settings grow up
 * to [most] times in [content] and no further. Such a word has the width its icon's place gives it and is cut
 * short past that, which at twice the size left "Po…" of Power; the icon says what the word does.
 */
@Composable
fun LettersUpTo(most: Float, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    if (density.fontScale <= most) content()
    else CompositionLocalProvider(LocalDensity provides Density(density.density, most), content = content)
}

/** The height of the app's window. */
val LocalWindowHeight = compositionLocalOf { 800.dp }

/** How wide the box ([Section]) is inside, for what is laid out in it. */
val LocalBoxWidth = compositionLocalOf { 600.dp }

/**
 * Whether the box this is in has less room across than [needed], which is what a row takes with letters of
 * the usual size: where they are set larger, it takes more.
 */
@Composable
fun narrowerThan(needed: Dp): Boolean = LocalBoxWidth.current < needed * LocalDensity.current.fontScale.coerceIn(0.85f, 2f)
