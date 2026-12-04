package app.torrentcast.tv

import app.torrentcast.cast.Links
import app.torrentcast.net.HttpAnswer
import app.torrentcast.net.LocalNetwork
import app.torrentcast.net.NotHttpException
import app.torrentcast.net.Tie
import app.torrentcast.net.Way
import app.torrentcast.shownName
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import kotlin.math.max
import kotlin.math.min
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Kodi answered and said no, what answered is not Kodi, or Kodi may not be asked from where this device is.
 * [refused]: it did not take the user name or password. [answered]: Kodi itself said that it cannot do what
 * it was asked (it has no such player any more, say). (Nothing answering at all is a plain IOException.)
 */
class KodiException(message: String, val refused: Boolean = false, val answered: Boolean = false) : IOException(message)

/** A subtitle or sound track of the video in Kodi, as Kodi lists it. */
data class KodiTrack(
    val index: Int,         // its number in Kodi's list: what Kodi is told to choose it
    val name: String,       // what Kodi calls it; often empty
    val language: String,   // as the video names it ("eng"); "" or "und" when it does not
    val detail: String = "",  // a sound track's kind ("ac3 5.1"); "forced" for such subtitles
)

/** What Kodi's video player is doing. */
data class KodiStatus(
    val player: Int,
    val position: Double,   // seconds
    val duration: Double,   // seconds; 0 while Kodi does not know it yet
    val speed: Int,         // 0 paused or still opening, 1 playing
    val file: String,       // the link it plays, as Kodi writes it; "" when it does not say
    val subtitles: List<KodiTrack> = emptyList(),
    val subtitle: Int? = null,  // the subtitle track that is shown; null when none is
    val sounds: List<KodiTrack> = emptyList(),
    val sound: Int? = null,     // the sound track that plays
)

/**
 * Kodi's remote control (in Kodi: Settings, Services, Control, "Allow remote control via HTTP"): JSON-RPC,
 * one question per connection.
 *
 * Written out by hand over a plain socket, like the app's other talk with the TV, which leaves Android's rule
 * against plain HTTP, which is there for the internet, as it is. Kodi's password is not encrypted on the way,
 * so it is sent nowhere but to an address of a home network, over Wi-Fi or cable (see Vpn.only): not over
 * a VPN, and not over mobile data. Tied to Wi-Fi or cable or not (under a VPN app Android does not allow the
 * tie), nothing is written to a connection before it is known to have left that way.
 *
 * What answers is not trusted to be Kodi: its answer is given a size and a time it may not go beyond.
 *
 * Every call blocks: they are made off the main thread.
 */
class KodiClient(
    private val host: String,
    private val port: Int,
    private val user: String,
    private val password: String,
    /** Ties the socket to the home network, before it connects. */
    private val prepare: (Socket) -> Tie = { LocalNetwork.home.only(it, runCatching { InetAddress.getByName(host) }.getOrNull()) },
    /** The connection of this device that a connected socket left by. */
    private val went: (Socket) -> Way = { LocalNetwork.home.way(it.localAddress, it.inetAddress) },
    /** The connection that what is sent to an address leaves by: asked when nothing answered there. */
    private val towards: (String) -> Way = { LocalNetwork.towards(it) },
) {
    private var serial = 0

    val address: String get() = "$host:$port"

    /** Whether Kodi answers. One that answers and refuses the password, or is not Kodi, is a [KodiException]. */
    fun ping(timeoutMs: Int = PING_MS): Boolean = try {
        call("JSONRPC.Ping", null, timeoutMs) == "pong"
    } catch (error: KodiException) {
        throw error
    } catch (_: IOException) {
        false
    }

    /** Has Kodi play the video at [link]. Kodi says yes before it has opened it: [status] tells how that went. */
    fun open(link: String) {
        web(link)
        try {
            call("Player.Open", JSONObject().put("item", JSONObject().put("file", link)), OPEN_MS)
        } catch (_: SocketTimeoutException) {
            // It was told, and answers only once the video is open: asking what it plays tells the rest.
            // (A Kodi that is not there is no such timeout: see call.)
        }
    }

    /**
     * The player Kodi has going: the one for video, else the one for sound alone (a file of sound that was
     * given to it plays there); null when it plays neither.
     */
    fun status(): KodiStatus? {
        val players = call("Player.GetActivePlayers") as? JSONArray ?: return null
        var id = -1
        var video = false
        for (index in 0 until players.length()) {
            val player = players.optJSONObject(index) ?: continue
            val type = player.optString("type")
            val number = player.optInt("playerid", -1)
            if (number < 0 || (type != "video" && type != "audio")) continue  // pictures have no place in time
            if (id < 0 || type == "video") {
                id = number
                video = type == "video"
            }
            if (video) break
        }
        if (id < 0) return null
        return try {
            val got = call(
                "Player.GetProperties",
                JSONObject().put("playerid", id).put("properties", JSONArray(listOf("time", "totaltime", "speed"))),
            ) as? JSONObject ?: return null
            val item = (call(
                "Player.GetItem",
                JSONObject().put("playerid", id).put("properties", JSONArray(listOf("file"))),
            ) as? JSONObject)?.optJSONObject("item")
            // Asked apart from the rest: a Kodi that does not list them plays the video all the same. (Its
            // player for sound alone has no such lists.)
            val inside = if (!video) null else try {
                call(
                    "Player.GetProperties",
                    JSONObject().put("playerid", id).put(
                        "properties",
                        JSONArray(listOf("subtitleenabled", "currentsubtitle", "subtitles", "currentaudiostream", "audiostreams")),
                    ),
                ) as? JSONObject
            } catch (error: KodiException) {
                if (!error.answered) throw error
                null
            }
            KodiStatus(
                id,
                seconds(got.optJSONObject("time")),
                seconds(got.optJSONObject("totaltime")),
                got.optInt("speed", 0),
                item?.optString("file").orEmpty().take(MAX_LINK),
                subtitles = tracks(inside?.optJSONArray("subtitles"), sound = false),
                subtitle = inside?.takeIf { it.optBoolean("subtitleenabled") }?.let { current(it.optJSONObject("currentsubtitle")) },
                sounds = tracks(inside?.optJSONArray("audiostreams"), sound = true),
                sound = current(inside?.optJSONObject("currentaudiostream")),
            )
        } catch (error: KodiException) {
            if (!error.answered) throw error
            null  // the player ended between two questions
        }
    }

    private fun current(track: JSONObject?): Int? = track?.takeIf { it.has("index") }?.optInt("index", -1)?.takeIf { it >= 0 }

    private fun tracks(list: JSONArray?, sound: Boolean): List<KodiTrack> {
        if (list == null) return emptyList()
        val found = ArrayList<KodiTrack>()
        for (number in 0 until list.length()) {
            val track = list.optJSONObject(number) ?: continue
            val index = track.optInt("index", -1)
            if (index < 0) continue
            val detail = if (sound) {
                val channels = when (val count = track.optInt("channels")) {
                    0 -> ""
                    1 -> "mono"
                    2 -> "stereo"
                    6 -> "5.1"
                    8 -> "7.1"
                    else -> "$count channels"
                }
                // Named as the Sound menu names a cast video's tracks.
                val codec = when (val name = track.optString("codec").lowercase()) {
                    "ac3" -> "AC-3"
                    "eac3" -> "E-AC-3"
                    "dca", "dts" -> "DTS"
                    "dtshd_ma" -> "DTS-HD MA"
                    "dtshd_hra" -> "DTS-HD HRA"
                    "truehd" -> "TrueHD"
                    else -> name.uppercase().replace('_', ' ')
                }
                listOf(codec, channels).filter { it.isNotEmpty() }.joinToString(" ")
            } else {
                if (track.optBoolean("isforced")) "forced" else ""
            }
            found += KodiTrack(index, said(track.optString("name"), MAX_NAME), said(track.optString("language"), MAX_NAME), said(detail, MAX_NAME))
            if (found.size >= MAX_TRACKS) break
        }
        return found
    }

    /** Text out of an answer, for the screen: of a size, and with nothing in it that is not for reading. */
    private fun said(text: String, most: Int): String = shownName(text, most)

    /**
     * Kodi is handed web links and nothing else. It would also open an address of its own kinds (a file on
     * the TV, a share on the network, an add-on with its own commands): nothing of that sort is passed on.
     */
    private fun web(link: String) {
        if (!Links.isWebLink(link)) throw KodiException("Kodi is only given web links, and that is not one.")
    }

    /** Shows a subtitle track of the video that plays (its number in Kodi's list); null: none. */
    fun setSubtitle(player: Int, index: Int?) {
        val params = JSONObject().put("playerid", player)
        if (index == null) params.put("subtitle", "off") else params.put("subtitle", index).put("enable", true)
        call("Player.SetSubtitle", params)
    }

    /** Plays another of the video's sound tracks (its number in Kodi's list). */
    fun setSound(player: Int, index: Int) {
        call("Player.SetAudioStream", JSONObject().put("playerid", player).put("stream", index))
    }

    /** A subtitle file for the video that plays, by a link Kodi can fetch it from. */
    fun addSubtitle(player: Int, link: String) {
        web(link)
        call("Player.AddSubtitle", JSONObject().put("playerid", player).put("subtitle", link))
    }

    /**
     * Has it play ([play]) or pause: said outright, not as "the other of the two", so that a second press
     * before the first is seen does not undo it. Returns whether it plays after that, when Kodi says.
     */
    fun playPause(player: Int, play: Boolean): Boolean? {
        val answer = call("Player.PlayPause", JSONObject().put("playerid", player).put("play", play)) as? JSONObject
        return answer?.takeIf { it.has("speed") }?.let { it.optInt("speed", 0) != 0 }
    }

    fun seek(player: Int, seconds: Double) {
        val ms = (max(0.0, seconds) * 1000).toLong()
        val time = JSONObject()
            .put("hours", ms / 3_600_000)
            .put("minutes", ms / 60_000 % 60)
            .put("seconds", ms / 1000 % 60)
            .put("milliseconds", ms % 1000)
        call("Player.Seek", JSONObject().put("playerid", player).put("value", JSONObject().put("time", time)))
    }

    fun stop(player: Int) {
        call("Player.Stop", JSONObject().put("playerid", player))
    }

    private fun seconds(time: JSONObject?): Double {
        if (time == null) return 0.0
        return time.optInt("hours") * 3600.0 + time.optInt("minutes") * 60.0 + time.optInt("seconds") + time.optInt("milliseconds") / 1000.0
    }

    private fun carriedOff() = KodiException(
        "A VPN app on this device carries off what is sent to the TV, so nothing was sent to Kodi. " +
            "Allow local network access in the VPN app.",
    )

    private fun notKodi(detail: String = ""): KodiException =
        KodiException("What answers at $host:$port is not Kodi's remote control" + (if (detail.isEmpty()) "" else " ($detail)") + ".")

    private fun call(method: String, params: JSONObject? = null, timeoutMs: Int = CALL_MS): Any? {
        if (!LocalNetwork.isHomeAddress(host)) {
            throw KodiException("Kodi is only talked to on the home network, and $host is not an address there.")
        }
        val id = synchronized(this) { ++serial }
        val question = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method)
        if (params != null) question.put("params", params)
        val body = question.toString().toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
            .append("POST /jsonrpc HTTP/1.1\r\n")
            .append("Host: ").append(host).append(':').append(port).append("\r\n")
            .append("Content-Type: application/json\r\n")
            .append("Content-Length: ").append(body.size).append("\r\n")
        if (user.isNotEmpty() || password.isNotEmpty()) {
            val both = Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
            head.append("Authorization: Basic ").append(both).append("\r\n")
        }
        head.append("Connection: close\r\n\r\n")

        val socket = Socket()
        val (code, payload) = try {
            val tie = prepare(socket)
            if (tie == Tie.NO_HOME) {
                throw KodiException("This device is not on Wi-Fi (or a cable network), and Kodi on the TV is talked to nowhere else.")
            }
            try {
                socket.connect(InetSocketAddress(host, port), min(timeoutMs, CONNECT_MS))
            } catch (error: IOException) {
                // Where a VPN app takes the home network's addresses into its tunnel, that is why nothing
                // answers: it is said, and Kodi is not taken to be closed.
                if (towards(host) == Way.VPN) throw carriedOff()
                // Not there at all: told apart from a Kodi that is there and takes its time to answer.
                throw if (error is SocketTimeoutException) IOException("nothing answers at $host:$port", error) else error
            }
            // Nothing is written before it is known which way the socket went. One that could not be tied went
            // where Android sent it. And a tie does not hold against a VPN app that has made the TV's address
            // one of this device's own, or carries it in its tunnel (see Vpn.astray): a tied one is asked too.
            when (went(socket)) {
                Way.HOME -> Unit
                Way.VPN -> throw carriedOff()
                Way.OTHER -> throw KodiException(
                    "What is sent to Kodi on the TV would not go over Wi-Fi (or a cable network) from here, so nothing was sent.",
                )
            }
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true
            val output = socket.getOutputStream()
            output.write(head.toString().toByteArray(Charsets.ISO_8859_1) + body)
            output.flush()
            // Each read has its time limit (soTimeout); the answer as a whole gets one too.
            val until = System.nanoTime() + (timeoutMs + WHOLE_ANSWER_MS) * 1_000_000L
            try {
                HttpAnswer.read(BufferedInputStream(HttpAnswer.Timed(socket.getInputStream(), until), 8192), MAX_ANSWER)
            } catch (_: NotHttpException) {
                throw notKodi()
            } catch (_: EOFException) {
                throw IOException("Kodi ended the connection")
            }
        } finally {
            runCatching { socket.close() }
        }
        if (code == 401) {
            throw KodiException(
                "Kodi did not take the user name or password. They are set in Kodi under Settings, Services, Control.",
                refused = true,
            )
        }
        if (code != 200) throw notKodi("error $code")
        val answer = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (_: JSONException) {
            throw notKodi()
        } catch (_: StackOverflowError) {
            // Brackets inside brackets, thousands deep: no answer of Kodi's, and more than the reader has room for.
            throw notKodi()
        }
        answer.optJSONObject("error")?.let {
            throw KodiException("Kodi: " + said(it.optString("message"), MAX_MESSAGE).ifEmpty { "it could not do that" }, answered = true)
        }
        return answer.opt("result")
    }

    companion object {
        const val PING_MS = 2_500
        private const val CALL_MS = 6_000
        private const val OPEN_MS = 20_000
        private const val CONNECT_MS = 3_000
        private const val WHOLE_ANSWER_MS = 2_000  // on top of a call's time limit, for the answer to come in whole
        private const val MAX_ANSWER = 1 shl 20
        private const val MAX_LINK = 4096
        private const val MAX_TRACKS = 200
        private const val MAX_NAME = 80
        private const val MAX_MESSAGE = 200
    }
}
