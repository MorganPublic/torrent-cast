package app.torrentcast

import app.torrentcast.net.HttpAnswer
import app.torrentcast.net.NotHttpException
import app.torrentcast.net.readAtMost
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** What a device on the home network answers is read by hand, and is not trusted to be what it should be. */
class HttpAnswerTest {
    private fun read(text: String, most: Int = 1000): Pair<Int, String> =
        HttpAnswer.read(text.toByteArray(Charsets.ISO_8859_1).inputStream(), most).let { it.first to it.second.toString(Charsets.ISO_8859_1) }

    @Test
    fun anAnswerIsReadInEachOfItsThreeShapes() {
        assertEquals(200 to "hello", read("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello and more"))
        assertEquals(200 to "hello", read("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nhel\r\n2;x=y\r\nlo\r\n0\r\n\r\n"))
        assertEquals(404 to "gone", read("HTTP/1.0 404 Not Found\r\n\r\ngone"))
        assertEquals(204 to "", read("HTTP/1.1 204 No Content\nContent-Length: 0\n\n"))
    }

    @Test
    fun whatIsNoAnswerOrTooMuchOfOneIsNotTaken() {
        for (bad in listOf(
            "SSH-2.0-OpenSSH\r\n\r\n",
            "HTTP/1.1 OK\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 2000\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-5\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3e8\r\n" + "z".repeat(1000) + "\r\n1\r\nz\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\n" + "X: y\r\n".repeat(200) + "\r\n",
            "HTTP/1.1 200 OK\r\nX: " + "y".repeat(10_000) + "\r\n\r\n",
            "HTTP/1.1 200 OK\r\n\r\n" + "z".repeat(1001),
        )) {
            assertThrows(bad.take(60), NotHttpException::class.java) { read(bad) }
        }
        // Cut short.
        assertThrows(EOFException::class.java) { read("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nshort") }
        assertThrows(EOFException::class.java) { read("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhel") }
        assertThrows(EOFException::class.java) { read("") }
    }

    @Test
    fun anAnswerThatDribblesInGetsNoMoreTimeThanOneThatDoesNotCome() {
        val late = HttpAnswer.Timed("HTTP/1.1 200 OK\r\n\r\n".byteInputStream(), System.nanoTime() - 1)
        assertThrows(SocketTimeoutException::class.java) { HttpAnswer.read(late, 100) }
    }

    @Test
    fun aStreamIsReadToItsEndOnlyWhenThatIsNotTooFar() {
        assertEquals(1000, ByteArray(1000).inputStream().readAtMost(1000).size)
        assertThrows(IOException::class.java) { ByteArray(1001).inputStream().readAtMost(1000) }
    }
}
