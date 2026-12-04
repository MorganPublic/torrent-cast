package app.torrentcast.cast

import app.torrentcast.shownName
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Something the TV refused or did not answer. [code] is the TV's own error number, when it gave one. */
class CastException(message: String, val code: Int? = null, val loadFailed: Boolean = false) : IOException(message)

/**
 * A Cast sender on one open connection to a TV: it follows what the TV reports (the app that is open, the
 * volume, the video and where it is) and sends it commands.
 *
 * The connection is used until it ends ([closed]); a new one is a new CastClient.
 */
class CastClient(
    private val channel: CastChannel,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _receiver = MutableStateFlow<ReceiverStatus?>(null)
    private val _media = MutableStateFlow<MediaStatus?>(null)
    private val _messages = MutableSharedFlow<CastMessage>(extraBufferCapacity = 32)

    /** The TV's own state; null until it has answered once. */
    val receiver: StateFlow<ReceiverStatus?> = _receiver

    /** The video on the TV; null when its app has none (or is not one that says). */
    val media: StateFlow<MediaStatus?> = _media

    /**
     * Whether [media] says what is so. False from meeting an app on the TV (on connecting, or when the app
     * changes) until that app has said what it plays: a null [media] then means "not heard yet", not "nothing".
     */
    val mediaKnown: StateFlow<Boolean> get() = _mediaKnown
    private val _mediaKnown = MutableStateFlow(false)

    /** [media] and [mediaKnown] as they belong together: for a reader that acts on the one in the light of the other. */
    data class Playing(val media: MediaStatus?, val known: Boolean)

    val playing: StateFlow<Playing> get() = _playing
    private val _playing = MutableStateFlow(Playing(null, false))

    private fun heard(media: MediaStatus?, known: Boolean) {
        _playing.value = Playing(media, known)
        _media.value = media
        _mediaKnown.value = known
    }

    /** Messages in namespaces this class does not handle itself (an app's own, such as YouTube's). */
    val messages: SharedFlow<CastMessage> = _messages

    /** Completes when the connection has ended: with what ended it, or null when it was closed from here. */
    val closed = CompletableDeferred<Throwable?>()

    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    private val requestIds = AtomicInteger(0)
    private val transports: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile private var mediaTransport: String? = null
    @Volatile private var lastHeard = clock()
    @Volatile private var jobs: List<Job> = emptyList()

    /** Says hello to the TV, starts listening, and returns once the TV has reported its state. */
    suspend fun start(timeoutMs: Long = 8000) {
        send(NS_CONNECTION, PLATFORM_ID, connectMessage())
        jobs = listOf(scope.launch(io) { readLoop() }, scope.launch { watchSilence() }, scope.launch { heartbeat() })
        request(NS_RECEIVER, PLATFORM_ID, JSONObject().put("type", "GET_STATUS"), timeoutMs)
    }

    /** Ends the connection. (Off the main thread: closing a TLS connection writes to the network.) */
    suspend fun close() = withContext(NonCancellable + io) { shutdown(null) }

    /** Ends the connection: off the main thread (it writes to the network). */
    private fun shutdown(cause: Throwable?) {
        if (!closed.complete(cause)) return
        // Goodbye is said only on a connection that is closed from here: one that broke has nobody listening.
        // It is given a second to go out: a device that takes nothing is not waited for on the way out.
        if (cause == null) {
            runCatching { channel.send(CastMessage(SENDER_ID, PLATFORM_ID, NS_CONNECTION, """{"type":"CLOSE"}"""), GOODBYE_MS) }
        }
        channel.close()
        jobs.forEach { it.cancel() }
        val error = CastException("the connection to the TV ended")
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
    }

    private fun readLoop() {
        try {
            while (true) {
                val message = channel.read() ?: break
                lastHeard = clock()
                handle(message)
            }
            shutdown(IOException("the TV closed the connection"))
        } catch (error: Throwable) {
            shutdown(error)
        }
    }

    /**
     * Ends a connection the TV has gone quiet on. Apart from [heartbeat]: what that sends can be held up by a
     * device that reads nothing, and the watch for silence must go on then.
     */
    private suspend fun watchSilence() {
        while (scope.isActive && !closed.isCompleted) {
            delay(HEARTBEAT_MS)
            if (clock() - lastHeard > SILENCE_MS) {
                withContext(NonCancellable + io) { shutdown(IOException("the TV stopped answering")) }
                return
            }
        }
    }

    /** A sign of life every few seconds: a TV hangs up on a sender it does not hear from, and answers each one. */
    private suspend fun heartbeat() {
        while (scope.isActive && !closed.isCompleted) {
            delay(HEARTBEAT_MS)
            runCatching { send(NS_HEARTBEAT, PLATFORM_ID, JSONObject().put("type", "PING")) }
        }
    }

    private fun handle(message: CastMessage) {
        val data = try {
            JSONObject(message.payload)
        } catch (_: Exception) {
            return
        }
        val type = data.optString("type")
        when (message.namespace) {
            // Answered to whoever asked, as long as its name is one a TV's parts have: the answer carries it.
            NS_HEARTBEAT -> if (type == "PING" && message.source.length <= MAX_ID) {
                channel.send(CastMessage(SENDER_ID, message.source, NS_HEARTBEAT, """{"type":"PONG"}"""))
            }
            NS_CONNECTION -> if (type == "CLOSE") {
                transports.remove(message.source)
                if (message.source == mediaTransport) {
                    mediaTransport = null
                    heard(null, true)  // the app has gone: it plays nothing
                }
            }
            NS_RECEIVER -> if (type == "RECEIVER_STATUS") onReceiverStatus(ReceiverStatus.parse(data.optJSONObject("status")))
            NS_MEDIA -> if (type == "MEDIA_STATUS") onMediaStatus(data, message.source)
            else -> _messages.tryEmit(message)
        }
        val id = data.optInt("requestId", 0)
        if (id != 0) pending.remove(id)?.complete(data)
    }

    private fun onReceiverStatus(status: ReceiverStatus) {
        val app = status.app
        val transport = app?.transportId?.takeIf { it.isNotEmpty() }
        val speaksMedia = app != null && NS_MEDIA in app.namespaces
        val wanted = if (speaksMedia) transport else null
        if (wanted != mediaTransport) {
            mediaTransport = wanted
            // Another app: what was said about the last one's video is over, and until this one has answered
            // nothing is known. No app that plays video: nothing is playing.
            heard(null, wanted == null)
        } else if (wanted == null && !_mediaKnown.value) {
            heard(null, true)
        }
        // What answers as the TV could name another app with every message: only the last few are kept.
        if (transport != null && transport !in transports && transports.size >= MAX_TRANSPORTS) transports.clear()
        if (transport != null && transports.add(transport)) {
            channel.send(CastMessage(SENDER_ID, transport, NS_CONNECTION, connectMessage().toString()))
            if (speaksMedia) {
                val ask = JSONObject().put("type", "GET_STATUS").put("requestId", requestIds.incrementAndGet())
                channel.send(CastMessage(SENDER_ID, transport, NS_MEDIA, ask.toString()))
            }
        }
        _receiver.value = status
    }

    private fun onMediaStatus(data: JSONObject, source: String) {
        if (source != mediaTransport) return  // an app that has gone since
        val entry = data.optJSONArray("status")?.optJSONObject(0)
        heard(if (entry == null) null else MediaStatus.parse(entry, _media.value, clock()), true)
    }

    private suspend fun send(namespace: String, destination: String, payload: JSONObject) {
        if (closed.isCompleted) throw CastException("the connection to the TV ended")
        withContext(io) { channel.send(CastMessage(SENDER_ID, destination, namespace, payload.toString())) }
    }

    private suspend fun request(namespace: String, destination: String, payload: JSONObject, timeoutMs: Long = 10_000): JSONObject {
        val id = requestIds.incrementAndGet()
        payload.put("requestId", id)
        val answer = CompletableDeferred<JSONObject>()
        pending[id] = answer
        try {
            send(namespace, destination, payload)
            return withTimeout(timeoutMs) { answer.await() }
        } catch (_: TimeoutCancellationException) {
            throw CastException("the TV did not answer")
        } catch (error: IOException) {
            throw error as? CastException ?: CastException("the connection to the TV ended: ${error.message ?: error.javaClass.simpleName}")
        } finally {
            pending.remove(id)
        }
    }

    // ------------------------------------------------------------------ the TV itself

    suspend fun refresh() {
        request(NS_RECEIVER, PLATFORM_ID, JSONObject().put("type", "GET_STATUS"))
        mediaTransport?.let { transport ->
            runCatching { request(NS_MEDIA, transport, JSONObject().put("type", "GET_STATUS"), 5000) }
        }
    }

    suspend fun setVolume(level: Double) {
        if (!level.isFinite()) return
        val volume = JSONObject().put("level", level.coerceIn(0.0, 1.0))
        request(NS_RECEIVER, PLATFORM_ID, JSONObject().put("type", "SET_VOLUME").put("volume", volume))
    }

    suspend fun setMuted(muted: Boolean) {
        val volume = JSONObject().put("muted", muted)
        request(NS_RECEIVER, PLATFORM_ID, JSONObject().put("type", "SET_VOLUME").put("volume", volume))
    }

    /** Opens the app on the TV (it stays as it is when that app is open already) and returns it. */
    suspend fun launch(appId: String, timeoutMs: Long = 30_000): CastApp {
        _receiver.value?.app?.takeIf { it.appId == appId && it.transportId.isNotEmpty() }?.let { return it }
        val answer = request(NS_RECEIVER, PLATFORM_ID, JSONObject().put("type", "LAUNCH").put("appId", appId), timeoutMs)
        if (answer.optString("type") == "LAUNCH_ERROR") {
            throw CastException("the TV could not open the app (${reason(answer, "no reason given")})")
        }
        val status = withTimeoutOrNull(timeoutMs) {
            _receiver.first { status ->
                val open = status?.app
                open != null && open.appId == appId && open.transportId.isNotEmpty()
            }
        }
        return status?.app ?: throw CastException("the TV did not open the app")
    }

    /** Closes the app that is open on the TV: the TV goes back to its home screen. */
    suspend fun stopApp() {
        val app = _receiver.value?.app ?: return
        if (app.isIdleScreen) return
        request(NS_RECEIVER, PLATFORM_ID, JSONObject().put("type", "STOP").put("sessionId", app.sessionId))
    }

    /** A message for the open app, in a namespace of its own. */
    suspend fun sendToApp(namespace: String, payload: JSONObject) {
        val transport = _receiver.value?.app?.transportId?.takeIf { it.isNotEmpty() }
            ?: throw CastException("no app is open on the TV")
        send(namespace, transport, payload)
    }

    // ------------------------------------------------------------------ the video

    /**
     * Hands a video to the TV's own player (the Default Media Receiver). Returns once the TV has taken it;
     * throws a CastException with loadFailed set when the TV says it cannot load it.
     */
    suspend fun load(request: LoadRequest, timeoutMs: Long = 30_000) {
        val app = launch(APP_MEDIA_RECEIVER, timeoutMs)
        val answer = request(NS_MEDIA, app.transportId, request.toJson(app.sessionId), timeoutMs)
        when (val type = answer.optString("type")) {
            "MEDIA_STATUS" -> Unit
            "LOAD_FAILED" -> {
                val code = answer.optInt("detailedErrorCode", -1).takeIf { it >= 0 }
                throw CastException(
                    "the TV could not play it (" + (code?.let { "error $it: " } ?: "") +
                        "a format it cannot play, or a file it could not fetch)",
                    code, loadFailed = true,
                )
            }
            "LOAD_CANCELLED" -> throw CastException("the TV dropped it for something else")
            else -> throw CastException("the TV did not take the video (${"${shownName(type, MAX_REASON)} ${reason(answer, "")}".trim()})")
        }
    }

    suspend fun play() = mediaCommand("PLAY")

    suspend fun pause() = mediaCommand("PAUSE")

    suspend fun seek(seconds: Double) {
        if (!seconds.isFinite()) throw CastException("that is not a place in the video")
        mediaCommand("SEEK") { put("currentTime", seconds.coerceAtLeast(0.0)) }
    }

    /** Which of the tracks named in the load are shown; none switches subtitles off. */
    suspend fun setActiveTracks(ids: List<Int>) = mediaCommand("EDIT_TRACKS_INFO") { put("activeTrackIds", JSONArray(ids)) }

    private suspend fun mediaCommand(type: String, fill: JSONObject.() -> Unit = {}) {
        val transport = mediaTransport ?: throw CastException("nothing is playing on the TV")
        val status = _media.value ?: throw CastException("nothing is playing on the TV")
        val message = JSONObject().put("type", type).put("mediaSessionId", status.mediaSessionId)
        message.fill()
        val answer = request(NS_MEDIA, transport, message)
        when (answer.optString("type")) {
            "INVALID_REQUEST", "INVALID_PLAYER_STATE" ->
                throw CastException("the TV's player would not do that now (${reason(answer, answer.optString("type"))})")
        }
    }

    /**
     * The reason the TV gave, as it can be shown: it is that device's own text, of any length and with whatever
     * it put into it (see shownName). [otherwise] when it gave none.
     */
    private fun reason(answer: JSONObject, otherwise: String): String =
        shownName(answer.optString("reason"), MAX_REASON).ifEmpty { otherwise }

    private fun connectMessage(): JSONObject =
        JSONObject().put("type", "CONNECT").put("origin", JSONObject()).put("userAgent", "TorrentCast")

    companion object {
        private const val HEARTBEAT_MS = 5000L
        private const val SILENCE_MS = 20_000L
        private const val GOODBYE_MS = 1000L
        private const val MAX_REASON = 120     // characters of a reason the TV gives that are shown
        private const val MAX_TRANSPORTS = 16  // apps on the TV that were said hello to, on one connection

        /** Opens a connection to the TV and starts a client on it. The caller's scope outlives the client. */
        suspend fun connect(
            host: String,
            port: Int,
            scope: CoroutineScope,
            clock: () -> Long,
            connectTimeoutMs: Int = 6000,
        ): CastClient {
            // Opened on another thread, which a cancel does not stop: a connection that is made after the
            // cancel is closed here, not left open with nobody at this end.
            var opened: CastChannel? = null
            val channel = try {
                withContext(Dispatchers.IO) { CastChannel.open(host, port, connectTimeoutMs).also { opened = it } }
            } catch (error: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) { opened?.close() }
                throw error
            }
            val client = CastClient(channel, scope, clock)
            try {
                client.start()
            } catch (error: Throwable) {
                client.close()
                throw error
            }
            return client
        }
    }
}
