package app.torrentcast

import app.torrentcast.net.LocalNetwork
import app.torrentcast.net.Tie
import app.torrentcast.net.Way
import app.torrentcast.tv.KodiClient
import app.torrentcast.tv.KodiException
import app.torrentcast.tv.KodiTrack
import java.net.ServerSocket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Torrent Cast's side of Kodi's remote control, against a stand-in for Kodi ([FakeKodi]). */
class KodiClientTest {
    private val kodis = ArrayList<FakeKodi>()

    private fun kodi(user: String = "", password: String = "") = FakeKodi(user, password).also { kodis += it }

    private fun client(kodi: FakeKodi, user: String = "", password: String = "") =
        KodiClient("127.0.0.1", kodi.port, user, password, prepare = { Tie.TIED })

    @After
    fun stop() = kodis.forEach { it.close() }

    @Test
    fun aVideoIsOpenedFollowedSkippedThroughAndStopped() {
        val kodi = kodi()
        val client = client(kodi)
        assertTrue(client.ping())
        assertNull("it plays nothing yet", client.status())

        val link = "http://192.168.1.20:40123/0a1b2c/Holiday%20Film.mkv"
        client.open(link)
        assertEquals(link, kodi.asked.last().second!!.getJSONObject("item").getString("file"))
        val opened = client.status()!!
        assertEquals(1, opened.player)
        assertEquals(0, opened.speed)
        assertEquals(600.0, opened.duration, 0.001)
        assertEquals(link, opened.file)

        assertEquals(true, client.playPause(opened.player, play = true))
        assertEquals(1, client.status()!!.speed)
        // Said outright: a second press of the same, before the first has been seen, does not undo it.
        assertEquals(true, client.playPause(opened.player, play = true))
        assertEquals(1, client.status()!!.speed)
        assertEquals(false, client.playPause(opened.player, play = false))
        assertEquals(0, client.status()!!.speed)
        assertEquals(true, kodi.asked.last { it.first == "Player.PlayPause" }.second!!.get("play") == false)

        client.seek(opened.player, 3725.5)  // 1 h 2 min 5.5 s
        assertEquals(3725.5, kodi.playing!!.seconds, 0.001)
        assertEquals(3725.5, client.status()!!.position, 0.001)
        client.seek(opened.player, -4.0)
        assertEquals("before the start is the start", 0.0, kodi.playing!!.seconds, 0.001)

        client.stop(opened.player)
        assertNull(client.status())
        assertEquals("JSONRPC.Ping", kodi.methods().first())
    }

    @Test
    fun aFileOfSoundAloneIsFollowedToo() {
        val kodi = kodi()
        kodi.player = "audio"
        val client = client(kodi)
        val link = "http://192.168.1.20:40123/0a1b2c/Song.mp3"
        client.open(link)
        val opened = client.status()!!
        assertEquals("Kodi's player for sound alone", 0, opened.player)
        assertEquals(link, opened.file)
        assertEquals(600.0, opened.duration, 0.001)
        assertTrue(opened.subtitles.isEmpty() && opened.sounds.isEmpty())
        assertEquals("it is not asked for a video's tracks", 1, kodi.methods().count { it == "Player.GetProperties" })
        client.seek(opened.player, 42.0)
        assertEquals(42.0, client.status()!!.position, 0.001)
        client.stop(opened.player)
        assertNull(client.status())
    }

    @Test
    fun aWrongPasswordIsToldFromAKodiThatIsNotThere() {
        val kodi = kodi("kodi", "s3cret pässword")
        assertTrue(client(kodi, "kodi", "s3cret pässword").ping())
        for (wrong in listOf(client(kodi, "kodi", "guess"), client(kodi))) {
            try {
                wrong.ping()
                fail("a wrong password was taken")
            } catch (error: KodiException) {
                assertTrue(error.refused)
            }
        }
        assertEquals("only the right one got through", 1, kodi.asked.size)

        // Nothing listens there at all: that is no error, Kodi is just not running.
        val free = ServerSocket(0).use { it.localPort }
        assertFalse(KodiClient("127.0.0.1", free, "", "", prepare = { Tie.TIED }).ping(800))
        kodi.down = true
        assertFalse(client(kodi, "kodi", "s3cret pässword").ping(800))
    }

    @Test
    fun somethingElseAtThatPortIsSaidToBeNoKodi() {
        val kodi = kodi()
        kodi.stranger = true
        try {
            client(kodi).ping()
            fail("it was taken for Kodi")
        } catch (error: KodiException) {
            assertFalse(error.refused)
            assertTrue(error.message, error.message!!.contains("is not Kodi"))
        }
    }

    @Test
    fun kodiIsTalkedToOnTheHomeNetworkOnly() {
        for (home in listOf("192.168.1.20", "10.0.2.2", "172.16.0.9", "172.31.255.1", "169.254.3.4", "127.0.0.1")) {
            assertTrue(home, LocalNetwork.isHomeAddress(home))
        }
        for (away in listOf("8.8.8.8", "172.32.0.1", "172.15.0.1", "192.169.1.1", "203.0.113.5", "kodi.example", "")) {
            assertFalse(away, LocalNetwork.isHomeAddress(away))
        }
        // As the TV, this device's own inner address cannot be chosen: what answers there is an app on this device.
        assertTrue(LocalNetwork.isTvAddress("192.168.1.20"))
        assertTrue(LocalNetwork.isTvAddress("10.0.2.2"))
        assertFalse(LocalNetwork.isTvAddress("127.0.0.1"))
        assertFalse(LocalNetwork.isTvAddress("127.4.5.6"))
        assertFalse(LocalNetwork.isTvAddress("8.8.8.8"))
        // An address out on the internet is not connected to at all: the password would cross it unencrypted.
        try {
            KodiClient("203.0.113.5", 8080, "kodi", "secret", prepare = { fail("a socket was made ready for it"); Tie.TIED }).ping()
            fail("it was asked")
        } catch (error: KodiException) {
            assertTrue(error.message, error.message!!.contains("home network"))
        }
        // Nor is anything sent while this device is on no Wi-Fi or cable network.
        val kodi = kodi("kodi", "secret")
        try {
            KodiClient("127.0.0.1", kodi.port, "kodi", "secret", prepare = { Tie.NO_HOME }).ping()
            fail("it was asked")
        } catch (error: KodiException) {
            assertTrue(error.message, error.message!!.contains("Wi-Fi"))
        }
        assertTrue(kodi.asked.isEmpty())
    }

    @Test
    fun underAVpnAppNothingIsSentBeforeTheWayIsKnown() {
        // Android does not let an app tie a socket to Wi-Fi while a VPN app carries it: the socket goes where
        // Android sends it, and the password follows only when that was the home network.
        val kodi = kodi("kodi", "secret")
        fun loose(way: Way) = KodiClient("127.0.0.1", kodi.port, "kodi", "secret", prepare = { Tie.LOOSE }, went = { way })
        for ((way, word) in listOf(Way.VPN to "VPN app", Way.OTHER to "Wi-Fi")) {
            try {
                loose(way).ping()
                fail("it was asked by way of $way")
            } catch (error: KodiException) {
                assertTrue(error.message, error.message!!.contains(word))
                assertFalse(error.refused)
            }
        }
        assertTrue("nothing reached it", kodi.asked.isEmpty())
        assertTrue(loose(Way.HOME).ping())
        assertEquals(1, kodi.asked.size)
        // A socket that was tied is asked as well: a tie does not hold against a VPN app that has taken the
        // TV's address for its own tunnel, where what listens is that app.
        try {
            KodiClient("127.0.0.1", kodi.port, "kodi", "secret", prepare = { Tie.TIED }, went = { Way.VPN }).ping()
            fail("it was asked over a tied socket that a VPN app took")
        } catch (error: KodiException) {
            assertTrue(error.message, error.message!!.contains("VPN app"))
        }
        assertEquals("the password went nowhere", 1, kodi.asked.size)
        assertTrue(KodiClient("127.0.0.1", kodi.port, "kodi", "secret", prepare = { Tie.TIED }, went = { Way.HOME }).ping())
    }

    @Test
    fun aKodiThatAVpnAppKeepsOutOfReachIsNotTakenToBeClosed() {
        val free = ServerSocket(0).use { it.localPort }
        fun loose(way: Way) = KodiClient("127.0.0.1", free, "kodi", "secret", prepare = { Tie.LOOSE }, towards = { way })
        // Nothing answers, and what is sent there goes into a VPN: that is said.
        try {
            loose(Way.VPN).ping(800)
            fail("it was taken for a Kodi that is not running")
        } catch (error: KodiException) {
            assertTrue(error.message, error.message!!.contains("VPN app"))
            assertFalse(error.refused)
        }
        // Nothing answers on the home network itself: Kodi is not running.
        assertFalse(loose(Way.HOME).ping(800))
        assertFalse(loose(Way.OTHER).ping(800))
        // The same for a socket that was tied: a VPN app can stand in the way of that one too.
        try {
            KodiClient("127.0.0.1", free, "", "", prepare = { Tie.TIED }, towards = { Way.VPN }).ping(800)
            fail("it was taken for a Kodi that is not running")
        } catch (error: KodiException) {
            assertTrue(error.message, error.message!!.contains("VPN app"))
        }
    }

    @Test
    fun whatAnswersIsHeldToASizeAndATime() {
        val kodi = kodi()
        fun notTaken(what: String) {
            try {
                client(kodi).ping()
                fail("$what was taken for Kodi")
            } catch (error: KodiException) {
                assertTrue(error.message, error.message!!.contains("is not Kodi"))
            }
        }
        // A piece that says it is as large as a number gets, after a small one: the two must not add up to a small number.
        kodi.raw = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1\r\n{\r\n7fffffff\r\n".toByteArray()
        notTaken("a piece of two thousand million bytes")
        kodi.raw = ("HTTP/1.1 200 OK\r\n" + "X-More: of the same\r\n".repeat(500) + "\r\n{}").toByteArray()
        notTaken("headers without end")
        // An answer that comes a letter at a time gets no more time than one that does not come.
        kodi.raw = null
        kodi.trickle = true
        val began = System.nanoTime()
        assertFalse(client(kodi).ping(300))
        assertTrue("it was waited for too long", System.nanoTime() - began < 10_000_000_000L)
    }

    @Test
    fun anAnswerThatComesInPiecesIsRead() {
        val kodi = kodi()
        kodi.inPieces = true
        val client = client(kodi)
        assertTrue(client.ping())
        client.open("http://10.0.0.2:1/t/a.mkv")
        assertNotNull(client.status())
    }

    @Test
    fun theSubtitlesAndSoundTracksOfAVideoAreListedChosenAndAddedTo() {
        val kodi = kodi()
        val client = client(kodi)
        client.open("http://10.0.0.2:1/t/a.mkv")
        val on = kodi.playing!!
        on.subtitles += listOf(FakeKodi.Track("", "eng"), FakeKodi.Track("Signs", "eng", forced = true), FakeKodi.Track("Commentary", "ger"))
        on.sounds += listOf(FakeKodi.Track("", "eng", "ac3", 6), FakeKodi.Track("Director", "eng", "aac", 2))

        var status = client.status()!!
        assertEquals(
            listOf(KodiTrack(0, "", "eng"), KodiTrack(1, "Signs", "eng", "forced"), KodiTrack(2, "Commentary", "ger")),
            status.subtitles,
        )
        assertNull("none is shown yet", status.subtitle)
        assertEquals(listOf(KodiTrack(0, "", "eng", "AC-3 5.1"), KodiTrack(1, "Director", "eng", "AAC stereo")), status.sounds)
        assertEquals(0, status.sound)

        client.setSubtitle(status.player, 2)
        assertEquals(2, client.status()!!.subtitle)
        client.setSubtitle(status.player, null)
        assertNull(client.status()!!.subtitle)
        assertEquals("switched off, not forgotten", 2, on.subtitle)
        client.setSound(status.player, 1)
        assertEquals(1, client.status()!!.sound)

        // A subtitle file, by its link on this device: in Kodi's list from then on, and shown.
        val link = "http://192.168.1.20:40123/0a1b2c/sub1000.vtt"
        client.addSubtitle(status.player, link)
        assertEquals(link, kodi.asked.last().second!!.getString("subtitle"))
        status = client.status()!!
        assertEquals(4, status.subtitles.size)
        assertEquals(3, status.subtitle)
    }

    @Test
    fun aKodiThatDoesNotListTracksStillSaysWhereTheVideoIs() {
        val kodi = kodi()
        kodi.noTracks = true
        val client = client(kodi)
        client.open("http://10.0.0.2:1/t/a.mkv")
        kodi.playing!!.seconds = 12.0
        val status = client.status()!!
        assertEquals(12.0, status.position, 0.001)
        assertTrue(status.subtitles.isEmpty() && status.sounds.isEmpty())
        assertNull(status.subtitle)
        assertNull(status.sound)
    }

    @Test
    fun aPlayerThatEndsBetweenTwoQuestionsIsNoError() {
        val kodi = kodi()
        val client = client(kodi)
        client.open("http://10.0.0.2:1/t/a.mkv")
        // Kodi still lists the player, and has no more to say about it a moment later.
        val real = kodi.playing
        kodi.after = { method -> if (method == "Player.GetActivePlayers") kodi.playing = null }
        assertNull(client.status())
        assertEquals("Player.GetProperties", kodi.methods().last())
        kodi.after = {}
        kodi.playing = real
        assertNotNull(client.status())
    }
}
