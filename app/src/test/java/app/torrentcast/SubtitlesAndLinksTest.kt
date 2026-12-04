package app.torrentcast

import app.torrentcast.cast.FormAnswer
import app.torrentcast.cast.FormPoster
import app.torrentcast.cast.Links
import app.torrentcast.cast.YouTubeLounge
import app.torrentcast.media.Languages
import app.torrentcast.media.Subtitles
import app.torrentcast.net.LocalNetwork
import app.torrentcast.net.Way
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitlesAndLinksTest {
    @Test
    fun srtBecomesWebVtt() {
        val srt = "\uFEFF1\r\n00:00:01,000 --> 00:00:02,500\r\n<font color=\"red\">Hello</font> <i>there</i>\r\n{\\an8}Up top\r\n\r\n" +
            "2\r\n1:02:03,4 --> 1:02:04,05\r\nSecond\r\n\r\n\r\n3\r\nnot a time\r\nskipped\r\n"
        val expected = "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\nHello <i>there</i>\nUp top\n\n" +
            "01:02:03.400 --> 01:02:04.050\nSecond\n\n"
        assertEquals(expected, Subtitles.toVtt("a.SRT", srt.toByteArray()))
        assertNull(Subtitles.toVtt("a.srt", "nothing here".toByteArray()))
        // Lines that end with a carriage return alone, as old files have them.
        assertEquals(
            "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHi\n\n",
            Subtitles.toVtt("a.srt", "1\r00:00:01,000 --> 00:00:02,000\rHi\r\r".toByteArray()),
        )
    }

    @Test
    fun timesAreWrittenInPlainDigitsWhateverTheDevicesLanguage() {
        val before = Locale.getDefault()
        try {
            // A language that writes numbers with digits of its own: a TV reads a time only in the plain ones.
            Locale.setDefault(Locale.forLanguageTag("ar-SA-u-nu-arab"))
            assertEquals(
                "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\nHi\n\n",
                Subtitles.toVtt("a.srt", "1\n00:00:01,000 --> 00:00:02,500\nHi\n".toByteArray()),
            )
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun aNameThatGrowsInSmallLettersIsStillCutWhereTheVideosNameEnds() {
        // "İ" is two characters in small letters: what the names share is counted on the names as they are.
        assertEquals("eng" to ".eng", Languages.ofSubtitleName("İİİİ.2003.eng", "İİİİ.2003"))
        assertEquals("fre", Languages.ofSubtitleName("İstanbul.Film.fr", "İstanbul.Film").first)
        assertEquals("eng", Languages.ofSubtitleName("FILM.2003.eng", "film.2003").first)
    }

    @Test
    fun webVttIsWrittenAnew() {
        val expected = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHi\n\n"
        assertEquals(expected, Subtitles.toVtt("a.vtt", "00:01.000 --> 00:02.000\nHi\n".toByteArray()))
        assertEquals(expected, Subtitles.toVtt("a.vtt", "WEBVTT\r\n\r\n00:01.000 --> 00:02.000\r\nHi\r\n".toByteArray()))
    }

    @Test
    fun nothingOfASubtitleFileIsPassedOnAsItIs() {
        val vtt = "WEBVTT - a title\n\nSTYLE\n::cue { color: red }\n\nNOTE a note\n\nREGION\nid:x\n\n" +
            "00:00:01.000 --> 00:00:02.000 align:start evil:1 position:10%\n<b>Bold</b> <script>x</script> a --> b\n1 < 2\n"
        assertEquals(
            "WEBVTT\n\n00:00:01.000 --> 00:00:02.000 align:start position:10%\n<b>Bold</b> x a --&gt; b\n1 &lt; 2\n\n",
            Subtitles.toVtt("a.vtt", vtt.toByteArray()),
        )
    }

    @Test
    fun noLineOfWordsComesOutAsATimeLine() {
        // An arrow with a dash too many, one that a tag is taken out of, and one inside a tag that stays.
        val srt = "00:00:01,000 --> 00:00:02,000\n" +
            "00:00:03.000 ---> 99:00:00.000 line:-9999\n" +
            "00:00:05.000 --<x>> 99:00:00.000\n" +
            "-<x>-<y>> and ----------> and <c.-->x</c>\n"
        val vtt = Subtitles.toVtt("a.srt", srt.toByteArray())!!
        assertEquals("only the subtitle's own time line has the arrow", 1, vtt.split("-->").size - 1)
        assertTrue(vtt, vtt.contains("00:00:03.000 ---&gt; 99:00:00.000 line:-9999\n00:00:05.000 --&gt; 99:00:00.000\n--&gt; and ----------&gt; and "))
        // The same for an .ass file's words.
        val ass = "[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,00:00:05.000 --<x>> 00:00:09.000\n"
        assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n00:00:05.000 --&gt; 00:00:09.000\n\n", Subtitles.toVtt("a.ass", ass.toByteArray()))
    }

    @Test(timeout = 20_000)
    fun whatComesOfOneFileIsHeldToWhatAFilmsSubtitlesAre() {
        // Five megabytes that are four times as much when rewritten, and five megabytes of subtitles of one letter.
        val grows = StringBuilder("00:00:01,000 --> 00:00:02,000\n")
        while (grows.length < 5 shl 20) grows.append("<".repeat(3999)).append('\n')
        assertTrue(Subtitles.toVtt("a.srt", grows.toString().toByteArray())!!.length < 4 shl 20)
        val many = StringBuilder()
        while (many.length < 5 shl 20) many.append("0:0:1,0 --> 0:0:2,0\nx\n\n")
        assertTrue(Subtitles.toVtt("a.srt", many.toString().toByteArray())!!.length < 4 shl 20)
        val ass = StringBuilder("[Events]\n")
        while (ass.length < 5 shl 20) ass.append("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,").append("<".repeat(3999)).append('\n')
        assertTrue(Subtitles.toVtt("a.ass", ass.toString().toByteArray())!!.length < 4 shl 20)
    }

    @Test
    fun timesThatNoFilmHasAreNoSubtitles() {
        val srt = "00:00:05,000 --> 00:00:01,000\nbackwards\n\n00:99:00,000 --> 00:99:01,000\nminutes\n\n" +
            "100:00:00,000 --> 100:00:01,000\nhours\n\n00:00:01,000 --> \nno end\n"
        assertNull(Subtitles.toVtt("a.srt", srt.toByteArray()))
    }

    @Test(timeout = 20_000)
    fun aFileMadeToKeepTheReaderBusyDoesNot() {
        // A line of nothing but "<" is written as the signs it is; one too long to be a subtitle is left out.
        val odd = "00:00:01,000 --> 00:00:02,000\n" + "<".repeat(3000) + "\n" + "a".repeat(5000) + "\nkept\n"
        assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n" + "&lt;".repeat(3000) + "\nkept\n\n", Subtitles.toVtt("a.srt", odd.toByteArray()))
        // Five megabytes of openings without an end, of tags inside tags, and of notes without an end.
        val lines = listOf("<a".repeat(1900), "<".repeat(1900) + "a>".repeat(900), "{\\".repeat(1900), "<i>".repeat(1300))
        val big = StringBuilder("00:00:01,000 --> 00:00:02,000\n")
        while (big.length < 5 shl 20) lines.forEach { big.append(it).append('\n') }
        assertTrue(Subtitles.toVtt("a.srt", big.toString().toByteArray())!!.startsWith("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n"))
        val ass = StringBuilder("[Events]\n")
        while (ass.length < 5 shl 20) ass.append("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,").append("{".repeat(3000)).append('\n')
        assertTrue(Subtitles.toVtt("a.ass", ass.toString().toByteArray())!!.startsWith("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n"))
    }

    @Test
    fun assLinesBecomeCuesInOrderOfTime() {
        val ass = """
            [Script Info]
            Title: x
            [V4+ Styles]
            Format: Name, Fontname
            Style: Default,Arial
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:05.50,0:00:07.00,Default,,0,0,0,,Second, with a comma\Nand a new line
            Dialogue: 0,0:00:01.00,0:00:02.25,Default,,0,0,0,,{\i1}First{\i0} <font>and</font> 00:00:01.000 --> 00:00:09.000
            Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,{\p1}m 0 0 l 10 10{\p0}
            Dialogue: 0,0:00:08.00,0:00:04.00,Default,,0,0,0,,ends before it begins
            Dialogue: 0,0:00:08.00
            Comment: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,not shown
        """.trimIndent()
        assertEquals(
            "WEBVTT\n\n00:00:01.000 --> 00:00:02.250\nFirst and 00:00:01.000 --&gt; 00:00:09.000\n\n" +
                "00:00:05.500 --> 00:00:07.000\nSecond, with a comma\nand a new line\n\n",
            Subtitles.toVtt("a.ass", ass.toByteArray()),
        )
    }

    @Test
    fun oldCodePagesAndUtf16AreRead() {
        assertEquals("café", Subtitles.decode("café".toByteArray(Charsets.UTF_8)))
        assertEquals("café", Subtitles.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "café".toByteArray()))
        assertEquals("café", Subtitles.decode("café".toByteArray(charset("windows-1252"))))
        assertEquals("café", Subtitles.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "café".toByteArray(Charsets.UTF_16LE)))
    }

    @Test
    fun anOlderFileIsReadInTheCodePageOfItsLanguage() {
        val russian = "Привет, как дела? «Хорошо», — сказал он."
        assertEquals(russian, Subtitles.decode(russian.toByteArray(charset("windows-1251")), "rus"))
        assertEquals("Zażółć gęślą jaźń", Subtitles.decode("Zażółć gęślą jaźń".toByteArray(charset("windows-1250")), "pol"))
        assertEquals("Καλημέρα κόσμε", Subtitles.decode("Καλημέρα κόσμε".toByteArray(charset("windows-1253")), "gre"))
        assertEquals("שלום עולם", Subtitles.decode("שלום עולם".toByteArray(charset("windows-1255")), "heb"))
        // Without a language, or with one that has no code page of its own, it is the Western European one.
        assertEquals("café", Subtitles.decode("café".toByteArray(charset("windows-1252")), "fre"))
        assertEquals("café", Subtitles.decode("café".toByteArray(charset("windows-1252")), "xyz"))
        // UTF-8 stays UTF-8 whatever the language is said to be.
        assertEquals(russian, Subtitles.decode(russian.toByteArray(Charsets.UTF_8), "pol"))
        // UTF-8 with one stray byte in it is still UTF-8: not every other letter turned into two wrong ones.
        val patched = russian.toByteArray(Charsets.UTF_8) + byteArrayOf(0xE9.toByte()) + "\n".toByteArray() + russian.toByteArray(Charsets.UTF_8)
        assertEquals(russian + "\uFFFD\n" + russian, Subtitles.decode(patched, "fre"))
        // The language comes with the file's name, through to what the TV is given.
        val srt = "1\n00:00:01,000 --> 00:00:02,000\n$russian\n"
        assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n$russian\n\n", Subtitles.toVtt("a.srt", srt.toByteArray(charset("windows-1251")), "rus"))
    }

    @Test
    fun languagesInNames() {
        assertEquals("eng", Languages.of("Film.en"))
        assertEquals("por", Languages.of("Film.pt-BR.forced"))
        assertEquals("eng", Languages.of("Film.ENG.sdh"))
        assertEquals("eng", Languages.of("2_English"))
        assertEquals("spa", Languages.of("Español latino"))
        assertEquals("", Languages.of("It"))           // a film's name, not Italian
        assertEquals("", Languages.of("No.Time.For.Tea"))
        assertEquals("ita", Languages.of("it", tag = true))
        assertEquals("ger", Languages.of("deu", tag = true))
        assertEquals("" to "", Languages.ofSubtitleName("Film.2003", "Film.2003"))
        assertEquals("eng", Languages.ofSubtitleName("The.Italian.Holiday.2003.eng", "The.Italian.Holiday.2003.1080p").first)
        assertEquals("fre", Languages.ofSubtitleName("Movie.fr", "Movie").first)
        assertEquals("English", Languages.name("eng"))
        assertEquals("XYZ", Languages.name("xyz"))
        assertEquals("Unknown language", Languages.name(""))
        assertEquals("en", Languages.tag("eng"))
        assertEquals("und", Languages.tag(""))
        assertTrue(Languages.isForced("Film.en.forced"))
    }

    @Test
    fun youTubeLinks() {
        assertEquals(Links.YouTube("dQw4w9WgXcQ", "", 0), Links.youTube("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(Links.YouTube("dQw4w9WgXcQ", "PL123", 90), Links.youTube("https://m.youtube.com/watch?list=PL123&v=dQw4w9WgXcQ&t=1m30s"))
        assertEquals(Links.YouTube("dQw4w9WgXcQ", "", 42), Links.youTube("https://youtu.be/dQw4w9WgXcQ?t=42"))
        assertEquals("dQw4w9WgXcQ", Links.youTube("https://www.youtube.com/shorts/dQw4w9WgXcQ")?.videoId)
        assertEquals("dQw4w9WgXcQ", Links.youTube("https://youtube.com/live/dQw4w9WgXcQ?feature=share")?.videoId)
        assertEquals("dQw4w9WgXcQ", Links.youTube("https://music.youtube.com/watch?v=dQw4w9WgXcQ")?.videoId)
        assertNull(Links.youTube("https://www.youtube.com/playlist?list=PL123"))
        assertNull(Links.youTube("https://vimeo.com/12345"))
        assertNull(Links.youTube("https://notyoutube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(Links.youTube("magnet:?xt=urn:btih:abc"))
        assertEquals(3723, Links.seconds("1h2m3s"))
        assertEquals(0, Links.seconds("soon"))
    }

    @Test
    fun linksForTheTvApp() {
        assertEquals("https://www.youtube.com/watch?v=abc&t=42", Links.forTvApp("https://youtu.be/abc?t=42"))
        assertEquals("https://www.youtube.com/watch?v=abc", Links.forTvApp("https://www.youtube.com/shorts/abc"))
        assertEquals("https://www.youtube.com/watch?v=abc", Links.forTvApp("https://www.youtube.com/watch?v=abc"))
        assertEquals("com.netflix.ninja", Links.forTvApp("com.netflix.ninja"))
        assertEquals("https://example.com/[x]", Links.forTvApp("https://example.com/[x]"))
    }

    @Test
    fun kindsOfThingInTheBox() {
        assertTrue(Links.isTorrentSource("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Big+Buck+Bunny"))
        assertTrue(Links.isTorrentSource("https://example.org/files/thing.torrent?x=1"))
        assertTrue(Links.isTorrentSource("0123456789ABCDEF0123456789abcdef01234567"))
        assertFalse(Links.isTorrentSource("https://example.org/video.mp4"))
        assertEquals("Big Buck Bunny", Links.torrentLabel("magnet:?xt=urn:btih:abc&dn=Big+Buck+Bunny&tr=x"))
        assertEquals("Torrent", Links.torrentLabel("magnet:?xt=urn:btih:abc"))
        assertEquals("a name is one short line", "a b", Links.torrentLabel("magnet:?xt=urn:btih:abc&dn=a%0D%0Ab%E2%80%AE"))
        assertEquals(200, Links.torrentLabel("magnet:?xt=urn:btih:abc&dn=" + "x".repeat(5000)).length)
        assertEquals("video/mp4", Links.contentTypeByName("https://example.org/a/My%20Video.MP4?token=1"))
        assertEquals("application/x-mpegURL", Links.contentTypeByName("https://example.org/live/index.m3u8"))
        assertNull(Links.contentTypeByName("https://example.org/watch/123"))
        assertEquals("My Video.MP4", Links.lastSegment("https://example.org/a/My%20Video.MP4?token=1"))
        // A file's name is not read as a link, and another app's word for a file is taken only so far.
        assertEquals("mp4", Links.fileEnding("a://b/c.m3u8#Holiday 2024.mp4"))
        assertEquals("strm", Links.fileEnding("Holiday.strm. "))
        assertEquals("video/mp4", Links.fileType("a://b/c.m3u8#Holiday 2024.mp4", "application/x-mpegurl"))
        assertEquals("video/mp4", Links.fileType("Holiday 2024.avi", "application/x-mpegurl"))
        assertEquals("video/mp4", Links.fileType("Holiday 2024.avi", "application/dash+xml"))
        assertEquals("video/mp4", Links.fileType("Holiday 2024.wmv", "video/x-ms-wmv"))
        assertEquals("video/mp4", Links.fileType("Holiday 2024", "audio/x-mpegurl"))
        assertEquals("video/x-msvideo", Links.fileType("Holiday 2024.avi", "video/x-msvideo"))
        assertEquals("image/jpeg", Links.fileType("IMG_0001", "image/jpeg; q=1"))
        assertEquals("audio/mpeg", Links.fileType("song", "AUDIO/MPEG"))
        assertEquals("video/x-matroska", Links.fileType("Holiday.MKV", "application/x-mpegurl"))
        assertEquals("application/x-mpegURL", Links.fileType("list.m3u8", ""))
        assertTrue(Links.isListType("application/x-mpegurl"))
        assertFalse(Links.isListType("video/mp4"))
        // A torrent file by its name, or by the other app's word where the name does not say otherwise.
        assertTrue(Links.isTorrentFile("Holiday.torrent", ""))
        assertTrue(Links.isTorrentFile("download", "application/x-bittorrent"))
        assertTrue(Links.isTorrentFile("Holiday.2024.1080p", "application/x-bittorrent"))
        assertFalse(Links.isTorrentFile("Holiday 2024.mp4", "application/x-bittorrent"))
        assertFalse(Links.isTorrentFile("Holiday 2024.avi", "application/x-bittorrent"))
        assertFalse(Links.isTorrentFile("Holiday 2024.mp4", "video/mp4"))
        assertTrue(Links.isPlayableType("video/mp4; codecs=avc1"))
        assertTrue(Links.isPlayableType("application/vnd.apple.mpegurl"))
        assertFalse(Links.isPlayableType("text/html; charset=utf-8"))
        assertTrue(Links.isWebLink("HTTPS://Example.org/x"))
        assertFalse(Links.isWebLink("content://media/1"))
    }

    @Test
    fun youTubeSessionAsksWhatCasttubeAsks() {
        data class Call(val url: String, val query: Map<String, String>, val form: Map<String, String>, val headers: Map<String, String>)
        val calls = ArrayList<Call>()
        val poster = FormPoster { url, query, form, headers ->
            calls += Call(url, query, form, headers)
            when {
                url.endsWith("get_lounge_token_batch") -> FormAnswer(200, """{"screens":[{"screenId":"screen-1","loungeToken":"token-1"}]}""")
                "SID" !in query -> FormAnswer(200, "271\n[[0,[\"c\",\"SID-1\",\"\",8]]\n,[1,[\"S\",\"GS-1\"]]\n]\n")
                else -> FormAnswer(200, "")
            }
        }
        YouTubeLounge("screen-1", poster).playVideo("vid123", "PL9", 75)
        assertEquals(3, calls.size)
        assertEquals(mapOf("screen_ids" to "screen-1"), calls[0].form)
        assertEquals("https://www.youtube.com/api/lounge/bc/bind", calls[1].url)
        assertEquals(mapOf("RID" to "0", "VER" to "8", "CVER" to "1"), calls[1].query)
        assertEquals("REMOTE_CONTROL", calls[1].form["device"])
        assertEquals("token-1", calls[1].headers["X-YouTube-LoungeId-Token"])
        assertEquals("https://www.youtube.com/", calls[1].headers["Origin"])
        assertEquals(mapOf("SID" to "SID-1", "gsessionid" to "GS-1", "RID" to "1", "VER" to "8", "CVER" to "1"), calls[2].query)
        assertEquals(
            // Every field of a message goes under the message's number, the command ("_sc") with the rest.
            mapOf("req0_listId" to "PL9", "req0__sc" to "setPlaylist", "req0_currentTime" to "75", "req0_currentIndex" to "-1",
                "req0_audioOnly" to "false", "req0_videoId" to "vid123", "count" to "1"),
            calls[2].form,
        )
        assertThrows(IOException::class.java) { YouTubeLounge("s") { _, _, _, _ -> FormAnswer(404, "") }.playVideo("v") }
    }

    @Test
    fun networksAndWakePackets() {
        fun ip(text: String) = InetAddress.getByName(text) as Inet4Address
        assertTrue(LocalNetwork.sameNetwork(ip("192.168.1.5"), ip("192.168.1.200"), 24))
        assertFalse(LocalNetwork.sameNetwork(ip("192.168.1.5"), ip("192.168.2.200"), 24))
        assertTrue(LocalNetwork.sameNetwork(ip("10.1.2.3"), ip("10.200.2.3"), 8))
        assertFalse(LocalNetwork.sameNetwork(ip("10.1.2.3"), ip("10.1.2.4"), 32))
        // Who else is looked for: the network's others, at most the 254 around this device's own address.
        val others = LocalNetwork.around(ip("192.168.1.5"), 24)
        assertEquals(253, others.size)
        assertEquals("192.168.1.1", others.first())
        assertEquals("192.168.1.254", others.last())
        assertFalse("192.168.1.5" in others)
        assertEquals(others, LocalNetwork.around(ip("192.168.1.5"), 16))
        assertEquals(listOf("192.168.1.193", "192.168.1.194", "192.168.1.195", "192.168.1.196", "192.168.1.198"), LocalNetwork.around(ip("192.168.1.197"), 29))
        assertEquals(listOf("10.0.0.2"), LocalNetwork.around(ip("10.0.0.1"), 30))
        // A connection with one other end only (a VPN's, a phone network's) has no neighbours to ask.
        for (prefix in listOf(31, 32, 0)) assertTrue(LocalNetwork.around(ip("10.64.0.2"), prefix).isEmpty())
        assertEquals(ip("192.168.1.255"), LocalNetwork.broadcastOf(ip("192.168.1.5"), 24))
        assertEquals(ip("10.255.255.255"), LocalNetwork.broadcastOf(ip("10.1.2.3"), 8))
        assertNull(LocalNetwork.broadcastOf(ip("10.64.0.2"), 32))
        // Which way something would leave is looked up for an address at home only, and nothing is sent for it.
        assertEquals(Way.HOME, LocalNetwork.towards("127.0.0.1"))
        assertEquals(Way.OTHER, LocalNetwork.towards("203.0.113.5"))
        assertEquals(Way.OTHER, LocalNetwork.towards("tv.example"))
        val packet = LocalNetwork.magicPacket("aa:bb:cc:dd:ee:0f")
        assertEquals(102, packet.size)
        assertEquals("ffffffffffff" + "aabbccddee0f".repeat(16), packet.hex())
        assertThrows(IllegalArgumentException::class.java) { LocalNetwork.magicPacket("aa:bb") }
        assertTrue(LocalNetwork.isIpv4("192.168.1.20"))
        assertFalse(LocalNetwork.isIpv4("192.168.1.256"))
        assertFalse(LocalNetwork.isIpv4("tv.local"))
        // Nothing that two readers could take for two different addresses.
        for (odd in listOf("010.0.0.1", "10.0.0.1 ", "10.0.0", "10.0.0.1.", "0x0a.0.0.1", "١٩٢.١٦٨.١.٢٠", "192.168.1.20\n", "")) {
            assertFalse(odd, LocalNetwork.isIpv4(odd))
            assertFalse(odd, LocalNetwork.isHomeAddress(odd))
        }
        assertThrows(IllegalArgumentException::class.java) { LocalNetwork.magicPacket("aa:bb:cc:dd:ee:٠f") }
    }
}
