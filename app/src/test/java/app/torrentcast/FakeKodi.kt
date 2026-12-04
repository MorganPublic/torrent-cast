package app.torrentcast

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject

/**
 * A stand-in for Kodi's remote control ("Allow remote control via HTTP"), for the tests: it answers the few
 * questions Torrent Cast asks, the way Kodi's JSON-RPC does, and keeps what it was asked.
 */
class FakeKodi(private val user: String = "", private val password: String = "") : Closeable {
    /** A subtitle or sound track of what it plays. */
    class Track(val name: String, val language: String, val codec: String = "", val channels: Int = 0, val forced: Boolean = false)

    class Playing(val file: String, @Volatile var seconds: Double, val total: Double, @Volatile var speed: Int) {
        val subtitles = CopyOnWriteArrayList<Track>()
        @Volatile var subtitle = -1        // the one it would show
        @Volatile var subtitleOn = false   // and whether it shows it
        val sounds = CopyOnWriteArrayList<Track>()
        @Volatile var sound = 0
    }

    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort

    /** Every question it was asked: the method, and what came with it. */
    val asked = CopyOnWriteArrayList<Pair<String, JSONObject?>>()

    /** What its player has on; null when it plays nothing. */
    @Volatile var playing: Playing? = null

    /** Which of its players that is: the one for video, or the one for sound alone ("audio"). */
    @Volatile var player = "video"

    /** What it does when told to open a link. */
    @Volatile var onOpen: (String) -> Unit = { link -> playing = Playing(link, 0.0, 600.0, 0) }

    /** It is not running: whoever connects is let go without a word. */
    @Volatile var down = false

    /** Something else answers at its port. */
    @Volatile var stranger = false

    /** It sends its answers in pieces, with no length named. */
    @Volatile var inPieces = false

    /** It cannot be asked about a video's tracks (an answer of "no" to that, and to nothing else). */
    @Volatile var noTracks = false

    /** How many skips it does not take from now on (an answer of "no" to each), before it takes one again. */
    @Volatile var refusedSkips = 0

    /** Called with the method each time it has made up an answer, before that is sent. */
    @Volatile var after: (String) -> Unit = {}

    /** Something hostile answers at its port: these bytes, whatever it is asked. */
    @Volatile var raw: ByteArray? = null

    /** Something answers at its port that never gets to the end of its answer: a letter at a time. */
    @Volatile var trickle = false

    init {
        Thread({
            while (true) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                runCatching { client.use(::serve) }
            }
        }, "fake-kodi").apply { isDaemon = true }.start()
    }

    fun methods(): List<String> = asked.map { it.first }

    override fun close() {
        runCatching { socket.close() }
    }

    private fun serve(client: Socket) {
        if (down) return
        client.soTimeout = 3000
        val input = BufferedInputStream(client.getInputStream())
        val request = line(input)
        val headers = HashMap<String, String>()
        while (true) {
            val header = line(input)
            if (header.isEmpty()) break
            headers[header.substringBefore(':').trim().lowercase()] = header.substringAfter(':').trim()
        }
        val body = ByteArray(headers["content-length"]?.toIntOrNull() ?: 0)
        var got = 0
        while (got < body.size) got += input.read(body, got, body.size - got).also { if (it < 0) return }
        val output = client.getOutputStream()
        raw?.let {
            output.write(it)
            output.flush()
            return
        }
        if (trickle) {
            output.write("HTTP/1.1 200 OK\r\nX-Slow: ".toByteArray())
            repeat(150) {
                output.write('a'.code)
                output.flush()
                Thread.sleep(100)
            }
            return
        }
        if (stranger || request != "POST /jsonrpc HTTP/1.1") {
            output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\nConnection: close\r\n\r\nnot here\n".toByteArray())
            return
        }
        if (user.isNotEmpty() || password.isNotEmpty()) {
            val wanted = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
            if (headers["authorization"] != wanted) {
                output.write("HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"Kodi\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
        }
        val question = JSONObject(String(body, Charsets.UTF_8))
        val method = question.getString("method")
        val params = question.optJSONObject("params")
        asked += method to params
        val answer = JSONObject().put("jsonrpc", "2.0").put("id", question.get("id"))
        try {
            answer.put("result", result(method, params))
        } catch (error: IllegalStateException) {
            answer.put("error", JSONObject().put("code", -32100).put("message", error.message))
        }
        after(method)
        val bytes = answer.toString().toByteArray(Charsets.UTF_8)
        if (inPieces) {
            output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray())
            val half = bytes.size / 2
            for (piece in listOf(bytes.copyOfRange(0, half), bytes.copyOfRange(half, bytes.size))) {
                output.write((Integer.toHexString(piece.size) + "\r\n").toByteArray())
                output.write(piece)
                output.write("\r\n".toByteArray())
            }
            output.write("0\r\n\r\n".toByteArray())
        } else {
            output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            output.write(bytes)
        }
        output.flush()
    }

    private fun result(method: String, params: JSONObject?): Any {
        val on = playing
        return when (method) {
            "JSONRPC.Ping" -> "pong"
            "Player.Open" -> {
                onOpen(params!!.getJSONObject("item").getString("file"))
                "OK"
            }
            "Player.GetActivePlayers" ->
                if (on == null) JSONArray()
                else JSONArray().put(JSONObject().put("playerid", if (player == "video") 1 else 0).put("type", player).put("playertype", "internal"))
            "Player.GetProperties" -> {
                on ?: error("Failed to execute method.")
                val wanted = params!!.getJSONArray("properties")
                val said = JSONObject()
                for (number in 0 until wanted.length()) {
                    val name = wanted.getString(number)
                    if (noTracks && name !in setOf("speed", "time", "totaltime")) error("Invalid params.")
                    // Its player for sound alone answers none of the questions about a video's tracks.
                    if (player != "video" && name !in setOf("speed", "time", "totaltime")) error("Failed to execute method.")
                    when (name) {
                        "speed" -> said.put(name, on.speed)
                        "time" -> said.put(name, time(on.seconds))
                        "totaltime" -> said.put(name, time(on.total))
                        "subtitleenabled" -> said.put(name, on.subtitleOn)
                        "currentsubtitle" -> said.put(name, on.subtitles.getOrNull(on.subtitle)?.let { subtitle(on.subtitle, it) } ?: JSONObject())
                        "subtitles" -> said.put(name, JSONArray().also { list -> on.subtitles.forEachIndexed { index, track -> list.put(subtitle(index, track)) } })
                        "currentaudiostream" -> said.put(name, on.sounds.getOrNull(on.sound)?.let { sound(on.sound, it) } ?: JSONObject())
                        "audiostreams" -> said.put(name, JSONArray().also { list -> on.sounds.forEachIndexed { index, track -> list.put(sound(index, track)) } })
                        else -> error("Invalid params.")
                    }
                }
                said
            }
            "Player.SetSubtitle" -> {
                on ?: error("Failed to execute method.")
                when (val to = params!!.get("subtitle")) {
                    "off" -> on.subtitleOn = false
                    "on" -> on.subtitleOn = true
                    is Int -> {
                        if (to !in on.subtitles.indices) error("Invalid params.")
                        on.subtitle = to
                        if (params.optBoolean("enable")) on.subtitleOn = true
                    }
                    else -> error("Invalid params.")
                }
                "OK"
            }
            "Player.SetAudioStream" -> {
                on ?: error("Failed to execute method.")
                val to = params!!.getInt("stream")
                if (to !in on.sounds.indices) error("Invalid params.")
                on.sound = to
                "OK"
            }
            "Player.AddSubtitle" -> {
                on ?: error("Failed to execute method.")
                // As Kodi is taken to do (not seen on a real one yet): the file is in its list from then on, and
                // is the one it shows.
                on.subtitles += Track(params!!.getString("subtitle").substringAfterLast('/'), "")
                on.subtitle = on.subtitles.size - 1
                on.subtitleOn = true
                "OK"
            }
            "Player.GetItem" -> {
                on ?: error("Failed to execute method.")
                JSONObject().put("item", JSONObject().put("file", on.file).put("label", "a video").put("type", "unknown"))
            }
            "Player.PlayPause" -> {
                on ?: error("Failed to execute method.")
                // "play": true or false; without it (or with "toggle"), the other of the two.
                on.speed = when (params?.opt("play")) {
                    true -> 1
                    false -> 0
                    else -> if (on.speed == 0) 1 else 0
                }
                JSONObject().put("speed", on.speed)
            }
            "Player.Seek" -> {
                on ?: error("Failed to execute method.")
                if (refusedSkips > 0) {
                    refusedSkips--
                    error("Failed to execute method.")
                }
                val to = params!!.getJSONObject("value").getJSONObject("time")
                on.seconds = to.getInt("hours") * 3600.0 + to.getInt("minutes") * 60.0 + to.getInt("seconds") + to.getInt("milliseconds") / 1000.0
                JSONObject().put("time", time(on.seconds)).put("totaltime", time(on.total))
            }
            "Player.Stop" -> {
                playing = null
                "OK"
            }
            else -> error("Method not found.")
        }
    }

    private fun subtitle(index: Int, track: Track): JSONObject =
        JSONObject().put("index", index).put("name", track.name).put("language", track.language).put("isforced", track.forced)

    private fun sound(index: Int, track: Track): JSONObject =
        JSONObject().put("index", index).put("name", track.name).put("language", track.language)
            .put("codec", track.codec).put("channels", track.channels).put("bitrate", 640000)

    private fun time(seconds: Double): JSONObject {
        val ms = (seconds * 1000).toLong()
        return JSONObject().put("hours", ms / 3_600_000).put("minutes", ms / 60_000 % 60).put("seconds", ms / 1000 % 60).put("milliseconds", ms % 1000)
    }

    private fun line(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next < 0 || next == '\n'.code) break
            bytes.write(next)
        }
        return bytes.toString("ISO-8859-1").trimEnd('\r')
    }
}
