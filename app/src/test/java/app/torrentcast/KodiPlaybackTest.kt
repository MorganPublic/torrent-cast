package app.torrentcast

import app.torrentcast.data.Settings
import app.torrentcast.net.Tie
import app.torrentcast.tv.KodiClient
import app.torrentcast.tv.KodiEnd
import app.torrentcast.tv.KodiException
import app.torrentcast.tv.KodiPlayback
import app.torrentcast.tv.KodiStatus
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** One video handed to Kodi and followed to its end, against a stand-in for Kodi ([FakeKodi]). */
class KodiPlaybackTest {
    private val kodi = FakeKodi()
    private val launched = CopyOnWriteArrayList<String>()
    private val heard = CopyOnWriteArrayList<KodiStatus?>()
    private val link = "http://192.168.1.20:40123/t0k3n/Holiday%20Film.mkv"

    // The app's own waits, shortened for the tests.
    private val pace = KodiPlayback.Pace(pingMs = 20, wakeMs = 300, settleMs = 10, fastMs = 20, slowMs = 20, neverMs = 500, lostMs = 300)

    private fun client(of: FakeKodi = kodi, user: String = "", password: String = "") =
        KodiClient("127.0.0.1", of.port, user, password, prepare = { Tie.TIED })

    private fun playback(
        startAt: Double = 0.0,
        client: KodiClient = client(),
        pace: KodiPlayback.Pace = this.pace,
        launch: suspend (String) -> Boolean = { launched += it; true },
    ) = KodiPlayback(client, link, "t0k3n", startAt, launch, { heard += it }, pace)

    /** Runs it to its end, with [steps] played out on the side: what Kodi and the person at the TV do meanwhile. */
    private fun during(playback: KodiPlayback, steps: suspend () -> Unit): KodiEnd = runBlocking {
        val end = async(Dispatchers.Default) { playback.run() }
        steps()
        withTimeout(15_000) { end.await() }
    }

    private suspend fun until(what: String, done: () -> Boolean) {
        withTimeoutOrNull(8_000) { while (!done()) delay(5) } ?: fail("never came: $what")
    }

    @After
    fun stop() = kodi.close()

    @Test
    fun aVideoIsOpenedInKodiAndFollowedToItsEnd() {
        val playback = playback()
        val end = during(playback) {
            until("the link in Kodi") { kodi.playing != null }
            assertEquals(link, kodi.playing!!.file)
            until("a first look at it") { heard.any { it != null } }
            assertEquals("opening is not playing", 0L, playback.playingAt)
            kodi.playing!!.seconds = 3.0
            kodi.playing!!.speed = 1
            until("it seen playing") { playback.playingAt != 0L }
            assertFalse(playback.nearEnd())
            kodi.playing!!.seconds = 596.0
            until("its place near the end") { playback.last?.position == 596.0 }
            kodi.playing = null
        }
        assertEquals(KodiEnd.PLAYED, end)
        assertEquals("Kodi is brought to the front once", listOf(KodiPlayback.KODI_LINK), launched)
        assertNull("the end is told", heard.last())
        assertEquals(600.0, playback.last!!.duration, 0.001)
        assertFalse("from the start there is nothing to skip to", "Player.Seek" in kodi.methods())
        assertEquals(1, kodi.methods().count { it == "Player.Open" })
    }

    @Test
    fun aVideoGoesOnFromWhereItWasLeftAndAStopOnTheTvIsHeard() {
        val playback = playback(startAt = 120.0)
        assertFalse("it is not where it was left yet", playback.resumed)
        val end = during(playback) {
            until("the link in Kodi") { kodi.playing != null }
            kodi.playing!!.seconds = 1.0
            kodi.playing!!.speed = 1
            until("the skip to where it was left") { kodi.playing?.seconds == 120.0 }
            until("its new place") { playback.last?.position == 120.0 }
            kodi.playing = null
        }
        assertEquals(KodiEnd.STOPPED, end)
        assertEquals("it is sent there once", 1, kodi.methods().count { it == "Player.Seek" })
        assertTrue(playback.resumed)
        assertEquals(120.0, playback.last!!.position, 0.001)
    }

    @Test
    fun aSkipThatKodiDidNotTakeIsSentAgain() {
        kodi.refusedSkips = 2
        val playback = playback(startAt = 120.0)
        val end = during(playback) {
            until("the link in Kodi") { kodi.playing != null }
            kodi.playing!!.seconds = 1.0
            kodi.playing!!.speed = 1
            until("the skip that it takes") { kodi.playing?.seconds == 120.0 }
            until("its new place") { playback.last?.position == 120.0 }
            kodi.playing = null
        }
        assertEquals(KodiEnd.STOPPED, end)
        assertEquals("two that were not taken, and the one that was", 3, kodi.methods().count { it == "Player.Seek" })
        assertTrue(playback.resumed)
    }

    @Test
    fun aSkipThatKodiNeverTakesIsGivenUpAndItsFirstSecondsAreNotItsPlace() {
        kodi.refusedSkips = 1000
        val playback = playback(startAt = 120.0)
        val end = during(playback) {
            until("the link in Kodi") { kodi.playing != null }
            kodi.playing!!.seconds = 1.0
            kodi.playing!!.speed = 1
            until("the tries") { kodi.methods().count { it == "Player.Seek" } == KodiPlayback.MAX_SKIPS }
            delay(300)  // some looks more: none of them tries again
            assertEquals(KodiPlayback.MAX_SKIPS, kodi.methods().count { it == "Player.Seek" })
            assertFalse("it never got to where it was left: what it has played is not its place", playback.resumed)
            // Someone skips ahead at the TV, past where it was to go on from: then it is there.
            kodi.playing!!.seconds = 300.0
            until("its place") { playback.resumed }
            kodi.playing = null
        }
        assertEquals(KodiEnd.STOPPED, end)
        assertEquals(KodiPlayback.MAX_SKIPS, kodi.methods().count { it == "Player.Seek" })
    }

    @Test
    fun aKodiThatIsNotRunningIsStartedThroughTheRemote() {
        kodi.down = true
        // Time enough for Kodi to start, however slow the PC that runs this is.
        val patient = KodiPlayback.Pace(pingMs = 20, wakeMs = 10_000, settleMs = 10, fastMs = 20, slowMs = 20, neverMs = 5_000, lostMs = 300)
        val end = during(playback(pace = patient)) {
            until("the link that starts Kodi") { launched.isNotEmpty() }
            delay(80)
            kodi.down = false  // it has started
            until("a first look at it") { heard.any { it != null } }
            kodi.playing = null
        }
        assertEquals(KodiEnd.STOPPED, end)
        assertEquals(listOf(KodiPlayback.KODI_LINK), launched)
    }

    @Test
    fun aKodiThatDoesNotKnowItsOwnLinkIsAskedForByName() {
        kodi.down = true
        val playback = playback(launch = { asked ->
            launched += asked
            if (asked == KodiPlayback.KODI_APP) kodi.down = false
            true
        })
        val end = during(playback) {
            until("a first look at it") { heard.any { it != null } }
            kodi.playing = null
        }
        assertEquals(KodiEnd.STOPPED, end)
        assertEquals(listOf(KodiPlayback.KODI_LINK, KodiPlayback.KODI_APP), launched)
    }

    @Test
    fun aKodiThatDoesNotAnswerIsSaidSoWithWhatToDo() {
        kodi.down = true
        try {
            runBlocking { playback().run() }
            fail("it went on without Kodi")
        } catch (error: KodiException) {
            assertFalse(error.refused)
            assertTrue(error.message, error.message!!.contains("Allow remote control via HTTP"))
        }
        assertEquals(listOf(KodiPlayback.KODI_LINK, KodiPlayback.KODI_APP), launched)

        // Without the remote's connection there is no way to start it: said at once.
        try {
            runBlocking { playback(launch = { false }).run() }
            fail("it went on without Kodi")
        } catch (error: KodiException) {
            assertTrue(error.message, error.message!!.contains("remote connection is not up"))
        }
        assertTrue("it was told nothing", kodi.asked.isEmpty())
    }

    @Test
    fun aRefusedPasswordEndsItBeforeAnythingIsOpened() {
        FakeKodi("kodi", "right").use { locked ->
            try {
                runBlocking { playback(client = client(locked, "kodi", "wrong")).run() }
                fail("a wrong password was taken")
            } catch (error: KodiException) {
                assertTrue(error.refused)
            }
            assertTrue(locked.asked.isEmpty())
        }
    }

    @Test
    fun aLinkThatKodiNeverGetsToPlayIsGivenUp() {
        kodi.onOpen = {}  // it takes the link, and no player comes of it
        assertEquals(KodiEnd.NEVER_STARTED, during(playback()) {})
        assertTrue("Player.Open" in kodi.methods())
        assertTrue(heard.isNotEmpty() && heard.all { it == null })
    }

    @Test
    fun anotherVideoTakingItsPlaceInKodiIsAStop() {
        val playback = playback()
        val end = during(playback) {
            until("a first look at it") { heard.any { it != null } }
            kodi.playing = FakeKodi.Playing("http://192.168.1.9:8200/other/Home%20Video.mp4", 88.0, 90.0, 1)
        }
        assertEquals(KodiEnd.STOPPED, end)
        assertEquals("the other video's place is not taken for this one's", 0.0, playback.last!!.position, 0.001)
    }

    @Test
    fun aVideoElsewhereIsKnownByItsLinkAndWhatWasOnBeforeIsNotTakenForIt() {
        val film = "https://videos.example.com/films/Holiday%20Film.mkv?key=abc#t=10"
        val mark = KodiPlayback.markOf(film)
        assertEquals("films/Holiday Film.mkv?key=abc", mark)
        assertTrue(KodiPlayback.named(mark, film))
        assertTrue("Kodi may write the link its own way", KodiPlayback.named(mark, "https://videos.example.com:443/films/Holiday Film.mkv?key=abc"))
        assertFalse(KodiPlayback.named(mark, "https://videos.example.com/films/Other%20Film.mkv?key=abc"))
        assertEquals("a link with nothing after its server", "videos.example.com/", KodiPlayback.markOf("http://videos.example.com/"))
        assertFalse("no mark is nobody's video", KodiPlayback.named("", film))
        assertTrue(KodiPlayback.named("film.mkv", "http://192.168.1.9/a/film.mkv"))
        assertFalse("a name that only ends the same", KodiPlayback.named("film.mkv", "http://192.168.1.9/a/other-film.mkv"))

        // Kodi has another video on, takes the link, and never gets to open it.
        kodi.playing = FakeKodi.Playing("http://192.168.1.9:8200/other/Home%20Video.mp4", 88.0, 900.0, 1)
        kodi.onOpen = {}
        val playback = KodiPlayback(client(), film, mark, 0.0, { launched += it; true }, { heard += it }, pace)
        assertFalse(playback.told)
        assertEquals(KodiEnd.NEVER_STARTED, during(playback) {})
        assertTrue("Kodi was told of it", playback.told)
        assertTrue("the video from before is not this one", heard.isNotEmpty() && heard.all { it == null })
        assertNull(playback.last)
    }

    @Test
    fun aKodiThatFallsSilentIsGivenUpAfterAWhile() {
        val end = during(playback()) {
            until("a first look at it") { heard.any { it != null } }
            kodi.down = true
            delay(100)
            assertTrue("a short silence is not the end", heard.last() != null)
        }
        assertEquals(KodiEnd.LOST, end)
    }

    @Test
    fun anAnswerThatMakesNoSenseIsNotTakenForTheEndOfTheVideo() {
        val patient = KodiPlayback.Pace(pingMs = 20, wakeMs = 300, settleMs = 10, fastMs = 20, slowMs = 20, neverMs = 500, lostMs = 20_000)
        val playback = playback(pace = patient)
        val end = during(playback) {
            until("a first look at it") { heard.any { it != null } }
            kodi.stranger = true  // for a moment something else answers there
            delay(150)
            kodi.stranger = false
            kodi.playing!!.seconds = 50.0
            until("its place afterwards") { playback.last?.position == 50.0 }
            kodi.playing = null
        }
        assertEquals(KodiEnd.STOPPED, end)
        assertEquals("only its real end was told as one", 1, heard.count { it == null })
    }

    @Test
    fun theKodiSettingsAreKeptAndABadPortIsNotTaken() {
        val fresh = Settings.fromJson(JSONObject())
        assertEquals("the TV's own player until Kodi is chosen", Player.CAST, fresh.player)
        assertEquals(8080, fresh.kodiPort)
        assertEquals("kodi", fresh.kodiUser)
        assertEquals("", fresh.kodiPassword)

        val set = fresh.copy(player = Player.KODI, kodiPort = 9090, kodiUser = "me", kodiPassword = " p:ä ss ")
        val back = Settings.fromJson(JSONObject(set.toJson().toString()))
        assertEquals(set, back)

        for (bad in listOf(0, 70_000, -1)) {
            assertEquals(8080, Settings.fromJson(set.toJson().put("kodi_port", bad)).kodiPort)
        }
        assertEquals(8080, Settings.fromJson(set.toJson().put("kodi_port", "9090")).kodiPort)

        assertEquals(Player.CAST, Settings.fromJson(JSONObject().put("player", 7)).player)
        assertEquals(Player.KODI, Settings.fromJson(JSONObject().put("player", "kodi")).player)
    }
}
