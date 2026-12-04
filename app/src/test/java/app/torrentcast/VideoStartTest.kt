package app.torrentcast

import app.torrentcast.media.VideoStart
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStartTest {
    private fun hex(text: String): ByteArray =
        text.split(' ', '\n').filter { it.isNotBlank() }.map { it.toInt(16).toByte() }.toByteArray()

    private fun padded(start: ByteArray, size: Int = 4096): ByteArray = start + ByteArray(maxOf(0, size - start.size))

    /** A Matroska header as mkvmerge writes it, with [doctype] as what the file says it is. */
    private fun matroska(doctype: String): ByteArray {
        val name = doctype.toByteArray()
        val body = hex("42 86 81 01 42 F7 81 01 42 F2 81 04 42 F3 81 08 42 82") + byteArrayOf((0x80 or name.size).toByte()) + name +
            hex("42 87 81 04 42 85 81 02")
        return hex("1A 45 DF A3") + byteArrayOf((0x80 or body.size).toByte()) + body + hex("18 53 80 67 01 00 00 00 5A 3B 2C 1D")
    }

    /** Broadcast packets of [length] bytes, the first at [first]. */
    private fun packets(length: Int, first: Int, count: Int = 44, text: String = ""): ByteArray {
        val all = ByteArray(first + length * count) { 0x41 }  // nothing but the letter A between the marks
        for (n in 0 until count) {
            val at = first + n * length
            all[at] = 0x47
            all[at + 1] = 0x41
            all[at + 2] = 0x41
            all[at + 3] = 0x31
        }
        text.toByteArray().copyInto(all, first + 8)
        return all
    }

    @Test
    fun theFormsATorrentsVideoCanHaveAreKnown() {
        assertTrue("Matroska", VideoStart.isVideo(padded(matroska("matroska"))))
        assertTrue("WebM", VideoStart.isVideo(padded(matroska("webm"))))
        assertTrue("Matroska with its length written long", VideoStart.isVideo(padded(hex("1A 45 DF A3 01 00 00 00 00 00 00 0B 42 82 88") + "matroska".toByteArray())))
        assertTrue("MP4", VideoStart.isVideo(padded(hex("00 00 00 20") + "ftypisom".toByteArray() + hex("00 00 02 00") + "isomiso2avc1mp41".toByteArray())))
        assertTrue("QuickTime", VideoStart.isVideo(padded(hex("00 00 00 08") + "wide".toByteArray() + hex("5A 3B 2C 1D") + "mdat".toByteArray())))
        assertTrue("MP4 that begins with its pictures", VideoStart.isVideo(padded(hex("5A 3B 2C 1D") + "mdat".toByteArray())))
        assertTrue("AVI", VideoStart.isVideo(padded("RIFF".toByteArray() + hex("24 5A 3B 2C") + "AVI LIST".toByteArray())))
        assertTrue("Flash", VideoStart.isVideo(padded("FLV".toByteArray() + hex("01 05 00 00 00 09 00 00 00 00"))))
        assertTrue("Windows Media", VideoStart.isVideo(padded(hex("30 26 B2 75 8E 66 CF 11 A6 D9 00 AA 00 62 CE 6C"))))
        assertTrue("MPEG", VideoStart.isVideo(padded(hex("00 00 01 BA 44 00 04 00 04 01"))))
        assertTrue("MPEG pictures", VideoStart.isVideo(padded(hex("00 00 01 B3 2D 01 E0 24"))))
        assertTrue("broadcast", VideoStart.isVideo(packets(188, 0)))
        assertTrue("broadcast, as a disc holds it", VideoStart.isVideo(packets(192, 4)))
    }

    @Test
    fun aListOfAddressesIsNoVideoWhateverItsNameSays() {
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nhttps://example.com/a.ts\n"
        val manifest = "<?xml version=\"1.0\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" profiles=\"urn:mpeg:dash:profile:isoff-live:2011\">"
        val session = "v=0\no=- 0 0 IN IP4 203.0.113.9\nc=IN IP4 203.0.113.9\nm=video 5004 RTP/AVP 96\n"
        for (text in listOf(playlist, manifest, session, "ffconcat version 1.0\nfile 'https://example.com/a.mkv'\n", "[playlist]\nFile1=https://example.com/a\n")) {
            assertFalse(text.take(12), VideoStart.isVideo(padded(text.toByteArray())))
            assertFalse(text.take(12) + " (short)", VideoStart.isVideo(text.toByteArray()))
        }
        assertFalse(VideoStart.isVideo(ByteArray(0)))
        assertFalse(VideoStart.isVideo(ByteArray(4096)))
        assertFalse("text", VideoStart.isVideo(padded("Once upon a time there was a video.".toByteArray())))
    }

    @Test
    fun textInsideWhatBeginsAsAVideoIsTurnedAwayToo() {
        // The marks of a video, with a list of addresses behind them for a player that reads text out of anything.
        val session = "\nc=IN IP4 203.0.113.9\nm=video 5004 RTP/AVP 96\n"
        assertFalse(VideoStart.isVideo(packets(188, 0, text = session)))
        assertFalse(VideoStart.isVideo(padded(matroska("matroska") + session.toByteArray())))
        assertFalse(VideoStart.isVideo(padded("    free<mpd xmlns=\"urn:mpeg:dash:schema:mpd:2011\">".toByteArray())))
        assertFalse("a box of a size no such box has", VideoStart.isVideo(padded("    free".toByteArray())))
        assertFalse("a picture", VideoStart.isVideo(padded(hex("00 00 00 0C") + "ftypjp2 ".toByteArray())))
    }

    @Test
    fun whatAPlayerWouldOnlyGuessAtIsTurnedAway() {
        assertFalse("a header that names nothing known", VideoStart.isVideo(padded(matroska("mystery!"))))
        assertFalse("a header that is longer than what is there", VideoStart.isVideo(matroska("matroska").copyOf(20)))
        assertFalse("a header of no length", VideoStart.isVideo(padded(hex("1A 45 DF A3 80"))))
        assertFalse("three packets, then text", VideoStart.isVideo(packets(188, 0, count = 3) + ByteArray(4096) { 0x41 }))
        assertFalse("too few packets to tell", VideoStart.isVideo(packets(188, 0, count = 10)))
        assertFalse("RIFF, but sound", VideoStart.isVideo(padded("RIFF".toByteArray() + hex("24 5A 3B 2C") + "WAVEfmt ".toByteArray())))
        assertFalse("an MP4 box that is not a start", VideoStart.isVideo(padded(hex("00 00 00 18") + "skip".toByteArray())))
    }

    @Test
    fun aFileFromThisDeviceIsKeptFromBeingAListOfAddresses() {
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nhttps://example.com/a.ts\n"
        val manifest = "<?xml version=\"1.0\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" profiles=\"urn:mpeg:dash:profile:isoff-live:2011\">"
        val session = "v=0\no=- 0 0 IN IP4 203.0.113.9\nc=IN IP4 203.0.113.9\nm=video 5004 RTP/AVP 96\n"
        for (text in listOf(playlist, manifest, session)) {
            assertTrue(text.take(12), VideoStart.readsAsList(text.toByteArray()))
            assertTrue(text.take(12) + " (with nothing behind it)", VideoStart.readsAsList(padded(text.toByteArray())))
        }
        // Music and pictures are no videos, and no such lists either; nor is text that names no addresses.
        assertFalse("MP3", VideoStart.readsAsList(padded("ID3".toByteArray() + hex("04 00 00 00 00 21 76"))))
        assertFalse("FLAC", VideoStart.readsAsList(padded("fLaC".toByteArray() + hex("00 00 00 22"))))
        assertFalse("JPEG", VideoStart.readsAsList(padded(hex("FF D8 FF E0 00 10") + "JFIF".toByteArray())))
        assertFalse("MP4", VideoStart.readsAsList(padded(hex("00 00 00 20") + "ftypisom".toByteArray())))
        assertFalse("text", VideoStart.readsAsList("Once upon a time there was a video.".toByteArray()))
        // A player reads a beginning as text up to its first zero byte: what stands behind one is not read so.
        assertFalse(VideoStart.readsAsList(padded(matroska("matroska") + session.toByteArray())))
        assertFalse(VideoStart.readsAsList(ByteArray(0)))
    }

    @Test
    fun onlyTheBeginningIsRead() {
        val all = ByteArray(3 * VideoStart.HEAD) { (it % 251).toByte() }
        assertArrayEquals(all.copyOf(VideoStart.HEAD), VideoStart.head(all.inputStream()))
        assertEquals(10, VideoStart.head(ByteArray(10).inputStream()).size)
        // What comes in a few bytes at a time is read on until there is enough.
        val slow = object : java.io.InputStream() {
            var at = 0
            override fun read(): Int = if (at < all.size) all[at++].toInt() and 0xFF else -1
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                if (at >= all.size) return -1
                val take = minOf(7, count, all.size - at)
                all.copyInto(buffer, offset, at, at + take)
                at += take
                return take
            }
        }
        assertArrayEquals(all.copyOf(VideoStart.HEAD), VideoStart.head(slow))
    }
}
