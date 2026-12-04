package app.torrentcast

import app.torrentcast.media.Probe
import app.torrentcast.media.Probe.Stream
import app.torrentcast.media.VideoPlan
import app.torrentcast.media.mostConverted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlanTest {
    private fun video(codec: String = "h264", pixels: String = "yuv420p", profile: String = "") =
        Stream(0, "video", codec, pixels = pixels, profile = profile)

    private fun sound(index: Int, codec: String, channels: Int, default: Boolean = false, language: String = "", title: String = "") =
        Stream(index, "audio", codec, channels, language = language, title = title, default = default)

    private fun text(index: Int, language: String = "", title: String = "", codec: String = "subrip", forced: Boolean = false, default: Boolean = false) =
        Stream(index, "subtitle", codec, language = language, title = title, forced = forced, default = default)

    private fun probe(vararg streams: Stream) = Probe(5400.0, streams.toList())

    @Test
    fun ffprobesReportIsRead() {
        val json = """{"streams":[
            {"index":0,"codec_name":"hevc","codec_type":"video","pix_fmt":"yuv420p10le","disposition":{"default":1,"attached_pic":0}},
            {"index":1,"codec_name":"dts","codec_type":"audio","channels":6,"disposition":{"default":1},"tags":{"language":"eng","title":"Surround"}},
            {"index":2,"codec_name":"aac","codec_type":"audio","channels":2,"disposition":{"default":0},"tags":{"LANGUAGE":"ger"}},
            {"index":3,"codec_name":"subrip","codec_type":"subtitle","disposition":{"default":0,"forced":1},"tags":{"language":"eng"}},
            {"index":4,"codec_name":"mjpeg","codec_type":"video","disposition":{"attached_pic":1}}
            ],"format":{"duration":"5400.25"}}"""
        val probe = Probe.parse(json)!!
        assertEquals(5400.25, probe.duration, 0.001)
        assertEquals("hevc", probe.video?.codec)
        assertEquals(listOf(1, 2), probe.sounds.map { it.index })
        assertEquals(6, probe.sound()?.channels)
        assertEquals("ger", probe.sounds[1].language)
        assertEquals("Surround", probe.sounds[0].title)
        assertTrue(probe.streams[3].forced)
        assertTrue("a cover picture is not the video", probe.streams[4].cover)
        assertNull(Probe.parse("{}"))
        assertNull(Probe.parse("not json"))
        assertNull(Probe.parse("""{"streams":[]}"""))
    }

    @Test
    fun aVideoATvPlaysIsLeftAsItIs() {
        assertNull(VideoPlan.arguments(probe(video(), sound(1, "aac", 2)), "Film.mkv"))
        assertNull(VideoPlan.arguments(probe(video("hevc"), sound(1, "eac3", 6)), "Film.mp4"))
        assertNull("AAC surround is left alone for a TV that plays it", VideoPlan.arguments(probe(video(), sound(1, "aac", 6)), "Film.mkv"))
        assertNull("no sound at all", VideoPlan.arguments(probe(video()), "Film.webm"))
        assertNull("nothing can be done without a picture", VideoPlan.arguments(probe(sound(0, "dts", 6)), "Film.mkv"))
    }

    @Test
    fun soundATvRefusesIsConvertedAndThePictureCopied() {
        val dts = VideoPlan.arguments(probe(video(), sound(1, "dts", 6, default = true)), "Film.mkv")!!
        assertEquals(
            listOf("-map", "0:0", "-c:v", "copy", "-map", "0:1", "-c:a", "ac3", "-b:a", "640k", "-sn", "-dn", "-map_chapters", "-1"),
            dts,
        )
        val wide = VideoPlan.arguments(probe(video(), sound(1, "truehd", 8)), "Film.mkv")!!
        assertTrue("7.1 becomes 5.1", wide.containsAll(listOf("-c:a", "ac3", "-ac", "6")))
        val two = VideoPlan.arguments(probe(video(), sound(1, "dts", 2)), "Film.mkv")!!
        assertEquals(listOf("-c:a", "aac", "-aac_coder", "fast", "-b:a", "192k"), two.subList(6, 12))
        assertFalse("-ac" in two)
    }

    @Test
    fun aacSurroundBecomesStereoOnlyForATvThatRefusesIt() {
        val film = probe(video(), sound(1, "aac", 6))
        assertTrue(VideoPlan.surroundAac(film))
        assertFalse(VideoPlan.surroundAac(probe(video(), sound(1, "aac", 2))))
        assertFalse(VideoPlan.surroundAac(probe(video(), sound(1, "ac3", 6))))
        val args = VideoPlan.arguments(film, "Film.mkv", stereoAac = true)!!
        assertEquals(listOf("-c:a", "aac", "-aac_coder", "fast", "-b:a", "192k", "-ac", "2"), args.subList(6, 14))
        assertNull(VideoPlan.arguments(probe(video(), sound(1, "ac3", 6)), "Film.mkv", stereoAac = true))
    }

    @Test
    fun anotherKindOfFileIsOnlyRepacked() {
        val args = VideoPlan.arguments(probe(video(), sound(1, "mp3", 2)), "Film.avi")!!
        assertEquals(listOf("-map", "0:0", "-c:v", "copy", "-map", "0:1", "-c:a", "copy", "-sn", "-dn", "-map_chapters", "-1"), args)
    }

    @Test
    fun theSoundThatPlaysIsTheDefaultOneUnlessAnotherIsChosen() {
        val film = probe(video(), sound(1, "ac3", 6, default = true), sound(2, "aac", 2), sound(3, "dts", 6))
        assertEquals(1, film.sound()?.index)
        assertNull("the first track, which is the default one, plays as it is", VideoPlan.arguments(film, "Film.mkv"))
        assertNull("choosing it changes nothing", VideoPlan.arguments(film, "Film.mkv", chosen = 1))
        val other = VideoPlan.arguments(film, "Film.mkv", chosen = 2)!!
        assertEquals(listOf("-map", "0:2", "-c:a", "copy"), other.subList(4, 8))
        val converted = VideoPlan.arguments(film, "Film.mkv", chosen = 3)!!
        assertEquals(listOf("-map", "0:3", "-c:a", "ac3"), converted.subList(4, 8))
        assertEquals("a track that is not there falls back to the default", 1, film.sound(9)?.index)
        assertNull("no track is marked: the first one plays", VideoPlan.arguments(probe(video(), sound(1, "aac", 2), sound(2, "ac3", 6)), "Film.mkv"))
    }

    @Test
    fun aDefaultTrackThatIsNotTheFirstIsNotLeftToTheTv() {
        // A TV's player starts the first sound track it can play, whatever the file marks as its main one.
        val film = probe(video(), sound(1, "ac3", 6), sound(2, "aac", 2, default = true))
        assertEquals(2, film.sound()?.index)
        val main = VideoPlan.arguments(film, "Film.mkv")!!
        assertEquals("the marked track alone is kept", listOf("-map", "0:0", "-c:v", "copy", "-map", "0:2", "-c:a", "copy"), main.subList(0, 8))
        val first = VideoPlan.arguments(film, "Film.mkv", chosen = 1)!!
        assertEquals("nor is the first one left to a TV that goes by the mark", listOf("-map", "0:1", "-c:a", "copy"), first.subList(4, 8))
        // A first track that a TV does not play: which one it starts in its place is not certain either.
        val skipped = probe(video(), sound(1, "dts", 6), sound(2, "ac3", 6, default = true))
        assertEquals(listOf("-map", "0:2", "-c:a", "copy"), VideoPlan.arguments(skipped, "Film.mkv")!!.subList(4, 8))
    }

    @Test
    fun aPictureATvMayNotShowIsNoticed() {
        assertTrue(VideoPlan.pictureOk(probe(video("hevc", "yuv420p10le"))))
        assertFalse("10-bit H.264", VideoPlan.pictureOk(probe(video("h264", "yuv420p10le"))))
        assertFalse(VideoPlan.pictureOk(probe(video("mpeg4"))))
        // The ffprobe inside the app names no pixel format (it has no video decoder): the profile tells it.
        for (profile in listOf("High 10", "High 10 Intra", "High 4:2:2", "High 4:4:4 Predictive", "CAVLC 4:4:4")) {
            assertFalse(profile, VideoPlan.pictureOk(probe(video("h264", pixels = "", profile = profile))))
        }
        for (profile in listOf("High", "Main", "Constrained Baseline", "")) {
            assertTrue(profile, VideoPlan.pictureOk(probe(video("h264", pixels = "", profile = profile))))
        }
        assertTrue("a Cast player shows 10-bit HEVC", VideoPlan.pictureOk(probe(video("hevc", pixels = "", profile = "Main 10"))))
        // As that ffprobe reports such a file.
        val report = """{"streams":[{"index":0,"codec_name":"h264","profile":"High 10","codec_type":"video"},
            {"index":1,"codec_name":"aac","profile":"LC","codec_type":"audio","channels":2}],"format":{"duration":"4.0"}}"""
        val read = Probe.parse(report)!!
        assertEquals("High 10", read.video!!.profile)
        assertFalse(VideoPlan.pictureOk(read))
    }

    @Test
    fun subtitleTracksAreNamed() {
        val tracks = VideoPlan.subtitles(
            probe(
                video(),
                text(2, "eng"),
                text(3, "eng", "English (SDH)"),
                text(4, "ger", "Forced", forced = true),
                text(5, "", "Signs"),
                text(6, "fre", codec = "hdmv_pgs_subtitle"),
                text(7, "xyz"),
                text(8, "und"),
            )
        )
        assertEquals(
            listOf("English", "English (English (SDH))", "German (forced)", "Signs", "French - picture-based", "XYZ", "Subtitles"),
            tracks.map { it.label },
        )
        assertEquals(listOf("eng", "eng", "ger", "", "fre", "xyz", ""), tracks.map { it.language })
        // A title in another writing is all that tells two tracks of one language apart: it is kept.
        val russian = VideoPlan.subtitles(probe(video(), text(2, "rus", "Форсированные"), text(3, "rus", "Полные"), text(4, "spa", "Español"), text(5, "chi", "简体")))
        assertEquals(listOf("Russian (Форсированные)", "Russian (Полные)", "Spanish", "Chinese (简体)"), russian.map { it.label })
        assertEquals(VideoPlan.INSIDE + 2, tracks[0].id)
        assertEquals(2, tracks[0].inside)
        assertTrue(tracks.all { it.vtt.isEmpty() })
        assertFalse(tracks[4].text)
        assertTrue(tracks[2].forced)
    }

    @Test
    fun theSubtitlesShownFromTheStartAreTheBestInTheWantedLanguage() {
        fun track(id: Int, language: String, forced: Boolean = false, inside: Int? = id, text: Boolean = true, default: Boolean = false) =
            SubtitleTrack(id, "t$id", language, forced, "", inside, text, default)

        assertEquals(2, VideoPlan.default(listOf(track(1, "ger"), track(2, "eng"), track(3, "eng", forced = true)), "eng"))
        assertEquals("a subtitle file wins from a track inside", 5, VideoPlan.default(listOf(track(4, "eng"), track(5, "eng", inside = null)), "eng"))
        assertEquals("the one marked as default", 7, VideoPlan.default(listOf(track(6, "eng"), track(7, "eng", default = true)), "eng"))
        assertEquals("one that names no language", 9, VideoPlan.default(listOf(track(8, "ger"), track(9, "")), "eng"))
        assertNull("all in another language", VideoPlan.default(listOf(track(1, "ger"), track(2, "xyz")), "eng"))
        assertNull("pictures cannot be shown", VideoPlan.default(listOf(track(1, "eng", text = false)), "eng"))
        assertNull("forced ones alone are not the film's subtitles", VideoPlan.default(listOf(track(1, "eng", forced = true)), "eng"))
        assertEquals(
            "one that could not be read out of the video is passed over",
            2,
            VideoPlan.default(listOf(track(1, "eng", default = true).copy(unreadable = true), track(2, "eng")), "eng"),
        )
        assertNull(VideoPlan.default(emptyList(), "eng"))
    }

    @Test
    fun soundTracksAreNamed() {
        assertEquals("English - AC-3 5.1", VideoPlan.soundLabel(sound(1, "ac3", 6, language = "eng"), 1))
        assertEquals("German - DTS 5.1 (Kinofassung)", VideoPlan.soundLabel(sound(2, "dts", 6, language = "ger", title = "Kinofassung"), 2))
        assertEquals("Track 3 - AAC stereo (Commentary)", VideoPlan.soundLabel(sound(3, "aac", 2, title = "Commentary"), 3))
        assertEquals("English - AAC stereo", VideoPlan.soundLabel(sound(1, "aac", 2, language = "eng", title = "English"), 1))
        assertEquals("Russian - AC-3 5.1 (Дубляж)", VideoPlan.soundLabel(sound(1, "ac3", 6, language = "rus", title = "Дубляж"), 1))
        assertEquals("Russian - AC-3 5.1 (Авторский (одноголосый))", VideoPlan.soundLabel(sound(2, "ac3", 6, language = "rus", title = "Авторский (одноголосый)"), 2))
        assertEquals("Spanish - AAC stereo", VideoPlan.soundLabel(sound(3, "aac", 2, language = "spa", title = "Español"), 3))
        assertEquals("Japanese - AAC stereo (日本語)", VideoPlan.soundLabel(sound(4, "aac", 2, language = "jpn", title = "日本語"), 4))
    }

    @Test
    fun whatAConversionMayWriteHasAnEnd() {
        val mb = 1L shl 20
        // A film of 4 GB and two hours: its own size twice over, and sound of 640 kbit/s for its length.
        val film = mostConverted(4096 * mb, 7200.0)
        assertTrue(film >= 4096 * mb + 7200 * 80_000L)
        assertTrue(film <= 2 * 4096 * mb + 800 * mb)
        // A small file that says it is a thousand hours long is not given a thousand hours' worth.
        assertEquals(mostConverted(30 * mb, 12 * 3600.0), mostConverted(30 * mb, 3_600_000.0))
        assertTrue(mostConverted(30 * mb, 3_600_000.0) < 5 * 1024 * mb)
        // One that does not say how long it is gets the same.
        assertEquals(mostConverted(30 * mb, 12 * 3600.0), mostConverted(30 * mb, 0.0))
        assertTrue(mostConverted(30 * mb, 300.0) < 200 * mb)
    }

    @Test
    fun aProgramsLinesAreReadWithAnEndToEach() {
        val read = ArrayList<String>()
        val printed = "one\r\n" + "x".repeat(50) + "\n\nlast"
        app.torrentcast.media.lines(printed.byteInputStream(), most = 10) { read += it }
        assertEquals(listOf("one", "x".repeat(10), "", "last"), read)
        assertTrue(VideoPlan.castFile("Film.MKV"))
        assertFalse(VideoPlan.castFile("film.avi"))
    }
}
