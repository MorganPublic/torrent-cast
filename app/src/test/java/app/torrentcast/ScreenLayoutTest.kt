package app.torrentcast

import androidx.compose.ui.unit.dp
import app.torrentcast.ui.RemoteShape
import app.torrentcast.ui.ScreenLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which layout a window of a given size gets: phones and tablets held either way, and windows between them. */
class ScreenLayoutTest {
    private fun layout(width: Int, height: Int) = ScreenLayout.of(width.dp, height.dp)

    @Test
    fun aPhoneHeldUprightHasOnePaneAndTheDestinationsAtTheBottom() {
        for ((width, height) in listOf(320 to 569, 360 to 640, 393 to 851, 412 to 915, 480 to 960)) {
            assertEquals("$width x $height", ScreenLayout(twoPanes = false, rail = false), layout(width, height))
        }
    }

    @Test
    fun aPhoneHeldSidewaysHasOnePaneAndTheDestinationsAtTheSide() {
        // Also one that is wide enough for two panes: they would each show a strip.
        for ((width, height) in listOf(569 to 320, 640 to 360, 851 to 393, 915 to 412, 960 to 479)) {
            assertEquals("$width x $height", ScreenLayout(twoPanes = false, rail = true), layout(width, height))
        }
    }

    @Test
    fun aTabletHeldUprightHasOnePaneAndTheDestinationsAtTheSide() {
        for ((width, height) in listOf(600 to 960, 673 to 841, 800 to 1280, 839 to 1200)) {
            assertEquals("$width x $height", ScreenLayout(twoPanes = false, rail = true), layout(width, height))
        }
    }

    @Test
    fun aWideAndHighWindowHasBothPanes() {
        for ((width, height) in listOf(840 to 480, 960 to 600, 1280 to 800, 1920 to 1080, 2560 to 1600)) {
            assertEquals("$width x $height", ScreenLayout(twoPanes = true, rail = true), layout(width, height))
        }
    }

    @Test
    fun aSmallWindowOfASharedScreenKeepsTheDestinationsAtTheBottom() {
        // Half of a phone's screen: low, and no wider than a phone. A rail would leave the pane 80 dp less.
        assertEquals(ScreenLayout(twoPanes = false, rail = false), layout(360, 300))
        assertEquals(ScreenLayout(twoPanes = false, rail = false), layout(479, 479))
        // Half of a tablet's, either way.
        assertEquals(ScreenLayout(twoPanes = false, rail = true), layout(640, 800))
        assertEquals(ScreenLayout(twoPanes = false, rail = true), layout(1280, 380))
    }

    @Test
    fun twoPanesShareTheWidthAndLeaveWhatNeitherCanUse() {
        // The narrowest window with two panes: 840 dp less the rail's 80.
        val (remote, tv) = ScreenLayout.paneWidths(760.dp)
        assertEquals(340.dp, remote)
        assertEquals(420.dp, tv)
        // A tablet of 1280 dp: all of it is used.
        val (remoteOnTablet, tvOnTablet) = ScreenLayout.paneWidths(1200.dp)
        assertEquals(480.dp, remoteOnTablet)
        assertEquals(720.dp, tvOnTablet)
        // A window wider than both can use.
        val (remoteOnDesk, tvOnDesk) = ScreenLayout.paneWidths(1840.dp)
        assertEquals(480.dp, remoteOnDesk)
        assertEquals(760.dp, tvOnDesk)
        for (width in 760..2600 step 20) {
            val (r, t) = ScreenLayout.paneWidths(width.dp)
            assertTrue("$width", r + t <= width.dp && r >= 340.dp && t >= 420.dp)
        }
    }

    @Test
    fun theRemoteIsOneBlockWhereTheWindowIsHigh() {
        for (width in listOf(200, 252, 292, 344, 464, 652)) {
            assertEquals("$width", RemoteShape.TALL, RemoteShape.of(width.dp, 640.dp))
            assertEquals("$width", RemoteShape.TALL, RemoteShape.of(width.dp, 480.dp))
        }
    }

    @Test
    fun theRemoteLiesAcrossALowWindow() {
        // A phone of 800 x 360 held sideways: the pane is 720 wide, the box 652 inside.
        assertEquals(RemoteShape.ACROSS, RemoteShape.of(652.dp, 360.dp))
        // One of 640 x 360: the box is 492 inside, too little for keys at both sides of the arrows.
        assertEquals(RemoteShape.BESIDE, RemoteShape.of(492.dp, 360.dp))
        // Half of a phone's screen: low, and narrow too.
        assertEquals(RemoteShape.TALL, RemoteShape.of(292.dp, 300.dp))
    }

    @Test
    fun theRingOfArrowsFitsTheBoxAndALowWindow() {
        assertEquals(228.dp, RemoteShape.ring(292.dp, 640.dp))
        assertEquals(200.dp, RemoteShape.ring(200.dp, 640.dp))   // no wider than the box
        assertEquals(228.dp, RemoteShape.ring(652.dp, 360.dp))
        assertEquals(188.dp, RemoteShape.ring(652.dp, 320.dp))   // on the screen with the box's heading
        assertEquals(160.dp, RemoteShape.ring(652.dp, 240.dp))   // and no smaller than this
        // Whatever the window, the keys beside the ring have room for three in a row.
        for (width in 150..700 step 10) for (height in 200..470 step 30) {
            val ring = RemoteShape.ring(width.dp, height.dp)
            val shape = RemoteShape.of(width.dp, height.dp)
            assertTrue("$width x $height", ring <= width.dp || width < 120)
            if (shape == RemoteShape.BESIDE) assertTrue("$width x $height", width.dp - ring - 32.dp >= 140.dp)
            if (shape == RemoteShape.ACROSS) assertTrue("$width x $height", (width.dp - ring - 32.dp) / 2 >= 156.dp)
            assertFalse("$width x $height", shape == RemoteShape.TALL && width.dp >= ring + 172.dp)
        }
    }
}
