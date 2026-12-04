package app.torrentcast

import app.torrentcast.torrent.TorrentEngine
import app.torrentcast.torrent.TorrentFile
import app.torrentcast.torrent.TorrentSource
import java.io.File
import java.io.RandomAccessFile
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.address
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.settings_pack

/**
 * The torrent engine against a seeder in this same process, over 127.0.0.1: nothing leaves the PC (no DHT, no
 * trackers). Runs where the engine's native part for this PC is at hand (see app/build.gradle.kts).
 */
class TorrentEngineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var seeder: SessionManager? = null
    private var engine: TorrentEngine? = null

    @After
    fun stop() {
        engine?.close()
        seeder?.stop()
    }

    private fun waitFor(what: String, seconds: Int = 60, done: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!done()) {
            if (System.nanoTime() > end) throw AssertionError("timed out waiting for $what")
            Thread.sleep(100)
        }
    }

    /** Seeds a folder with a film, a small sample and a subtitle file. Returns the torrent's bytes and the seeder's port. */
    private fun seed(film: ByteArray): Pair<ByteArray, Int> = seed(64 * 1024) { it.writeBytes(film) }

    /** The same, with the film as [write] makes it, in parts of [part] bytes. */
    private fun seed(part: Int, write: (File) -> Unit): Pair<ByteArray, Int> {
        val shared = folder.newFolder("seed", "Holiday Film")
        write(File(shared, "Holiday.Film.mkv"))
        File(shared, "sample.mp4").writeBytes(ByteArray(100_000) { 7 })
        File(shared, "Holiday.Film.en.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nHello\n")
        // Empty files, one of them in folders of its own, and a "video" of next to nothing.
        File(shared, "empty.nfo").writeBytes(ByteArray(0))
        File(shared, "Extras/Deep").mkdirs()
        File(shared, "Extras/Deep/empty.txt").writeBytes(ByteArray(0))
        File(shared, "Extras/tiny.mkv").writeBytes(ByteArray(300) { 9 })
        val torrent = TorrentBuilder().path(shared).pieceSize(part).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val session = SessionManager(false)
        seeder = session
        val pack = SettingsPack().listenInterfaces("127.0.0.1:0")
        pack.setEnableDht(false)
        pack.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false)
        pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
        pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
        session.start(SessionParams(pack))
        val info = TorrentInfo(torrent)
        session.download(info, shared.parentFile)
        // Not before it has looked its files over: someone who connects during that is turned away for a minute.
        waitFor("the seeder", 180) { session.swig().listen_port() != 0 && session.find(info.infoHash())?.status()?.isSeeding == true }
        val port = session.swig().listen_port()
        return torrent to port
    }

    @Test
    fun aFileIsReadWhileItDownloadsAndNothingIsSharedAfterwards() {
        assumeTrue(System.getProperty("libtorrent4j.jni.path").orEmpty().isNotEmpty())
        val film = ByteArray(3 * 1024 * 1024 + 12345).also { Random(7).nextBytes(it) }
        val (torrent, port) = seed(film)
        val hash = TorrentInfo(torrent).infoHash().toHex()
        val downloads = folder.newFolder("downloads")

        val magnet = "magnet:?xt=urn:btih:$hash&x.pe=127.0.0.1:$port"
        val engine = TorrentEngine(downloads, TorrentSource.Magnet(magnet), route = "127.0.0.1", dht = false, fenced = false)
        this.engine = engine
        assertEquals(hash, engine.hash)

        var files: List<TorrentFile>? = null
        waitFor("what the torrent holds") { engine.files().also { files = it } != null }
        assertTrue(File(engine.folder, TorrentEngine.SOURCE).isFile)
        val videos = TorrentEngine.videos(files!!)
        assertEquals(listOf("Holiday.Film.mkv", "sample.mp4"), videos.map { it.name })
        assertEquals(listOf("Holiday.Film.en.srt"), TorrentEngine.subtitlesFor(videos[0], files!!).map { it.name })
        assertFalse(engine.streamable())
        // Known, and nothing chosen yet: no file of the torrent is on the device, and no folder for one.
        Thread.sleep(1000)
        assertEquals(emptyList<String>(), File(engine.folder, TorrentEngine.FILES).walk().filter { it.isFile }.map { it.name }.toList())
        assertFalse(File(engine.folder, "${TorrentEngine.FILES}/Holiday Film/Extras").exists())

        engine.select(videos[0], inOrder = true)
        val media = engine.media()
        assertEquals(film.size.toLong(), media.length)
        assertEquals("video/x-matroska", media.contentType)

        // A read from the middle, at once: it waits for those parts, and gets them right.
        val from = 2 * 1024 * 1024 + 77
        val middle = media.open(from.toLong()).use { input ->
            val out = ByteArray(200_000)
            var got = 0
            while (got < out.size) got += input.read(out, got, out.size - got)
            out
        }
        assertArrayEquals(film.copyOfRange(from, from + middle.size), middle)

        waitFor("the download") { engine.status().finished }
        assertTrue(engine.streamable())
        // A subtitle file counts once it has been seen whole for a moment: not while its last part is being written.
        waitFor("its subtitle file", 10) { engine.subtitleFiles().size == 1 }
        assertFalse(engine.subtitlesMissing())
        engine.finish()
        assertEquals("what had arrived is still known when the download is done", 1, engine.subtitleFiles().size)
        assertTrue(engine.status().finished)
        assertArrayEquals(film, media.open(0).use { it.readBytes() })
        // Nothing is shared afterwards: the one who had it is left without anybody.
        val shared = seeder!!.find(TorrentInfo(torrent).infoHash())
        waitFor("the sharing to end", 30) { shared.status().numPeers() == 0 }
        // The torrent's own files lie in a folder to themselves, apart from what the app keeps beside them.
        assertTrue(File(engine.folder, "${TorrentEngine.FILES}/Holiday Film/Holiday.Film.mkv").isFile)
        assertFalse(File(engine.folder, "Holiday Film").exists())
        assertFalse("the sample was not asked for", File(engine.folder, "${TorrentEngine.FILES}/Holiday Film/sample.mp4").let { it.isFile && it.length() == 100_000L && it.readBytes().all { b -> b == 7.toByte() } })
        // Nor is anything else of the torrent there that was not chosen: not its empty files, and not their folders.
        assertFalse(File(engine.folder, "${TorrentEngine.FILES}/Holiday Film/empty.nfo").exists())
        assertFalse(File(engine.folder, "${TorrentEngine.FILES}/Holiday Film/Extras").exists())

        // The same magnet link again: what it holds is known from the file kept beside the download.
        val again = TorrentEngine(downloads, TorrentSource.Magnet("magnet:?xt=urn:btih:$hash"), route = "127.0.0.1", dht = false, fenced = false)
        this.engine = again
        waitFor("the kept description", 10) { again.files() != null }
        again.select(TorrentEngine.videos(again.files()!!)[0], inOrder = false)
        waitFor("the check of what is on the device") { again.status().finished }
        assertNotNull(again.fileOnDisk(TorrentEngine.videos(again.files()!!)[0]).takeIf { it.length() == film.size.toLong() })
    }

    @Test
    fun aFilmComesInFromItsStartSoThatItCanPlayLongBeforeItIsAllHere() {
        assumeTrue(System.getProperty("libtorrent4j.jni.path").orEmpty().isNotEmpty())
        val film = ByteArray(48 * 1024 * 1024).also { Random(5).nextBytes(it) }
        val (torrent, port) = seed(film)
        val info = TorrentInfo(torrent)
        seeder!!.find(info.infoHash()).setUploadLimit(6 * 1024 * 1024)
        val magnet = "magnet:?xt=urn:btih:${info.infoHash().toHex()}&x.pe=127.0.0.1:$port"
        val engine = TorrentEngine(folder.newFolder("downloads"), TorrentSource.Magnet(magnet), route = "127.0.0.1", dht = false, fenced = false)
        this.engine = engine
        val asked = System.nanoTime()
        waitFor("what the torrent holds") { engine.files() != null }
        // What it holds comes as fast as it is sent: nothing of the torrent is held back before that is known.
        val took = (System.nanoTime() - asked) / 1_000_000
        assertTrue("what the torrent holds took $took ms to arrive", took < 10_000)
        // The moment in which a video is chosen: it must not upset the order afterwards.
        Thread.sleep(1500)
        engine.select(TorrentEngine.videos(engine.files()!!)[0], inOrder = true)
        // Its very first part is all a player on the TV that takes any video (Kodi) is made to wait for.
        var first = 1.0
        waitFor("its first part") {
            first = engine.status().let { it.done.toDouble() / it.size }
            engine.started()
        }
        assertFalse("the first part was here only when all of the start was", engine.streamable())
        assertTrue("its first part came only at ${(first * 100).toInt()}%", first < 0.2)
        var share = 0.0
        waitFor("enough of it to start playing") {
            share = engine.status().let { it.done.toDouble() / it.size }
            engine.streamable()
        }
        // Its first 16 MB and its last 4 MB are 42% of it: scattered, they are complete only near the end.
        // (A file's end that is asked for like the rest of it arrives when two thirds of the file have.)
        assertTrue("it could start only at ${(share * 100).toInt()}%", share < 0.6)
    }

    @Test
    fun aFilmOfOrdinarySizeCanStartWhenAFewPercentOfItAreHere() {
        assumeTrue(System.getProperty("libtorrent4j.jni.path").orEmpty().isNotEmpty())
        // 1 GB in parts of 1 MB, from someone who sends 8 MB a second, as a magnet link met for the first time.
        val megabyte = 1024 * 1024
        val (torrent, port) = seed(megabyte) { file ->
            RandomAccessFile(file, "rw").use { out ->
                val block = ByteArray(megabyte).also { Random(11).nextBytes(it) }
                for (part in 0 until 1024) {
                    // No two parts alike: each carries its number.
                    block[0] = part.toByte()
                    block[1] = (part shr 8).toByte()
                    out.write(block)
                }
            }
        }
        val info = TorrentInfo(torrent)
        seeder!!.find(info.infoHash()).setUploadLimit(8 * megabyte)
        val magnet = "magnet:?xt=urn:btih:${info.infoHash().toHex()}&x.pe=127.0.0.1:$port"
        val engine = TorrentEngine(folder.newFolder("downloads"), TorrentSource.Magnet(magnet), route = "127.0.0.1", dht = false, fenced = false)
        this.engine = engine
        waitFor("what the torrent holds") { engine.files() != null }
        // Chosen at once, and looked after the way the app does while it waits to hand the film over.
        val chosen = System.nanoTime()
        fun since() = (System.nanoTime() - chosen) / 1_000_000
        engine.select(TorrentEngine.videos(engine.files()!!)[0], inOrder = true)
        var first = -1.0
        var firstAfter = 0L
        var share = 1.0
        var looks = 0
        while (true) {
            val here = engine.status().let { it.done.toDouble() / it.size }
            if (first < 0 && engine.started()) {
                first = here
                firstAfter = since()
            }
            if (engine.streamable()) {
                share = here
                break
            }
            if (looks++ % 40 == 0) engine.lead()
            if (since() > 60_000) throw AssertionError("timed out waiting for enough of it to start playing")
            Thread.sleep(25)
        }
        val after = since()
        // Its first part is asked for before all else, and is here when little else is: Kodi waits for no more.
        assertTrue("its first part came only at ${"%.2f".format(first * 100)}%, after $firstAfter ms", first < 0.005)
        // Its first 16 MB and its last 4 MB are 2% of it: that is when the TV's own player is given it.
        assertTrue("it could start only at ${"%.2f".format(share * 100)}%", share < 0.05)
        // Sent at 8 MB a second, that much takes under three seconds.
        assertTrue("it could start only after $after ms", after < 15_000)
    }

    @Test
    fun aDownloadStoppedPartWayLetsGoAtOnceAndIsPickedUpLater() {
        assumeTrue(System.getProperty("libtorrent4j.jni.path").orEmpty().isNotEmpty())
        val film = ByteArray(24 * 1024 * 1024).also { Random(9).nextBytes(it) }
        val (torrent, port) = seed(film)
        seeder!!.uploadRateLimit(1024 * 1024)
        val hash = TorrentInfo(torrent).infoHash().toHex()
        val downloads = folder.newFolder("downloads")
        val magnet = "magnet:?xt=urn:btih:$hash&x.pe=127.0.0.1:$port"
        val engine = TorrentEngine(downloads, TorrentSource.Magnet(magnet), route = "127.0.0.1", dht = false, fenced = false)
        this.engine = engine
        waitFor("what the torrent holds") { engine.files() != null }
        val video = TorrentEngine.videos(engine.files()!!)[0]
        engine.select(video, inOrder = true)
        val media = engine.media()
        waitFor("some of it") { engine.status().done > 2 * 1024 * 1024 }
        assertFalse(engine.status().finished)

        // The TV is reading a part that has not come when the download is stopped: that read ends too.
        val reader = Thread { runCatching { media.open(12L * 1024 * 1024).use { it.read(ByteArray(1000)) } } }.apply { start() }
        Thread.sleep(300)
        val start = System.nanoTime()
        engine.close()
        val took = (System.nanoTime() - start) / 1_000_000
        assertTrue("stopping took $took ms", took < 5000)
        reader.join(5000)
        assertFalse("the read went on after the download was stopped", reader.isAlive)

        seeder!!.uploadRateLimit(0)
        val again = TorrentEngine(downloads, TorrentSource.Magnet(magnet), route = "127.0.0.1", dht = false, fenced = false)
        this.engine = again
        waitFor("the kept description", 10) { again.files() != null }
        again.select(TorrentEngine.videos(again.files()!!)[0], inOrder = true)
        waitFor("the rest") { again.status().finished }
        again.finish()
        assertArrayEquals(film, again.media().open(0).use { it.readBytes() })
    }

    /** A torrent file written out by hand: each of [paths] is a file of one byte in it. */
    private fun torrentOf(paths: List<String>): ByteArray {
        fun text(value: String) = "${value.toByteArray().size}:$value"
        val files = paths.joinToString("") { path -> "d6:lengthi1e4:pathl" + path.split('/').joinToString("") { text(it) } + "ee" }
        val head = "d4:infod5:filesl${files}e4:name1:x12:piece lengthi32768e6:pieces20:"
        return head.toByteArray() + ByteArray(20) { 1 } + "ee".toByteArray()
    }

    @Test
    fun aTorrentThatHoldsMoreThanAnyVideoTorrentDoesIsTurnedAwayBeforeAnythingIsMadeForIt() {
        assumeTrue(System.getProperty("libtorrent4j.jni.path").orEmpty().isNotEmpty())
        val downloads = folder.newFolder("d")
        val many = runCatching { TorrentEngine(downloads, TorrentSource.File(torrentOf((1..20_001).map { "f$it/x.mkv" }), "x.torrent"), null, dht = false) }
        assertTrue(many.exceptionOrNull()?.message.orEmpty(), many.exceptionOrNull()?.message.orEmpty().contains("20001 files"))
        val deep = runCatching { TorrentEngine(downloads, TorrentSource.File(torrentOf(listOf("a/".repeat(30) + "x.mkv")), "x.torrent"), null, dht = false) }
        assertTrue(deep.exceptionOrNull()?.message.orEmpty(), deep.exceptionOrNull()?.message.orEmpty().contains("deeper"))
        assertEquals("nothing was made for either", 0, downloads.list()!!.size)
        // One that is within both is taken (and stopped again at once).
        TorrentEngine(downloads, TorrentSource.File(torrentOf(listOf("a/b/x.mkv", "a/y.srt")), "x.torrent"), "127.0.0.1", dht = false, fenced = false).close()
    }

    @Test
    fun tiedToAVpnNobodyOnThisDeviceOrTheHomeNetworkIsTalkedTo() {
        assumeTrue(System.getProperty("libtorrent4j.jni.path").orEmpty().isNotEmpty())
        val (torrent, port) = seed(ByteArray(300_000).also { Random(3).nextBytes(it) })
        val hash = TorrentInfo(torrent).infoHash().toHex()
        // As the app makes one for a VPN. The seeder is at an address that is not out on the internet: this device's own.
        val engine = TorrentEngine(folder.newFolder("downloads"), TorrentSource.Magnet("magnet:?xt=urn:btih:$hash&x.pe=127.0.0.1:$port"), route = "127.0.0.1", dht = false)
        this.engine = engine
        Thread.sleep(4000)
        assertNull("it learnt what the torrent holds from someone it must not talk to", engine.files())
        assertEquals(0, engine.status().peers)
        // The fence itself, as the engine is given it: home and provider networks, this device, and the
        // addresses that mean "everyone" are behind it; what is out on the internet is not.
        val fence = TorrentEngine.notOutThere()
        fun behind(host: String): Boolean {
            val error = error_code()
            val at = address.from_string(host, error)
            assertEquals(host, 0, error.value())
            return fence.access(at) != 0L
        }
        val home = listOf(
            "10.1.2.3", "172.16.0.1", "172.31.255.254", "192.168.1.20", "169.254.7.7", "100.64.0.1", "100.127.255.254",
            "127.0.0.1", "0.0.0.0", "224.0.0.251", "255.255.255.255", "::1", "fd12:3456::1", "fe80::1", "ff02::fb",
        )
        for (host in home) assertTrue(host, behind(host))
        val outThere = listOf("8.8.8.8", "9.255.255.255", "11.0.0.1", "172.15.255.255", "172.32.0.1", "192.167.1.1", "192.169.0.1",
            "100.63.255.255", "100.128.0.1", "169.253.1.1", "223.255.255.255", "2001:4860:4860::8888")
        for (host in outThere) assertFalse(host, behind(host))
    }

    @Test
    fun ofMoreSubtitleFilesThanAreFetchedTheOnesInTheWantedLanguageComeFirst() {
        val video = TorrentFile(0, "Film/Film.mkv", 1L shl 30)
        val names = listOf(
            "Arabic", "Bulgarian", "Chinese", "Czech", "Danish", "Dutch", "English", "Finnish", "French", "German",
            "Greek", "Hebrew", "Hungarian", "Italian", "Japanese", "Korean", "Spanish", "Film",
        )
        val files = listOf(video) + names.mapIndexed { at, name -> TorrentFile(at + 1, "Film/Subs/$name.srt", 50_000) }
        val taken = TorrentEngine.subtitlesFor(video, files, "spa").map { it.name }
        assertEquals(12, taken.size)
        assertEquals(listOf("Spanish.srt", "Film.srt", "Arabic.srt"), taken.take(3))
        // With no more than are fetched anyway, they stay as the torrent lists them.
        assertEquals(listOf("Arabic.srt", "Spanish.srt"), TorrentEngine.subtitlesFor(video, listOf(video, files[1], files[17]), "spa").map { it.name })
        // And no more of them in all than is kept of the tracks inside one video.
        val large = listOf(video) + (1..5).map { TorrentFile(it, "Film/$it.srt", 3L shl 20) }
        assertEquals(2, TorrentEngine.subtitlesFor(video, large).size)
    }

    @Test
    fun aFileThatIsNoTorrentIsRefused() {
        assumeTrue(System.getProperty("libtorrent4j.jni.path").orEmpty().isNotEmpty())
        val error = runCatching { TorrentEngine(folder.newFolder("d"), TorrentSource.File("not a torrent".toByteArray(), "x.torrent"), null, dht = false) }
        assertTrue(error.exceptionOrNull()?.message.orEmpty().contains("not a torrent"))
    }
}
