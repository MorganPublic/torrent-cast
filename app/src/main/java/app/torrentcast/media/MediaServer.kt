package app.torrentcast.media

import app.torrentcast.net.LocalNetwork
import app.torrentcast.shownFileName
import app.torrentcast.toHex
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** The video the TV is given a link to: something of a known length that can be read from any point. */
interface ServedMedia {
    val name: String
    val contentType: String

    /** Below 0 for a video that is still being written ([GrowingFile]): that one is read from its start only. */
    val length: Long
    val lastModified: Long

    /** False for a torrent's video that is still arriving: reading it can wait for what is not here yet. */
    val complete: Boolean get() = true

    /** What tells this video from another: what was found out about one is kept under it. */
    val key: String get() = "$name|$length|$lastModified"

    /** A stream that starts [offset] bytes in. The server closes it. */
    fun open(offset: Long): InputStream
}

/** A subtitle track: UTF-8 WebVTT, asked for anew each time the TV fetches it (a track may still be growing). */
class ServedTrack(val id: Int, val content: () -> ByteArray)

/**
 * The small web server the TV fetches a video on this device from, and its subtitle tracks, for as long as
 * the video plays.
 *
 * Only the TV is answered: anyone else on the network gets nothing, and neither does another app on this
 * device, whichever of this device's addresses it asks at. The link is no secret from such an app (a TV tells
 * whoever asks it what it is playing), so the link alone must not be enough. Nor is the TV's address, while
 * a VPN app on this device has that address itself or carries it in its tunnel. A server made with no TV's
 * address is for this app's own programs (ffprobe and ffmpeg, see [VideoTools]): it answers 127.0.0.1 alone,
 * and its link is told to nobody but them.
 *
 * Of those who are answered, only who asks with the link (it begins with a token nobody can guess) gets more
 * than a "not found", and nobody else can hold the server's connections. Only the TV is given permission to
 * read from another site's page (its player is such a page).
 */
class MediaServer(
    private val media: ServedMedia?,
    tracks: List<ServedTrack>,
    /** The TV's address or addresses; empty for a server that this app's own programs read from. */
    private val tvAddresses: Set<String>,
    private val onTrackFetched: (id: Int, sent: ByteArray) -> Unit = { _, _ -> },
    /** The first part of every path: only who was given the link (the TV) can ask for anything. */
    private val token: String = newToken(),
    /** The TV asked for the video (each time it does: a player asks many times). On one of the server's threads. */
    private val onMediaFetched: () -> Unit = {},
) : Closeable {
    private val tracks = ConcurrentHashMap(tracks.associateBy { "/$token/sub${it.id}.vtt" })
    private val tokenBytes = token.toByteArray(Charsets.ISO_8859_1)
    private val socket = ServerSocket()
    private val workers: ExecutorService = Executors.newCachedThreadPool { task ->
        Thread(task, "media-server-${threadNumber.incrementAndGet()}").apply { isDaemon = true }
    }
    /** An open connection: when a byte last went over it, and whether it has asked with the token. */
    private class Line(@Volatile var at: Long, @Volatile var known: Boolean = false)

    private val open = ConcurrentHashMap<Socket, Line>()
    @Volatile private var closed = false

    val port: Int get() = socket.localPort

    /** What the video is called in its link: the file's name, cut to a size (a name the TV can show). */
    private val servedName: String = media?.let { pathName(it.name) }.orEmpty()

    /** The path of the video: the token, then its name. */
    val mediaPath: String = if (media == null) "" else "/$token/" + encodePath(servedName)

    fun trackPath(id: Int): String = "/$token/sub$id.vtt"

    /** One more subtitle track, for a player that can be given one while the video plays. Returns its path. */
    fun add(track: ServedTrack): String {
        val path = trackPath(track.id)
        tracks[path] = track
        return path
    }

    fun start() {
        socket.reuseAddress = false
        // The one for this app's own programs is not on the network at all.
        socket.bind(if (tvAddresses.isEmpty()) InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0) else InetSocketAddress(0), 16)
        workers.execute(::acceptLoop)
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
        // Not toList(): with one connection left, it asks for "the first" of a map a worker may just have emptied.
        for (client in open.keys) runCatching { client.close() }
        workers.shutdownNow()
    }

    private fun acceptLoop() {
        while (!closed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            val from = client.inetAddress?.hostAddress.orEmpty()
            if (!allowed(client.inetAddress) || !makeRoom()) {
                runCatching { client.close() }
                continue
            }
            val line = Line(System.nanoTime())
            open[client] = line
            try {
                workers.execute {
                    try {
                        serve(client, line, isTv = from in tvAddresses)
                    } catch (_: IOException) {
                        // the player let go (a seek, a stop): normal
                    } catch (_: RuntimeException) {
                    } catch (_: InterruptedException) {
                        // close() while a video waited for a part of itself that is not here yet
                    } catch (_: OutOfMemoryError) {
                        // What was asked for did not fit at this moment: that one answer is lost, not the app.
                    } finally {
                        runCatching { client.close() }
                        open.remove(client)
                    }
                }
            } catch (_: RuntimeException) {  // shutting down
                runCatching { client.close() }
                open.remove(client)
            }
        }
    }

    /**
     * True when one more connection may be taken. At the limit, a connection that has not asked with the
     * token gives way first, however new it is: whoever merely found the port cannot keep the TV out by
     * holding connections open. Otherwise the one that has stood still longest gives way, if it has stood
     * still for a while: a player that went away without a word (Wi-Fi gone, standby) leaves a connection
     * that looks alive and is not. A paused player's connection also stands still: closing it does no harm,
     * the player asks again from where it was.
     */
    private fun makeRoom(): Boolean {
        if (open.size < MAX_CONNECTIONS) return true
        // Not toList() or first(): a worker may empty the map meanwhile.
        val gives = open.entries.filter { !it.value.known }.minByOrNull { it.value.at }
            ?: open.entries.minByOrNull { it.value.at }?.takeIf { System.nanoTime() - it.value.at >= STALLED_NS }
            ?: return open.size < MAX_CONNECTIONS
        open.remove(gives.key)
        runCatching { gives.key.close() }
        return true
    }

    private fun allowed(address: InetAddress?): Boolean {
        if (address == null) return false
        if (tvAddresses.isEmpty()) return address.isLoopbackAddress
        val from = address.hostAddress ?: return false
        // The TV's address is not the TV while a VPN app on this device stands in for it (see Vpn.astray).
        return from in tvAddresses && !LocalNetwork.home.astray(address)
    }

    private fun serve(client: Socket, line: Line, isTv: Boolean) {
        client.soTimeout = FIRST_REQUEST_MS  // a player asks at once
        client.tcpNoDelay = true
        val input = BufferedInputStream(client.getInputStream(), 8192)
        val output = client.getOutputStream()
        while (!closed) {
            val request = try {
                HttpRequest.read(input) ?: return
            } catch (_: SocketTimeoutException) {
                return
            }
            val asked = request.path.substringBefore('?').substringBefore('#')
            if (!hasToken(asked)) {
                // Not who the link was given to: one answer, the same whatever was asked, and the connection ends.
                writeHead(output, 404, "Not Found", listOf("Content-Length" to "0", "Connection" to "close"))
                output.flush()
                return
            }
            line.known = true
            line.at = System.nanoTime()
            client.soTimeout = IDLE_TIMEOUT_MS
            // Nothing more is expected from a player while it is sent a video: its side ending means it has gone.
            val there = {
                try {
                    client.soTimeout = 1
                    input.mark(1)
                    if (input.read() < 0) false else true.also { input.reset() }
                } catch (_: SocketTimeoutException) {
                    true
                } catch (_: IOException) {
                    false
                } finally {
                    runCatching { client.soTimeout = IDLE_TIMEOUT_MS }
                }
            }
            val keep = respond(request, asked, output, isTv, there) { line.at = System.nanoTime() }
            output.flush()
            if (!keep || request.header("connection").equals("close", ignoreCase = true)) return
        }
    }

    /**
     * Whether a path begins with the token and a "/". Compared in a time that does not depend on where the
     * two differ, so that nothing about the token can be learned by timing wrong guesses.
     */
    private fun hasToken(path: String): Boolean {
        if (!path.startsWith("/") || path.length < tokenBytes.size + 2 || path[tokenBytes.size + 1] != '/') return false
        return MessageDigest.isEqual(path.substring(1, tokenBytes.size + 1).toByteArray(Charsets.ISO_8859_1), tokenBytes)
    }

    /**
     * Answers one request, which was asked with the token: [asked] is its path. False when the connection
     * cannot be used for another (the body was cut short).
     */
    private fun respond(
        request: HttpRequest, asked: String, output: OutputStream, isTv: Boolean, there: () -> Boolean, progress: () -> Unit,
    ): Boolean {
        val head = request.method == "HEAD"
        if (request.method == "OPTIONS") {  // the TV's player may ask before it fetches a track
            writeHead(output, 204, "No Content", cors(isTv) + listOf("Content-Length" to "0"))
            return true
        }
        if (request.method != "GET" && !head) {
            writeHead(output, 405, "Method Not Allowed", listOf("Allow" to "GET, HEAD, OPTIONS", "Content-Length" to "0"))
            return true
        }
        val track = tracks[asked]
        if (track != null) {
            val data = track.content()
            writeHead(
                output, 200, "OK",
                cors(isTv) + listOf(
                    "Content-Type" to "text/vtt; charset=utf-8",
                    "Content-Length" to data.size.toString(),
                    "Cache-Control" to "no-store",  // a track that grows must be fetched anew by every cast
                ),
            )
            if (!head) {
                output.write(data)
                if (isTv) onTrackFetched(track.id, data)
            }
            return true
        }
        val video = media
        if (video == null || decodePath(asked) != "/$token/$servedName") {
            writeHead(output, 404, "Not Found", listOf("Content-Length" to "0"))
            return true
        }
        val size = video.length
        if (isTv && !head) runCatching { onMediaFetched() }
        if (size < 0) return stream(video, output, head, isTv, there, progress)
        val range = when (val parsed = parseRange(request.header("range"), size)) {
            RangeResult.Invalid -> {
                writeHead(output, 400, "Bad Request", listOf("Content-Length" to "0"))
                return true
            }
            RangeResult.Unsatisfiable -> {
                writeHead(output, 416, "Range Not Satisfiable", listOf("Content-Range" to "bytes */$size", "Content-Length" to "0"))
                return true
            }
            is RangeResult.Bytes -> parsed
        }
        val headers = ArrayList(cors(isTv))
        headers += "Accept-Ranges" to "bytes"
        headers += "Content-Type" to video.contentType
        headers += "Content-Length" to (range.last - range.first + 1).toString()
        if (range.partial) headers += "Content-Range" to "bytes ${range.first}-${range.last}/$size"
        if (video.lastModified > 0) headers += "Last-Modified" to httpDate(video.lastModified)
        writeHead(output, if (range.partial) 206 else 200, if (range.partial) "Partial Content" else "OK", headers)
        if (head || size == 0L) return true
        video.open(range.first).use { source ->
            val buffer = ByteArray(COPY_BUFFER)
            var left = range.last - range.first + 1
            while (left > 0) {
                val got = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (got < 0) return false  // shorter than it said: the TV must not take what follows for more of it
                output.write(buffer, 0, got)
                progress()
                left -= got
            }
        }
        return true
    }

    /**
     * A video that is still being written ([ServedMedia.length] below 0): sent from its start as it comes,
     * with no length named and no skipping about in it. The end is said when it is reached; a connection
     * that ends without that word tells the player it did not get all of it. A player that asks again
     * "from where it was" gets it from the start once more, which is what such an answer means.
     */
    private fun stream(
        video: ServedMedia, output: OutputStream, head: Boolean, isTv: Boolean, there: () -> Boolean, progress: () -> Unit,
    ): Boolean {
        writeHead(
            output, 200, "OK",
            cors(isTv) + listOf("Content-Type" to video.contentType, "Transfer-Encoding" to "chunked", "Cache-Control" to "no-store"),
        )
        if (head) return true
        video.open(0).use { source ->
            // A piece goes out with its length before it and a line end after it in one go: on a line that
            // sends at once, three writes are three packets.
            val buffer = ByteArray(CHUNK_HEAD + COPY_BUFFER + LINE_END.size)
            while (true) {
                val got = source.read(buffer, CHUNK_HEAD, COPY_BUFFER)
                if (got < 0) break
                if (got == 0) {
                    // Nothing new was written for a while. A player that waits for more is not one that has
                    // stood still ([makeRoom]); one that has gone is not waited on any longer.
                    if (!there()) return false
                    progress()
                    continue
                }
                val size = Integer.toHexString(got).toByteArray(Charsets.ISO_8859_1) + LINE_END
                val from = CHUNK_HEAD - size.size
                size.copyInto(buffer, from)
                LINE_END.copyInto(buffer, CHUNK_HEAD + got)
                output.write(buffer, from, size.size + got + LINE_END.size)
                progress()
            }
        }
        output.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        return true
    }

    private fun cors(isTv: Boolean): List<Pair<String, String>> = if (!isTv) emptyList() else listOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
        "Access-Control-Allow-Headers" to "Range, Content-Type",
        "Access-Control-Expose-Headers" to "Content-Length, Content-Range, Accept-Ranges",
    )

    private fun writeHead(output: OutputStream, code: Int, reason: String, headers: List<Pair<String, String>>) {
        val text = StringBuilder("HTTP/1.1 $code $reason\r\n")
        text.append("Date: ").append(httpDate(System.currentTimeMillis())).append("\r\n")
        // A value comes from outside in one case (a file's type, as another app reports it): it stays on its line.
        for ((name, value) in headers) text.append(name).append(": ").append(value.filter { it >= ' ' && it.code != 127 }).append("\r\n")
        text.append("\r\n")
        output.write(text.toString().toByteArray(Charsets.ISO_8859_1))
    }

    sealed interface RangeResult {
        data class Bytes(val first: Long, val last: Long, val partial: Boolean) : RangeResult
        data object Invalid : RangeResult
        data object Unsatisfiable : RangeResult
    }

    companion object {
        private const val MAX_CONNECTIONS = 16
        private const val MAX_NAME = 100
        private const val FIRST_REQUEST_MS = 5_000  // for a new connection to say what it wants
        private const val IDLE_TIMEOUT_MS = 30_000
        private const val COPY_BUFFER = 256 * 1024
        private const val CHUNK_HEAD = 10  // a piece's length in sixteens (eight signs at most) and a line end
        private const val STALLED_NS = 20_000_000_000L
        private val LINE_END = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())

        fun newToken(): String = ByteArray(16).also(SecureRandom()::nextBytes).toHex()
        private val threadNumber = AtomicInteger()

        /**
         * A file's name as the last part of its link. The name comes from elsewhere (a torrent, another app):
         * it is cut to a size that a request holds, and is never one that a player reads as "this folder" or
         * "the one above".
         */
        fun pathName(name: String): String =
            shownFileName(name.replace('/', ' ').replace('\\', ' '), MAX_NAME).trim('.', ' ').ifEmpty { "video" }

        /** "bytes=a-b", "bytes=a-" and "bytes=-n" (the last n). */
        fun parseRange(header: String?, size: Long): RangeResult {
            if (header == null || !header.startsWith("bytes=")) return RangeResult.Bytes(0, size - 1, false)
            val part = header.substring(6).split(",")[0].trim()
            val start = part.substringBefore('-')
            val end = part.substringAfter('-', "")
            if (!part.contains('-')) return RangeResult.Invalid
            val first: Long
            var last: Long
            try {
                if (start.isNotEmpty()) {
                    first = start.toLong()
                    last = if (end.isNotEmpty()) end.toLong() else size - 1
                } else if (end.isNotEmpty()) {
                    first = maxOf(0L, size - end.toLong())
                    last = size - 1
                } else {
                    return RangeResult.Invalid
                }
            } catch (_: NumberFormatException) {
                return RangeResult.Invalid
            }
            if (first < 0 || first >= size || first > last) return RangeResult.Unsatisfiable
            last = minOf(last, size - 1)
            return RangeResult.Bytes(first, last, true)
        }

        /** A file name as a path segment: everything but letters, digits and "-._~" as %XX of its UTF-8. */
        fun encodePath(name: String): String {
            val out = StringBuilder()
            for (byte in name.toByteArray(Charsets.UTF_8)) {
                val char = (byte.toInt() and 0xFF).toChar()
                if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char in "-._~") out.append(char)
                else out.append('%').append("%02X".format(byte.toInt() and 0xFF))
            }
            return out.toString()
        }

        fun decodePath(path: String): String {
            val bytes = java.io.ByteArrayOutputStream()
            var index = 0
            while (index < path.length) {
                val char = path[index]
                if (char == '%' && index + 2 < path.length) {
                    val value = path.substring(index + 1, index + 3).toIntOrNull(16)
                    if (value != null) {
                        bytes.write(value)
                        index += 3
                        continue
                    }
                }
                bytes.write(char.toString().toByteArray(Charsets.UTF_8))
                index++
            }
            return bytes.toByteArray().toString(Charsets.UTF_8)
        }

        fun httpDate(millis: Long): String =
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
                .format(Date(millis))
    }
}

/** The first line and the headers of a request. A body is never sent to this server. */
class HttpRequest(val method: String, val path: String, private val headers: Map<String, String>) {
    fun header(name: String): String? = headers[name.lowercase()]

    companion object {
        private const val MAX_HEAD = 16 * 1024

        /** Null when the connection was closed before a new request began. */
        fun read(input: InputStream): HttpRequest? {
            val lines = ArrayList<String>()
            val line = StringBuilder()
            var total = 0
            while (true) {
                val byte = input.read()
                if (byte < 0) {
                    if (lines.isEmpty() && line.isEmpty()) return null
                    throw IOException("the request ended in the middle")
                }
                if (++total > MAX_HEAD) throw IOException("a request head of more than $MAX_HEAD bytes")
                if (byte == '\n'.code) {
                    val text = line.toString().trimEnd('\r')
                    line.setLength(0)
                    if (text.isEmpty()) {
                        if (lines.isEmpty()) continue  // an empty line before the request line is allowed
                        break
                    }
                    lines += text
                } else {
                    line.append(byte.toChar())
                }
            }
            val first = lines[0].split(' ')
            if (first.size < 2) throw IOException("not a request: ${lines[0].take(40)}")
            val headers = HashMap<String, String>()
            for (header in lines.drop(1)) {
                val colon = header.indexOf(':')
                if (colon > 0) headers[header.substring(0, colon).trim().lowercase()] = header.substring(colon + 1).trim()
            }
            return HttpRequest(first[0].uppercase(), first[1], headers)
        }
    }
}
