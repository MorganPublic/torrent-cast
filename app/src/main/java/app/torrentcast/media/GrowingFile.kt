package app.torrentcast.media

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * A video that is read while it is still being written: a torrent's video that is given other sound as it
 * arrives. How long it will be is not known before it is all there, so a TV gets it as one stream from its
 * start ([MediaServer] sends it that way), and a reader that has caught up with the writer waits for more.
 *
 * [part]: the file as it is written. [whole]: what it is called once it is all there. [state]: where the
 * writing is.
 */
class GrowingFile(private val part: File, private val whole: File, private val state: () -> State) : ServedMedia {
    enum class State { GROWING, DONE, FAILED }

    override val name: String = whole.name
    override val contentType: String = "video/x-matroska"
    override val length: Long get() = -1
    override val lastModified: Long get() = 0
    override val complete: Boolean get() = false

    override fun open(offset: Long): InputStream = Tail(offset)

    private inner class Tail(private var position: Long) : InputStream() {
        private var file: RandomAccessFile? = null
        @Volatile private var shut = false

        override fun read(): Int {
            val one = ByteArray(1)
            while (true) {
                val got = read(one, 0, 1)
                if (got != 0) return if (got < 0) -1 else one[0].toInt() and 0xFF
            }
        }

        /**
         * As any stream's, but for one thing: 0 comes back when nothing more was written for a while, so
         * that whoever sends this on can see whether anyone is still there to send it to.
         */
        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            var waited = 0L
            while (true) {
                // Asked before the file is looked at: what is in the file once the writing is over is all of it.
                val was = state()
                val got = synchronized(this) {
                    if (shut) throw IOException("closed")
                    val open = file ?: open().also { file = it }
                    val here = open.length()
                    if (position >= here) 0 else {
                        open.seek(position)
                        open.read(buffer, offset, minOf(count.toLong(), here - position).toInt())
                    }
                }
                if (got > 0) {
                    position += got
                    return got
                }
                when (was) {
                    State.DONE -> return -1
                    State.FAILED -> throw IOException("the video could not be converted to its end")
                    State.GROWING -> try {
                        if (waited >= PAUSE_MS) return 0
                        Thread.sleep(WAIT_MS)
                        waited += WAIT_MS
                    } catch (_: InterruptedException) {
                        throw IOException("closed")
                    }
                }
            }
        }

        /** The file under the name it is written under; under its final name once it has been given that. */
        private fun open(): RandomAccessFile = try {
            RandomAccessFile(part, "r")
        } catch (_: FileNotFoundException) {
            RandomAccessFile(whole, "r")
        }

        override fun close() {
            shut = true
            synchronized(this) {
                file?.close()
                file = null
            }
        }
    }

    private companion object {
        const val WAIT_MS = 150L
        const val PAUSE_MS = 2_000L
    }
}
