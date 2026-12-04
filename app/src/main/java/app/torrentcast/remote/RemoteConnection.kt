package app.torrentcast.remote

import app.torrentcast.net.LanLine
import app.torrentcast.proto.ProtoMessage
import app.torrentcast.proto.ProtoWriter
import app.torrentcast.shownName
import app.torrentcast.proto.readDelimited
import app.torrentcast.proto.writeDelimited
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Android key codes by short names of this app's own, and by Android's own names. */
object RemoteKeys {
    private val CODES = mapOf(
        "HOME" to 3, "BACK" to 4, "DPAD_UP" to 19, "DPAD_DOWN" to 20, "DPAD_LEFT" to 21, "DPAD_RIGHT" to 22,
        "DPAD_CENTER" to 23, "VOLUME_UP" to 24, "VOLUME_DOWN" to 25, "POWER" to 26, "ENTER" to 66, "DEL" to 67,
        "MENU" to 82, "SEARCH" to 84, "MEDIA_PLAY_PAUSE" to 85, "MEDIA_STOP" to 86, "MEDIA_NEXT" to 87,
        "MEDIA_PREVIOUS" to 88, "MEDIA_REWIND" to 89, "MEDIA_FAST_FORWARD" to 90, "MEDIA_PLAY" to 126,
        "MEDIA_PAUSE" to 127, "VOLUME_MUTE" to 164, "INFO" to 165, "CHANNEL_UP" to 166, "CHANNEL_DOWN" to 167,
        "GUIDE" to 172, "CAPTIONS" to 175, "SETTINGS" to 176, "TV_INPUT" to 178, "SLEEP" to 223, "WAKEUP" to 224,
    )
    private val FRIENDLY = mapOf(
        "up" to "DPAD_UP", "down" to "DPAD_DOWN", "left" to "DPAD_LEFT", "right" to "DPAD_RIGHT",
        "ok" to "DPAD_CENTER", "select" to "DPAD_CENTER", "enter" to "DPAD_CENTER",
        "back" to "BACK", "home" to "HOME", "menu" to "MENU", "settings" to "SETTINGS", "input" to "TV_INPUT",
        "power" to "POWER", "sleep" to "SLEEP", "wake" to "WAKEUP",
        "play" to "MEDIA_PLAY", "pause" to "MEDIA_PAUSE", "playpause" to "MEDIA_PLAY_PAUSE", "stop" to "MEDIA_STOP",
        "next" to "MEDIA_NEXT", "prev" to "MEDIA_PREVIOUS", "ff" to "MEDIA_FAST_FORWARD", "rw" to "MEDIA_REWIND",
        "volup" to "VOLUME_UP", "voldown" to "VOLUME_DOWN", "mute" to "VOLUME_MUTE",
    )

    /** The code for "volup", "VOLUME_UP" or "KEYCODE_VOLUME_UP"; null for a name that is none of the known ones. */
    fun code(name: String): Int? {
        val android = FRIENDLY[name.lowercase()] ?: name.uppercase().removePrefix("KEYCODE_")
        return CODES[android]
    }
}

data class RemoteVolume(val level: Int, val max: Int, val muted: Boolean)

data class RemoteState(
    val started: Boolean = false,
    val isOn: Boolean? = null,
    val volume: RemoteVolume? = null,
    val currentApp: String = "",
    val model: String = "",
    val vendor: String = "",
)

/**
 * An open remote-control connection to a Google TV / Android TV (protocol version 2), after androidtvremote2.
 *
 * Messages are remotemessage.proto RemoteMessage: 1 remote_configure {1 code1, 2 device_info {1 model,
 * 2 vendor, 3 unknown1, 4 unknown2, 5 package_name, 6 app_version}}, 2 remote_set_active {1 active},
 * 8 remote_ping_request {1 val1}, 9 remote_ping_response {1 val1}, 10 remote_key_inject {1 key_code,
 * 2 direction}, 20 remote_ime_key_inject {1 app_info {1 counter, 12 app_package}, 2 text_field_status
 * {1 counter_field}}, 21 remote_ime_batch_edit {1 ime_counter, 2 field_counter, 3 edit_info {1 insert,
 * 2 text_field_status {1 start, 2 end, 3 value}}}, 22 remote_ime_show_request {2 remote_text_field_status},
 * 40 remote_start {1 started}, 50 remote_set_volume_level {6 volume_max, 7 volume_level, 8 volume_muted},
 * 90 remote_app_link_launch_request {1 app_link}.
 */
class RemoteConnection(
    private val input: InputStream,
    private val output: OutputStream,
    private val closer: Closeable,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    enableIme: Boolean,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _state = MutableStateFlow(RemoteState())
    val state: StateFlow<RemoteState> = _state

    /** Completes when the connection has ended: with what ended it, or null when it was closed from here. */
    val closed = CompletableDeferred<Throwable?>()
    private val startedSignal = CompletableDeferred<Unit>()

    private var features = FEATURE_PING or FEATURE_KEY or FEATURE_POWER or FEATURE_VOLUME or FEATURE_APP_LINK or
        (if (enableIme) FEATURE_IME else 0)
    @Volatile private var lastTraffic = clock()
    private var imeCounter = 0
    private var imeFieldCounter = 0
    private var hasImeCounter = false
    private var hasImeFieldCounter = false
    @Volatile private var jobs: List<Job> = emptyList()
    private val writeLock = Any()

    /** The certificate the TV showed when this connection was made: it carries the TV's name and network card address. */
    var tvCertificate: X509Certificate? = null
        private set

    fun start() {
        jobs = listOf(scope.launch(io) { readLoop() }, scope.launch { watchIdle() })
    }

    /** Waits until the TV says it is ready for commands. False when the connection ended, or time ran out, first. */
    suspend fun awaitStarted(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        select {
            startedSignal.onAwait { true }
            closed.onAwait { false }
        }
    } ?: false

    suspend fun close() = withContext(NonCancellable + io) { shutdown(null) }

    /** Ends the connection: off the main thread (closing it writes to the network). */
    private fun shutdown(cause: Throwable?) {
        if (!closed.complete(cause)) return
        runCatching { closer.close() }
        jobs.forEach { it.cancel() }
    }

    private fun readLoop() {
        try {
            while (true) {
                val raw = readDelimited(input) ?: break
                lastTraffic = clock()
                val answer = handle(ProtoMessage.parse(raw))
                if (answer != null) write(answer)
            }
            shutdown(IOException("the TV closed the connection"))
        } catch (error: Throwable) {
            shutdown(error)
        }
    }

    /**
     * The TV pings every five seconds while nothing is sent to it; three missed and it would hang up itself.
     * So do we, once nothing has gone either way for that long.
     */
    private suspend fun watchIdle() {
        while (!closed.isCompleted) {
            delay(2000)
            if (clock() - lastTraffic > IDLE_MS) {
                withContext(NonCancellable + io) { shutdown(IOException("the TV stopped answering")) }
                return
            }
        }
    }

    private fun handle(message: ProtoMessage): ProtoWriter? {
        when {
            message.has(1) -> {  // remote_configure
                val configure = message.message(1)
                val info = configure?.message(2)
                _state.update { it.copy(model = said(info?.string(1)), vendor = said(info?.string(2))) }
                features = features and (configure?.int(1) ?: 0)
                val device = ProtoWriter().int(3, 1).string(4, "1").string(5, "atvremote").string(6, "1.0.0")
                return ProtoWriter().message(1, ProtoWriter().int(1, features).message(2, device))
            }
            message.has(2) -> return ProtoWriter().message(2, ProtoWriter().int(1, features))  // remote_set_active
            message.has(20) -> {  // remote_ime_key_inject: which app is in front, and its text field
                val inject = message.message(20)
                val app = inject?.message(1)
                imeCounter = app?.int(1) ?: 0
                imeFieldCounter = inject?.message(2)?.int(1) ?: 0
                hasImeCounter = imeCounter != 0
                hasImeFieldCounter = imeFieldCounter != 0
                _state.update { it.copy(currentApp = said(app?.string(12))) }
            }
            message.has(22) -> message.message(22)?.message(2)?.let {  // remote_ime_show_request
                imeFieldCounter = it.int(1)
                hasImeFieldCounter = true
            }
            message.has(21) -> message.message(21)?.let {  // remote_ime_batch_edit
                if (!hasImeCounter) imeCounter = it.int(1)
                if (!hasImeFieldCounter) imeFieldCounter = it.int(2)
            }
            message.has(50) -> message.message(50)?.let { level ->  // remote_set_volume_level
                _state.update { it.copy(volume = RemoteVolume(level.int(7), level.int(6), level.bool(8))) }
            }
            message.has(40) -> {  // remote_start
                val on = message.message(40)?.bool(1) ?: false
                _state.update { it.copy(started = true, isOn = on) }
                startedSignal.complete(Unit)
            }
            message.has(8) -> {  // remote_ping_request
                val value = message.message(8)?.int(1) ?: 0
                return ProtoWriter().message(9, ProtoWriter().int(1, value))
            }
        }
        return null
    }

    // What is sent counts against the idle time as what is heard does (androidtvremote2 does the same): a TV
    // does not ping while it is being sent commands, and it answers no key press, so a long run of presses
    // would look like silence otherwise and end the connection under the user's thumb.
    private suspend fun send(message: ProtoWriter) {
        if (closed.isCompleted) throw IOException("the connection to the TV's remote ended")
        lastTraffic = clock()
        withContext(io) { write(message) }
    }

    /** A name the TV gives (its model, the app in front), for the screen. */
    private fun said(text: String?): String = shownName(text.orEmpty(), 80)

    private fun write(message: ProtoWriter) = synchronized(writeLock) { writeDelimited(output, message.toByteArray()) }

    /** One press of a key. */
    suspend fun key(code: Int) = send(ProtoWriter().message(10, ProtoWriter().int(1, code).int(2, DIRECTION_SHORT)))

    /** Opens a link in whichever of the TV's apps takes it, or an app by its id (com.netflix.ninja). */
    suspend fun launch(link: String) = send(ProtoWriter().message(90, ProtoWriter().string(1, link)))

    /** Types into the text field that has the cursor on the TV. Needs a connection made with enableIme. */
    suspend fun text(text: String) {
        val field = ProtoWriter().int(1, text.length).int(2, text.length).string(3, text)
        val edit = ProtoWriter().int(1, 1).message(2, field)
        send(ProtoWriter().message(21, ProtoWriter().int(1, imeCounter).int(2, imeFieldCounter).message(3, edit)))
    }

    companion object {
        private const val FEATURE_PING = 1
        private const val FEATURE_KEY = 2
        private const val FEATURE_IME = 4
        private const val FEATURE_POWER = 32
        private const val FEATURE_VOLUME = 64
        private const val FEATURE_APP_LINK = 512
        private const val DIRECTION_SHORT = 3
        private const val IDLE_MS = 16_000L

        /**
         * Connects and waits for the TV to be ready. Throws NotPairedException when the TV does not know this
         * device's certificate, RemoteUnreachableException when it does not answer.
         *
         * [enableIme] is needed for typing text and for the TV to say which app is in front; without it the
         * TV's own on-screen keyboard keeps working while this is connected.
         */
        suspend fun connect(
            host: String,
            identity: RemoteIdentity,
            scope: CoroutineScope,
            clock: () -> Long,
            enableIme: Boolean = false,
            connectTimeoutMs: Int = 6000,
            /** Whether the certificate the TV presents is that of a TV this device was paired with (see KnownTvs). */
            trusted: (X509Certificate) -> Boolean,
        ): RemoteConnection {
            var line: LanLine? = null
            var connection: RemoteConnection? = null
            try {
                val certificate = withContext(Dispatchers.IO) {
                    // Is this the TV that was paired with? That is asked in the middle of the handshake, before
                    // this device presents its own certificate: what answers at the TV's address and is not
                    // that TV does not get to see who is calling.
                    val opened = try {
                        RemotePairing.connectTo(host, REMOTE_PORT, identity, connectTimeoutMs, trusted)
                    } catch (error: SSLException) {
                        if (hungUp(error)) throw RemoteUnreachableException("the TV hung up while connecting", error)
                        throw NotPairedException("the TV has not accepted this device as a remote yet")
                    }
                    line = opened
                    // And once more of the connection as it stands, before a single message goes out.
                    val presented = runCatching { opened.socket.session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                    if (presented == null || !trusted(presented)) throw UnknownTvException()
                    presented
                }
                val opened = line ?: throw RemoteUnreachableException("the TV's remote did not open")
                val made = RemoteConnection(
                    opened.socket.getInputStream(), opened.socket.getOutputStream(), opened, scope, clock, enableIme,
                )
                connection = made
                made.tvCertificate = certificate
                made.start()
                if (!made.awaitStarted(10_000)) {
                    val cause = if (made.closed.isCompleted) made.closed.await() else null
                    // With TLS 1.3 a TV that does not know the certificate lets the handshake through and hangs up after it.
                    if (cause is SSLException && !hungUp(cause)) {
                        throw NotPairedException("the TV no longer accepts this device as a remote")
                    }
                    throw RemoteUnreachableException("the TV's remote did not get ready", cause)
                }
                return made
            } catch (error: Throwable) {
                // Also when whoever asked for the connection no longer wants it: nothing half-open stays behind.
                withContext(NonCancellable + Dispatchers.IO) {
                    connection?.close() ?: line?.close()
                }
                throw error
            }
        }

        /**
         * Whether a TLS failure is the line going down (a TV that is starting up, or going to sleep) rather
         * than the TV turning this device's certificate away.
         */
        internal fun hungUp(error: Throwable): Boolean {
            var at: Throwable? = error
            repeat(6) {
                val here = at ?: return false
                if (here is SocketException || here is SocketTimeoutException) return true
                if (HUNG_UP.containsMatchIn(here.message.orEmpty())) return true
                at = here.cause
            }
            return false
        }

        private val HUNG_UP = Regex("reset by peer|broken pipe|timed out|timeout", RegexOption.IGNORE_CASE)
    }
}
