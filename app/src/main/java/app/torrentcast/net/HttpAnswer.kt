package app.torrentcast.net

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException

/** What came back is not an HTTP answer, or is more of one than is taken. */
class NotHttpException : IOException("not an HTTP answer")

/** All that a stream holds, when that is no more than [most] bytes; an IOException when it is more. */
fun InputStream.readAtMost(most: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    val block = ByteArray(8192)
    while (true) {
        val more = read(block)
        if (more < 0) break
        if (bytes.size() + more > most) throw IOException("the answer is larger than one of its kind can be")
        bytes.write(block, 0, more)
    }
    return bytes.toByteArray()
}

/**
 * One HTTP answer, read by hand off a socket to a device on the home network (Kodi, a Cast device's own page).
 * What answers is not trusted to be what it should be: its answer is given a size it may not go beyond, and
 * with [Timed] a time. An answer that is cut short is an EOFException.
 */
object HttpAnswer {
    private const val MAX_LINE = 8_192
    private const val MAX_HEADERS = 100

    /** The status code and the body. [most]: the largest body that is taken, in bytes. */
    fun read(input: InputStream, most: Int): Pair<Int, ByteArray> {
        val code = line(input).takeIf { it.startsWith("HTTP/") }?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: throw NotHttpException()
        var length = -1
        var chunked = false
        var headers = 0
        while (true) {
            val header = line(input)
            if (header.isEmpty()) break
            if (++headers > MAX_HEADERS) throw NotHttpException()
            val value = header.substringAfter(':', "").trim()
            when (header.substringBefore(':').trim().lowercase()) {
                "content-length" -> length = value.toIntOrNull()?.takeIf { it in 0..most } ?: throw NotHttpException()
                "transfer-encoding" -> chunked = value.lowercase().contains("chunked")
            }
        }
        val body = when {
            chunked -> chunks(input, most)
            length >= 0 -> exactly(input, length)
            else -> rest(input, most)
        }
        return code to body
    }

    private fun line(input: InputStream): String {
        val bytes = ByteArrayOutputStream(64)
        while (true) {
            val next = input.read()
            if (next < 0) {
                if (bytes.size() == 0) throw EOFException("the connection ended before the answer was whole")
                break
            }
            if (next == '\n'.code) break
            if (bytes.size() >= MAX_LINE) throw NotHttpException()
            bytes.write(next)
        }
        return bytes.toString("ISO-8859-1").trimEnd('\r')
    }

    private fun exactly(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var got = 0
        while (got < count) {
            val more = input.read(bytes, got, count - got)
            if (more < 0) throw EOFException("the connection ended before the answer was whole")
            got += more
        }
        return bytes
    }

    private fun rest(input: InputStream, most: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val block = ByteArray(4096)
        while (true) {
            val more = input.read(block)
            if (more < 0) break
            if (bytes.size() + more > most) throw NotHttpException()
            bytes.write(block, 0, more)
        }
        return bytes.toByteArray()
    }

    private fun chunks(input: InputStream, most: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val size = line(input).substringBefore(';').trim().toIntOrNull(16) ?: throw NotHttpException()
            if (size == 0) break
            // Written so that a size near the largest number there is cannot slip past by wrapping around.
            if (size < 0 || size > most - bytes.size()) throw NotHttpException()
            bytes.write(exactly(input, size))
            line(input)  // the line end after each piece
        }
        return bytes.toByteArray()
    }

    /** An answer that keeps coming in dribbles gets no more time than one that does not come: reads end at [until] (System.nanoTime). */
    class Timed(input: InputStream, private val until: Long) : FilterInputStream(input) {
        private fun check() {
            if (System.nanoTime() - until > 0) throw SocketTimeoutException("the answer took too long")
        }

        override fun read(): Int {
            check()
            return super.read()
        }

        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            check()
            return super.read(bytes, offset, count)
        }
    }
}
