package app.torrentcast

import app.torrentcast.media.GrowingFile
import app.torrentcast.media.MediaServer
import app.torrentcast.media.MediaServer.RangeResult
import app.torrentcast.media.ServedMedia
import app.torrentcast.media.ServedTrack
import app.torrentcast.net.HomeNetwork
import app.torrentcast.net.LocalNetwork
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaServerTest {
    private val bytes = ByteArray(200_000) { (it * 31 + it / 251).toByte() }
    private val video = object : ServedMedia {
        override val name = "Fïlm (2003) [1080p] & more.mkv"
        override val contentType = "video/x-matroska"
        override val length = bytes.size.toLong()
        override val lastModified = 1_700_000_000_000L
        override fun open(offset: Long): InputStream = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
    }
    private val fetched = CopyOnWriteArrayList<Int>()
    private var servers = ArrayList<MediaServer>()

    private fun server(tv: Set<String>, media: ServedMedia? = video): MediaServer {
        val server = MediaServer(media, listOf(ServedTrack(3) { "WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n".toByteArray() }), tv,
            onTrackFetched = { id, _ -> fetched += id }, token = "t0k3n")
        server.start()
        servers += server
        return server
    }

    @After
    fun stop() = servers.forEach { it.close() }

    private fun get(server: MediaServer, path: String, range: String? = null, method: String = "GET"): HttpURLConnection {
        val connection = URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection
        connection.requestMethod = method
        if (range != null) connection.setRequestProperty("Range", range)
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        return connection
    }

    @Test
    fun servesTheWholeFileAndRanges() {
        val server = server(tv = setOf("127.0.0.1"))
        assertEquals("/t0k3n/F%C3%AFlm%20%282003%29%20%5B1080p%5D%20%26%20more.mkv", server.mediaPath)

        val whole = get(server, server.mediaPath + "?x=1-2")
        assertEquals(200, whole.responseCode)
        assertEquals("video/x-matroska", whole.contentType)
        assertEquals("bytes", whole.getHeaderField("Accept-Ranges"))
        assertEquals("*", whole.getHeaderField("Access-Control-Allow-Origin"))
        assertEquals(bytes.size.toString(), whole.getHeaderField("Content-Length"))
        assertArrayEquals(bytes, whole.inputStream.readBytes())

        val middle = get(server, server.mediaPath, "bytes=1000-1999")
        assertEquals(206, middle.responseCode)
        assertEquals("bytes 1000-1999/${bytes.size}", middle.getHeaderField("Content-Range"))
        assertArrayEquals(bytes.copyOfRange(1000, 2000), middle.inputStream.readBytes())

        val tail = get(server, server.mediaPath, "bytes=-500")
        assertEquals(206, tail.responseCode)
        assertArrayEquals(bytes.copyOfRange(bytes.size - 500, bytes.size), tail.inputStream.readBytes())

        val open = get(server, server.mediaPath, "bytes=199000-")
        assertEquals("bytes 199000-199999/200000", open.getHeaderField("Content-Range"))
        assertEquals(1000, open.inputStream.readBytes().size)

        val past = get(server, server.mediaPath, "bytes=200000-")
        assertEquals(416, past.responseCode)
        assertEquals("bytes */200000", past.getHeaderField("Content-Range"))

        val head = get(server, server.mediaPath, method = "HEAD")
        assertEquals(200, head.responseCode)
        assertEquals(bytes.size.toString(), head.getHeaderField("Content-Length"))

        assertEquals(404, get(server, "/other.mkv").responseCode)
        assertEquals(404, get(server, "/").responseCode)
        assertEquals(404, get(server, "/t0k3n/other.mkv").responseCode)
        // The right name is not enough: the link's token is what lets a request in.
        assertEquals(404, get(server, server.mediaPath.removePrefix("/t0k3n")).responseCode)
        assertEquals(404, get(server, server.mediaPath.replace("t0k3n", "t0k3m")).responseCode)
        assertEquals(32, MediaServer.newToken().length)
        assertTrue(MediaServer.newToken() != MediaServer.newToken())
    }

    @Test
    fun aTrackAddedWhileItRunsIsServedFromThenOn() {
        val server = server(tv = setOf("127.0.0.1"))
        assertEquals(404, get(server, server.trackPath(1000)).responseCode)
        val path = server.add(ServedTrack(1000) { "WEBVTT\n\n00:03.000 --> 00:04.000\nLater\n".toByteArray() })
        assertEquals(server.trackPath(1000), path)
        val track = get(server, path)
        assertEquals(200, track.responseCode)
        assertTrue(String(track.inputStream.readBytes()).contains("Later"))
        assertEquals("the ones it had are still there", 200, get(server, server.trackPath(3)).responseCode)
    }

    @Test
    fun servesTracksAndSaysWhenTheTvTookOne() {
        val server = server(tv = setOf("127.0.0.1"))
        val track = get(server, server.trackPath(3))
        assertEquals(200, track.responseCode)
        assertEquals("text/vtt; charset=utf-8", track.contentType)
        assertEquals("no-store", track.getHeaderField("Cache-Control"))
        assertTrue(track.inputStream.readBytes().toString(Charsets.UTF_8).startsWith("WEBVTT"))
        assertEquals(listOf(3), fetched.toList())
        assertEquals(200, get(server, server.trackPath(3), method = "HEAD").responseCode)
        assertEquals(listOf(3), fetched.toList())  // looking is not taking
        assertEquals(404, get(server, "/t0k3n/sub4.vtt").responseCode)
        assertEquals(404, get(server, "/sub3.vtt").responseCode)
        val options = get(server, server.trackPath(3), method = "OPTIONS")
        assertEquals(204, options.responseCode)
        assertEquals("GET, HEAD, OPTIONS", options.getHeaderField("Access-Control-Allow-Methods"))
    }

    @Test
    fun anotherAppOnThisDeviceIsNotServedEvenWithTheLink() {
        // The TV is elsewhere, and this machine is not it: the link, which a TV tells to whoever asks, is not enough.
        val server = server(tv = setOf("192.168.1.20"))
        for (path in listOf(server.mediaPath, server.trackPath(3), "/")) {
            val answer = runCatching { get(server, path).responseCode }
            assertTrue("$path was answered: $answer", answer.exceptionOrNull() is java.io.IOException)
        }
        assertEquals(emptyList<Int>(), fetched.toList())
    }

    @Test
    fun theTvsAddressInTheHandsOfAVpnAppIsNotTheTv() {
        // A VPN app can give its tunnel the TV's address, or carry that address in its tunnel: what asks from
        // there is then on this device. It gets nothing, with the link and all.
        val server = server(tv = setOf("127.0.0.1"))
        val before = LocalNetwork.home
        LocalNetwork.home = object : HomeNetwork {
            override fun astray(address: InetAddress?) = true
        }
        try {
            for (path in listOf(server.mediaPath, server.trackPath(3))) {
                val answer = runCatching { get(server, path).responseCode }
                assertTrue("$path was answered: $answer", answer.exceptionOrNull() is java.io.IOException)
            }
        } finally {
            LocalNetwork.home = before
        }
        assertEquals(emptyList<Int>(), fetched.toList())
        assertEquals("the TV itself is answered again once that is over", 200, get(server, server.mediaPath, method = "HEAD").responseCode)
    }

    @Test
    fun aServerForThisAppsOwnProgramsAnswersThisDeviceAlone() {
        val server = server(tv = emptySet())
        val whole = get(server, server.mediaPath)
        assertEquals(200, whole.responseCode)
        assertNull("no page of another site is let in", whole.getHeaderField("Access-Control-Allow-Origin"))
        assertArrayEquals(bytes, whole.inputStream.readBytes())
        get(server, server.trackPath(3)).inputStream.readBytes()
        assertEquals("nothing is taken for the TV's", emptyList<Int>(), fetched.toList())
        assertEquals(404, get(server, server.mediaPath.replace("t0k3n", "t0k3m")).responseCode)
        // "Alone": it listens at this device's own address only, so that nobody on a network can so much as
        // connect. Tried at an address this computer has on a network, where it has one.
        val onANetwork = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        if (onANetwork != null) {
            assertThrows(IOException::class.java) { Socket().use { it.connect(InetSocketAddress(onANetwork, server.port), 2000) } }
        }
    }

    @Test
    fun severalRequestsOnOneConnection() {
        val server = server(tv = setOf("127.0.0.1"))
        Socket("127.0.0.1", server.port).use { socket ->
            socket.soTimeout = 3000
            val output = socket.getOutputStream()
            val input = socket.getInputStream()
            repeat(3) {
                output.write("GET ${server.mediaPath} HTTP/1.1\r\nHost: x\r\nRange: bytes=0-9\r\n\r\n".toByteArray())
                output.flush()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                assertTrue(head.toString(), head.startsWith("HTTP/1.1 206"))
                val body = ByteArray(10)
                var got = 0
                while (got < 10) got += input.read(body, got, 10 - got)
                assertArrayEquals(bytes.copyOf(10), body)
            }
        }
    }

    @Test
    fun aVideoThatIsStillWrittenIsSentAsItGrows() {
        val folder = java.nio.file.Files.createTempDirectory("growing").toFile()
        val part = java.io.File(folder, "film.cast.mkv.1.part")
        val whole = java.io.File(folder, "film.cast.mkv")
        val state = java.util.concurrent.atomic.AtomicReference(GrowingFile.State.GROWING)
        part.writeBytes(bytes.copyOf(70_000))
        val server = server(tv = setOf("127.0.0.1"), media = GrowingFile(part, whole) { state.get() })
        val writer = kotlin.concurrent.thread {
            Thread.sleep(400)
            java.io.FileOutputStream(part, true).use { it.write(bytes, 70_000, 100_000) }
            Thread.sleep(400)
            java.io.FileOutputStream(part, true).use { it.write(bytes, 170_000, 30_000) }
            part.renameTo(whole)
            state.set(GrowingFile.State.DONE)
        }
        try {
            // A player's "from the start, please" is answered with all of it, and no length is named.
            val got = get(server, server.mediaPath, "bytes=0-")
            assertEquals(200, got.responseCode)
            assertEquals("chunked", got.getHeaderField("Transfer-Encoding"))
            assertNull(got.getHeaderField("Content-Length"))
            assertNull(got.getHeaderField("Accept-Ranges"))
            assertEquals("video/x-matroska", got.contentType)
            assertArrayEquals(bytes, got.inputStream.readBytes())
            writer.join()
            // Once it is all there, it is read under its final name.
            assertArrayEquals(bytes, get(server, server.mediaPath).inputStream.readBytes())
            assertEquals(200, get(server, server.mediaPath, method = "HEAD").responseCode)

            // One that could not be written to its end: the player is not told that what it got was all.
            whole.delete()
            part.writeBytes(bytes.copyOf(1000))
            state.set(GrowingFile.State.FAILED)
            val cut = get(server, server.mediaPath)
            assertTrue(runCatching { cut.inputStream.readBytes() }.exceptionOrNull() is java.io.IOException)
        } finally {
            writer.join()
            folder.deleteRecursively()
        }
    }

    @Test
    fun aPlayerThatLeavesWhileAVideoStillGrowsIsNotWaitedOn() {
        val folder = java.nio.file.Files.createTempDirectory("growing").toFile()
        val part = java.io.File(folder, "film.cast.mkv.1.part").apply { writeBytes(bytes.copyOf(5_000)) }
        val asked = java.util.concurrent.atomic.AtomicInteger()
        try {
            val server = server(tv = setOf("127.0.0.1"), media = GrowingFile(part, java.io.File(folder, "film.cast.mkv")) {
                asked.incrementAndGet()
                GrowingFile.State.GROWING
            })
            Socket("127.0.0.1", server.port).use { socket ->
                socket.getOutputStream().write("GET ${server.mediaPath} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                socket.soTimeout = 3000
                val input = socket.getInputStream()
                var got = 0
                while (got < 5_000) got += input.read(ByteArray(8192)).also { assertTrue(it > 0) }
                // Nothing more is written: the player is still there, and goes on being asked about.
                Thread.sleep(3_000)
                val then = asked.get()
                Thread.sleep(600)
                assertTrue(asked.get() > then)
                // And what is written after such a wait still reaches it.
                java.io.FileOutputStream(part, true).use { it.write(bytes, 5_000, 2_000) }
                var more = 0
                while (more < 2_000) more += input.read(ByteArray(8192)).also { assertTrue(it > 0) }
            }
            // It has gone: within a few seconds nobody looks for more of the video on its behalf.
            Thread.sleep(3_500)
            val then = asked.get()
            Thread.sleep(800)
            assertEquals(then, asked.get())
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun closingWhileAVideoWaitsForMoreOfItself() {
        val waiting = java.util.concurrent.CountDownLatch(1)
        val slow = object : ServedMedia by video {
            override fun open(offset: Long): InputStream = object : InputStream() {
                override fun read(): Int {
                    waiting.countDown()
                    Thread.sleep(60_000)  // a part of a torrent's video that has not arrived
                    return -1
                }
            }
        }
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        try {
            val server = server(tv = setOf("127.0.0.1"), media = slow)
            Socket("127.0.0.1", server.port).use { socket ->
                socket.getOutputStream().write("GET ${server.mediaPath} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                assertTrue(waiting.await(3, java.util.concurrent.TimeUnit.SECONDS))
                server.close()
                socket.soTimeout = 3000
                while (runCatching { socket.getInputStream().read() }.getOrDefault(-1) >= 0) {
                    // read to its end
                }
            }
            Thread.sleep(300)
            assertEquals(emptyList<Throwable>(), uncaught.toList())  // on Android, one would end the app
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun rangeHeaders() {
        assertEquals(RangeResult.Bytes(0, 99, false), MediaServer.parseRange(null, 100))
        assertEquals(RangeResult.Bytes(0, 99, true), MediaServer.parseRange("bytes=0-", 100))
        assertEquals(RangeResult.Bytes(10, 20, true), MediaServer.parseRange("bytes=10-20", 100))
        assertEquals(RangeResult.Bytes(10, 99, true), MediaServer.parseRange("bytes=10-500", 100))
        assertEquals(RangeResult.Bytes(90, 99, true), MediaServer.parseRange("bytes=-10", 100))
        assertEquals(RangeResult.Bytes(0, 99, true), MediaServer.parseRange("bytes=-500", 100))
        assertEquals(RangeResult.Bytes(5, 6, true), MediaServer.parseRange("bytes=5-6, 20-30", 100))
        assertEquals(RangeResult.Unsatisfiable, MediaServer.parseRange("bytes=100-", 100))
        assertEquals(RangeResult.Unsatisfiable, MediaServer.parseRange("bytes=50-40", 100))
        assertEquals(RangeResult.Invalid, MediaServer.parseRange("bytes=-", 100))
        assertEquals(RangeResult.Invalid, MediaServer.parseRange("bytes=a-b", 100))
        assertEquals(RangeResult.Invalid, MediaServer.parseRange("bytes=5", 100))
        assertEquals(RangeResult.Bytes(0, 99, false), MediaServer.parseRange("items=1-2", 100))
    }

    @Test
    fun namesSurviveTheLink() {
        for (name in listOf("a b.mkv", "100% [x] é ü 日本.mp4", "plus+and&hash#.mkv", "q?.mkv")) {
            assertEquals("/$name", MediaServer.decodePath("/" + MediaServer.encodePath(name)))
        }
        assertEquals("/50%.mkv", MediaServer.decodePath("/50%.mkv"))
    }

    @Test
    fun whoDoesNotKnowTheLinkIsLetGoOfAtOnce() {
        val server = server(tv = setOf("127.0.0.1"))
        Socket("127.0.0.1", server.port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write("GET /nothing HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            // Read to the end: there is one, because the server hangs up.
            val answer = socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
            assertTrue(answer, answer.startsWith("HTTP/1.1 404"))
            assertTrue(answer, "Connection: close" in answer)
            assertFalse(answer, "Server:" in answer)
        }
    }

    @Test
    fun strangersDoNotKeepTheTvOut() {
        val server = server(tv = setOf("127.0.0.1"))
        // More connections than the server keeps, none of which says what it wants.
        val idle = List(40) { patiently { Socket("127.0.0.1", server.port) } }
        try {
            val whole = patiently { get(server, server.mediaPath).also { it.responseCode } }
            assertEquals(200, whole.responseCode)
            assertEquals(bytes.size, whole.inputStream.use { it.readBytes() }.size)
        } finally {
            idle.forEach { it.close() }
        }
    }

    /**
     * A connection made in a burst, tried again when it is turned away. Only so many can wait in line for the
     * server to take them, which it does in a moment; where one more than that comes, Windows (where this
     * test may run) refuses it outright, and Android lets it wait.
     */
    private fun <T> patiently(connect: () -> T): T {
        repeat(100) {
            try {
                return connect()
            } catch (_: ConnectException) {
                Thread.sleep(20)
            }
        }
        return connect()
    }

    @Test
    fun aNameIsCutAndMadeSafeForTheLink() {
        assertEquals("a b.mkv", MediaServer.pathName("a/b.mkv"))
        assertEquals("a b", MediaServer.pathName("a\r\nb"))
        assertEquals("video", MediaServer.pathName("..."))
        val long = MediaServer.pathName("x".repeat(500) + ".mkv")
        assertTrue(long, long.length <= 100 && long.endsWith(".mkv"))
    }
}
