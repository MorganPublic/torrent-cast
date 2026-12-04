package app.torrentcast

import java.io.File
import java.util.Random
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.settings_pack

/**
 * Not a test: a seeder on this PC for trying the app in an emulator without the internet (tools/seed.ps1 runs
 * it). It shares a made-up "film" from 127.0.0.1, which the emulator reaches as 10.0.2.2, slowly enough to
 * watch it come in. The torrent has no tracker, and the seeder itself announces it nowhere.
 *
 * TORRENT_CAST_SEED names a work folder: the magnet link is written to magnet.txt in it, and the seeder stops
 * when a file named stop appears there (or after an hour).
 */
class LocalSeeder {
    @Test
    fun seed() {
        val work = File(System.getenv("TORRENT_CAST_SEED").orEmpty())
        assumeTrue(work.path.isNotEmpty())
        val megabytes = System.getenv("TORRENT_CAST_SEED_MB")?.toIntOrNull() ?: 60
        val shared = File(work, "Holiday Film 2024").apply { deleteRecursively(); mkdirs() }
        // A real video in place of the made-up one, for trying what the app does with a video's sound and tracks.
        val film = System.getenv("TORRENT_CAST_SEED_FILM")?.takeIf { it.isNotEmpty() }?.let(::File)
        if (film != null) film.copyTo(File(shared, "Holiday.Film.2024.mkv"))
        else File(shared, "Holiday.Film.2024.mkv").outputStream().use { out ->
            val random = Random(11)
            val block = ByteArray(1 shl 20)
            repeat(megabytes) {
                random.nextBytes(block)
                out.write(block)
            }
        }
        File(shared, "Holiday.Film.2024.en.srt").writeText("1\n00:00:01,000 --> 00:00:04,000\nHello from the torrent.\n")
        File(shared, "sample.mkv").writeBytes(ByteArray(300_000) { 3 })
        File(shared, "readme.txt").writeText("A made-up film for testing.")
        val torrent = TorrentBuilder().path(shared).pieceSize(256 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val info = TorrentInfo(torrent)

        val session = SessionManager(false)
        val pack = SettingsPack().listenInterfaces("127.0.0.1:6891")
        pack.setEnableDht(false)
        pack.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false)
        pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
        pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
        // Over TCP only: the emulator's own network passes UDP to this PC poorly, and a transfer over it stalls.
        pack.setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), false)
        pack.setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), false)
        session.start(SessionParams(pack))
        session.download(info, shared.parentFile)
        // The link is handed out only once the seeder has looked its files over: someone who connects during
        // that is turned away for a minute.
        while (session.find(info.infoHash())?.status()?.isSeeding != true) Thread.sleep(200)
        // On the torrent itself: a limit on the whole session leaves a downloader on this PC out.
        session.find(info.infoHash()).setUploadLimit((System.getenv("TORRENT_CAST_SEED_KBPS")?.toIntOrNull() ?: 1500) * 1024)
        File(work, "holiday.torrent").writeBytes(torrent)
        File(work, "magnet.txt").writeText("magnet:?xt=urn:btih:${info.infoHash().toHex()}&dn=Holiday+Film+2024&x.pe=10.0.2.2:6891")
        val stop = File(work, "stop").apply { delete() }
        val end = System.currentTimeMillis() + 60 * 60 * 1000
        while (!stop.exists() && System.currentTimeMillis() < end) Thread.sleep(500)
        session.stop()
    }
}
