package app.torrentcast.cast

import app.torrentcast.net.LanTls
import app.torrentcast.proto.ProtoMessage
import app.torrentcast.proto.ProtoWriter
import app.torrentcast.proto.readExactly
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/** One message on a Cast connection (CASTV2): who it is from and for, its namespace, and a JSON text. */
data class CastMessage(
    val source: String,
    val destination: String,
    val namespace: String,
    val payload: String,
) {
    /** cast_channel.proto, CastMessage: 1 protocol_version, 2 source_id, 3 destination_id, 4 namespace,
     *  5 payload_type, 6 payload_utf8. */
    fun encode(): ByteArray = ProtoWriter()
        .int(1, 0)            // CASTV2_1_0
        .string(2, source)
        .string(3, destination)
        .string(4, namespace)
        .int(5, 0)            // STRING
        .string(6, payload)
        .toByteArray()

    companion object {
        fun decode(data: ByteArray): CastMessage {
            val message = ProtoMessage.parse(data)
            return CastMessage(message.string(2), message.string(3), message.string(4), message.string(6))
        }
    }
}

/**
 * The framing of a Cast connection: every message is preceded by its length as four bytes, big-endian.
 * Reading is done by one thread; writing may come from any. [writeMs]: how long a message may take to go out.
 */
class CastChannel(
    input: InputStream,
    private val output: OutputStream,
    private val closer: Closeable,
    private val writeMs: Long = WRITE_MS,
) : Closeable {
    private val input = BufferedInputStream(input)
    private val writing = ReentrantLock()

    /**
     * Sends one message, in [withinMs] at most for all of it: the wait for a turn, and the writing.
     *
     * A device that has stopped reading takes nothing more once what is on the way to it has filled up, and a
     * write to it then waits for as long as that device likes, with everyone else who has something to send
     * waiting behind it. So a turn is waited for no longer than this, and a write that has not gone out in
     * that time ends the connection, which is what lets go of it.
     */
    fun send(message: CastMessage, withinMs: Long = writeMs) {
        val body = message.encode()
        if (body.size > MAX_MESSAGE) throw IOException("a message of ${body.size} bytes is more than a TV takes")
        val frame = ByteArray(4 + body.size)
        frame[0] = (body.size ushr 24).toByte()
        frame[1] = (body.size ushr 16).toByte()
        frame[2] = (body.size ushr 8).toByte()
        frame[3] = body.size.toByte()
        body.copyInto(frame, 4)
        val turn = try {
            writing.tryLock(withinMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!turn) throw IOException(NOT_TAKEN)
        try {
            val late = AtomicBoolean()
            val deadline = watch.schedule({
                late.set(true)
                close()
            }, withinMs, TimeUnit.MILLISECONDS)
            try {
                output.write(frame)
                output.flush()
            } catch (error: IOException) {
                throw if (late.get()) IOException(NOT_TAKEN, error) else error
            } finally {
                deadline.cancel(false)
            }
        } finally {
            writing.unlock()
        }
    }

    /** The next message; null when the other side closed the connection between two messages. */
    fun read(): CastMessage? {
        val first = input.read()
        if (first < 0) return null
        val rest = input.readExactly(3)
        val size = (first shl 24) or ((rest[0].toInt() and 0xFF) shl 16) or
            ((rest[1].toInt() and 0xFF) shl 8) or (rest[2].toInt() and 0xFF)
        if (size < 0 || size > MAX_INCOMING) throw IOException("a message length of $size: not a Cast device")
        return CastMessage.decode(input.readExactly(size))
    }

    override fun close() {
        runCatching { closer.close() }
    }

    companion object {
        const val MAX_MESSAGE = 65535  // a real receiver drops the connection on a bigger one

        // A TV sends nothing larger than that either. Twice as much is taken, and no more: what is at the other
        // end may not be a TV, and every message is held in memory whole.
        private const val MAX_INCOMING = 1 shl 17

        // A TV that is there takes a message at once. One that has not taken it in this time is not waited for.
        private const val WRITE_MS = 10_000L
        private const val NOT_TAKEN = "the TV is not taking what is sent to it"

        // Ends a write that has gone on for too long, by closing the connection (LanTls does the same for a handshake).
        private val watch = ScheduledThreadPoolExecutor(1) { work -> Thread(work, "cast-write-deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }

        fun open(host: String, port: Int = CAST_PORT, connectTimeoutMs: Int = 6000): CastChannel {
            val line = LanTls.connect(host, port, connectTimeoutMs)
            return try {
                CastChannel(line.socket.getInputStream(), line.socket.getOutputStream(), line)
            } catch (error: Throwable) {
                line.close()
                throw error
            }
        }
    }
}
