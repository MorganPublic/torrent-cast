package app.torrentcast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import app.torrentcast.cast.APP_MEDIA_RECEIVER
import app.torrentcast.cast.APP_YOUTUBE
import app.torrentcast.cast.CastApp
import app.torrentcast.cast.CastClient
import app.torrentcast.cast.CastDevice
import app.torrentcast.cast.CastException
import app.torrentcast.cast.Discovery
import app.torrentcast.cast.Links
import app.torrentcast.cast.LoadRequest
import app.torrentcast.cast.LoadTrack
import app.torrentcast.cast.MediaStatus
import app.torrentcast.cast.ReceiverStatus
import app.torrentcast.cast.castYouTube
import app.torrentcast.data.Settings
import app.torrentcast.data.SettingsStore
import app.torrentcast.media.ContentUriMedia
import app.torrentcast.media.GrowingFile
import app.torrentcast.media.Languages
import app.torrentcast.media.MediaServer
import app.torrentcast.media.PickedFile
import app.torrentcast.media.ServedMedia
import app.torrentcast.media.ServedTrack
import app.torrentcast.media.Probe
import app.torrentcast.media.Recent
import app.torrentcast.media.Subtitles
import app.torrentcast.media.VideoPlan
import app.torrentcast.media.VideoStart
import app.torrentcast.media.VideoTools
import app.torrentcast.torrent.FileMedia
import app.torrentcast.torrent.LibraryItem
import app.torrentcast.tv.KodiClient
import app.torrentcast.tv.KodiEnd
import app.torrentcast.tv.KodiException
import app.torrentcast.tv.KodiPlayback
import app.torrentcast.tv.KodiStatus
import app.torrentcast.tv.KodiTrack
import app.torrentcast.net.BuiltInVpn
import app.torrentcast.net.CarriedOffException
import app.torrentcast.net.LocalNetwork
import app.torrentcast.net.Vpn
import app.torrentcast.remote.KnownTvs
import app.torrentcast.remote.NotPairedException
import app.torrentcast.remote.RemoteConnection
import app.torrentcast.remote.RemoteIdentity
import app.torrentcast.remote.RemoteKeys
import app.torrentcast.remote.RemotePairing
import app.torrentcast.remote.RemoteState
import app.torrentcast.remote.UnknownTvException
import app.torrentcast.remote.forgetIdentity
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Torrent Cast itself, without its screen: the link to the TV, what is playing, the queue, the remote control.
 *
 * One of these lives for as long as the app's process. Everything here runs on the main thread; whatever
 * touches the network or a file is handed to another and awaited.
 */
class Controller(context: Context) {
    private val context: Context = context.applicationContext

    // Something unexpected in one piece of work ends that piece, and is said on the screen. It does not end
    // the app, and with it what is playing and what is downloading.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error -> unexpected(error) }
    )
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
    private val identityDir: File get() = context.filesDir

    val store = SettingsStore(File(context.filesDir, "settings.json")).also { store ->
        store.onFailure = { error -> scope.launch { say("The settings could not be kept on this device (${reason(error)}).", true) } }
    }
    val settings: StateFlow<Settings> get() = store.settings

    // ------------------------------------------------------------------ what the screen shows

    private val _castLine = MutableStateFlow(StatusLine(Dot.GREY, CAST_NONE))
    private val _remoteLine = MutableStateFlow(StatusLine(Dot.GREY, REMOTE_NONE))
    private val _remoteState = MutableStateFlow(RemoteLinkState.NO_ADDRESS)
    private val _nowPlaying = MutableStateFlow(NowPlaying())
    private val _volume = MutableStateFlow(VolumeState())
    private val _queue = MutableStateFlow<List<QueueItem>>(emptyList())
    private val _current = MutableStateFlow<QueueItem?>(null)
    private val _casting = MutableStateFlow(false)
    private val _held = MutableStateFlow(false)
    private val _subtitleMenu = MutableStateFlow(SubtitleMenu())
    private val _message = MutableStateFlow(
        if (store.startedAfresh) {
            Message(
                "The settings could not be read and start afresh: the TV has to be chosen again. Downloads are kept until " +
                    "you delete them; how long they are kept is set under Settings.",
                true,
            )
        } else {
            Message(hint(store.value.player))
        }
    )
    private val _pairing = MutableStateFlow<PairingState>(PairingState.Idle)
    private val _found = MutableStateFlow<List<CastDevice>>(emptyList())
    private val _searching = MutableStateFlow(false)
    private val _background = MutableStateFlow(false)
    private val _keepAwake = MutableStateFlow(false)

    val castLine: StateFlow<StatusLine> = _castLine
    val remoteLine: StateFlow<StatusLine> = _remoteLine
    val remoteState: StateFlow<RemoteLinkState> = _remoteState
    val nowPlaying: StateFlow<NowPlaying> = _nowPlaying
    val volume: StateFlow<VolumeState> = _volume
    val queue: StateFlow<List<QueueItem>> = _queue

    /** What this device put on the TV and still follows; null when it put nothing there. */
    val current: StateFlow<QueueItem?> = _current

    /** True from "Cast to TV" until the TV has taken the video. */
    val casting: StateFlow<Boolean> = _casting

    /** The queue waits for Next (something was stopped, or failed): nothing lands on a TV uninvited. */
    val held: StateFlow<Boolean> = _held
    val subtitleMenu: StateFlow<SubtitleMenu> = _subtitleMenu

    private val _soundMenu = MutableStateFlow(SoundMenu())
    val soundMenu: StateFlow<SoundMenu> = _soundMenu

    private val _castStage = MutableStateFlow("")
    /** What is being done to a video before it goes to the TV ("Converting sound… 40 %"); "" when nothing is. */
    val castStage: StateFlow<String> = _castStage
    val message: StateFlow<Message> = _message
    val pairing: StateFlow<PairingState> = _pairing
    val found: StateFlow<List<CastDevice>> = _found
    val searching: StateFlow<Boolean> = _searching

    /** There is work that must go on when the screen is left: something this device cast is on the TV. */
    val backgroundWork: StateFlow<Boolean> = _background

    /** This device must stay awake and on Wi-Fi: the TV fetches the video from it, or the queue has more. */
    val keepAwake: StateFlow<Boolean> = _keepAwake

    private val _lastStart = MutableStateFlow("")
    /** How long each stage took when a torrent was last started on the TV, and by which player; "" until there is one. */
    val lastStart: StateFlow<String> = _lastStart

    // ------------------------------------------------------------------ what it keeps to itself

    /** One thing this device put on the TV, from "Cast to TV" until it has ended. */
    private class Session(
        var item: QueueItem,           // gains the tracks found inside the video once it has been looked into
        val staleContent: String,   // what was on the TV before: its status is not this video's
        var startedMs: Long,
        val startAt: Double,
        var activeTrack: Int?,
    ) {
        var contentId: String? = null  // the link the TV's own player was given; null for a cast to a TV app
        var server: MediaServer? = null
        var standing: Session? = null  // what this device still has on the TV until this one gets there
        var sent = false               // it has been handed to the TV (which then drops what it had)
        var loaded = false             // the TV has taken it
        var seen = false               // the TV has been seen playing it
        var confirmed = false          // the subtitle track has been checked once it played
        var stopped = false            // Stop was pressed here
        var last: MediaStatus? = null
        var probe: Probe? = null       // what is inside the video, when it could be looked into
        var growing = false            // a torrent's video that was still arriving when it was cast
        var live: Live? = null         // it goes to the TV while it is converted: one stream, with no skipping in it
        var stage = ""               // what is being done to the video before it goes to the TV
        var preparing = false          // that is going on now (a late word of its progress is not shown)
        var stages: Stages? = null     // a torrent handed over while it downloads: how its start went so far
        @Volatile var firstRead = 0L   // when the TV first asked for the video
        var timed = false              // its start-up times have been told
        var warning: String? = null    // what the TV may make of it, found while it was made ready; said once it plays
        var savedMs = 0L               // when where it is was last kept for "Resume at"
        var unsaidSince = 0L           // since when the app on the TV has not said what it plays; 0: it has

        fun warn(text: String) {
            warning = listOfNotNull(warning, text).joinToString(" ")
        }

        fun isOurs(media: MediaStatus, now: Long): Boolean =
            contentId?.let { media.contentId == it } ?: (media.contentId != staleContent || now - startedMs > FRESH_MS)

        /** Whether it had all but played out when the TV was last heard about it. */
        fun nearEnd(now: Long): Boolean {
            val status = last ?: return false
            val duration = status.duration ?: return false
            return status.position(now) >= duration - max(2.0, min(20.0, 0.1 * duration))
        }
    }

    /**
     * A torrent's video that is given other sound (or made another kind of file) while it arrives. The TV
     * reads what has been written so far; when the download and this are done, it is a converted video like
     * any other.
     */
    private class Live(val source: ServedMedia, val label: String, val target: File) {
        @Volatile var part: File? = null   // what is written, until it is all there and gets [target]'s name
        @Volatile var state = GrowingFile.State.GROWING
        @Volatile var seconds = 0.0        // how much of the video has been converted
        var job: Job? = null
    }

    @Volatile private var live: Live? = null

    /**
     * A video that Kodi on the TV plays (the other player, beside the TV's own Cast player). One on this
     * device is served from it for as long as Kodi reads it, and Kodi is asked now and then how far it is.
     */
    private class KodiPlay(val item: QueueItem, val stages: Stages?) {
        val id: String? get() = item.libraryId  // a download: its place under Downloads
        val label: String get() = item.label
        var server: MediaServer? = null
        var base = ""                  // where that server is, as the TV reaches it
        var nextTrack = OWN_TRACKS     // the number the next subtitle file that is added for it gets
        var client: KodiClient? = null
        var playback: KodiPlayback? = null
        var job: Job? = null
        var mark = ""                  // the part of its link that only it has
        var last: KodiStatus? = null   // what Kodi last said of it, or was last told from here
        var stampMs = 0L               // when that was
        val orders = Mutex()           // what Kodi is told about it goes there in the order it was pressed
        var seeks = 0                  // how often it was sent elsewhere in the video from here
        var soughtUntil = 0L           // until when the place it was sent to stands against what Kodi says
        var toggles = 0                // how often play or pause was pressed here
        var toggledUntil = 0L          // until when that press stands against what Kodi says
        var stage = "Starting Kodi"    // what is going on until it plays
        var playing = false            // Kodi has been seen playing it
        @Volatile var firstRead = 0L   // when the TV first asked for the video
        var savedMs = 0L               // when where it is was last kept for "Resume at"
        var under: List<KodiOn> = emptyList()  // what Kodi had on before it, until Kodi is seen to play this instead
        var standing: List<MediaServer> = emptyList()  // what served those: Kodi plays them until it has opened this
    }

    /** A video that Kodi has on, or was told to open, through this device: enough to know it again and stop it. */
    private class KodiOn(val client: KodiClient, val player: Int?, val mark: String)

    private var kodi: KodiPlay? = null

    private val client = MutableStateFlow<CastClient?>(null)
    private val remote = MutableStateFlow<RemoteConnection?>(null)
    private val foreground = MutableStateFlow(false)
    private val castRetry = MutableStateFlow(0)
    private val remoteRetry = MutableStateFlow(0)
    private val pairingBusy = MutableStateFlow(false)

    private val waiting = ArrayList<QueueItem>()
    private var session: Session? = null
    private var hold = false
    private var castJob: Job? = null
    private var nextId = 1L
    private var messageSerial = 0L
    // The message that says why a download's video did not play, if one did (none has the number this starts with).
    private var unplayedSerial = -1L
    // The TVs (addresses) that refused AAC surround sound since the app was started (see [stereoFor]).
    private val stereoNow = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var handing = 0  // downloads on their way to the TV whose subtitle files are being read first

    private var castVolume: VolumeState? = null
    private var volumeJob: Job? = null
    private var walk = 0
    private var walking = false
    private val remoteCommands = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var typing: Job? = null

    private var pairingSession: RemotePairing? = null
    private var pairingIdentity: RemoteIdentity? = null
    private var pairingHost = ""     // the address the pairing was opened with: the one that is then known
    @Volatile private var pairingRun = 0
    @Volatile private var pairingOpening: RemotePairing? = null  // one the TV has not shown its code for yet

    private val discovery by lazy { Discovery(this.context) }
    private var searchJob: Job? = null

    private val vpn = Vpn(this.context).also { LocalNetwork.home = it }

    /** ffprobe and ffmpeg: what is inside a video, its subtitles, and sound a TV plays. */
    private val tools = VideoTools(this.context)

    /** What has been found inside the videos looked into lately, and the subtitles read out of them. */
    private val looks = Recent<Probe>(24)

    // What was seen in a torrent's video when it was asked whether it plays as it is: not looked up again
    // seconds later, when it goes to the TV.
    @Volatile private var glance: Pair<ServedMedia, Probe>? = null
    private val texts = Recent<Map<Int, String>>(4)

    /** Videos that were given other sound for the TV. They are as large as the videos themselves. */
    private val converted = File(this.context.filesDir, "converted")

    /** Torrent Cast's own VPN, made from the user's WireGuard file. */
    val tunnel = BuiltInVpn(this.context, scope).also { own -> vpn.ours = { own.isOn } }

    /** Torrent downloads, and what they have left on this device. */
    val downloads = Downloads(
        this.context, scope, store, vpn, tunnel,
        say = ::downloadSays,
        changed = ::publish,
        inUse = { (waiting.map { it.libraryId } + session?.item?.libraryId + session?.standing?.item?.libraryId + kodi?.id).filterNotNull().toSet() },
        ready = ::playDownload,
        stopped = ::downloadStopped,
        plays = ::playsAsItIs,
        deleted = ::downloadDeleted,
        direct = { store.value.player == Player.KODI && store.value.device.isNotEmpty() },
    )

    /** Whether a VPN is connected on this device, for the Settings screen. */
    val vpnAddress: StateFlow<String?> get() = vpn.address

    /** A VPN that is up on this device and is none for torrents, for the Settings screen. Looked up when asked. */
    fun idleVpn(): Vpn.Idle? = vpn.idle()

    init {
        scope.launch { runCastLink() }
        scope.launch { runRemoteLink() }
        scope.launch {
            for (command in remoteCommands) {
                try {
                    command()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    unexpected(error)
                }
            }
        }
        // What a conversion, or a reading of subtitles, that was cut short left behind.
        scope.launch(Dispatchers.IO) {
            runCatching { tools.sweep() }
            runCatching { sweepConverted(starting = true) }
        }
    }

    private val tvName: String get() = store.value.deviceName.ifEmpty { store.value.device.ifEmpty { "the TV" } }

    private fun say(text: String, error: Boolean = false) {
        _message.value = Message(text, error, ++messageSerial)
    }

    /**
     * What the downloads have to say. News of theirs does not take the place of the reason a download's video
     * did not play, while that is still on the screen: it is put after it. The download goes on after such a
     * refusal, and "Downloaded" would otherwise be all that is left to read of it.
     */
    private fun downloadSays(text: String, error: Boolean) {
        val shown = _message.value
        if (!error && shown.text.isNotEmpty() && shown.serial == unplayedSerial) say("${shown.text} $text", true)
        else say(text, error)
    }

    /** Something that should not happen did, in a piece of work that has ended with it. From any thread. */
    private fun unexpected(error: Throwable) {
        scope.launch { say("Something went wrong inside Torrent Cast (${error.javaClass.simpleName}). What it was doing has stopped.", true) }
    }

    /**
     * Runs [work] again when it ended in something unexpected: the link to the TV is not lost for the rest
     * of the run to one answer that nothing here was written for.
     */
    private suspend fun again(work: suspend () -> Unit) {
        while (true) {
            try {
                work()
                return
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                unexpected(error)
                delay(RETRY_MS)
            }
        }
    }

    /** Takes the bottom line off the screen: an error stays there until then, or until something else is said. */
    fun clearMessage() {
        _message.value = Message(serial = ++messageSerial)
    }

    private fun reason(error: Throwable): String {
        // A user name and password that were held back are why Kodi said no: that is said, not that they are wrong.
        if (error is KodiException && error.refused && store.value.let { it.device.isNotEmpty() && !it.kodiKnown }) return KODI_HELD
        return error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }

    /** The screen is in front (or no longer). The links to the TV are kept only while someone looks, or something plays. */
    fun setForeground(value: Boolean) {
        foreground.value = value
    }

    /** Try both links again now: Refresh, or a permission that has just been given. */
    fun refresh() {
        val c = client.value
        if (c == null) castRetry.value++ else scope.launch { runCatching { c.refresh() } }
        if (remote.value == null) remoteRetry.value++
    }

    // ------------------------------------------------------------------ the Cast link

    private data class CastTarget(val host: String, val port: Int, val wanted: Boolean, val retry: Int)

    private suspend fun runCastLink() {
        combine(store.settings, foreground, _background, castRetry) { settings, front, work, retry ->
            CastTarget(settings.device, settings.devicePort, front || work, retry)
        }.distinctUntilChanged().collectLatest { target -> again { castLink(target) } }
    }

    private suspend fun castLink(target: CastTarget) {
        if (target.host.isEmpty()) {
            _castLine.value = StatusLine(Dot.GREY, CAST_NONE)
            castGone()
            return
        }
        if (!target.wanted) {
            // Nobody looks, and nothing plays: the connection has been let go, and the screen does not go on
            // saying that it is there.
            if (_castLine.value.dot == Dot.GREEN) {
                _castLine.value = StatusLine(Dot.AMBER, "Cast: checking…")
                castGone()
            }
            return
        }
        if (_castLine.value.dot != Dot.GREEN) _castLine.value = StatusLine(Dot.AMBER, "Cast: checking…")
        var downSince = clock()  // since when there has been no connection that held
        var failed = 0           // tries since then

        // Nothing has been heard for so long that what was playing cannot be followed any more. Not one that
        // is still being made ready: that has not been on the TV yet, and says so itself if the TV stays away.
        fun giveUp() {
            // Counted from when the video went to the TV, where that was later: one put on a TV that had only
            // just come back has not been lost for as long as the TV was away before it.
            session?.takeIf { it.loaded && clock() - maxOf(downSince, it.startedMs) > GIVE_UP_MS }?.let { lost ->
                ended(lost, finished = false, note = "The TV stopped answering while \"${lost.item.label}\" was on.")
            }
        }
        while (true) {
            var carried = false
            val c = try {
                CastClient.connect(target.host, target.port, scope, clock)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                carried = carriedOff(error)
                null
            }
            if (c == null) {
                _castLine.value = StatusLine(Dot.RED, if (carried) CAST_CARRIED else CAST_OFFLINE)
                castGone()
                giveUp()
                // A TV that only dropped the line (its Wi-Fi, a restart of its Cast service) is back in seconds.
                delay(if (failed++ < 2) 2_000L else RETRY_MS)
                continue
            }
            val up = clock()
            try {
                client.value = c
                coroutineScope {
                    val watch = launch {
                        combine(c.receiver, c.playing) { receiver, playing -> receiver to playing }
                            .collect { (receiver, playing) -> applyStatus(c, receiver, playing) }
                    }
                    val poll = launch {
                        // The TV reports when something changes; asking now and then keeps the position true
                        // (and asks again an app that has not yet said what it plays).
                        while (true) {
                            delay(POLL_MS)
                            if (c.media.value?.active == true || !c.mediaKnown.value) runCatching { c.refresh() }
                            // An app that stays silent changes nothing that is watched: looked at from here, too.
                            if (!c.mediaKnown.value) applyStatus(c, c.receiver.value, c.playing.value)
                        }
                    }
                    c.closed.await()
                    watch.cancel()
                    poll.cancel()
                }
            } finally {
                client.value = null
                c.close()
            }
            _castLine.value = StatusLine(Dot.AMBER, "Cast: checking…")
            if (clock() - up >= STEADY_MS) {
                failed = 0
                downSince = clock()
                delay(1500)
            } else {
                // A TV that takes the connection and drops it at once is asked again less and less often, as
                // one that does not answer is; and it counts as away for as long as it goes on like that.
                giveUp()
                delay(if (failed++ < 2) 1500 else RETRY_MS)
            }
        }
    }

    /** Whether a connection to the TV came to nothing because a VPN app took it (see [CarriedOffException]). */
    private fun carriedOff(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(8).any { it is CarriedOffException }

    /** Nothing is known about the TV now. */
    private fun castGone() {
        castVolume = null
        showVolume()
        _nowPlaying.value = kodi?.let(::kodiShown) ?: session?.let { NowPlaying(title = it.item.label) } ?: NowPlaying()
        publish()
    }

    private fun applyStatus(c: CastClient, receiver: ReceiverStatus?, playing: CastClient.Playing) {
        if (client.value !== c) return
        val media = playing.media
        val now = clock()
        val app = receiver?.app?.takeIf { !it.isIdleScreen }
        val name = app?.displayName.orEmpty()
        _castLine.value = StatusLine(Dot.GREEN, if (name.isNotEmpty()) "Cast: connected — $name" else "Cast: connected")
        castVolume = receiver?.volumeLevel?.let { VolumeState((it * 100).roundToInt().coerceIn(0, 100), receiver.muted) }
        showVolume()
        follow(c, media, playing.known, now)
        showNowPlaying(app, media, now)
        publish()
    }

    /** Whether what this device cast is still on, has ended, or was never played. */
    private fun follow(c: CastClient, media: MediaStatus?, heard: Boolean, now: Long) {
        val s = session ?: return
        if (!s.loaded) return
        val ours = media != null && s.isOurs(media, now)
        // Right after (re)connecting, the app on the TV has not yet said what it plays: no word is not an end.
        // ([heard] belongs to this very [media]: read apart, the one could be from before the other.)
        val known = media != null || heard
        if (known) s.unsaidSince = 0
        when {
            ours && media.active -> {
                s.seen = true
                s.last = media
                // Kept now and then, not only when it ends: an app that Android closes does not get to say where it was.
                if (now - s.savedMs >= SAVE_MS) {
                    s.savedMs = now
                    remember(s)
                }
                if (!s.timed && media.playerState == "PLAYING") {
                    s.timed = true
                    s.stages?.let { startUp(Player.CAST, it, s.firstRead, now) }
                }
                if (!s.confirmed && media.playerState == "PLAYING") {
                    s.confirmed = true
                    val tv = store.value.device
                    if (s.item.stereoTry && tv.isNotEmpty() && !stereoFor(tv)) {
                        // As stereo it plays: its surround sound was what the TV refused. Held to until the app
                        // is closed, and no longer: what answers at the TV's address is taken at its word for
                        // that much. The lasting setting is the user's to make.
                        stereoNow += tv
                        say("This TV did not play the video's AAC surround sound, and plays it as stereo. Such sound is converted to stereo for it until the app is closed; Settings → Subtitles and sound makes that lasting.")
                    }
                    // Some TVs take the track named in the load only once the video plays.
                    val track = s.activeTrack
                    if (track != null && s.contentId != null && track !in media.activeTrackIds) {
                        scope.launch { runCatching { c.setActiveTracks(listOf(track)) } }
                    }
                }
            }
            // An app that never says what it plays is not waited for without end: the video would be served,
            // and this device kept awake, for as long.
            s.seen && !known -> {
                if (s.unsaidSince == 0L) s.unsaidSince = now
                else if (now - s.unsaidSince >= UNSAID_MS) ended(s, finished = false)
            }
            s.seen -> {
                val failed = ours && media.idleReason == "ERROR"
                val finished = (ours && media.idleReason == "FINISHED") || (!failed && !s.stopped && s.nearEnd(now))
                // A TV that refuses a video's sound starts it and gives up at once, with an error (stopping it
                // with the TV's own remote is no error).
                if (failed && !s.stopped && now - s.startedMs < EARLY_MS && againAsStereo(s)) return
                ended(s, finished, if (failed) "The TV stopped playing \"${s.item.label}\": an error on its side." else null)
            }
            ours && media.playerState == "IDLE" && media.idleReason == "ERROR" -> castFailed(
                s, CastException("the TV could not play it (a format it cannot play, or a file it could not fetch)", loadFailed = true),
            )
        }
    }

    private fun showNowPlaying(app: CastApp?, media: MediaStatus?, now: Long) {
        val s = session
        _nowPlaying.value = kodi?.let(::kodiShown) ?: when {
            media != null && media.active -> NowPlaying(
                title = media.title.ifEmpty {
                    if (s != null && s.loaded && s.isOurs(media, now)) s.item.label
                    else app?.displayName.orEmpty().ifEmpty { "Playing" }
                },
                state = when (media.playerState) {
                    "PLAYING" -> "Playing"
                    "PAUSED" -> "Paused"
                    else -> "Buffering"
                },
                app = app?.takeIf { it.appId != APP_MEDIA_RECEIVER }?.displayName.orEmpty(),
                idle = false,
                playing = media.playerState == "PLAYING",
                duration = media.duration,
                positionBase = media.currentTime,
                stampMs = media.stampMs,
                rate = media.playbackRate,
            )
            s != null -> NowPlaying(title = s.item.label, state = s.stage.ifEmpty { "Starting" })
            app != null && app.appId != APP_MEDIA_RECEIVER ->
                NowPlaying(title = app.statusText.ifEmpty { app.displayName }, app = app.displayName)
            else -> NowPlaying()
        }
    }

    /** Everything the screen is told about the queue and what is on, in one go (so nothing flickers in between). */
    private fun publish() {
        val s = session
        val k = kodi
        val heard = k?.last  // what Kodi last said of the video it was given
        if (waiting.isEmpty()) hold = false
        _queue.value = waiting.toList()
        _current.value = s?.item ?: k?.item
        _casting.value = s != null && !s.loaded || k != null && heard == null
        _held.value = hold
        // A conversion that follows a download ends with it: a download that was stopped leaves it nothing to read.
        val converting = live?.takeIf { it.state == GrowingFile.State.GROWING }
        if (converting != null && !downloads.active && !converting.source.complete) converting.job?.cancel()
        _background.value = s != null || downloads.active || converting != null || kodi != null || handing > 0
        _keepAwake.value = downloads.active || converting != null || kodi != null || handing > 0 ||
            s != null && (s.server != null || s.stage.isNotEmpty() || waiting.isNotEmpty())
        _castStage.value = (s?.takeIf { !it.loaded }?.stage ?: k?.takeIf { heard == null }?.stage).orEmpty()
        val sounds = s?.takeIf { it.loaded }?.probe?.sounds.orEmpty()
        _soundMenu.value = when {
            // Kodi has all of a video's sound tracks at hand: another one is chosen in it, at once.
            k != null -> if (heard == null || heard.sounds.size < 2) SoundMenu() else SoundMenu(
                heard.sounds.mapIndexed { number, track -> SoundTrack(track.index, kodiLabel(track, "Track ${number + 1}")) },
                heard.sound,
            )
            s == null || sounds.size < 2 -> SoundMenu()
            else -> SoundMenu(
                sounds.mapIndexed { number, stream -> SoundTrack(stream.index, VideoPlan.soundLabel(stream, number + 1)) },
                s.probe?.sound(s.item.sound)?.index,
                SoundMenu.AGAIN,
            )
        }
        val media = client.value?.media?.value?.takeIf { it.active }
        _subtitleMenu.value = when {
            k != null && heard == null -> SubtitleMenu(note = SubtitleMenu.KODI_OPENING)
            k != null && heard != null -> SubtitleMenu(
                enabled = true,
                note = if (heard.subtitles.isEmpty()) SubtitleMenu.NONE else "",
                tracks = heard.subtitles.mapIndexed { number, track ->
                    SubtitleTrack(
                        track.index, kodiLabel(track, "Subtitles ${number + 1}"),
                        Languages.of(track.language, tag = true), track.detail == "forced", vtt = "",
                    )
                },
                active = heard.subtitle,
            )
            s != null && s.loaded && s.item.kind != ItemKind.YOUTUBE -> SubtitleMenu(
                enabled = true,
                note = if (s.item.tracks.isEmpty()) SubtitleMenu.NONE else "",
                tracks = s.item.tracks,
                active = s.activeTrack,
            )
            s != null && !s.loaded -> SubtitleMenu(note = "Subtitles are listed here once the video is on the TV.")
            media != null || s != null -> SubtitleMenu(note = SubtitleMenu.WEB)
            else -> SubtitleMenu()
        }
    }

    // ------------------------------------------------------------------ casting

    /** "Cast to TV": plays it now, over whatever is on. */
    fun cast(source: Source) {
        if (torrent(source, queue = false) {}) return
        val item = makeItem(source) ?: return
        play(item)
    }

    /**
     * "Add to queue": after what is on now; at once when nothing is. [taken]: called once it has been taken,
     * and whoever gave it can let go of it (the box is emptied). At once; but for a torrent only when its
     * download has begun, which may be after a question, and is never when that question is answered with no.
     */
    fun enqueue(source: Source, taken: () -> Unit) {
        if (torrent(source, queue = true, taken)) return
        val item = makeItem(source) ?: return
        waiting += item
        if (session == null && kodi == null && !hold) {
            kick()
        } else {
            say("Added to the queue: ${item.label} (${waiting.size} waiting)")
        }
        publish()
        taken()
    }

    private fun makeItem(source: Source): QueueItem? {
        if (store.value.device.isEmpty()) {
            say("No TV is chosen yet. Press Find… and choose yours.", true)
            return null
        }
        return when (source) {
            is Source.File -> QueueItem(nextId++, source.file.name, ItemKind.FILE, source.file.uri.toString(), source.file)
            is Source.Text -> {
                val text = source.text.trim()
                when {
                    text.isEmpty() -> {
                        say("The box is empty: paste a link or choose a file first.", true)
                        null
                    }
                    Links.youTube(text) != null ->
                        QueueItem(nextId++, shownName("YouTube: " + text.substringAfter("://"), MAX_LABEL), ItemKind.YOUTUBE, text)
                    Links.isWebLink(text) -> QueueItem(
                        nextId++, shownName(Links.lastSegment(text), MAX_LABEL).ifEmpty { shownName(text.substringAfter("://"), MAX_LABEL) },
                        ItemKind.LINK, text,
                    )
                    else -> {
                        say("That is not a link: it should start with https://", true)
                        null
                    }
                }
            }
        }
    }

    /**
     * A torrent (a magnet link, a .torrent link or file): downloaded, then played or queued. False when it is
     * no torrent. [begun]: called when its download has begun.
     */
    private fun torrent(source: Source, queue: Boolean, begun: () -> Unit): Boolean = when (source) {
        is Source.File -> source.file.isTorrent.also { if (it) downloads.open(source.file, queue, begun) }
        is Source.Text -> Links.isTorrentSource(source.text).also { if (it) downloads.open(source.text, queue, begun) }
    }

    /** A download that can be played now (it has finished, or enough of it is here): onto the TV, or into the queue. */
    private fun playDownload(ready: Ready) {
        // Work from here on, until it is on its way to the TV: the download that ended with this no longer
        // is, and an app with nothing to do may be closed by Android before the video has got there.
        handing++
        publish()
        scope.launch {
            try {
                val tracks = withContext(Dispatchers.IO) {
                    // Held to what the tracks inside one video are held to, whatever the list brings.
                    var bytes = 0L
                    ready.subtitles.take(MAX_OWN_FILES).mapIndexedNotNull { number, file ->
                        runCatching {
                            val size = file.length()
                            if (size !in 1..VideoTools.MAX_SUBTITLES || bytes + size > VideoTools.MAX_ALL_SUBTITLES) return@runCatching null
                            bytes += size
                            subtitleTrack(OWN_TRACKS + number, file.name, file.readBytes(), ready.name)
                        }.getOrNull()
                    }
                }
                val item = QueueItem(
                    nextId++, ready.name, ItemKind.DOWNLOAD, "download:${ready.id}",
                    tracks = tracks, local = ready.media, libraryId = ready.id,
                )
                when {
                    store.value.device.isEmpty() ->
                        say("\"${ready.name}\" is under Downloads. No TV is chosen yet: press Find… and choose yours.", true)
                    ready.queue && (session != null || kodi != null || hold) -> {
                        waiting += item
                        say("Added to the queue: ${item.label} (${waiting.size} waiting)")
                    }
                    // Handed over for Kodi with only its first part here: it goes there even when the player has
                    // been changed since, for the TV's own player could not start on so little.
                    ready.direct -> playInKodi(item, ready.startAt, ready.stages)
                    else -> {
                        val wanted = store.value.takeIf { it.subtitles }?.subtitleLanguage
                        play(item, ready.startAt, tracks.firstOrNull { !it.forced && it.language == wanted }?.id, ready.stages)
                    }
                }
            } finally {
                handing--
                publish()
            }
        }
    }

    /**
     * A download that had been handed over ended before it was all here. What waits in the queue of it could
     * be read no further than it was read before: it is taken out, and can be added again once it is here.
     */
    private fun downloadStopped(id: String) {
        val gone = waiting.filter { it.libraryId == id && it.local?.complete != true }
        if (gone.isEmpty()) return
        waiting.removeAll(gone)
        // Added to why the download stopped, which has just been said.
        val note = "\"${gone[0].label}\" was taken out of the queue: it can be added again once all of it is here."
        say(listOf(_message.value.text, note).filter { it.isNotEmpty() }.joinToString(" "), true)
        publish()
    }

    private fun subtitleTrack(id: Int, name: String, raw: ByteArray, video: String): SubtitleTrack? {
        val (language, extra) = Languages.ofSubtitleName(name.substringBeforeLast('.'), video.substringBeforeLast('.'))
        val vtt = Subtitles.toVtt(name, raw, written(language)) ?: return null
        // The name as any other name out of a torrent is shown: without what could make it read as something else.
        val label = (if (language.isNotEmpty()) Languages.name(language) + " - " else "") + shownFileName(name)
        return SubtitleTrack(id, label, language, Languages.isForced(extra), vtt)
    }

    /**
     * The language an older subtitle file is read as being written in. Such a file says nowhere how its
     * letters are stored: the language its name gives says most about that, then the one subtitles are
     * wanted in.
     */
    private fun written(named: String): String = named.ifEmpty { store.value.subtitleLanguage }

    /** Where a download is on the TV, or was stopped there, for "Resume at" under Downloads (0 when it played to its end). */
    private fun remember(s: Session) {
        val id = s.item.libraryId ?: return
        val last = s.last?.takeIf { s.seen } ?: return
        // Going by when the TV last said where it was: a TV that fell silent may have stopped there and then.
        val position = last.position(min(clock(), last.stampMs + POLL_MS))
        val duration = last.duration
        downloads.played(id, if (duration != null && position >= duration - 30) 0.0 else position)
    }

    /** Plays the next of the queue, when nothing this device put on the TV is on and the queue is not held. */
    private fun kick() {
        if (session != null || kodi != null || hold || waiting.isEmpty()) return
        play(waiting.removeAt(0))
    }

    /**
     * Onto the TV now, over whatever is on: with the player that is chosen. A YouTube link goes to the TV's
     * YouTube app whichever that is, and a link to a picture to the TV's own player: Kodi has no part in them
     * (its player for pictures has no place in time, and cannot be followed or stopped from here).
     */
    private fun play(item: QueueItem, startAt: Double = 0.0, activeTrack: Int? = null, stages: Stages? = null) {
        val picture = item.kind == ItemKind.LINK && Links.contentTypeByName(item.target)?.startsWith("image/") == true
        if (store.value.player == Player.KODI && item.kind != ItemKind.YOUTUBE && !picture) playInKodi(item, startAt, stages)
        else castItem(item, startAt, activeTrack, stages)
    }

    /**
     * Onto the TV through Cast: to its own player, or to its YouTube app. Called by name for a video that is
     * cast once more (with other subtitles or sound): that stays with the player it is in.
     */
    private fun castItem(item: QueueItem, startAt: Double = 0.0, activeTrack: Int? = null, stages: Stages? = null) {
        kodi?.let { leaveKodi(it, halt = true) }  // the TV's own player takes the screen from Kodi
        val previous = session
        previous?.let(::remember)
        castJob?.cancel()
        // What this device has on the TV keeps playing, and is served, until the new cast gets there. A cast
        // that had not got there itself hands on the one it was to replace.
        val standing = when {
            previous == null -> null
            previous.sent -> {
                previous.standing?.let(::release)
                previous.standing = null
                previous
            }
            else -> previous.standing.also {
                previous.standing = null
                release(previous)
            }
        }
        val onTv = client.value?.media?.value?.takeIf { it.active }?.contentId.orEmpty()
        val s = Session(item, onTv, clock(), startAt, activeTrack)
        s.stages = stages
        s.standing = standing
        session = s
        hold = false
        say(if (startAt >= 1) "Casting from ${formatTime(startAt)}…" else "Casting…")
        showIdle()
        publish()
        castJob = scope.launch {
            try {
                val c = if (item.kind == ItemKind.YOUTUBE) {
                    val video = Links.youTube(item.target) ?: throw CastException("that is not a YouTube link")
                    liveClient().also {
                        // Until the TV has opened its YouTube app, what it had on from this device still plays.
                        it.launch(APP_YOUTUBE)
                        s.sent = true
                        it.castYouTube(video)
                    }
                } else {
                    castOwn(s)
                }
                s.standing?.let(::release)  // the TV has let go of what it had
                s.standing = null
                if (session !== s) return@launch
                s.loaded = true
                s.startedMs = clock()
                val playing = "Playing \"${item.label}\" on \"$tvName\""
                // What was found while it was made ready is said now, where it stays: not minutes before it plays.
                s.warning?.let { say("$playing. $it", true) } ?: say(playing)
                applyStatus(c, c.receiver.value, c.playing.value)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // When nothing got to the TV, what it had from this device is still there: playing, or being
                // taken (handed to the TV, which had not yet said that it took it).
                castFailed(s, error, keep = s.standing?.takeIf { !s.sent && (it.loaded || it.sent) })
                return@launch
            }
            delay(START_WAIT_MS)
            if (session === s && !s.seen) {
                if (item.kind == ItemKind.YOUTUBE) ended(s, finished = false)
                else castFailed(s, CastException("the TV took it but did not start playing it"))
            }
        }
    }

    /**
     * The connection to the TV as it is now, waited for a little when there is none: never one from before,
     * which the TV may have dropped since.
     */
    private suspend fun liveClient(): CastClient =
        client.value?.takeIf { !it.closed.isCompleted }
            ?: withTimeoutOrNull(CONNECT_WAIT_MS) { client.filterNotNull().first { !it.closed.isCompleted } }
            ?: throw CastException("the TV is not answering (off, in standby, or not at this address)")

    /**
     * A file on this device, or a direct link to a video: for the TV's own player, with this device's subtitle
     * tracks. Returns the connection it was handed over on.
     */
    private suspend fun castOwn(s: Session): CastClient = coroutineScope {
        val device = store.value.device
        // A TV that is not there is said now, not after the video has been made ready for it.
        val first = liveClient()
        var opening: Deferred<Result<CastApp>>? = null
        var media: ServedMedia? = s.item.local
        val contentType: String
        if (media == null && s.item.kind == ItemKind.FILE) {
            val file = s.item.file ?: throw CastException("the file is no longer known")
            val served = ContentUriMedia(context.contentResolver, file)
            withContext(Dispatchers.IO) {
                if (!served.readable()) throw CastException("${file.name} can no longer be opened. Choose it again.")
                served.length
            }
            checkFile(file, served, forKodi = false)
            media = served
        }
        if (media != null) {
            // The TV's player is opened while the video is looked into: a TV takes seconds over that, and more
            // when it first has to wake. Not while another app is on: that would be closed long before a
            // video that has to be converted comes.
            val on = first.receiver.value
            if (on != null && (on.app == null || on.app.isIdleScreen || on.app.appId == APP_MEDIA_RECEIVER)) {
                opening = async { runCatching { first.launch(APP_MEDIA_RECEIVER) } }
            }
            s.preparing = true
            media = try {
                prepare(s, media)
            } finally {
                s.preparing = false
                stage(s, "")
            }
            contentType = media.contentType
        } else {
            contentType = linkType(s.item.target)
        }
        val item = s.item  // with the tracks found inside the video
        val shown = item.tracks.filter { it.vtt.isNotEmpty() }
        var contentId = item.target
        var tracks = emptyList<LoadTrack>()
        if (media != null || shown.isNotEmpty()) {
            val host = ownAddress(device) ?: throw CastException(NO_OWN_ADDRESS)
            val server = MediaServer(
                media,
                shown.map { track -> ServedTrack(track.id) { track.vtt.toByteArray(Charsets.UTF_8) } },
                setOf(device),
                onMediaFetched = { if (s.firstRead == 0L) s.firstRead = clock() },
            )
            s.server = server  // before it starts: whoever drops this cast closes it
            withContext(Dispatchers.IO) { server.start() }
            val base = "http://$host:${server.port}"
            if (media != null) contentId = base + server.mediaPath  // a link of its own each time: the server's token is in it
            tracks = shown.map { LoadTrack(it.id, base + server.trackPath(it.id), it.label, Languages.tag(it.language)) }
        }
        s.contentId = contentId
        publish()
        // The connection as it is now: making a video ready can take long enough for the TV to have dropped
        // the one from before and come back on another.
        val c = liveClient()
        if (c === first) {
            // Not asked for a second time while the TV is opening it; a TV that could not open it is not asked again.
            opening?.await()?.exceptionOrNull()?.let { throw it }
        } else {
            opening?.cancel()  // asked on a connection that has gone: the load below opens the player itself
        }
        s.sent = true
        c.load(
            LoadRequest(
                contentId = contentId,
                contentType = contentType,
                title = item.label,
                startAt = if (s.live != null) 0.0 else s.startAt,  // a stream that grows has no place to start but its start
                tracks = tracks,
                activeTrackId = s.activeTrack?.takeIf { id -> shown.any { it.id == id } },
            )
        )
        c
    }

    /**
     * Looks into a video before it goes to the TV, and does what the TV needs: lists the subtitle tracks
     * inside it, reads them out when one of them is to be shown, and gives the video other sound (or
     * another kind of file) when a Cast player would not play it as it is, or another sound track was
     * chosen. Returns what the TV is given: [source] itself, or the converted video.
     *
     * A torrent's video that is still arriving is only looked into: the rest needs all of it.
     */
    private suspend fun prepare(s: Session, source: ServedMedia): ServedMedia {
        if (!source.contentType.startsWith("video/")) return source
        if (!tools.available) {
            if (s.item.kind == ItemKind.DOWNLOAD) checkStart(source)
            if (!VideoPlan.castFile(source.name)) {
                s.warn("It is a kind of file a TV's Cast player may not play, and this device cannot convert it.")
            }
            return source
        }
        // A download is the same video whether the torrent engine or the library hands it over.
        val key = s.item.libraryId?.let { "download:$it" } ?: source.key
        s.growing = !source.complete
        val glanced = glance?.takeIf { it.first === source && !source.complete }?.second
        glance = null
        val probe = looks[key] ?: glanced ?: run {
            stage(s, "Looking inside")
            // What is seen in a video that is still arriving is not kept: all of it may show more.
            tools.probe(source)?.also { if (source.complete) looks[key] = it }
        } ?: run {
            // What cannot be read as a video goes to the TV as it is: of a torrent, only what begins as one.
            if (s.item.kind == ItemKind.DOWNLOAD) checkStart(source)
            return source
        }
        s.probe = probe
        if (!s.item.looked) {
            // Listed again when all of the video is here: one that is still arriving may not show all of its
            // tracks yet, and a track inside it that was wanted from the start can only be read out then.
            val tracks = s.item.tracks.filter { it.inside == null } + VideoPlan.subtitles(probe)
            s.item = s.item.copy(tracks = tracks, looked = source.complete)
            if (s.activeTrack == null && store.value.subtitles) {
                // Among what can be shown now: a track inside a video that is still arriving cannot be read out yet.
                val showable = if (s.growing) tracks.filter { it.inside == null } else tracks
                s.activeTrack = VideoPlan.default(showable, store.value.subtitleLanguage)
            }
            if (!VideoPlan.pictureOk(probe)) {
                val kind = probe.video?.let { if (it.codec == "h264" && it.profile.isNotEmpty()) "H.264 ${it.profile}" else it.codec }
                s.warn("Its picture is in a format ($kind) that a TV's Cast player may not show: " +
                    "Torrent Cast converts a video's sound, not its picture.")
            }
        }
        val wanted = s.item.tracks.firstOrNull { it.id == s.activeTrack }
        if (wanted?.inside != null && wanted.vtt.isEmpty()) {
            if (s.growing || !wanted.text || wanted.unreadable) {
                s.activeTrack = null
            } else {
                val stream: Int = wanted.inside
                val known = texts[key].orEmpty()
                val read = if (stream in known) known else {
                    stage(s, "Reading subtitles")
                    // The one that is wanted first, then the others while there is room: only so many are read
                    // out in one go, and only so much is kept (a video can hold hundreds of tracks).
                    val others = s.item.tracks.filter { it.text && it.vtt.isEmpty() && !it.unreadable }.mapNotNull { it.inside }
                    val fresh = try {
                        tools.subtitles(source, (listOf(stream) + others).filter { it !in known }, probe.duration) { part ->
                            scope.launch { stage(s, "Reading subtitles", part) }
                        }
                    } catch (_: IOException) {
                        null  // the video is cast without them; said below
                    }
                    when {
                        fresh == null -> known + (stream to "")
                        (known.values + fresh.values).sumOf { it.length.toLong() } > VideoTools.MAX_ALL_SUBTITLES -> fresh.also { texts[key] = it }
                        else -> (known + fresh).also { texts[key] = it }
                    }
                }
                // One that did not come out is marked: asking for it again would only start the video anew.
                // One that was not read for stays as it is, and is read out when it is asked for.
                s.item = s.item.copy(tracks = s.item.tracks.map { track ->
                    val text = track.inside?.let { read[it] }
                    when {
                        !track.text || track.vtt.isNotEmpty() || text == null -> track
                        text.isEmpty() -> track.copy(unreadable = true)
                        else -> track.copy(vtt = text)
                    }
                })
                if (read[stream].isNullOrEmpty()) {
                    s.activeTrack = null
                    s.warn("The subtitles \"${wanted.label}\" could not be read out of the video.")
                }
            }
        }
        val stereo = s.item.stereoTry || stereoFor(store.value.device)
        val plan = VideoPlan.arguments(probe, source.name, stereo, s.item.sound) ?: run {
            // As it is, then. Of a torrent, only what begins as a video does: what this app's own look takes
            // for a video, a TV's player may still read as something else, going by its first bytes.
            if (s.item.kind == ItemKind.DOWNLOAD) checkStart(source)
            return source
        }
        // Named after what it was made from, then after how: a download's copies can be found when it is deleted.
        val name = madeFrom(key) + sha256Hex("$key ${plan.joinToString(" ")}".toByteArray()).take(24)
        val target = File(converted, "$name.cast.mkv")
        val there = withContext(Dispatchers.IO) { target.isFile && target.length() > 0 }
        // With the sound copied, only the kind of file changes, or which of its sound tracks is in it.
        val what = if (plan.windowed(2).any { it == listOf("-c:a", "copy") }) "Preparing video" else "Converting sound"
        val running = live?.takeIf { it.target == target && it.state == GrowingFile.State.GROWING }
        if (!there && s.growing) return convertLive(s, source, plan, target, probe.duration, what, running)
        var made = there
        if (!made && running != null) {
            // It has all arrived, and the conversion that kept up with the download is at its last part.
            while (running.state == GrowingFile.State.GROWING) {
                stage(s, what, if (probe.duration > 0) (running.seconds / probe.duration).toFloat().coerceIn(0f, 1f) else null)
                delay(500)
            }
            // One that failed on the way is done again below: all of the video is here now.
            made = running.state == GrowingFile.State.DONE
        }
        if (!made) {
            val free = withContext(Dispatchers.IO) {
                converted.mkdirs()
                sweepConverted()  // first what is no longer kept: its room may be what this one needs
                convertRoom()
            }
            if (free < source.length + CONVERT_SPARE) {
                throw CastException(
                    "its sound has to be converted for the TV, and there is not enough room on this device for that " +
                        "(${Downloads.bytes(source.length)} is needed)"
                )
            }
            say("\"${s.item.label}\" is being made ready for the TV (${what.lowercase()}). It starts by itself when that is done" +
                (if (s.standing?.loaded == true) "; what is on keeps playing." else "."))
            stage(s, what)
            try {
                tools.convert(source, plan, target, probe.duration, room = ::convertRoom) { part -> scope.launch { stage(s, what, part) } }
            } catch (error: IOException) {
                throw CastException("it could not be converted for the TV (${reason(error)})")
            }
        }
        withContext(Dispatchers.IO) {
            target.setLastModified(System.currentTimeMillis())
            sweepConverted(keep = target)
        }
        return FileMedia(target)
    }

    /**
     * A torrent's file, before the TV is given it as it is: it has to begin as a video does ([VideoStart]).
     * Its name says it is a video, and its bytes come from strangers.
     */
    private suspend fun checkStart(media: ServedMedia) {
        val head = try {
            withTimeoutOrNull(HEAD_WAIT_MS) {
                runInterruptible(Dispatchers.IO) { media.open(0).use { VideoStart.head(it) } }
            }
        } catch (error: IOException) {
            throw CastException("its beginning could not be read (${reason(error)})")
        } ?: throw CastException("its beginning has not arrived yet")
        if (!VideoStart.isVideo(head)) {
            throw CastException("it does not begin as a video does (a file in a torrent can be something other than its name says)")
        }
    }

    /**
     * A file from this device, before a player is given it. What another app hands over is that app's to name
     * and to fill: under a video's name it can be a list of addresses, which a player then fetches from the
     * TV, over the home network's own internet address. Such a list is given to a player only when the
     * file's own name says that it is one.
     */
    private suspend fun checkFile(file: PickedFile, media: ServedMedia, forKodi: Boolean) {
        if (Links.contentTypeOfFile(file.name)?.let(Links::isListType) == true) return
        if (forKodi && Links.fileEnding(file.name) in Links.KODI_LISTS) {
            throw CastException("Kodi reads a file of this name as a list of addresses to fetch, and Torrent Cast gives it none (open it in Kodi itself)")
        }
        val head = try {
            withTimeoutOrNull(HEAD_WAIT_MS) {
                runInterruptible(Dispatchers.IO) { media.open(0).use { VideoStart.head(it) } }
            }
        } catch (error: IOException) {
            throw CastException("its beginning could not be read (${reason(error)})")
        } ?: throw CastException("the app that holds it did not hand over its beginning")
        if (VideoStart.readsAsList(head)) {
            throw CastException("it is a list of addresses for a player to fetch (a streaming playlist), which its name does not say")
        }
    }

    /**
     * A torrent's video that needs other sound, while it is still arriving: the conversion follows the
     * download, and the TV is given what has been written so far as one stream that grows. It cannot be
     * skipped through until it is all there ([skipLive]), and it starts at the video's start.
     */
    private suspend fun convertLive(
        s: Session, source: ServedMedia, plan: List<String>, target: File, duration: Double, what: String, running: Live?,
    ): ServedMedia {
        val l = running ?: run {
            val free = withContext(Dispatchers.IO) {
                converted.mkdirs()
                sweepConverted()
                convertRoom()
            }
            // The download still takes its own room, too.
            val coming = ((1f - (downloads.state.value?.fraction ?: 1f)).coerceIn(0f, 1f) * source.length).toLong()
            if (free < coming + source.length + CONVERT_SPARE) {
                throw CastException(
                    "its sound has to be converted for the TV, and there is not enough room on this device to do that while " +
                        "it downloads (${Downloads.bytes(coming + source.length)} is needed). Play it from Downloads when it is all here"
                )
            }
            startLive(source, s.item.label, plan, target, duration)
        }
        say("\"${s.item.label}\" is being made ready for the TV as it downloads (${what.lowercase()}). It starts in a moment.")
        stage(s, what)
        // A little of it has to be written before a player has anything to begin with.
        while (l.state == GrowingFile.State.GROWING && l.seconds < LIVE_LEAD_SECONDS &&
            withContext(Dispatchers.IO) { l.part?.length() ?: 0L } < LIVE_LEAD_BYTES
        ) delay(300)
        return when (l.state.also { if (session !== s) throw CancellationException() }) {
            GrowingFile.State.FAILED -> throw CastException("it could not be converted for the TV as it arrived")
            GrowingFile.State.DONE -> {  // all of it was here after all
                s.growing = false
                FileMedia(target)
            }
            GrowingFile.State.GROWING -> {
                s.live = l
                GrowingFile(l.part ?: throw CastException("it could not be converted for the TV as it arrived"), target) { l.state }
            }
        }
    }

    private fun startLive(source: ServedMedia, label: String, plan: List<String>, target: File, duration: Double): Live {
        live?.takeIf { it.state == GrowingFile.State.GROWING }?.job?.cancel()  // one at a time, as downloads are
        val l = Live(source, label, target)
        live = l
        l.job = scope.launch {
            try {
                tools.convert(source, plan, target, duration, growing = { l.part = it }, room = ::convertRoom) { part -> l.seconds = part * duration }
                withContext(Dispatchers.IO) {
                    target.setLastModified(System.currentTimeMillis())
                    sweepConverted(keep = target)
                }
                l.state = GrowingFile.State.DONE
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                l.state = GrowingFile.State.FAILED
                // Not when it was ended on purpose (the download was stopped): that can look like a failure here.
                if (isActive && (session?.live === l || downloads.active)) {
                    val why = if (error is IOException) reason(error) else error.javaClass.simpleName
                    say("\"$label\" could not be converted while it downloaded ($why). Play it from Downloads when it is all here.", true)
                }
            } finally {
                if (l.state == GrowingFile.State.GROWING) l.state = GrowingFile.State.FAILED  // cancelled
                publish()
            }
        }
        return l
    }

    /**
     * A skip in a video that goes to the TV while it is converted, to [to] seconds. There is no jumping about
     * in that stream; once all of it has been converted it is cast again as a file, from where the skip leads.
     */
    private fun skipLive(s: Session, to: Double) {
        val l = s.live ?: return
        if (l.state == GrowingFile.State.DONE) castItem(s.item, max(0.0, to), s.activeTrack)
        else say("\"${s.item.label}\" is converted for the TV while it downloads: skipping in it works once it has all arrived.")
    }

    /** The room left on the device where converted videos are written, in bytes. */
    private fun convertRoom(): Long = converted.usableSpace

    /** How the name of every converted copy of one video begins ([key]: as the video is known in [prepare]). */
    private fun madeFrom(key: String): String = sha256Hex(key.toByteArray()).take(16) + "-"

    /**
     * A download was deleted: the copies of it that were made for the TV go with it. Each is about as large as
     * the video was, and nothing else in the app shows or removes them.
     */
    private fun downloadDeleted(id: String) {
        val mark = madeFrom("download:$id")
        // Not what a conversion is writing at this moment (it ends by itself, and is swept up later).
        val busy = live?.takeIf { it.state == GrowingFile.State.GROWING }?.let { listOfNotNull(it.target, it.part) }.orEmpty()
        scope.launch(Dispatchers.IO) {
            converted.listFiles().orEmpty().filter { it.name.startsWith(mark) && it !in busy }.forEach { it.delete() }
        }
    }

    /**
     * Converted videos are kept while they are fresh: the last three, for as long as downloads are kept.
     * [starting]: the app has just started, so nothing is being converted: whatever is unfinished goes.
     */
    private fun sweepConverted(keep: File? = null, starting: Boolean = false) {
        val days = store.value.keepDays
        val files = converted.listFiles().orEmpty()
        val written = live?.part  // a download that stands still for a while leaves it untouched for as long
        files.filter {
            it.name.endsWith(".part") && it != keep && it != written &&
                (starting || System.currentTimeMillis() - it.lastModified() > 10 * 60_000)
        }.forEach { it.delete() }
        val done = files.filter { it.name.endsWith(".cast.mkv") }.sortedByDescending { it.lastModified() }
        done.forEachIndexed { number, file ->
            val old = days > 0 && System.currentTimeMillis() - file.lastModified() > days * LibraryItem.DAY_MS
            if (file != keep && (number >= 3 || old)) file.delete()
        }
    }

    /**
     * Whether a torrent's video can start on the TV while it arrives: not when it first has to be given
     * other sound, which needs all of it. True when that cannot be told.
     */
    private suspend fun playsAsItIs(media: ServedMedia): Boolean {
        if (!tools.available) return true
        val probe = tools.probe(media, 45_000) ?: return true
        glance = media to probe
        return VideoPlan.arguments(probe, media.name, stereoFor(store.value.device)) == null
    }

    /**
     * Whether AAC surround sound is turned into stereo for the TV at this address: the user has set that, or
     * the TV refused such sound since the app was started.
     */
    private fun stereoFor(tv: String): Boolean = tv in store.value.tvStereoAac || tv in stereoNow

    /**
     * The type of a link that the TV's player can be handed as it is: by its ending, else by asking its site.
     * A CastException says why it cannot be handed over: what its site answered, not a guess.
     */
    private suspend fun linkType(link: String): String {
        Links.contentTypeByName(link)?.let { return it }
        val other = "Torrent Cast does not read the video pages of sites; Open in TV app may play it."
        if (!link.startsWith("https://", ignoreCase = true)) {
            throw CastException("its ending does not say what kind of file it is, and only an https:// link is asked that. $other")
        }
        val (code, type) = withContext(Dispatchers.IO) {
            try {
                // Some sites answer only to the way a player asks: for the file's first byte.
                asked(link, "HEAD").takeIf { it.first in 200..299 && it.second.isNotEmpty() } ?: asked(link, "GET")
            } catch (error: IOException) {
                throw CastException("its site did not say what kind of file it is (${reason(error)})")
            } catch (error: RuntimeException) {
                throw CastException("it is not a link that can be asked for (${error.javaClass.simpleName})")
            }
        }
        return when {
            code !in 200..299 -> throw CastException("its site answered with an error ($code), so the TV could not fetch it either")
            Links.isPlayableType(type) -> type
            type.isEmpty() -> throw CastException("its site does not say what kind of file it is. $other")
            else -> throw CastException("it is not a direct link to a video (its site says it is \"$type\"). $other")
        }
    }

    /** What a site answers when it is asked for a link: its code, and the kind of file it says that is ("" when it does not). */
    private fun asked(link: String, method: String): Pair<Int, String> {
        val connection = URL(link).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = method
            if (method == "GET") connection.setRequestProperty("Range", "bytes=0-0")
            connection.connectTimeout = 6000
            connection.readTimeout = 6000
            val type = shownName(connection.contentType.orEmpty().substringBefore(';'), 80).lowercase()
            return connection.responseCode to type
        } finally {
            connection.disconnect()  // nothing of the file itself is read
        }
    }

    /** This device's address as the TV reaches it; null when it has none on the TV's network. */
    private suspend fun ownAddress(tv: String): String? {
        store.value.ownAddress.takeIf { it.isNotEmpty() }?.let { return it }
        return withContext(Dispatchers.IO) {
            val local = LocalNetwork.addressFor(tv)
            if (local != null && LocalNetwork.onSameNetwork(tv)) local else systemAddressFor(tv) ?: local
        }
    }

    /**
     * The address on the TV's network that Android reports for the device. On a Chromebook the app runs behind
     * an address of its own, and this is where the Chromebook's real one shows.
     */
    private fun systemAddressFor(tv: String): String? = runCatching {
        val target = InetAddress.getByName(tv) as? Inet4Address ?: return null
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        for (network in manager.allNetworks) {
            val links = manager.getLinkProperties(network) ?: continue
            for (link in links.linkAddresses) {
                val address = link.address as? Inet4Address ?: continue
                if (LocalNetwork.sameNetwork(address, target, link.prefixLength)) return address.hostAddress
            }
        }
        null
    }.getOrNull()

    private fun release(s: Session) {
        val server = s.server ?: return
        s.server = null
        scope.launch(Dispatchers.IO) { server.close() }
    }

    private fun drop(s: Session) {
        if (session !== s) return
        session = null
        remember(s)
        if (castJob?.isActive == true && !s.loaded) castJob?.cancel()
        s.standing?.let(::release)
        s.standing = null
        release(s)
    }

    /** What was on has ended: played out (the queue goes on), or stopped, replaced or lost (the queue waits). */
    private fun ended(s: Session, finished: Boolean, note: String? = null) {
        if (session !== s) return
        drop(s)
        val count = waiting.size
        when {
            finished || count == 0 -> {
                if (note != null) say(note, true)
                else if (s.stopped) say("Stopped")
                else if (finished) say("\"${s.item.label}\" has finished.")
                // Ended from the TV's side, without a word of why (its own remote, another app taking the screen).
                else if (s.seen) say("\"${s.item.label}\" is no longer playing on the TV.")
                kick()
            }
            else -> {
                hold = true
                val start = note ?: if (s.stopped) "Stopped." else "Playback was stopped."
                say("$start $count waiting in the queue: press Next to carry on.", note != null)
            }
        }
        showIdle()
        publish()
    }

    /** While the TV plays nothing: what is being put on it, if anything. */
    private fun showIdle() {
        if (_nowPlaying.value.idle) {
            _nowPlaying.value = kodi?.let(::kodiShown)
                ?: session?.let { NowPlaying(title = it.item.label, state = it.stage.ifEmpty { "Starting" }) } ?: NowPlaying()
        }
    }

    /** What is being done to the video before it goes to the TV, for the screen; "" when that is over. */
    private fun stage(s: Session, text: String, part: Float? = null) {
        val shown = if (text.isEmpty()) "" else if (part == null) "$text…" else "$text… ${(part * 100).toInt()} %"
        if (session !== s || s.stage == shown || (shown.isNotEmpty() && !s.preparing)) return
        s.stage = shown
        showIdle()
        publish()
    }

    /**
     * A TV refused a video whose sound is AAC surround (5.1), which some TVs' Cast players do not play: the
     * video is cast once more with that sound turned into stereo. False when this is not such a case.
     *
     * Only for a video the TV did fetch from this device: one it never asked for failed for another reason
     * (the network, the TV itself), and a TV is not to be taken for one that refuses surround sound for that.
     */
    private fun againAsStereo(s: Session): Boolean {
        val probe = s.probe ?: return false
        if (session !== s || s.growing || s.item.stereoTry || !tools.available || s.firstRead == 0L) return false
        if (stereoFor(store.value.device) || !VideoPlan.surroundAac(probe, s.item.sound)) return false
        val position = s.last?.position(clock())?.takeIf { it > 30 } ?: s.startAt
        drop(s)
        castItem(s.item.copy(stereoTry = true), position, s.activeTrack)
        say("The TV did not play \"${s.item.label}\". Its sound is AAC surround, which some TVs refuse: trying once more with stereo sound.")
        return true
    }

    /** [keep]: what this device still has on the TV, because the cast that failed never got there. */
    private fun castFailed(s: Session, error: Throwable, keep: Session? = null) {
        if (session !== s) return
        // Only when the TV itself said that it could not play it: a line that dropped or a TV that took too
        // long says nothing about the video's sound.
        if (s.sent && (error as? CastException)?.loadFailed == true && againAsStereo(s)) return
        if (keep != null) s.standing = null
        drop(s)
        val text = "Could not cast \"${s.item.label}\": ${reason(error)}"
        if (keep != null) {
            session = keep
            say(text, true)
            if (s.item.kind == ItemKind.DOWNLOAD) unplayedSerial = messageSerial
            if (!keep.loaded) {
                // It had been handed to the TV, and the cast that waited for the TV's word on it was ended by
                // the one that failed now. It counts as taken from here on; as any cast, it is ended when the
                // TV is never seen playing it.
                keep.loaded = true
                keep.startedMs = clock()
                castJob = scope.launch {
                    delay(START_WAIT_MS)
                    if (session === keep && !keep.seen) {
                        if (keep.item.kind == ItemKind.YOUTUBE) ended(keep, finished = false)
                        else castFailed(keep, CastException("the TV took it but did not start playing it"))
                    }
                }
            }
            client.value?.let { applyStatus(it, it.receiver.value, it.playing.value) }
            showIdle()
            publish()
            return
        }
        val count = waiting.size
        hold = count > 0
        say(if (count > 0) "$text $count waiting in the queue: press Next to carry on." else text, true)
        if (s.item.kind == ItemKind.DOWNLOAD) unplayedSerial = messageSerial
        showIdle()
        publish()
    }

    // ------------------------------------------------------------------ the queue

    /** Next: what is first in the queue, now. */
    fun next() {
        if (waiting.isEmpty()) {
            say("Nothing else is queued. Add to queue puts what is in the box after what is on now.")
            return
        }
        hold = false
        play(waiting.removeAt(0))
    }

    fun playNow(id: Long) {
        val index = waiting.indexOfFirst { it.id == id }
        if (index < 0) return
        hold = false
        play(waiting.removeAt(index))
    }

    fun moveInQueue(id: Long, by: Int) {
        val index = waiting.indexOfFirst { it.id == id }
        val to = index + by
        if (index < 0 || to !in waiting.indices) return
        waiting.add(to, waiting.removeAt(index))
        publish()
    }

    fun removeFromQueue(id: Long) {
        if (waiting.removeAll { it.id == id }) publish()
    }

    fun clearQueue() {
        if (waiting.isEmpty()) return
        waiting.clear()
        say("Queue cleared")
        publish()
    }

    // ------------------------------------------------------------------ play, pause, seek, stop

    /** A transport button: for what is cast when something is, else a media key of the TV's remote. */
    fun transport(what: Transport) {
        if (what == Transport.STOP) {
            stop()
            return
        }
        kodi?.let { play ->
            kodiTransport(play, what)
            return
        }
        val c = client.value
        val media = c?.media?.value?.takeIf { it.active }
        if (c == null || media == null) {
            remoteKey(what.key, what.label, "${what.label}: nothing is playing through Cast, and the remote connection is not up.")
            return
        }
        val growing = session?.takeIf { it.loaded && it.live != null }
        if (growing != null && what != Transport.TOGGLE) {
            val position = media.position(clock())
            skipLive(growing, if (what == Transport.REWIND) position - SKIP_SECONDS else position + SKIP_SECONDS)
            return
        }
        scope.launch {
            try {
                val position = media.position(clock())
                when (what) {
                    Transport.TOGGLE -> if (media.playerState == "PAUSED") c.play() else c.pause()
                    Transport.REWIND -> c.seek(max(0.0, position - SKIP_SECONDS))
                    Transport.FORWARD -> c.seek(media.duration?.let { min(position + SKIP_SECONDS, max(position, it - 2)) } ?: (position + SKIP_SECONDS))
                    Transport.STOP -> Unit
                }
            } catch (error: IOException) {
                say("${what.label}: ${reason(error)}", true)
            }
        }
    }

    fun seekTo(seconds: Double) {
        kodi?.let { play ->
            kodiSeek(play, seconds, "Seek")
            return
        }
        val c = client.value ?: return
        if (c.media.value?.active != true) return
        session?.takeIf { it.loaded && it.live != null }?.let {
            skipLive(it, seconds)
            return
        }
        scope.launch {
            try {
                c.seek(seconds)
            } catch (error: IOException) {
                say("Seek: ${reason(error)}", true)
            }
        }
    }

    /** Stop: ends what is on the TV. What is queued then waits for Next. */
    fun stop() {
        kodi?.let { play ->
            leaveKodi(play, halt = true)
            queueWaits(if (waiting.isEmpty()) "Stopped" else "Stopped.", false)
            return
        }
        val s = session
        s?.stopped = true
        val c = client.value
        val open = c?.receiver?.value?.app?.takeIf { !it.isIdleScreen }
        // A cast that is still being made ready has put nothing on the TV, and with another app open there not
        // even the TV's player was opened for it (see castOwn): that app is not this cast's to close.
        val others = s != null && !s.sent && s.standing == null && open != null && open.appId != APP_MEDIA_RECEIVER
        if (s != null && (!s.seen || c == null)) ended(s, finished = false)  // not on yet, or no TV to tell of its end
        when {
            others -> Unit
            c != null && (open != null || c.media.value?.active == true) -> scope.launch {
                try {
                    c.stopApp()
                    if (s == null) say("Stopped")
                } catch (error: IOException) {
                    say("Stop: ${reason(error)}", true)
                }
            }
            s == null -> remoteKey(Transport.STOP.key, "Stop", "Stop: nothing is playing through Cast, and the remote connection is not up.")
        }
    }

    // ------------------------------------------------------------------ Kodi on the TV

    /**
     * A video for Kodi on the TV instead of the TV's Cast player. One on this device (a download, a file) is
     * served from it as for a cast, and Kodi is told to open that link; a link to a video elsewhere is given
     * to Kodi as it is. Whatever this device had on the TV gives way.
     */
    private fun playInKodi(item: QueueItem, startAt: Double = 0.0, stages: Stages? = null) {
        val settings = store.value
        val device = settings.device
        session?.let { s ->
            // The TV's own player is told to let go of what this device gave it, as Stop does.
            val c = client.value
            if (c != null && (c.receiver.value?.app?.isIdleScreen == false || c.media.value?.active == true)) {
                scope.launch { runCatching { c.stopApp() } }
            }
            s.stopped = true
            drop(s)
        }
        // Kodi itself lets go of what it has on when it is told to open the next. Until then that is still on:
        // it is kept track of, to be stopped should this one never get as far as Kodi, and it is still served
        // (Kodi goes on reading it until it has opened this one).
        var standing = emptyList<MediaServer>()
        val under = kodi?.let { old ->
            kodiOn(old).also {
                standing = old.standing + listOfNotNull(old.server)
                old.standing = emptyList()
                old.server = null
                leaveKodi(old, halt = false)
            }
        }.orEmpty()
        hold = false
        val play = KodiPlay(item, stages)
        val asked = kodiClient(settings)
        play.client = asked
        play.under = under
        play.standing = standing
        kodi = play
        say(
            if (startAt >= 1) "Sending \"${item.label}\" to Kodi, from ${formatTime(startAt)}…"
            else "Sending \"${item.label}\" to Kodi on \"$tvName\"…"
        )
        _nowPlaying.value = kodiShown(play)
        publish()
        play.job = scope.launch {
            var arriving = false  // a torrent's video that is still coming in
            val end = try {
                var media: ServedMedia? = item.local
                if (media == null && item.kind == ItemKind.FILE) {
                    val file = item.file ?: throw KodiException("The file is no longer known. Choose it again.")
                    val served = ContentUriMedia(context.contentResolver, file)
                    withContext(Dispatchers.IO) {
                        if (!served.readable()) throw KodiException("${file.name} can no longer be opened. Choose it again.")
                        served.length
                    }
                    try {
                        checkFile(file, served, forKodi = true)
                    } catch (error: CastException) {
                        throw KodiException("\"${play.label}\" was not sent to Kodi: ${error.message}.")
                    }
                    media = served
                }
                var link = item.target  // a video elsewhere: Kodi fetches it there itself
                play.mark = KodiPlayback.markOf(link)
                if (media != null) {
                    arriving = !media.complete
                    // Kodi tells from a file's bytes what it is: of a torrent it is given only what begins as a video.
                    if (item.kind == ItemKind.DOWNLOAD) {
                        try {
                            checkStart(media)
                        } catch (error: CastException) {
                            throw KodiException("\"${play.label}\" was not sent to Kodi: ${error.message}.")
                        }
                    }
                    val host = ownAddress(device) ?: throw KodiException(NO_OWN_ADDRESS.replaceFirstChar(Char::uppercase))
                    val files = item.tracks.filter { it.vtt.isNotEmpty() }  // the subtitle files that came with it
                    val server = MediaServer(
                        media,
                        files.map { track -> ServedTrack(track.id) { track.vtt.toByteArray(Charsets.UTF_8) } },
                        setOf(device),
                        onMediaFetched = { if (play.firstRead == 0L) play.firstRead = clock() },
                    )
                    play.server = server  // before it starts: whoever drops this closes it
                    withContext(Dispatchers.IO) { server.start() }
                    play.base = "http://$host:${server.port}"
                    play.mark = server.mediaPath.trim('/').substringBefore('/')
                    play.nextTrack = (files.maxOfOrNull { it.id } ?: (OWN_TRACKS - 1)) + 1
                    link = play.base + server.mediaPath
                }
                val playback = KodiPlayback(
                    asked,
                    link = link,
                    mark = play.mark,
                    startAt = startAt,
                    launch = ::openOnTv,
                    onStatus = { status -> kodiHeard(play, status) },
                    // A torrent's first parts can be slow to come; anything else plays soon or not at all.
                    pace = KodiPlayback.Pace(neverMs = if (arriving) KODI_TORRENT_WAIT_MS else KODI_START_WAIT_MS),
                    clock = clock,
                )
                play.playback = playback
                playback.run()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (kodi === play) {
                    val reached = play.playback != null  // else it failed on this device, before Kodi was asked anything
                    val on = kodiOn(play)
                    dropKodi(play)
                    on.forEach { haltKodi(it) }  // nothing of this device's is left playing there with no way to stop it
                    queueWaits(
                        when {
                            error is KodiException -> reason(error)
                            error is IOException && reached -> "Kodi on the TV stopped answering (${reason(error)})."
                            error is IOException -> "\"${play.label}\" could not be made ready for Kodi (${reason(error)})."
                            else -> "\"${play.label}\" could not be sent to Kodi (${error.javaClass.simpleName})."
                        },
                        true,
                    )
                    if (play.item.kind == ItemKind.DOWNLOAD) unplayedSerial = messageSerial
                }
                return@launch
            }
            if (kodi !== play) return@launch
            val on = kodiOn(play)
            dropKodi(play)
            // One that Kodi was not seen to play is not to come on later, when nobody expects it any more.
            if (end == KodiEnd.NEVER_STARTED || end == KodiEnd.LOST) on.forEach { haltKodi(it) }
            when (end) {
                KodiEnd.PLAYED -> {
                    say("\"${play.label}\" has finished.")
                    kick()  // the queue goes on, as after a cast that played out
                }
                KodiEnd.STOPPED -> queueWaits("\"${play.label}\" was stopped on the TV.", false)
                KodiEnd.NEVER_STARTED -> queueWaits(
                    "Kodi took \"${play.label}\" and did not start playing it." +
                        if (arriving) " Is the download getting anywhere?" else "",
                    true,
                )
                KodiEnd.LOST -> queueWaits("Kodi on the TV stopped answering while \"${play.label}\" was on.", true)
            }
        }
    }

    /** What Kodi had did not play out: that is said, and what is queued waits for Next (as after a cast that was stopped). */
    private fun queueWaits(text: String, error: Boolean) {
        val count = waiting.size
        hold = count > 0
        say(if (count > 0) "$text $count waiting in the queue: press Next to carry on." else text, error)
        publish()
    }

    /**
     * A link for one of the TV's apps to open, over the remote's connection. False when that is not up
     * (the remote is not paired, or the TV does not answer there).
     */
    private suspend fun openOnTv(link: String): Boolean {
        // A remote that is not paired with this TV does not come up however long it is waited for.
        if (remote.value == null && _remoteState.value == RemoteLinkState.UNPAIRED) return false
        val r = remote.value ?: withTimeoutOrNull(REMOTE_WAIT_MS) { remote.filterNotNull().first() } ?: return false
        // In line with the remote's other commands: they go to the TV one after another.
        val sent = CompletableDeferred<Boolean>()
        remoteCommands.trySend {
            if (sent.isCompleted) return@trySend  // given up on meanwhile: the TV is not sent it after all
            sent.complete(
                try {
                    r.launch(link)
                    true
                } catch (_: Exception) {
                    false
                }
            )
        }
        return try {
            withTimeoutOrNull(REMOTE_WAIT_MS) { sent.await() } ?: false
        } finally {
            sent.complete(false)  // no longer waited for, whether it took too long or the video was let go
        }
    }

    /** What Kodi said when it was asked about the video it was given; null while it plays nothing of ours. */
    private fun kodiHeard(play: KodiPlay, status: KodiStatus?) {
        if (kodi !== play) return
        if (status == null) {
            if (!play.playing) play.stage = "Waiting for Kodi"
        } else {
            val before = play.last
            val now = clock()
            // For a moment after a press here Kodi may still say what was before it: until then the press stands.
            var heard = status
            if (before != null && now < play.soughtUntil) {
                val sent = kodiPosition(play, before)
                if (abs(status.position - sent) > KODI_NEAR) heard = heard.copy(position = sent)
            }
            if (before != null && now < play.toggledUntil && (status.speed != 0) != (before.speed != 0)) {
                heard = heard.copy(speed = before.speed)
            }
            play.last = heard
            play.stampMs = now
            play.under = emptyList()  // Kodi plays this one: what it had on before has made way
            closeServers(play.standing)
            play.standing = emptyList()
            // Kept now and then, not only when it ends: an app that Android closes does not get to say where it was.
            if (play.playing && play.stampMs - play.savedMs >= SAVE_MS) {
                play.savedMs = play.stampMs
                rememberKodi(play)
            }
            if (!play.playing) {
                if (status.speed != 0 && status.position > 0) {
                    play.playing = true
                    say("Playing \"${play.label}\" in Kodi on \"$tvName\"")
                    play.stages?.let { startUp(Player.KODI, it, play.firstRead, play.stampMs) }
                    startSubtitles(play, status)
                } else {
                    play.stage = "Kodi is opening it"
                }
            }
            // The menus and the Cast button follow what Kodi says; not rebuilt for a position that moved on.
            if (before == null || before.subtitles != status.subtitles || before.subtitle != status.subtitle ||
                before.sounds != status.sounds || before.sound != status.sound
            ) publish()
        }
        _nowPlaying.value = kodiShown(play)
    }

    /** A track as Kodi lists it, named the way this app names a video's tracks: its language first. */
    private fun kodiLabel(track: KodiTrack, fallback: String): String {
        val code = Languages.of(track.language, tag = true)
        val language = when {
            code.isNotEmpty() -> Languages.name(code)
            track.language.isEmpty() || track.language.equals("und", ignoreCase = true) -> ""
            else -> track.language.uppercase()
        }
        val rest = listOf(track.name, track.detail).filter { it.isNotEmpty() && !it.equals(language, ignoreCase = true) }.joinToString(", ")
        return when {
            language.isEmpty() -> rest.ifEmpty { fallback }
            rest.isEmpty() -> language
            else -> "$language - $rest"
        }
    }

    /**
     * Subtitles for a video that has just started in Kodi, by the rule the TV's own player gets: the subtitle
     * files that came with it (a torrent's) are given to Kodi, and with "subtitles on" in Settings the ones in
     * the chosen language are shown: such a file, else such a track inside the video. Nothing is switched off.
     */
    private fun startSubtitles(play: KodiPlay, status: KodiStatus) {
        val asked = play.client ?: return
        val wanted = store.value.takeIf { it.subtitles }?.subtitleLanguage?.takeIf { it.isNotEmpty() }
        val files = play.server?.let { server ->
            play.item.tracks.filter { it.vtt.isNotEmpty() }.map { it to play.base + server.trackPath(it.id) }
        }.orEmpty()
        val file = files.firstOrNull { (track, _) -> !track.forced && track.language == wanted }
        val inside = status.subtitles.takeIf { file == null && wanted != null && status.subtitle == null }
            ?.firstOrNull { it.detail != "forced" && Languages.of(it.language, tag = true) == wanted }
        if (files.isEmpty() && inside == null) return
        scope.launch {
            try {
                // Each is for the video this was started for: not for one that took its place meanwhile.
                for ((_, link) in files.filter { it !== file }) {
                    if (kodi !== play) return@launch
                    withContext(Dispatchers.IO) { asked.addSubtitle(status.player, link) }
                }
                if (kodi !== play) return@launch
                withContext(Dispatchers.IO) {
                    when {
                        // Last, for Kodi shows the file it was given last.
                        file != null -> asked.addSubtitle(status.player, file.second)
                        inside != null -> asked.setSubtitle(status.player, inside.index)
                        // No file is wanted on: what was shown before the files were given is shown again.
                        else -> asked.setSubtitle(status.player, status.subtitle)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (kodi === play) say("Subtitles for \"${play.label}\" could not be set in Kodi (${reason(error)}). Its own menu has them.", true)
            }
        }
    }

    /** A choice made in a menu here, passed on to Kodi: shown at once, and set right by what Kodi says next. */
    private fun kodiChoose(play: KodiPlay, what: String, shown: (KodiStatus) -> KodiStatus, tell: (KodiClient, Int) -> Unit) {
        val asked = play.client
        val status = play.last
        if (asked == null || status == null) {
            say("$what: Kodi has not opened the video yet.", true)
            return
        }
        play.last = shown(status)
        publish()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { tell(asked, status.player) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                say("$what: ${reason(error)}", true)
            }
        }
    }

    /** A subtitle file for the video that Kodi plays: served from this device, and Kodi is told to show it. */
    private fun kodiAddSubtitles(play: KodiPlay, uri: Uri) {
        val asked = play.client
        val status = play.last
        if (asked == null || status == null) {
            say("Subtitles can be added once Kodi has opened the video.", true)
            return
        }
        if (addingSubtitles) {
            say("The last subtitle file is still being added. Choose this one again in a moment.", true)
            return
        }
        addingSubtitles = true
        scope.launch {
            try {
                val (picked, vtt) = pickedSubtitles(uri, play.label) ?: return@launch
                if (kodi !== play) {
                    say("The video changed before ${picked.name} was read: add it again.", true)
                    return@launch
                }
                val server = trackServer(play)
                val path = server.add(ServedTrack(play.nextTrack++) { vtt.toByteArray(Charsets.UTF_8) })
                withContext(Dispatchers.IO) { asked.addSubtitle(status.player, play.base + path) }
                say("Subtitles: ${picked.name}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                say("Subtitles: ${reason(error)}", true)
            } finally {
                addingSubtitles = false
            }
        }
    }

    /**
     * The server that Kodi fetches from on this device. A video that Kodi fetches elsewhere (a link) has none
     * until a subtitle file is added for it: then one is started for that file alone.
     */
    private suspend fun trackServer(play: KodiPlay): MediaServer {
        play.server?.let { return it }
        val device = store.value.device
        val host = ownAddress(device) ?: throw KodiException(NO_OWN_ADDRESS.replaceFirstChar(Char::uppercase))
        val server = MediaServer(null, emptyList(), setOf(device))
        withContext(Dispatchers.IO) { server.start() }
        if (kodi !== play) {
            withContext(Dispatchers.IO) { server.close() }
            throw KodiException("The video changed meanwhile: add the subtitle file again.")
        }
        play.server = server
        play.base = "http://$host:${server.port}"
        return server
    }

    /** The "Now playing" box for what Kodi was given. */
    private fun kodiShown(play: KodiPlay): NowPlaying {
        // One that Kodi has open and holds paused counts too: it can be started and skipped through from here.
        val status = play.last?.takeIf { play.playing || it.position > 0 }
            ?: return NowPlaying(title = play.label, state = play.stage, app = "Kodi")
        return NowPlaying(
            title = play.label,
            state = if (status.speed == 0) "Paused" else "Playing",
            app = "Kodi",
            idle = false,
            playing = status.speed != 0,
            duration = status.duration.takeIf { it > 0 },
            positionBase = status.position,
            stampMs = play.stampMs,
            rate = status.speed.toDouble(),
        )
    }

    /** Where Kodi is in the video now, going by what it last said (which is a few seconds old at most). */
    private fun kodiPosition(play: KodiPlay, status: KodiStatus): Double =
        status.position + if (status.speed != 0) min(5.0, (clock() - play.stampMs) / 1000.0) * status.speed else 0.0

    /** Where Kodi is in a download, kept for "Resume at" under Downloads (0 when it played to its end). */
    private fun rememberKodi(play: KodiPlay) {
        val id = play.id ?: return
        // Where Kodi last said it was, not a guess at where it is by now: a Kodi that fell silent may have stopped.
        // And not the first seconds of one that was to go on from further in, and had not been sent there yet.
        val status = play.last?.takeIf { it.position > 0 && play.playback?.resumed != false } ?: return
        downloads.played(id, if (status.duration > 0 && status.position >= status.duration - 30) 0.0 else status.position)
    }

    private fun closeServers(servers: List<MediaServer>) {
        if (servers.isNotEmpty()) scope.launch(Dispatchers.IO) { servers.forEach { it.close() } }
    }

    /**
     * Kodi on the TV that is chosen. Its user name and password go only to the address they were entered
     * for: another device that is chosen later is asked without them.
     */
    private fun kodiClient(settings: Settings): KodiClient {
        val known = settings.kodiKnown
        return KodiClient(settings.device, settings.kodiPort, if (known) settings.kodiUser else "", if (known) settings.kodiPassword else "")
    }

    /** Lets go of what Kodi was given: where it was is remembered for "Resume at", and it is no longer served. */
    private fun dropKodi(play: KodiPlay) {
        if (kodi !== play) return
        kodi = null
        rememberKodi(play)
        closeServers(play.standing + listOfNotNull(play.server))
        play.standing = emptyList()
        play.server = null
        // What the TV says through Cast is shown again.
        _nowPlaying.value = NowPlaying()
        val c = client.value
        if (c != null) applyStatus(c, c.receiver.value, c.playing.value) else publish()
    }

    /** Ends what Kodi was given, from this side. [halt]: Kodi is told to stop playing it. */
    private fun leaveKodi(play: KodiPlay, halt: Boolean) {
        val on = kodiOn(play)
        val seen = play.last != null
        play.job?.cancel()
        dropKodi(play)
        // The one that was seen playing is stopped outright; anything else is looked for first.
        if (halt) on.forEachIndexed { index, it -> haltKodi(it, outright = seen && index == 0) }
    }

    /**
     * What Kodi has on, or may yet come to play, because of [play]: the video itself once Kodi was told of it,
     * and what Kodi had on before it for as long as Kodi was not seen to play this one instead.
     */
    private fun kodiOn(play: KodiPlay): List<KodiOn> {
        val asked = play.client
        val own = if (asked != null && play.playback?.told == true) KodiOn(asked, play.last?.player, play.mark) else null
        return listOfNotNull(own) + play.under
    }

    /**
     * Has Kodi stop a video. [outright]: the one that was on a moment ago, by its player (a press of Stop).
     * Otherwise it is looked for by its mark first, for Kodi may have something else on by now, which is not
     * this device's to stop.
     */
    private fun haltKodi(on: KodiOn, outright: Boolean = false) {
        scope.launch {
            try {
                val known = on.player
                if (outright && known != null) {
                    withContext(Dispatchers.IO) { on.client.stop(known) }
                    return@launch
                }
                // One that Kodi was still opening has no player until Kodi has the video's start: it is looked for
                // a while, or it would come on after all. Not once Kodi was given the next, which takes its place.
                repeat(if (known != null) 1 else KODI_STOP_TRIES) { round ->
                    if (round > 0) {
                        delay(KODI_STOP_EVERY_MS)
                        if (kodi != null) return@launch
                    }
                    val player = withContext(Dispatchers.IO) { on.client.status() }?.takeIf { KodiPlayback.named(on.mark, it.file) }?.player
                    if (player != null) {
                        withContext(Dispatchers.IO) { on.client.stop(player) }
                        return@launch
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Said after a press of Stop only: elsewhere what went wrong has been said already. A Kodi that
                // answers that it has no such player has nothing left to stop.
                val gone = error is KodiException && error.answered
                if (outright && !gone) say("Stop: Kodi did not answer (${reason(error)}). It may still be playing.", true)
            }
        }
    }

    private fun kodiTransport(play: KodiPlay, what: Transport) {
        val asked = play.client
        val status = play.last
        if (asked == null || status == null) {
            say("${what.label}: Kodi has not opened it yet.", true)
            return
        }
        if (what != Transport.TOGGLE) {
            val position = kodiPosition(play, status)
            kodiSeek(play, if (what == Transport.REWIND) position - SKIP_SECONDS else position + SKIP_SECONDS, what.label)
            return
        }
        // Said outright ("play", or "pause") and shown at once: Kodi is asked how it stands only every other
        // second, and a second press in that time would otherwise undo the first.
        val on = status.speed == 0
        val press = ++play.toggles
        kodiTold(play, status.copy(position = kodiPosition(play, status), speed = if (on) 1 else 0))
        play.toggledUntil = Long.MAX_VALUE
        scope.launch {
            play.orders.withLock {
                if (kodi !== play) return@launch
                val said = try {
                    withContext(Dispatchers.IO) { asked.playPause(status.player, on) } ?: on
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    say("${what.label}: ${reason(error)}", true)
                    null
                }
                if (kodi !== play || press != play.toggles) return@launch  // a later press settles it
                // One that failed is set right by what Kodi says next.
                play.toggledUntil = if (said == null) 0 else clock() + KODI_HOLD_MS
                val last = play.last
                if (said != null && last != null && (last.speed != 0) != said) {
                    kodiTold(play, last.copy(position = kodiPosition(play, last), speed = if (said) 1 else 0))
                }
            }
        }
    }

    /** What Kodi does with the video from now on, going by what it was just told: until it says so itself. */
    private fun kodiTold(play: KodiPlay, status: KodiStatus) {
        play.last = status
        play.stampMs = clock()
        _nowPlaying.value = kodiShown(play)
    }

    private fun kodiSeek(play: KodiPlay, seconds: Double, label: String) {
        val asked = play.client
        val status = play.last
        if (asked == null || status == null) {
            say("$label: Kodi has not opened it yet.", true)
            return
        }
        if (!seconds.isFinite()) return
        val to = max(0.0, if (status.duration > 0) min(seconds, status.duration - 2) else seconds)
        // It is there from now on, as far as this device goes: Kodi is asked where it is only every other
        // second, and a second press in that time would otherwise count from where it was before the first.
        val press = ++play.seeks
        kodiTold(play, status.copy(position = to))
        play.soughtUntil = Long.MAX_VALUE
        scope.launch {
            play.orders.withLock {
                // Of several presses in a row, only the last still has to get to Kodi.
                if (kodi !== play || press != play.seeks) return@launch
                val went = try {
                    withContext(Dispatchers.IO) { asked.seek(status.player, to) }
                    true
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    say("$label: ${reason(error)}", true)
                    false
                }
                if (kodi !== play || press != play.seeks) return@launch  // a later press settles it
                // One that failed is set right by what Kodi says next.
                play.soughtUntil = if (went) clock() + KODI_HOLD_MS else 0
            }
        }
    }

    /**
     * How long each stage of a torrent's start took, counted from the start of the download. Kept for both
     * players (Settings shows it), so that they can be set side by side on the same torrent.
     */
    private fun startUp(player: Player, stages: Stages, firstRead: Long, playing: Long) {
        fun at(ms: Long): String = if (ms <= 0) "not seen" else "${(ms - stages.begun) / 100 / 10.0} s"
        _lastStart.value = "${player.label}: file list ${at(stages.listed)} · handed to the TV ${at(stages.handed)} · " +
            "TV's first read ${at(firstRead)} · playing ${at(playing)}"
    }

    /**
     * The player on the TV that videos are given to from now on. What is on stays where it is. When it is
     * Kodi, whether Kodi is there is said at once: the first time, it still has to be set up.
     */
    fun setPlayer(player: Player) {
        if (store.value.player == player) return
        store.update { it.copy(player = player) }
        val settings = store.value
        if (player == Player.CAST) {
            say("Videos now go to the TV's own Cast player.")
            return
        }
        if (settings.device.isEmpty()) {
            say("Videos now go to Kodi on the TV. No TV is chosen yet: press Find… and choose yours.")
            return
        }
        val asked = kodiClient(settings)
        scope.launch {
            try {
                if (withContext(Dispatchers.IO) { asked.ping() }) {
                    say("Videos now go to Kodi on the TV: it answers at ${asked.address}.")
                } else {
                    say(
                        "Videos now go to Kodi on the TV. It is not answering at ${asked.address} now: it is started when " +
                            "something is played. Not set up yet? Settings, Player on the TV says how."
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                say(reason(error), true)
            }
        }
    }

    /** Asks Kodi on the TV whether it is there: the Check button in Settings. */
    fun checkKodi() {
        val settings = store.value
        if (settings.device.isEmpty()) {
            say("No TV is chosen yet: press Find… and choose yours.", true)
            return
        }
        val asked = kodiClient(settings)
        scope.launch {
            val problem = try {
                if (withContext(Dispatchers.IO) { asked.ping() }) null
                else "Kodi on the TV is not answering at ${asked.address}. Open Kodi and look under Settings, Services, Control: " +
                    "\"Allow remote control via HTTP\" has to be on, with this port."
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reason(error)
            }
            if (problem == null) say("Kodi answers at ${asked.address}.") else say(problem, true)
        }
    }

    // ------------------------------------------------------------------ volume

    /** The remote's own volume when it is connected (that is the TV's), else the Cast volume. */
    private fun showVolume() {
        val reported = remote.value?.state?.value?.volume?.takeIf { it.max > 0 }
        _volume.value = when {
            reported != null -> VolumeState((100.0 * reported.level / reported.max).roundToInt().coerceIn(0, 100), reported.muted, walking)
            else -> castVolume ?: VolumeState()
        }
    }

    fun setVolume(percent: Int) {
        val target = percent.coerceIn(0, 100)
        val r = remote.value
        val c = client.value
        volumeJob?.cancel()
        when {
            r != null && (r.state.value.volume?.max ?: 0) > 0 -> {
                val mine = ++walk
                walking = true
                showVolume()
                volumeJob = scope.launch {
                    try {
                        walkVolume(r, target)
                    } catch (error: IOException) {
                        say("Volume: ${reason(error)}", true)
                    } finally {
                        if (walk == mine) {
                            walking = false
                            showVolume()
                        }
                    }
                }
            }
            c != null -> volumeJob = scope.launch {
                try {
                    c.setVolume(target / 100.0)
                } catch (error: IOException) {
                    say("Volume: ${reason(error)}", true)
                }
            }
            else -> say("Volume: the TV is not answering.", true)
        }
    }

    /** Steps the TV's volume to a level with key presses: its remote has no way to name one. */
    private suspend fun walkVolume(r: RemoteConnection, percent: Int) {
        var stalls = 0
        repeat(150) {
            val volume = r.state.value.volume ?: return
            if (volume.max <= 0) return
            val target = (percent * volume.max / 100.0).roundToInt()
            if (volume.level == target) return
            r.key(RemoteKeys.code(if (target > volume.level) "VOLUME_UP" else "VOLUME_DOWN")!!)
            val moved = withTimeoutOrNull(700) { r.state.first { it.volume?.level != volume.level } }
            if (moved == null) {
                if (++stalls >= 3) return
            } else {
                stalls = 0
            }
        }
    }

    fun volumeStep(up: Boolean) {
        val c = client.value
        val level = castVolume?.percent
        when {
            remote.value != null -> remoteKey(if (up) "VOLUME_UP" else "VOLUME_DOWN", "Volume")
            c == null -> say("Volume: the TV is not answering.", true)
            // A step from a level that is not known would be a jump to near silence.
            level == null -> say("Volume: the TV does not say how loud it is. Its own remote, or pairing this one (Pair…), sets it.", true)
            else -> setVolume(level + if (up) 5 else -5)
        }
    }

    fun toggleMute() {
        val c = client.value
        when {
            remote.value != null -> remoteKey("VOLUME_MUTE", "Mute")
            c != null -> scope.launch {
                try {
                    c.setMuted(!(castVolume?.muted ?: false))
                } catch (error: IOException) {
                    say("Mute: ${reason(error)}", true)
                }
            }
            else -> say("Mute: the TV is not answering.", true)
        }
    }

    // ------------------------------------------------------------------ subtitles

    /** Shows a track of the video that is on (null: none). */
    fun setSubtitles(id: Int?) {
        kodi?.let { play ->
            // Kodi has the video's tracks at hand: it is told which one, and shows it at once.
            kodiChoose(play, "Subtitles", { it.copy(subtitle = id) }) { asked, player -> asked.setSubtitle(player, id) }
            if (play.last != null) say(_subtitleMenu.value.button)
            return
        }
        val s = session?.takeIf { it.loaded && it.item.kind != ItemKind.YOUTUBE } ?: return
        val c = client.value ?: return
        val track = s.item.tracks.firstOrNull { it.id == id }
        if (track != null && !track.text) {
            say("\"${track.label}\" are pictures of text, not text. A TV's Cast player can only be sent text subtitles.", true)
            return
        }
        if (track != null && track.unreadable) {
            say("The subtitles \"${track.label}\" could not be read out of the video.", true)
            return
        }
        if (track != null && track.vtt.isEmpty()) {
            // A track inside the video that has not been read out of it yet. The TV learns a video's tracks
            // when the video is handed to it, so it is cast again from where it was, with this track.
            if (s.growing) say("Subtitles inside a torrent's video can be shown once it has downloaded: play it from Downloads then.", true)
            else castItem(s.item, max(0.0, positionOf(s) - 2), id)
            return
        }
        s.activeTrack = id
        publish()
        scope.launch {
            try {
                c.setActiveTracks(listOfNotNull(id))
                say(_subtitleMenu.value.button)
            } catch (error: IOException) {
                say("Subtitles: ${reason(error)}", true)
            }
        }
    }

    /**
     * A subtitle file for the video that is on. The TV learns a video's tracks when the video is handed to
     * it, so the video is cast again from where it was, now with this track, and showing it.
     */
    fun addSubtitleFile(uri: Uri) {
        kodi?.let { play ->
            kodiAddSubtitles(play, uri)
            return
        }
        val s = session?.takeIf { it.loaded && it.item.kind != ItemKind.YOUTUBE }
        if (s == null) {
            say("Subtitles can be added to a video that this device put on the TV, once it plays.", true)
            return
        }
        if (s.live?.state == GrowingFile.State.GROWING) {
            // The TV learns a video's tracks when the video is handed to it, and this one has no place to go on from.
            say("\"${s.item.label}\" is converted for the TV while it downloads: a subtitle file can be added once it has all arrived.", true)
            return
        }
        if (addingSubtitles) {
            say("The last subtitle file is still being added. Choose this one again in a moment.", true)
            return
        }
        addingSubtitles = true
        scope.launch {
            try {
                addSubtitles(s, uri)
            } finally {
                addingSubtitles = false
            }
        }
    }

    private var addingSubtitles = false

    /** A subtitle file that was picked, as WebVTT text; null, and said, when no subtitle lines are in it. */
    private suspend fun pickedSubtitles(uri: Uri, video: String): Pair<PickedFile, String>? {
        val picked = withContext(Dispatchers.IO) { PickedFile.describe(context, uri) }
        val language = written(Languages.ofSubtitleName(picked.name.substringBeforeLast('.'), video.substringBeforeLast('.')).first)
        val vtt = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val raw = input.readNBytesCompat(MAX_SUBTITLE_BYTES + 1)
                    if (raw.size > MAX_SUBTITLE_BYTES) null else Subtitles.toVtt(picked.name, raw, language)
                }
            }.getOrNull()
        }
        if (vtt == null) {
            say("No subtitle lines were found in ${picked.name} (it should be an .srt, .vtt or .ass file).", true)
            return null
        }
        return picked to vtt
    }

    private suspend fun addSubtitles(s: Session, uri: Uri) {
        val (picked, vtt) = pickedSubtitles(uri, s.item.label) ?: return
        if (session !== s) {
            say("The video changed before ${picked.name} was read: add it again.", true)
            return
        }
        val stem = picked.name.substringBeforeLast('.')
        val (language, extra) = Languages.ofSubtitleName(stem, s.item.label.substringBeforeLast('.'))
        // Numbered after this device's own tracks: not after those inside the video, which have numbers of their own.
        val id = (s.item.tracks.filter { it.inside == null }.maxOfOrNull { it.id } ?: (OWN_TRACKS - 1)) + 1
        val label = (if (language.isNotEmpty()) Languages.name(language) + " - " else "") + picked.name
        val track = SubtitleTrack(id, label, language, Languages.isForced(extra), vtt)
        castItem(s.item.copy(tracks = s.item.tracks + track), startAt = max(0.0, positionOf(s) - 2), activeTrack = id)
    }

    /** Where the TV is in what this device cast. */
    private fun positionOf(s: Session): Double =
        client.value?.media?.value?.takeIf { it.active && s.isOurs(it, clock()) }?.position(clock())
            ?: s.last?.position(clock()) ?: 0.0

    /**
     * Another of the video's sound tracks. A TV's Cast player plays the one a file names first, so the video
     * is written anew with the chosen track in it, and cast again from where it was.
     */
    fun setSound(index: Int) {
        kodi?.let { play ->
            if (play.last?.sound == index) return
            kodiChoose(play, "Sound", { it.copy(sound = index) }) { asked, player -> asked.setSound(player, index) }
            return
        }
        val s = session?.takeIf { it.loaded } ?: return
        val probe = s.probe ?: return
        if (probe.sound(s.item.sound)?.index == index) return
        if (s.growing) {
            say("Another sound track of a torrent's video can be chosen once it has downloaded: play it from Downloads then.", true)
            return
        }
        castItem(s.item.copy(sound = index), max(0.0, positionOf(s) - 2), s.activeTrack)
    }

    // ------------------------------------------------------------------ the remote control

    private data class RemoteTarget(val host: String, val wanted: Boolean, val pairing: Boolean, val retry: Int)

    private suspend fun runRemoteLink() {
        combine(store.settings, foreground, _background, pairingBusy, remoteRetry) { settings, front, work, pairing, retry ->
            RemoteTarget(settings.device, front || work, pairing, retry)
        }.distinctUntilChanged().collectLatest { target -> again { remoteLink(target) } }
    }

    private suspend fun remoteLink(target: RemoteTarget) {
        if (target.host.isEmpty()) {
            showRemote(RemoteLinkState.NO_ADDRESS)
            return
        }
        // Whatever connection there was has been closed by now (another TV was chosen, a pairing has begun,
        // nobody looks any more): the screen does not go on saying that it is there.
        if (_remoteState.value == RemoteLinkState.CONNECTED) showRemote(RemoteLinkState.CONNECTING)
        if (target.pairing) return
        val identity = withContext(Dispatchers.IO) {
            if (RemoteIdentity.exists(identityDir)) runCatching { RemoteIdentity.load(identityDir) }.getOrNull() else null
        }
        if (identity == null) {
            showRemote(RemoteLinkState.UNPAIRED)
            return
        }
        if (!target.wanted) return
        showRemote(RemoteLinkState.CONNECTING)
        var brief = 0  // connections in a row that the TV took and dropped at once
        while (true) {
            val r = try {
                RemoteConnection.connect(target.host, identity, scope, clock, trusted = knownTv(target.host))
            } catch (error: CancellationException) {
                throw error
            } catch (_: UnknownTvException) {
                // Nothing was sent to it. Looked at again now and then: the TV may be back at its address.
                showRemote(RemoteLinkState.UNPAIRED, stranger = true)
                delay(UNPAIRED_RETRY_MS)
                continue
            } catch (_: NotPairedException) {
                // Looked at again now and then: a TV that was only starting up can look like one that says no.
                showRemote(RemoteLinkState.UNPAIRED)
                delay(UNPAIRED_RETRY_MS)
                continue
            } catch (error: Exception) {
                showRemote(RemoteLinkState.OFFLINE, carried = carriedOff(error))
                delay(RETRY_MS)
                continue
            }
            val up = clock()
            try {
                remote.value = r
                r.tvCertificate?.let { certificate ->
                    val mac = RemotePairing.nameAndMac(certificate).second
                    if (mac.isNotEmpty()) store.update { it.copy(mac = mac) }
                }
                coroutineScope {
                    val watch = launch { r.state.collect { state -> showRemote(RemoteLinkState.CONNECTED, state) } }
                    r.closed.await()
                    watch.cancel()
                }
            } finally {
                remote.value = null
                r.close()
            }
            showRemote(RemoteLinkState.CONNECTING)
            // A TV that takes the connection and drops it at once is asked again less and less often.
            brief = if (clock() - up >= STEADY_MS) 0 else brief + 1
            delay(if (brief < 3) 2000 else RETRY_MS)
        }
    }

    /** The check that what answers at [host] is a TV this device was paired with (see KnownTvs). */
    private fun knownTv(host: String): (X509Certificate) -> Boolean = { KnownTvs.accepts(identityDir, host, it) }

    /**
     * [stranger]: what answers at the TV's address is not the TV that was paired with. [carried]: nothing
     * answers there because a VPN app takes what is sent to the TV.
     */
    private fun showRemote(state: RemoteLinkState, tv: RemoteState? = null, stranger: Boolean = false, carried: Boolean = false) {
        _remoteState.value = state
        _remoteLine.value = when (state) {
            RemoteLinkState.NO_ADDRESS -> StatusLine(Dot.GREY, REMOTE_NONE)
            RemoteLinkState.UNPAIRED -> if (stranger) {
                StatusLine(Dot.RED, "Remote: what answers at this address is not the TV this device was paired with, so nothing is sent to it. If it is your TV (reset, or replaced), press Pair…")
            } else {
                StatusLine(Dot.AMBER, "Remote: not paired with this TV yet. Press Pair… (needed once)")
            }
            RemoteLinkState.CONNECTING -> StatusLine(Dot.AMBER, "Remote: connecting…")
            RemoteLinkState.OFFLINE -> StatusLine(
                Dot.RED,
                if (carried) "Remote: a VPN app on this device carries off what is sent to the TV; trying again"
                else "Remote: the TV is not answering (off or disconnected); trying again",
            )
            RemoteLinkState.CONNECTED -> StatusLine(
                Dot.GREEN,
                when (tv?.isOn) {
                    true -> "Remote: connected — TV on"
                    false -> "Remote: connected — TV in standby"
                    null -> "Remote: connected"
                },
            )
        }
        showVolume()
    }

    /** A button of the remote. Presses go to the TV one after another, in the order they were made. */
    fun key(name: String, label: String = name) = remoteKey(name, label)

    private fun remoteKey(name: String, label: String, whenDown: String? = null) {
        val r = remote.value
        val code = RemoteKeys.code(name)
        if (r == null || code == null) {
            say(whenDown ?: "$label needs the remote connection, which is not up (see the Remote line above).", true)
            return
        }
        val pressed = clock()
        remoteCommands.trySend {
            // One that could not go out for seconds (the TV was slow to take those before it) is not sent
            // after all: it would land long after it was meant.
            if (clock() - pressed > STALE_KEY_MS) return@trySend
            try {
                r.key(code)
            } catch (error: IOException) {
                say("$label: the TV did not take it (${reason(error)})", true)
            }
        }
    }

    /** "Open in TV app": hands a link to whichever of the TV's own apps takes it. */
    fun openInTvApp(text: String) {
        val link = Links.forTvApp(text.trim())
        if (link.isEmpty()) {
            say("The box is empty: paste a link first.", true)
            return
        }
        val r = remote.value
        if (r == null) {
            say("Open in TV app needs the remote connection, which is not up (see the Remote line above).", true)
            return
        }
        remoteCommands.trySend {
            try {
                r.launch(link)
                say("Sent to the TV: $link")
            } catch (error: IOException) {
                say("Open in TV app: the TV did not take it (${reason(error)})", true)
            }
        }
    }

    /**
     * Types into the text box that has the cursor on the TV (a search box, say). On a connection of its own,
     * made for it: one that types takes the place of the TV's own on-screen keyboard for as long as it is open.
     * False when the text was not taken to be sent (why has been said); [typed] is called once the TV has it.
     * Until then whoever gave the text keeps it: it may be long, and is not to be typed twice.
     */
    fun sendText(text: String, typed: () -> Unit = {}): Boolean {
        if (text.isEmpty()) return false
        val host = store.value.device
        if (remote.value == null) {
            say("Typing needs the remote connection, which is not up (see the Remote line above).", true)
            return false
        }
        if (typing?.isActive == true) {
            say("The last text is still being typed on the TV. Send this one again in a moment.", true)
            return false
        }
        // Not in line with the buttons: this makes a connection of its own, which can take seconds, and a
        // button pressed meanwhile (or a video on its way to Kodi) is not held up for that.
        typing = scope.launch {
            try {
                val identity = withContext(Dispatchers.IO) { RemoteIdentity.load(identityDir) }
                    ?: throw IOException("this device's pairing is gone: press Pair… again")
                val line = RemoteConnection.connect(host, identity, scope, clock, enableIme = true, trusted = knownTv(host))
                try {
                    delay(900)  // the TV first says which text box it is in
                    line.text(text)
                    delay(400)
                } finally {
                    line.close()
                }
                say("Typed on the TV")
                typed()
            } catch (error: IOException) {
                say("Typing: the TV did not take it (${reason(error)})", true)
            }
        }
        return true
    }

    /** Wake TV: the remote's wake key when it is connected (a TV in standby still listens), and Wake-on-LAN. */
    fun wake() {
        val mac = store.value.mac
        val r = remote.value
        if (r == null && mac.isEmpty()) {
            say(
                "Wake TV does not know this TV yet. Turn the TV on once while the remote is paired: " +
                    "Torrent Cast then learns how to wake it.",
                true,
            )
            return
        }
        scope.launch {
            if (r != null) runCatching { r.key(RemoteKeys.code("WAKEUP")!!) }
            val sent = if (mac.isEmpty()) 0 else withContext(Dispatchers.IO) { runCatching { LocalNetwork.sendWakeOnLan(mac) }.getOrDefault(0) }
            if (r == null && sent == 0) {
                say("The wake signal could not be sent. Is Wi-Fi on?", true)
                return@launch
            }
            say("Wake signal sent. Checking in a few seconds…")
            delay(5000)
            refresh()
        }
    }

    // ------------------------------------------------------------------ pairing the remote

    /** Pair…: asks the TV to show its code. */
    fun startPairing() {
        val host = store.value.device
        if (host.isEmpty()) {
            say("No TV is chosen yet. Press Find… and choose yours.", true)
            return
        }
        if (_pairing.value != PairingState.Idle) return
        val run = ++pairingRun
        _pairing.value = PairingState.Starting
        pairingBusy.value = true
        say("Asking the TV to show its pairing code… (the TV must be on)")
        scope.launch {
            try {
                val identity = withContext(Dispatchers.IO) {
                    if (RemoteIdentity.exists(identityDir)) runCatching { RemoteIdentity.load(identityDir) }.getOrNull() else null
                } ?: withContext(Dispatchers.Default) { RemoteIdentity.generate(CLIENT_NAME) }
                pairingIdentity = identity
                showCode(run, host, identity, wrong = false)
            } catch (error: Exception) {
                if (pairingRun == run) {
                    endPairing()
                    say("Pairing did not finish: ${reason(error)}", true)
                }
            }
        }
    }

    /**
     * Opens a pairing with the TV, which then shows a code. (Never cancelled half-way: it tidies up after
     * itself. A pairing that is given up while the TV is still being waited for is closed from outside, by
     * [endPairing], which ends the wait.)
     */
    private suspend fun showCode(run: Int, host: String, identity: RemoteIdentity, wrong: Boolean) {
        val opened = withContext(Dispatchers.IO) {
            val pairing = RemotePairing.open(host, identity)
            pairingOpening = pairing
            try {
                if (pairingRun != run) throw IOException("the pairing was given up")
                pairing.start(CLIENT_NAME)
            } catch (error: Throwable) {
                pairing.close()
                throw error
            } finally {
                pairingOpening = null
            }
            pairing
        }
        if (pairingRun != run) {
            withContext(Dispatchers.IO) { opened.close() }
            return
        }
        pairingSession = opened
        pairingHost = host
        val name = RemotePairing.nameAndMac(opened.serverCertificate).first.ifEmpty { tvName }
        _pairing.value = PairingState.Code(name, wrong)
    }

    fun submitPairingCode(text: String) {
        val opened = pairingSession ?: return
        val identity = pairingIdentity ?: return
        val shown = _pairing.value as? PairingState.Code ?: return
        val code = text.trim().uppercase()
        if (!Regex("^[0-9A-F]{6}$").matches(code)) {
            say("The code has 6 characters: digits and the letters A to F.", true)
            return
        }
        if (!opened.matches(code)) {  // caught here, before the TV is asked: its code stays the same
            _pairing.value = shown.copy(wrong = true, tries = shown.tries + 1)
            say("That is not the code on the TV's screen. Look again and type it once more.", true)
            return
        }
        val run = pairingRun
        val host = pairingHost  // the address the code was shown at, whatever is chosen by now
        _pairing.value = PairingState.Checking
        say("Checking the code…")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    opened.finish(code)
                    identity.save(identityDir)
                    KnownTvs.paired(identityDir, host, opened.serverCertificate)
                }.also { opened.close() }
            }
            if (pairingRun != run) return@launch
            pairingSession = null
            val error = result.exceptionOrNull()
            when {
                error == null -> {
                    val (name, mac) = RemotePairing.nameAndMac(opened.serverCertificate)
                    if (mac.isNotEmpty()) store.update { it.copy(mac = mac) }
                    endPairing()
                    say("Paired with ${name.ifEmpty { tvName }}. The remote buttons work now.")
                }
                error is NotPairedException -> try {
                    showCode(run, host, identity, wrong = true)
                    if (pairingRun == run) say("That code was not accepted. The TV is showing a new one.", true)
                } catch (again: Exception) {
                    if (pairingRun == run) {
                        endPairing()
                        say("Pairing did not finish: ${reason(again)}", true)
                    }
                }
                else -> {
                    endPairing()
                    say("Pairing did not finish: ${reason(error)}", true)
                }
            }
        }
    }

    fun cancelPairing() {
        if (_pairing.value == PairingState.Idle) return
        endPairing()
        say("Pairing cancelled.")
    }

    private fun endPairing() {
        pairingRun++
        val opened = listOfNotNull(pairingSession, pairingOpening)
        pairingSession = null
        pairingIdentity = null
        if (opened.isNotEmpty()) scope.launch(Dispatchers.IO) { opened.forEach { it.close() } }
        _pairing.value = PairingState.Idle
        pairingBusy.value = false
        remoteRetry.value++
    }

    /** Forgets this device's remote-control key: the TV must be paired with again. */
    fun forgetPairing() {
        scope.launch {
            withContext(Dispatchers.IO) { forgetIdentity(identityDir) }
            remoteRetry.value++
            say("The pairing was forgotten. Press Pair… to pair again.")
        }
    }

    // ------------------------------------------------------------------ finding and choosing the TV

    /** Find…: lists the TVs that announce themselves; asks every address of the home network when none does. */
    fun startSearch() {
        searchJob?.cancel()
        _found.value = emptyList()
        _searching.value = true
        searchJob = scope.launch {
            var announcing = emptyList<CastDevice>()  // what announces itself now, as Discovery keeps that list
            var answered = emptyList<CastDevice>()    // what answered when every address was asked
            // One row for each address and port: what announces itself at the TV's address with a port of its
            // own stands beside the TV, not in its place. No more rows than Discovery itself keeps.
            fun show() {
                _found.value = (announcing + answered).distinctBy { it.host to it.port }
                    .sortedWith(compareBy({ it.name.lowercase() }, { it.host }, { it.port })).take(MAX_FOUND)
            }
            val announced = launch {
                runCatching {
                    discovery.announced().collect { devices ->
                        announcing = devices
                        show()
                    }
                }
            }
            delay(3000)
            if (_found.value.isEmpty()) {
                answered = runCatching { Discovery.scan() }.getOrDefault(emptyList())
                show()
            }
            _searching.value = false
            announced.join()
        }
    }

    fun stopSearch() {
        searchJob?.cancel()
        searchJob = null
        _searching.value = false
    }

    fun chooseDevice(device: CastDevice) {
        // A TV is at an address of a home network: nothing here is sent to any other (see LanTls).
        if (!LocalNetwork.isTvAddress(device.host)) {
            say("${device.host} is not an address on a home network: a TV is only looked for there.", true)
            return
        }
        val before = store.value
        val changed = before.device != device.host
        if (changed) {
            session?.let(::drop)
            kodi?.let { leaveKodi(it, halt = false) }  // as for a cast: the TV it was on is left as it is
            hold = waiting.isNotEmpty()
            if (_pairing.value != PairingState.Idle) endPairing()  // that was with the TV at the other address
        }
        store.update {
            // Kodi's user name and password stay with the TV they were entered for. Where none were entered, or
            // they were entered before any TV was chosen, there is nothing to hold back: they are for this one.
            val free = it.device.isEmpty() && it.kodiFor.isEmpty() || it.kodiPassword.isEmpty() && it.kodiUser in NO_SECRET
            it.copy(
                device = device.host, devicePort = device.port, deviceName = device.name, mac = if (changed) "" else it.mac,
                kodiFor = if (free) device.host else it.kodiFor,
            )
        }
        val found = if (device.name == device.host) "The TV at ${device.host} is chosen." else "Found ${device.name} at ${device.host}."
        val kept = store.value.takeIf { changed && !it.kodiKnown }
        say(
            if (kept == null) found
            else "$found Kodi's user name and password were entered for the TV at ${kept.kodiFor.ifEmpty { "another address" }} " +
                "and are not sent to this one: enter them again in Settings if Kodi on this TV asks for them."
        )
        publish()
    }

    /** A TV by its address, typed in. False when that is no address of a home network. */
    fun chooseAddress(text: String): Boolean {
        val host = text.trim()
        if (!LocalNetwork.isIpv4(host)) {
            say("That is not an address: it should look like 192.168.1.50", true)
            return false
        }
        if (!LocalNetwork.isTvAddress(host)) {
            say("$host is not an address on a home network (those start with 192.168., 10. or 172.16. to 172.31.): a TV is only looked for there.", true)
            return false
        }
        chooseDevice(CastDevice(host, host))
        scope.launch {
            val name = Discovery.nameOf(host) ?: return@launch
            if (store.value.device == host) {
                store.update { it.copy(deviceName = name) }
                say("Found $name at $host.")
            }
        }
        return true
    }

    // ------------------------------------------------------------------ settings

    fun setSubtitlesByDefault(on: Boolean) = store.update { it.copy(subtitles = on) }

    fun setSubtitleLanguage(code: String) = store.update { it.copy(subtitleLanguage = code) }

    /** Whether AAC surround sound is turned into stereo for the TV in use (one that refuses it). */
    fun setStereoAac(on: Boolean) {
        val tv = store.value.device.takeIf { it.isNotEmpty() } ?: return
        if (!on) stereoNow -= tv
        store.update { it.copy(tvStereoAac = if (on) (it.tvStereoAac - tv) + tv else it.tvStereoAac - tv) }
    }

    /** This device's address as the TV reaches it; "" to have it found. False when it is neither. */
    fun setOwnAddress(text: String): Boolean {
        val address = text.trim()
        if (address.isNotEmpty() && !LocalNetwork.isHomeAddress(address)) return false
        store.update { it.copy(ownAddress = address) }
        return true
    }

    fun markAskedLocalNetwork() = store.update { it.copy(askedLocalNetwork = true) }

    fun markAskedNotifications() = store.update { it.copy(askedNotifications = true) }

    fun setWithoutVpn(allow: Boolean) = store.update { it.copy(withoutVpn = if (allow) "allow" else "ask") }

    /**
     * How long downloads are kept. Nothing is deleted at the press: what is past the new time shows as
     * "expires today" under Downloads, and goes when the app is next started or a download ends.
     */
    fun setKeepDays(days: Int) {
        val keep = days.coerceIn(0, 365)
        store.update { it.copy(keepDays = keep) }
        val due = if (keep == 0) 0 else downloads.items.value.count { it.daysLeft(System.currentTimeMillis(), keep) == 0 }
        if (due > 0) {
            say(
                (if (due == 1) "1 download was" else "$due downloads were") + " last used longer ago than that. " +
                    (if (due == 1) "It is" else "They are") + " deleted when Torrent Cast is next started, or when a download ends."
            )
        }
        downloads.refresh()
    }

    /** A press on something that gives a protection up came through another app's window, and was not taken. */
    fun coveredByAnotherApp() = say(
        "Another app is showing something over this screen (a screen filter, or a floating bubble), so that press was not taken. " +
            "Close it, then press again.",
        true,
    )

    fun setStreamTorrents(on: Boolean) = store.update { it.copy(streamTorrents = on) }

    /**
     * Kodi's port, user name and password, as they are set in Kodi: for the TV that is chosen now, and sent
     * to no other. False when the port is not one.
     */
    fun setKodi(port: String, user: String, password: String): Boolean {
        val number = port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return false
        store.update {
            it.copy(kodiPort = number, kodiUser = user.trim().take(Settings.MAX_SECRET), kodiPassword = password.take(Settings.MAX_SECRET), kodiFor = it.device)
        }
        return true
    }

    fun setVpnAuto(on: Boolean) = store.update { it.copy(vpnAuto = on) }

    /** A WireGuard file that was picked for the built-in VPN. */
    fun addVpnFile(uri: Uri) {
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.readNBytesCompat(70_000) } }.getOrNull()
            }
            val problem = if (bytes == null) "That file can no longer be opened." else tunnel.add(bytes)
            if (problem != null) say(problem, true)
            else say("The WireGuard file is kept. Press Connect once: Android then asks whether Torrent Cast may connect a VPN.", false)
        }
    }

    /** Connects the built-in VPN (Android has allowed it), for the Connect button. */
    fun connectVpn() {
        scope.launch {
            val problem = tunnel.connect()
            if (problem != null) say(problem, true)
            else say("The VPN is connected. It carries Torrent Cast only; the TV and the other apps on this device are not in it.", false)
        }
    }

    /** Android's "Connection request" question was answered with no. */
    fun vpnNotAllowed() = say("Android was not allowed to connect Torrent Cast's VPN, so it stays off.", true)

    fun disconnectVpn() {
        if (downloads.active) {
            say("A torrent is downloading through it. Cancel the download first, or leave the VPN on.", true)
            return
        }
        scope.launch { tunnel.disconnect() }
    }

    fun removeVpnFile() {
        if (downloads.active) {
            say("A torrent is downloading. Cancel the download first.", true)
            return
        }
        scope.launch {
            tunnel.remove()
            say("The WireGuard file is removed from this device.", false)
        }
    }

    // The app that holds a file answers for it, in its own time. On threads of their own: one that never
    // answers must not hold up what else this app does off the main thread (the download and its VPN guard).
    // A file another app hands over ("Open with", "Share") is asked about apart from one that is chosen here:
    // apps that never answer for what they handed over do not stand in the way of a file the user picks.
    private val asking = Dispatchers.IO.limitedParallelism(2)
    private val askingHanded = Dispatchers.IO.limitedParallelism(2)

    // Each app is asked about one file at a time, so that one app alone cannot take up all the threads there
    // are for asking: a second file of the same app waits for the first to be answered for.
    private val turns = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    /** The app that answers for a file: its package, where Android tells; "" where it does not. */
    private fun holderOf(uri: Uri): String {
        @Suppress("DEPRECATION")
        return runCatching { context.packageManager.resolveContentProvider(uri.authority.orEmpty(), 0)?.packageName }.getOrNull().orEmpty()
    }

    /**
     * A file that was chosen for the box. What it is called is asked in this app's own time, not the
     * screen's: a pane that was left, or built anew, before the app that holds the file had answered does not
     * lose it. [taken]: given the file, once it is known.
     */
    fun picked(uri: Uri, taken: (PickedFile) -> Unit) {
        scope.launch { describe(uri)?.let(taken) }
    }

    /** This device has no app to choose a file with (a TV box, or a device set up without one). */
    fun noFilePicker() = say("This device has no app to choose a file with.", true)

    /**
     * What Android calls a file that was picked, opened with Torrent Cast or shared with it; null when the
     * app that holds it does not answer (that has been said). [hold]: see [PickedFile.held].
     */
    suspend fun describe(uri: Uri, hold: Boolean = false): PickedFile? {
        val turn = turns.getOrPut(holderOf(uri)) { Mutex() }
        val waited = java.util.concurrent.atomic.AtomicBoolean(true)
        val got = java.util.concurrent.atomic.AtomicReference<PickedFile?>()
        val asked = scope.async(if (hold) askingHanded else asking) {
            turn.withLock {
                PickedFile.describe(context, uri, hold).also {
                    got.set(it)
                    // Nobody waits for it any more: what was opened for it is closed again.
                    if (!waited.get()) runCatching { it.held?.close() }
                }
            }
        }
        var taken = false
        try {
            val file = withTimeoutOrNull(ASK_FILE_MS) { asked.await() }
            if (file == null) say("The app that holds that file did not answer.", true) else taken = true
            return file
        } finally {
            if (!taken) {
                waited.set(false)
                asked.cancel()  // one that still waits for its app's turn is not kept waiting for it
                runCatching { got.get()?.held?.close() }  // it answered at the very moment it was given up on
            }
        }
    }

    /** The address this device would give the TV now, for the Settings screen; null when it cannot tell. */
    suspend fun addressForTv(): String? = store.value.device.takeIf { it.isNotEmpty() }?.let { tv ->
        withContext(Dispatchers.IO) {
            val local = LocalNetwork.addressFor(tv)
            if (local != null && LocalNetwork.onSameNetwork(tv)) local else systemAddressFor(tv) ?: local
        }
    }

    companion object {
        /** What the app says first: the button named as the chosen player has it. */
        fun hint(player: Player): String =
            "Paste a video link, or choose a file, then press ${if (player == Player.KODI) "Play in Kodi" else "Cast to TV"}."
        const val SKIP_SECONDS = 30
        const val OWN_TRACKS = 1000
        private const val MAX_LABEL = 200
        private const val MAX_FOUND = 64               // rows under Find…
        private const val NO_OWN_ADDRESS =
            "this device's own address on the home network could not be found. Is Wi-Fi on? (Settings has a box for it.)"
        private const val CAST_NONE = "Cast: no TV chosen yet"
        private const val CAST_OFFLINE = "Cast: the TV is not answering (off, in standby, or not at this address)"
        private const val CAST_CARRIED =
            "Cast: a VPN app on this device carries off what is sent to the TV. Allow local network access in the VPN app."
        private const val REMOTE_NONE = "Remote: no TV chosen yet"
        private const val CLIENT_NAME = "Torrent Cast"
        private const val RETRY_MS = 10_000L
        private const val UNPAIRED_RETRY_MS = 30_000L
        private const val STEADY_MS = 30_000L          // a connection that lasted this long was one
        private const val STALE_KEY_MS = 4_000L        // a button's press is not sent later than this
        private const val SAVE_MS = 30_000L            // how often where a download is on the TV is kept
        private const val POLL_MS = 10_000L
        private const val FRESH_MS = 25_000L
        private const val CONNECT_WAIT_MS = 12_000L
        private const val START_WAIT_MS = 60_000L
        private const val CONVERT_SPARE = 300L shl 20  // left free on the device after a conversion
        private const val LIVE_LEAD_SECONDS = 20.0     // of a video converted as it arrives, before the TV is given it
        private const val LIVE_LEAD_BYTES = 16L shl 20
        private val NO_SECRET = setOf("", "kodi")       // Kodi's user name as Kodi sets it: nothing to hold back
        private const val KODI_HELD = "Kodi on this TV asks for a user name and password. The ones kept here were entered " +
            "for another TV and were not sent: save them for this TV in Settings."
        private const val EARLY_MS = 25_000L           // a TV that gives up within this refused the video
        private const val GIVE_UP_MS = 90_000L
        private const val REMOTE_WAIT_MS = 4_000L      // for the remote's connection, when a link is to go to a TV app
        private const val HEAD_WAIT_MS = 30_000L           // for the beginning of a torrent's file, to be looked at
        private const val UNSAID_MS = 90_000L              // how long an app on the TV may leave unsaid what it plays
        private const val ASK_FILE_MS = 10_000L            // for another app to say what a file of its own is
        private const val KODI_START_WAIT_MS = 60_000L     // for Kodi to start playing what it was given
        private const val KODI_TORRENT_WAIT_MS = 180_000L  // and a torrent that is still coming in
        private const val KODI_HOLD_MS = 2_500L            // how long a press here stands against an older word from Kodi
        private const val KODI_NEAR = 12.0                 // seconds: within this of where it was sent, Kodi's word is taken
        private const val KODI_STOP_TRIES = 20             // looks for a video that Kodi was still opening when it was stopped
        private const val KODI_STOP_EVERY_MS = 1_000L
        private const val MAX_SUBTITLE_BYTES = 5 * 1024 * 1024
        private const val MAX_OWN_FILES = 12  // subtitle files of a torrent that go to the TV with its video
    }
}

/** Up to [limit] bytes of a stream (InputStream.readNBytes is not on every Android this runs on). */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (out.size() < limit) {
        val got = read(buffer, 0, min(buffer.size, limit - out.size()))
        if (got < 0) break
        out.write(buffer, 0, got)
    }
    return out.toByteArray()
}
