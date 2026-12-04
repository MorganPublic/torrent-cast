package app.torrentcast

import app.torrentcast.torrent.Library
import app.torrentcast.torrent.LibraryItem
import app.torrentcast.torrent.TorrentFile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val hash = "a".repeat(40)
    private val film = TorrentFile(2, "Holiday Film/Holiday.Film.mkv", 1000)
    private val day = LibraryItem.DAY_MS

    private fun library(): Library = Library(folder.root)

    private fun put(bytes: Int): File = File(folder.root, "$hash/files/${film.path}").apply {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(bytes))
    }

    @Test
    fun aDownloadIsListedAndReadyOnlyWhenAllOfItIsHere() {
        val library = library()
        library.record(hash, film, "magnet:?xt=urn:btih:$hash", 0.4, false, now = 10 * day)
        put(400)
        var item = library.list().single()
        assertEquals("$hash-2", item.id)
        assertEquals("Holiday.Film.mkv", item.name)
        assertFalse(item.ready)
        assertEquals(0.4, item.progress, 1e-9)

        library.record(hash, film, "", 1.0, true, now = 11 * day)
        assertFalse("marked complete, but the file is short", library.list().single().ready)
        put(1000)
        item = library.list().single()
        assertTrue(item.ready)
        assertEquals("the link it came from is kept", "magnet:?xt=urn:btih:$hash", item.source)
        assertEquals(10 * day, item.added)
    }

    @Test
    fun whereItWasStoppedIsRememberedAndCountsAsUse() {
        val library = library()
        library.record(hash, film, "", 1.0, true, now = 10 * day)
        put(1000)
        library.played("$hash-2", 754.5, now = 12 * day)
        val item = library.list().single()
        assertEquals(754.5, item.position, 1e-9)
        assertEquals(3, item.daysLeft(now = 14 * day, keepDays = 5))
        assertNull(item.daysLeft(now = 14 * day, keepDays = 0))
    }

    @Test
    fun oldDownloadsAreRemovedButNotOnesInUse() {
        val library = library()
        library.record(hash, film, "", 1.0, true, now = 10 * day, subtitles = listOf("Holiday Film/Holiday.Film.en.srt"))
        val file = put(1000)
        File(file.parentFile, "Holiday.Film.en.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nHi\n")
        assertEquals(listOf("Holiday.Film.en.srt"), library.subtitlesBeside(library.list().single()).map { it.name })

        assertEquals(0, library.purge(now = 14 * day, keepDays = 5, busy = emptySet()))
        assertEquals(0, library.purge(now = 20 * day, keepDays = 0, busy = emptySet()))
        assertEquals(0, library.purge(now = 20 * day, keepDays = 5, busy = setOf("$hash-2")))
        assertEquals(0, library.purge(now = 20 * day, keepDays = 5, busy = setOf(hash)))
        assertEquals(1, library.purge(now = 20 * day, keepDays = 5, busy = emptySet()))
        assertTrue(library.list().isEmpty())
        assertFalse("the torrent's folder goes with its last video", File(folder.root, hash).exists())
    }

    @Test
    fun onlyTheSubtitleFilesWrittenDownForAVideoAreItsOwn() {
        val library = library()
        val file = put(1000)
        val cue = "1\n00:00:01,000 --> 00:00:02,000\nHi\n"
        val subs = File(file.parentFile, "Subs").apply { mkdirs() }
        File(subs, "English.srt").writeText(cue)
        File(subs, "Türkçe İ.srt").writeText(cue)
        File(subs, "empty.srt").writeText("")
        // Of another video of the torrent that is gone again, or one that never arrived whole.
        File(subs, "left.behind.srt").writeText(cue)
        File(folder.root, "outside.srt").writeText(cue)
        library.record(
            hash, film, "", 1.0, true, now = 10 * day,
            subtitles = listOf(
                "Holiday Film/Subs/English.srt", "Holiday Film/Subs/Türkçe İ.srt", "Holiday Film/Subs/empty.srt",
                "Holiday Film/Subs/gone.srt", "../../outside.srt", "Holiday Film/Holiday.Film.mkv",
            ),
        )
        assertEquals(listOf("English.srt", "Türkçe İ.srt"), library.subtitlesBeside(library.list().single()).map { it.name })
        // Written down once, they stay when the record is brought up to date without them.
        library.played("$hash-2", 12.0, now = 11 * day)
        library.record(hash, film, "", 1.0, true, now = 11 * day)
        assertEquals(2, library.subtitlesBeside(library.list().single()).size)

        // A second video of the torrent has one of them as well: that one stays when the first video is deleted.
        val other = TorrentFile(5, "Holiday Film/Other.Film.mkv", 500)
        File(file.parentFile, "Other.Film.mkv").writeBytes(ByteArray(500))
        library.record(hash, other, "", 1.0, true, now = 12 * day, subtitles = listOf("Holiday Film/Subs/English.srt"))
        library.delete(library.list().single { it.index == 2 })
        assertFalse(file.exists())
        assertFalse(File(subs, "Türkçe İ.srt").exists())
        assertTrue(File(subs, "English.srt").exists())
        assertTrue("what was written down for no video is left alone", File(subs, "left.behind.srt").exists())
        assertEquals(listOf("English.srt"), library.subtitlesBeside(library.list().single()).map { it.name })
    }

    @Test
    fun aRecordThatPointsOutsideItsFolderIsIgnored() {
        val outside = File(folder.root, "secret.txt").apply { writeText("x") }
        File(folder.root, "$hash/files").mkdirs()
        // Not beyond the downloads folder, and not at what the app itself keeps beside the torrent's files either.
        File(folder.root, "$hash/source.torrent").writeText("x")
        File(folder.root, "$hash/item-0.json").writeText("""{"file": "../../secret.txt", "size": 1, "completed": true}""")
        File(folder.root, "$hash/item-1.json").writeText("""{"file": "../source.torrent", "size": 1, "completed": true}""")
        assertTrue(library().list().isEmpty())
        assertTrue(outside.exists())
    }

    @Test
    fun whatATorrentCallsItsFilesCannotStandInForTheAppsOwnRecords() {
        val library = library()
        // A torrent whose top folder has the name of a record: its files lie in a folder to themselves, and
        // the record is written beside that as for any other.
        val odd = TorrentFile(0, "item-0.json/Film.mkv", 1000)
        File(folder.root, "$hash/files/${odd.path}").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(1000))
        }
        assertTrue(library.record(hash, odd, "", 1.0, true, now = 10 * day))
        assertTrue(library.list().single().ready)

        // A torrent's file with the name of a record is not read as one.
        val other = "b".repeat(40)
        File(folder.root, "$other/files").mkdirs()
        File(folder.root, "$other/files/item-0.json").writeText("""{"file": "x.mkv", "size": 1, "completed": true}""")
        assertTrue(library.list().none { it.hash == other })

        // A record that cannot be written is said to be so: here a folder stands where it should go.
        File(folder.root, "$other/item-3.json").mkdirs()
        File(folder.root, "$other/item-3.json/x").writeText("x")
        assertFalse(library.record(other, TorrentFile(3, "x.mkv", 1), "", 0.0, false, now = 10 * day))
    }
}
