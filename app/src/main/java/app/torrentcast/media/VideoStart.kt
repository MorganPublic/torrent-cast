package app.torrentcast.media

import java.io.InputStream

/**
 * Whether a file begins as a video does.
 *
 * A torrent's video is taken by the ending of its name, and its bytes come from strangers. A player that
 * tells from the bytes themselves what it has been given (Kodi does) can be handed text that it takes for a
 * list of addresses, and it then fetches them from the TV: over the home network's own internet address,
 * which no VPN on this device hides. So what goes to such a player from a torrent has to begin as one of the
 * forms does that a torrent's video can have, and in the way such a player itself is sure of them. A list of
 * addresses, and any other text, does not.
 *
 * Each form is held to what FFmpeg (which Kodi plays with) takes for a certain match of it, so that nothing
 * that reads text out of the same bytes can be the better match. A video that begins in an unusual way is
 * turned away with the rest: that is the price.
 */
object VideoStart {
    /** How much of a file's beginning is looked at (of a shorter file: all of it). */
    const val HEAD = 8192

    /** The beginning of a file, as [isVideo] wants it. */
    fun head(input: InputStream): ByteArray {
        val buffer = ByteArray(HEAD)
        var have = 0
        while (have < buffer.size) {
            val got = input.read(buffer, have, buffer.size - have)
            if (got < 0) break
            have += got
        }
        return buffer.copyOf(have)
    }

    fun isVideo(head: ByteArray): Boolean =
        !listsAddresses(head) &&
            (matroska(head) || mp4(head) || avi(head) || flv(head) || asf(head) || mpeg(head) || transport(head))

    /**
     * Whether a player that goes by a file's bytes can take this beginning for a list of addresses to fetch.
     * For a file from this device that is not checked as a torrent's is ([isVideo]): music and pictures are
     * such files, too. FFmpeg, which Kodi plays with, reads a beginning as text up to its first zero byte, and
     * no further: a video, a piece of music or a picture has one within its first few bytes.
     */
    fun readsAsList(head: ByteArray): Boolean {
        val end = head.indexOf(0.toByte()).let { if (it < 0) head.size else it }
        return listsAddresses(head.copyOf(end))
    }

    /** What marks the three kinds of text a player fetches addresses from: a playlist, a manifest, a session description. */
    private fun listsAddresses(b: ByteArray): Boolean =
        holds(b, "#EXTM3U") || holds(b, "<MPD", anyCase = true) || holds(b, "c=IN IP")

    /** Matroska and WebM: the header's own length is given, and the header names one of the two. */
    private fun matroska(b: ByteArray): Boolean {
        if (!bytes(b, 0, 0x1A, 0x45, 0xDF, 0xA3) || b.size < 6) return false
        // A number as these files write one: the leading zero bits of its first byte say how many bytes follow.
        var total = b[4].toLong() and 0xFF
        var size = 1
        var mask = 0x80L
        while (size <= 8 && total and mask == 0L) {
            size++
            mask = mask shr 1
        }
        if (size > 8 || 4 + size > b.size) return false
        total = total and (mask - 1)
        for (n in 1 until size) total = (total shl 8) or (b[4 + n].toLong() and 0xFF)
        val from = 4 + size
        if (total !in 1..MAX_HEADER || from + total > b.size) return false
        val until = from + total.toInt()
        return holds(b, "matroska", from, until) || holds(b, "webm", from, until)
    }

    /** MP4 and QuickTime: the first box is one a video file starts with, of a size such a box has. */
    private fun mp4(b: ByteArray): Boolean {
        if (b.size < 12) return false
        val size = number(b, 0)
        return when {
            word(b, 4, "ftyp") -> size in 8..1024 && listOf("jp2 ", "jpx ", "jxl ").none { word(b, 8, it) }  // not a picture
            word(b, 4, "moov") || word(b, 4, "mdat") -> size == 0L || size == 1L || size >= 8
            word(b, 4, "wide") || word(b, 4, "free") || word(b, 4, "pnot") -> size in 8 until (1L shl 24)
            else -> false
        }
    }

    private fun avi(b: ByteArray): Boolean = word(b, 0, "RIFF") && (word(b, 8, "AVI ") || word(b, 8, "AVIX"))

    private fun flv(b: ByteArray): Boolean {
        if (!word(b, 0, "FLV") || b.size < 9) return false
        val body = number(b, 5)
        return (b[3].toInt() and 0xFF) < 5 && b[5].toInt() == 0 && body > 8 && body + 100 < b.size
    }

    /** Windows Media. */
    private fun asf(b: ByteArray): Boolean =
        bytes(b, 0, 0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11, 0xA6, 0xD9, 0x00, 0xAA, 0x00, 0x62, 0xCE, 0x6C)

    /** MPEG-1 and MPEG-2 as a file: a pack, or a picture sequence. Its first byte is zero, so no text starts there. */
    private fun mpeg(b: ByteArray): Boolean = bytes(b, 0, 0x00, 0x00, 0x01, 0xBA) || bytes(b, 0, 0x00, 0x00, 0x01, 0xB3)

    /** MPEG-2 as it is broadcast: packets of one length, each with its mark, for as far as is looked. */
    private fun transport(b: ByteArray): Boolean = packets(b, 188, 0) || packets(b, 192, 4)

    private fun packets(b: ByteArray, length: Int, first: Int): Boolean {
        var count = 0
        var at = first
        while (at + 4 <= b.size) {
            if ((b[at].toInt() and 0xFF) != 0x47 || (b[at + 3].toInt() and 0x30) == 0) return false
            count++
            at += length
        }
        return count >= MIN_PACKETS
    }

    private fun bytes(b: ByteArray, offset: Int, vararg wanted: Int): Boolean =
        offset + wanted.size <= b.size && wanted.indices.all { (b[offset + it].toInt() and 0xFF) == wanted[it] }

    private fun word(b: ByteArray, offset: Int, wanted: String): Boolean =
        offset + wanted.length <= b.size && wanted.indices.all { b[offset + it] == wanted[it].code.toByte() }

    /** Four bytes as a number, the first the largest; -1 when they are not there. */
    private fun number(b: ByteArray, offset: Int): Long {
        if (offset + 4 > b.size) return -1
        var value = 0L
        for (n in 0 until 4) value = (value shl 8) or (b[offset + n].toLong() and 0xFF)
        return value
    }

    private fun holds(b: ByteArray, wanted: String, from: Int = 0, until: Int = b.size, anyCase: Boolean = false): Boolean {
        for (start in from..until - wanted.length) {
            if (wanted.indices.all { same(b[start + it], wanted[it], anyCase) }) return true
        }
        return false
    }

    private fun same(byte: Byte, letter: Char, anyCase: Boolean): Boolean {
        val code = byte.toInt() and 0xFF
        return code == letter.code || (anyCase && code < 128 && code.toChar().equals(letter, ignoreCase = true))
    }

    private const val MAX_HEADER = 256L  // of a Matroska file; the ones that are made are some 40 bytes
    private const val MIN_PACKETS = 20   // of a broadcast stream, in a row from its very start
}
