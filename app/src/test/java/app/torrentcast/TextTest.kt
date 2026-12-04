package app.torrentcast

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextTest {
    @Test
    fun aPageOfFixedWidthBecomesParagraphs() {
        val page = "A title\n\nThe first line of a paragraph\nand its second.\n\n   * one item\n     that goes on\n   * another\n\n" +
            "=".repeat(78) + "\n\n1. A part\n\nThe MIT License\n===============\n\n   (a) a term\n\nIts text.\n-----\nMore.\n"
        assertEquals(
            listOf(
                "A title", "The first line of a paragraph and its second.", "* one item that goes on", "* another", "",
                "1. A part", "The MIT License", "(a) a term", "Its text.", "More.",
            ),
            paragraphs(page),
        )
        assertEquals(emptyList<String>(), paragraphs(" \n\n"))
    }

    /** The list of licences that the app carries and shows: all of its parts are there, and none is one endless paragraph. */
    @Test
    fun theLicencesTheAppShowsAreAllThere() {
        val shown = paragraphs(File("src/main/assets/third-party-notices.txt").readText())
        assertEquals(7, shown.count { it.isEmpty() })
        val parts = shown.filterIndexed { index, _ -> index > 0 && shown[index - 1].isEmpty() }
        assertEquals(
            listOf(
                "1. libtorrent", "2. libtorrent4j", "3. Boost", "4. Apache License 2.0", "5. wireguard-go", "6. Go",
                "7. GNU Lesser General Public License, version 2.1 (FFmpeg)",
            ),
            parts,
        )
        assertTrue(shown.maxOf { it.length } < 3000)
        assertTrue(shown.any { it.startsWith("- FFmpeg 9.1") && "section 7" in it })
        assertTrue(shown.any { "END OF TERMS AND CONDITIONS" in it })
        // "(c)" at the start of a line is a term of a licence, (a) (b) (c); no line of a copyright notice begins so.
        assertTrue(shown.none { it.startsWith("(c) ") && it[4].isDigit() })
    }

    @Test
    fun aNameFromSomewhereElseIsOneShortLine() {
        assertEquals("a b", shownName("a\r\nb"))
        assertEquals("abc", shownName("  abc\u0000 "))
        assertEquals("the marks that turn the writing around are left out", "exe.txt", shownName("\u202Eexe.\u2066txt\u200F"))
        assertEquals(5, shownName("x".repeat(50), 5).length)
        assertEquals("half of a character is none", "", shownName("\uD83D"))
        assertEquals("\uD83D\uDE00", shownName("\uD83D\uDE00"))
        assertEquals("and a whole one is not cut in half", "ab", shownName("ab\uD83D\uDE00", 3))
    }

    @Test
    fun aFilesNameKeepsItsEndingWhenItIsCut() {
        assertEquals("Film.mkv", shownFileName("Film.mkv"))
        val cut = shownFileName("x".repeat(300) + ".mkv", 100)
        assertEquals(100, cut.length)
        assertTrue(cut.endsWith(".mkv"))
        assertEquals(100, shownFileName("x".repeat(300) + ".not-an-ending-at-all", 100).length)
        assertEquals("", shownFileName("\n"))
    }

    @Test
    fun bytesAsText() {
        assertEquals("00ff10", byteArrayOf(0, -1, 16).toHex())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc".toByteArray()))
    }
}
