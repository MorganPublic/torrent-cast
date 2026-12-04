package app.torrentcast

import android.content.Context
import android.os.SystemClock
import app.torrentcast.cast.Links
import app.torrentcast.data.SettingsStore
import app.torrentcast.media.PickedFile
import app.torrentcast.media.ServedMedia
import app.torrentcast.net.BuiltInVpn
import app.torrentcast.net.Vpn
import app.torrentcast.torrent.FileMedia
import app.torrentcast.torrent.Library
import app.torrentcast.torrent.LibraryItem
import app.torrentcast.torrent.TorrentEngine
import app.torrentcast.torrent.TorrentException
import app.torrentcast.torrent.TorrentFile
import app.torrentcast.torrent.TorrentSource
import java.io.File
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.cancellation.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The download that is running, for the screen and the notification. */
/** [handed]: enough of it is here, and it was given to the TV (or the queue) once: it can be played from what is here. */
data class DownloadState(
    val name: String,
    val text: String,
    val fraction: Float? = null,
    val paused: Boolean = false,
    val handed: Boolean = false,
)

/** A question the download waits on. */
sealed interface DownloadAsk {
    /**
     * No VPN is connected: download all the same? [canConnect]: the built-in VPN has a file and can be connected.
     * [partial]: a VPN is up, but not one that all of this app's internet traffic goes through.
     * [other]: a VPN is up on this device that is not the app's own. Connecting the app's own would end it.
     */
    data class NoVpn(
        val request: DownloadRequest,
        val canConnect: Boolean = false,
        val partial: Boolean = false,
        val other: Boolean = false,
    ) : DownloadAsk

    /** The torrent holds several videos: which one? */
    data class Pick(val name: String, val files: List<TorrentFile>) : DownloadAsk
}

class DownloadRequest(
    val source: TorrentSource,
    val label: String,
    val queue: Boolean,             // when it can be played: after what is on, instead of over it
    val pick: Int? = null,          // the file of the torrent that is wanted, when that is known
    val withoutVpn: Boolean = false,
    val connectVpn: Boolean = false,  // connect the built-in VPN first, and end it with the download
    /** Called when the download has begun (its torrent was read and put to work): whoever gave it can let go of it. */
    val begun: () -> Unit = {},
)

/** A video that can go to the TV now: a finished download, or one far enough along to be played as it comes in. */
class Ready(
    val id: String,
    val name: String,
    val media: ServedMedia,
    val subtitles: List<File>,
    val queue: Boolean,
    val startAt: Double = 0.0,
    /** It was handed over for a full player on the TV (Kodi), with only its first part here. */
    val direct: Boolean = false,
    /** For one that was handed over while it downloads: when its start got how far. */
    val stages: Stages? = null,
)

/**
 * When a download's start reached each stage, in milliseconds since the device was switched on: for the
 * start-up times in Settings, which set the two players side by side.
 */
class Stages(val begun: Long, val listed: Long, val handed: Long)

/**
 * Torrent downloads and what they leave on the device. One download at a time. A torrent's traffic goes
 * through the VPN that is connected, and waits when that VPN drops; without any VPN it starts only when the
 * user has said so.
 */
class Downloads(
    context: Context,
    private val scope: CoroutineScope,
    private val store: SettingsStore,
    private val vpn: Vpn,
    private val tunnel: BuiltInVpn,
    private val say: (String, Boolean) -> Unit,
    private val changed: () -> Unit,
    private val inUse: () -> Set<String>,
    private val ready: (Ready) -> Unit,
    /**
     * A download that had been handed over ended before it was all here (it was cancelled, or failed): what
     * was handed over of it ([LibraryItem.id]) can be read no further than it has been read.
     */
    private val stopped: (String) -> Unit = {},
    /** Whether the TV plays this video as it is. One that is converted for it starts later while it arrives. */
    private val plays: suspend (ServedMedia) -> Boolean = { true },
    /** A download was deleted ([LibraryItem.id]): what else was made from it on this device can go. */
    private val deleted: (String) -> Unit = {},
    /**
     * Whether a torrent's video goes to a full player on the TV (Kodi). Such a player takes any
     * video as it is and asks for the parts it wants: it is given the video when its first part is here.
     */
    private val direct: () -> Boolean = { false },
) {
    private val context = context.applicationContext
    // In the app's own storage, not the shared one: Android serves the shared storage through a layer of its
    // own, which the torrent engine's way of writing files does not go well with (it brought that layer down).
    val root: File = File(this.context.filesDir, "downloads")
    private val library = Library(root)

    private val _state = MutableStateFlow<DownloadState?>(null)
    private val _ask = MutableStateFlow<DownloadAsk?>(null)
    private val _items = MutableStateFlow<List<LibraryItem>>(emptyList())
    val state: StateFlow<DownloadState?> = _state
    val ask: StateFlow<DownloadAsk?> = _ask
    val items: StateFlow<List<LibraryItem>> = _items

    /** The video that is being downloaded, as [LibraryItem.id]; null while none is, or before it is known which. */
    val running = MutableStateFlow<String?>(null)

    private var job: Job? = null
    private var picked: CompletableDeferred<TorrentFile?>? = null
    private var recorded = false  // the download that runs is listed under Downloads: there is something to continue
    private var replay = false    // the video that is being downloaded is wanted on the TV once more
    @Volatile private var activeHash: String? = null
    // Held while downloads are removed and while one is started: an old one is never removed under a new start.
    private val folders = Mutex()

    val active: Boolean get() = job != null

    init {
        refresh(purge = true)
    }

    private fun now(): Long = System.currentTimeMillis()

    /**
     * Reads the downloads folder again (and first removes what has not been used for the days that are set).
     * [spare]: a torrent that is left alone this once, whatever its age: the one a download that has just
     * ended was about (a video of it may be on its way to the TV, and is not in the queue yet).
     */
    fun refresh(purge: Boolean = false, spare: String? = null) {
        scope.launch {
            val busy = inUse()  // read here, on the main thread, where the queue lives
            _items.value = withContext(Dispatchers.IO) {
                folders.withLock {
                    if (purge) library.purge(now(), store.value.keepDays, busy + listOfNotNull(activeHash, spare))
                    library.list()
                }
            }
        }
    }

    // ------------------------------------------------------------------ starting one

    /**
     * A magnet link, a bare torrent number, or a link to a .torrent file. [begun]: called when its download
     * begins (which may be after a question, or never: whoever gave it keeps it until then).
     */
    fun open(text: String, queue: Boolean, begun: () -> Unit = {}) {
        val trimmed = text.trim()
        when {
            trimmed.startsWith("magnet:", ignoreCase = true) ->
                start(DownloadRequest(TorrentSource.Magnet(trimmed), Links.torrentLabel(trimmed), queue, begun = begun))
            Regex("^[0-9A-Fa-f]{40}$").matches(trimmed) ->
                start(DownloadRequest(TorrentSource.Magnet("magnet:?xt=urn:btih:$trimmed"), "Torrent", queue, begun = begun))
            !trimmed.startsWith("https://", ignoreCase = true) -> say("A link to a .torrent file must start with https://", true)
            // Said now, not once the download has been started for it.
            runCatching { URL(trimmed) }.isFailure -> say("That link is not one a .torrent file can be fetched from.", true)
            // Fetched only once the download has started: after the question about the VPN, and through the VPN.
            // Its name is what the link says: cleaned as every name from elsewhere is.
            else -> start(
                DownloadRequest(
                    TorrentSource.Link(trimmed),
                    shownName(Links.lastSegment(trimmed).removeSuffix(".torrent"), MAX_LINK_NAME).ifEmpty { "Torrent" }, queue, begun = begun,
                )
            )
        }
    }

    /**
     * Fetches a .torrent file from its site: through the VPN when the download is tied to one. Where the site
     * sends on to another address, that one is looked at in the same way before it is asked.
     */
    private suspend fun fetch(link: String, guarded: Boolean): ByteArray {
        var url = URL(link)
        repeat(MAX_HOPS) {
            val through = vpn.network
            if (guarded && through == null) throw TorrentException("the VPN disconnected before the torrent file was fetched")
            if (!url.protocol.equals("https", ignoreCase = true)) throw TorrentException("its site sent on to a link that is not https")
            // A VPN app that carries one kind of address only would let a site that has the other kind be
            // reached around it, from this device's own address. Which of a site's addresses is taken is not
            // this app's to say (and a site can name different ones each time it is asked): none is tried.
            if (through != null) {
                withContext(Dispatchers.IO) { vpn.leftBeside() }?.let { kind ->
                    throw TorrentException(
                        "its site could be reached around the VPN, which leaves $kind outside (use the torrent's magnet link instead)"
                    )
                }
            }
            val asked = url
            val connection = (if (through != null) through.openConnection(asked) else asked.openConnection()) as HttpsURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = false
            val answer: Any = coroutineScope {
                // Read on a thread of its own, so that a cancel, or the time running out, can end it: closing the
                // connection is the one thing that stops a read that waits on a slow site.
                val reading = async(Dispatchers.IO) {
                    when (val code = connection.responseCode) {
                        in 200..299 -> connection.inputStream.use { capped(it) { isActive } }
                        301, 302, 303, 307, 308 -> URL(asked, connection.getHeaderField("Location") ?: throw TorrentException("its site answered $code"))
                        else -> throw TorrentException("its site answered $code")
                    }
                }
                try {
                    withTimeoutOrNull(FETCH_MS) { reading.await() } ?: throw TorrentException("its site took too long to send it")
                } finally {
                    connection.disconnect()
                }
            }
            if (answer is ByteArray) return answer
            url = answer as URL
        }
        throw TorrentException("its site sent on from one address to the next too many times")
    }

    /** A .torrent file on this device. [begun]: see the other [open]. */
    fun open(file: PickedFile, queue: Boolean, begun: () -> Unit = {}) {
        if (busy()) return
        load(file.name, queue, begun) {
            (context.contentResolver.openInputStream(file.uri) ?: throw TorrentException("${file.name} can no longer be opened")).use { capped(it) }
        }
    }

    /** Says so when a download is running: there is one at a time. */
    private fun busy(): Boolean {
        if (active) say("One download at a time: \"${_state.value?.name}\" is still coming in. Cancel it under Downloads first.", true)
        return active
    }

    /** All of a .torrent file, up to the size one can have. [wanted]: false once nobody waits for it any more. */
    private fun capped(input: InputStream, wanted: () -> Boolean = { true }): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            if (!wanted()) throw TorrentException("it was no longer waited for")
            val got = input.read(buffer)
            if (got < 0) break
            out.write(buffer, 0, got)
            if (out.size() > MAX_TORRENT_FILE) throw TorrentException("it is larger than a .torrent file can be")
        }
        return out.toByteArray()
    }

    private fun load(name: String, queue: Boolean, begun: () -> Unit, read: () -> ByteArray) {
        scope.launch {
            val bytes = try {
                withContext(Dispatchers.IO) { read() }
            } catch (error: Exception) {
                say("Could not read $name: ${error.message ?: error.javaClass.simpleName}", true)
                return@launch
            }
            start(DownloadRequest(TorrentSource.File(bytes, name), name.removeSuffix(".torrent"), queue, begun = begun))
        }
    }

    /** False when it was not taken: another download is running. True also when it waits on the question about the VPN. */
    fun start(request: DownloadRequest): Boolean {
        if (busy()) return false
        var connect = request.connectVpn
        val up = vpn.address.value != null
        if (!up && !request.withoutVpn && !connect) {
            // The built-in VPN goes first: by itself when that is set and Android has allowed it before.
            val own = tunnel.hasFile && store.value.vpnAuto
            // Android allows one VPN at a time, and even asking it for the app's own ends another app's. With
            // one up on this device (also one that leaves this app out) that is for the user to decide.
            val other = !tunnel.isOn && vpn.anyOnDevice()
            when {
                own && !other && tunnel.consent() == null -> connect = true
                own || store.value.withoutVpn != "allow" -> {
                    _ask.value = DownloadAsk.NoVpn(request, canConnect = tunnel.hasFile, partial = vpn.present, other = other)
                    return true
                }
            }
        }
        _state.value = DownloadState(request.label, if (connect) CONNECTING else FINDING)
        // Known as running before it does anything: one that ends at its very first step (a link that cannot
        // be fetched) has then let go of everything, and is not kept here as a download that still runs.
        val launched = scope.launch(start = CoroutineStart.LAZY) { run(request, connect, expected = up || connect) }
        job = launched
        launched.start()
        changed()
        return true
    }

    /** The answer to "Download without a VPN?". [connect]: no, with the built-in VPN (Android has allowed it by now). */
    fun answerVpn(go: Boolean, always: Boolean = false, connect: Boolean = false) {
        val asked = _ask.value as? DownloadAsk.NoVpn ?: return
        _ask.value = null
        if (!go) return
        if (always) store.update { it.copy(withoutVpn = "allow") }
        val request = asked.request
        start(
            DownloadRequest(
                request.source, request.label, request.queue, request.pick, withoutVpn = !connect, connectVpn = connect, begun = request.begun,
            )
        )
    }

    /** The answer to "Which video?"; null: none, the download is dropped. */
    fun pick(file: TorrentFile?) {
        if (_ask.value is DownloadAsk.Pick) _ask.value = null
        picked?.complete(file)
    }

    fun cancel() {
        val running = job?.takeIf { it.isActive } ?: return
        running.cancel()
        // Shown until the torrent has let go of its files: only then can another start.
        _state.value?.let { _state.value = it.copy(text = "Stopping…", paused = false, handed = false) }
        say(
            if (recorded) "The download was cancelled. What has arrived is kept: Continue downloading picks it up."
            else "The download was cancelled.",
            false,
        )
    }

    /**
     * The video that is being downloaded goes to the TV once more, from what is here of it: it was stopped
     * there, or did not get to play (Kodi was not open, say). Only for one that was handed over before.
     */
    fun playNow() {
        if (_state.value?.handed == true) replay = true
    }

    // ------------------------------------------------------------------ the download itself

    /** [expected]: it was started with a VPN up, or with one to be connected: it does not begin without one. */
    private suspend fun run(request: DownloadRequest, connect: Boolean, expected: Boolean) {
        var engine: TorrentEngine? = null
        var done = false
        var given: String? = null  // the video, once it was handed over while it downloads
        var keep: (() -> Unit)? = null  // writes down how far it got, for one that is stopped part-way
        var ours = false  // the built-in VPN was connected for this download: it ends with it
        var watch: Job? = null  // acts on a VPN that goes away, between the looks of the rounds below
        val begun = SystemClock.elapsedRealtime()
        try {
            // The app's own VPN is connected for it, unless that is up already. An address that shows without
            // it is another VPN app's, and that app has lost the VPN to this one by now (Android allows one at
            // a time): what the torrent is tied to is the address that shows once the app's own is up.
            if (connect && !(tunnel.isOn && vpn.address.value != null)) {
                ours = !tunnel.isOn  // one the user has just connected by hand is left on afterwards
                val stale = vpn.address.value != null
                val before = vpn.generation
                tunnel.connect()?.let { throw TorrentException(it) }
                withTimeoutOrNull(15_000) {
                    while (vpn.address.value == null || (stale && vpn.generation == before)) delay(100)
                } ?: throw TorrentException("the VPN connected, but Android does not show it")
            }
            var bound = vpn.address.value
            // What was settled when it was started holds: a VPN that went away since is not a "yes" to going without.
            if (expected && bound == null) throw TorrentException("the VPN disconnected before the download began")
            var seen = vpn.generation
            var guarded = bound != null
            if (guarded && vpn.nameless) {
                say("This VPN names no name server, so Android looks up the names of sites and trackers outside it. The download itself goes through the VPN.", false)
            }
            var paused = false
            val asked = request.source
            val source = if (asked is TorrentSource.Link) {
                _state.value = DownloadState(request.label, "Fetching the torrent file…")
                TorrentSource.File(fetch(asked.url, guarded), shownName(Links.lastSegment(asked.url), MAX_LINK_NAME))
            } else asked
            // Kept from inside the other thread: a cancel during this would otherwise lose it, still running.
            val made = withContext(Dispatchers.IO) {
                folders.withLock {
                    TorrentEngine(root, source, bound).also {
                        engine = it
                        activeHash = it.hash
                    }
                }
            }
            // The torrent has been read and put to work: whoever gave it need not keep it any longer.
            request.begun()

            // A VPN that goes away is acted on at once, whatever the rounds below are busy with at that moment
            // (they look once a second at best, and not while a video is being looked into): the torrent's
            // sockets are taken off the VPN's address. guard() finds that at its next look, says so, and puts
            // them back once the VPN is back.
            val tied = AtomicBoolean(guarded)
            val cut = AtomicBoolean(false)  // it was taken off here, and has not been put on a VPN again
            val gate = Mutex()
            watch = scope.launch(Dispatchers.IO) {
                vpn.address.collect { address ->
                    if (address == null && tied.get()) gate.withLock {
                        if (vpn.address.value == null) {
                            cut.set(true)
                            runCatching { made.pause() }
                        }
                    }
                }
            }

            var again = 0  // seconds waited since the app's own VPN was last tried again
            /** Keeps the torrent on the VPN: follows it to a new address, and waits while it is down. True while waiting. */
            suspend fun guard(): Boolean {
                val current = vpn.address.value
                val generation = vpn.generation
                // Also when the VPN is back as it was before the rounds below had a look: its sockets are not.
                if (current != bound || (generation != seen && current != null) || (cut.get() && current != null)) {
                    bound = current
                    seen = generation
                    withContext(Dispatchers.IO) {
                        gate.withLock {
                            if (current == null) {
                                if (guarded) {
                                    made.pause()
                                    paused = true
                                }
                            } else if (vpn.address.value == current) {
                                made.rebind(current)
                                if (paused) made.resume()
                                paused = false
                                guarded = true
                                tied.set(true)
                                cut.set(false)
                            }
                            // Else it changed again on the way here: the next round looks at what it is then.
                        }
                    }
                }
                // The app's own VPN was taken away. One that was ended in Android's settings is brought back,
                // now and then, where Android still allows that. Not at once, and no more once another VPN has
                // shown on this device: even asking Android for the app's own takes the VPN from the app that
                // has it, and a VPN app can need some seconds before its connection shows. The torrent then
                // follows that VPN, or waits.
                if (paused && ours && current == null && !tunnel.isOn) {
                    if (withContext(Dispatchers.IO) { vpn.anyOnDevice() }) ours = false
                    else if (++again % BRING_BACK_S == 0 && tunnel.consent() == null) tunnel.connect()
                } else {
                    again = 0
                }
                return paused
            }

            var files: List<TorrentFile>? = null
            var looks = 0
            while (true) {
                files = withContext(Dispatchers.IO) { made.files() }
                if (files != null) break
                // What a magnet link's torrent holds is acted on the moment it is here, so it is looked for
                // several times a second. Everything else in this wait stays at once a second.
                if (looks % LOOKS_A_SECOND == 0) {
                    val seconds = looks / LOOKS_A_SECOND
                    if (guard()) {
                        _state.value = DownloadState(request.label, VPN_PAUSED, paused = true)
                    } else {
                        val status = withContext(Dispatchers.IO) { made.status() }
                        status.error?.let { throw TorrentException(it) }
                        val nobody = if (seconds >= 90 && status.peers == 0) " Nobody found sharing it yet." else ""
                        _state.value = DownloadState(request.label, "$FINDING ${people(status.peers)}$nobody")
                        if (seconds > 0 && seconds % 30 == 0) withContext(Dispatchers.IO) { made.askAgain() }
                    }
                }
                delay(1000L / LOOKS_A_SECOND)
                looks++
            }
            val listed = SystemClock.elapsedRealtime()

            val videos = TorrentEngine.videos(files)
            if (videos.isEmpty()) throw TorrentException("the torrent holds no video file")
            val known = withContext(Dispatchers.IO) { library.list() }.filter { it.hash == made.hash }
            val choice = request.pick?.let { wanted -> videos.firstOrNull { it.index == wanted } }
                ?: videos.singleOrNull()
                ?: videos[0].takeIf { it.size >= 5 * videos[1].size }
                ?: run {
                    val answer = CompletableDeferred<TorrentFile?>()
                    picked = answer
                    _state.value = DownloadState(request.label, "Waiting for you to choose a video…")
                    _ask.value = DownloadAsk.Pick(request.label, videos)
                    // The VPN is watched while the question is open, too.
                    while (!answer.isCompleted) {
                        if (guard()) _state.value = DownloadState(request.label, VPN_PAUSED, paused = true)
                        withTimeoutOrNull(1000) { answer.await() }
                    }
                    answer.await()
                }
                ?: throw CancellationException("no video was chosen")

            val id = "${made.hash}-${choice.index}"
            val before = known.firstOrNull { it.index == choice.index }
            if (before != null && before.ready) {
                // It is on the device already: nothing to download.
                done = true
                withContext(Dispatchers.IO) { made.close() }
                ready(Ready(id, choice.name, FileMedia(before.file), withContext(Dispatchers.IO) { library.subtitlesBeside(before) }, request.queue))
                return
            }
            val missing = choice.size - ((before?.progress ?: 0.0) * choice.size).toLong()
            val free = root.usableSpace
            if (free < missing + SPARE) {
                throw TorrentException(
                    "there is not enough room on this device: ${bytes(missing)} more is needed and ${bytes(free)} is free " +
                        "(${bytes(SPARE)} is always left over)"
                )
            }
            val inOrder = store.value.streamTorrents
            // Settled here for the whole download: a switch thrown half-way does not change what "enough" means.
            // One for the queue may still come to the TV's own player, which needs more of it than its first part.
            var toPlayer = inOrder && !request.queue && direct()
            val magnet = (request.source as? TorrentSource.Magnet)?.link.orEmpty()
            // "Continue downloading" of one that was being watched goes on where it was stopped.
            val startAt = before?.position?.takeIf { request.pick != null && it >= 30 } ?: 0.0
            val noted = withContext(Dispatchers.IO) {
                made.select(choice, inOrder, store.value.subtitleLanguage)
                library.record(made.hash, choice, magnet, before?.progress ?: 0.0, false, now())
            }
            // Without its record a download is listed nowhere: it could be neither played again nor deleted.
            if (!noted) throw TorrentException("it could not be written down on this device (is its storage full?)")
            recorded = true
            running.value = id
            refresh()
            // One and the same from the look into it to the hand-over, however many rounds lie between them:
            // what was seen in it is known again by it, and it is not looked into a second time.
            val media = made.media()

            var handed = false
            replay = false
            var enoughAt = 0L    // when enough of it was first here for the TV
            var looked = false   // whether the TV plays it as it is has been found out
            var convert = false  // it does not: its sound is converted as it arrives, and it starts a little later
            var early = false    // that much of it was here already (a download taken up again)
            var later = false    // it starts when all of it is here
            var resumed: Double? = null  // where it goes on, once it is handed over a second time (see below)
            var tick = 0
            while (true) {
                val waiting = guard()
                val status = withContext(Dispatchers.IO) { made.status() }
                status.error?.let { throw TorrentException(it) }
                if (status.finished) break
                val fraction = if (status.size > 0) status.done.toFloat() / status.size else 0f
                if (!status.checking) keep = { library.record(made.hash, choice, magnet, fraction.toDouble(), false, now()) }
                _state.value = DownloadState(
                    choice.name,
                    when {
                        waiting -> VPN_PAUSED
                        status.checking -> "Checking what is already downloaded…"
                        later -> progress(status) + " · " + LATER
                        convert && !handed -> progress(status) + " · " + SOON
                        else -> progress(status)
                    },
                    fraction,
                    waiting,
                    handed,
                )
                if (handed && replay) {
                    replay = false
                    // As it was handed over, and from where it was stopped: but what is converted as it arrives
                    // goes to the TV as one stream, from its start.
                    val from = if (convert) 0.0 else withContext(Dispatchers.IO) { library.find(id)?.position }?.takeIf { it >= 30 } ?: 0.0
                    if (toPlayer && !direct()) {
                        // It was handed over for Kodi with only its first part here, and the TV's own player
                        // has been chosen since. That one needs more of it, and may need its sound converted:
                        // it is handed over anew, as one for that player is, when enough of it is here.
                        toPlayer = false
                        handed = false
                        looked = false
                        enoughAt = 0L
                        resumed = from
                        say("\"${choice.name}\" goes to the TV's own player now: it starts there once enough of it is here.", false)
                    } else {
                        ready(Ready(id, choice.name, made.media(), withContext(Dispatchers.IO) { made.subtitleFiles() }, false, from, direct = toPlayer))
                    }
                }
                if (!handed && !later && inOrder && withContext(Dispatchers.IO) { if (toPlayer) made.started() else made.streamable() }) {
                    val from = resumed ?: if (request.queue) 0.0 else startAt
                    if (!looked) {
                        looked = true
                        // A full player takes it as it is: it is not looked into, and nothing is converted.
                        convert = !toPlayer && !plays(media)
                        // What is converted as it arrives goes to the TV as one stream from its start: one that
                        // is to go on where it was stopped waits for all of it.
                        later = convert && from > 0
                        early = convert && withContext(Dispatchers.IO) { made.streamable(LIVE_SHARE) }
                    }
                    // Converted as it arrives, it cannot be skipped through, and a TV that runs out of it has
                    // less to fall back on: more of it has to be here, and the download has to be under way.
                    val enough = !convert || early ||
                        (status.rate > 0 && status.peers > 0 && withContext(Dispatchers.IO) { made.streamable(LIVE_SHARE) })
                    if (!later && enough) {
                        // The torrent's subtitle files go to the TV with the video, once: they are small and are
                        // asked for first, and one that is still on its way is waited for, for a moment.
                        if (enoughAt == 0L) enoughAt = SystemClock.elapsedRealtime()
                        val waited = SystemClock.elapsedRealtime() - enoughAt >= SUBTITLE_WAIT_MS
                        if (waited || !withContext(Dispatchers.IO) { made.subtitlesMissing() }) {
                            handed = true
                            given = id
                            ready(
                                Ready(
                                    id, choice.name, media, withContext(Dispatchers.IO) { made.subtitleFiles() }, request.queue, from,
                                    direct = toPlayer, stages = Stages(begun, listed, SystemClock.elapsedRealtime()),
                                )
                            )
                        }
                    }
                }
                // Looked at in every round, so that a subtitle file counts from when it arrived, not from when it is wanted.
                if (!handed && !later && inOrder) withContext(Dispatchers.IO) { made.subtitlesMissing() }
                // Until then the beginning comes before all else, also past someone slow who was asked for a part of it.
                if (!handed && !later && inOrder && !waiting) withContext(Dispatchers.IO) { made.lead(if (convert) LIVE_SHARE else 0.0) }
                tick++
                if (tick % 20 == 0) {
                    // Not while what is here is being checked: the count starts at nothing then, and would be kept as that.
                    val free = withContext(Dispatchers.IO) {
                        if (!status.checking) library.record(made.hash, choice, magnet, fraction.toDouble(), false, now())
                        root.usableSpace
                    }
                    // Looked at again as it goes: other files of the torrent share its first and last piece, and
                    // other apps fill the device too.
                    if (free < LOW) throw TorrentException("this device is running out of room (${bytes(free)} is free)")
                }
                if (!waiting && status.peers == 0 && tick % 30 == 0) withContext(Dispatchers.IO) { made.askAgain() }
                // Until it is handed to the TV, whether enough is here is looked at four times a second (the
                // first part is all Kodi waits for); everything else in this round stays at once a second. Not
                // while nobody is connected, when nothing can arrive: but in the first rounds also then, while
                // the people it had are being called again.
                val soon = !handed && !later && inOrder && !waiting && (status.peers > 0 || tick <= FIRST_ROUNDS)
                var slept = 0
                while (slept < 1000) {
                    delay(250)
                    slept += 250
                    if (soon && withContext(Dispatchers.IO) {
                        // A subtitle file counts from when it arrived: seen here, it is not waited for anew
                        // at the moment the video itself can start.
                        made.subtitlesMissing()
                        if (toPlayer) made.started() else made.streamable(if (convert) LIVE_SHARE else 0.0)
                    }) break
                }
            }
            _state.value = DownloadState(choice.name, "Finishing…", 1f)
            val written = withContext(Dispatchers.IO) {
                made.finish()
                val written = library.record(made.hash, choice, magnet, 1.0, true, now(), made.keptSubtitles())
                // Set in here: a cancel that arrives at this very moment must not write the unfinished state
                // over the finished one on its way out.
                done = true
                written
            }
            if (!handed) {
                ready(Ready(id, choice.name, made.media(), withContext(Dispatchers.IO) { made.subtitleFiles() }, request.queue, if (request.queue) 0.0 else startAt))
            }
            if (written) say("Downloaded \"${choice.name}\". It is under Downloads.", false)
            else say("Downloaded \"${choice.name}\", but that could not be written down (is the device's storage full?): under Downloads it shows as unfinished.", true)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            say("The download of \"${request.label}\" stopped: ${error.message ?: error.javaClass.simpleName}", true)
        } catch (error: LinkageError) {
            // The engine's native part is missing for this device's processor, or would not load.
            say("Torrents do not work on this device: the torrent engine could not be loaded (${error.javaClass.simpleName}).", true)
        } finally {
            // All of it where a cancel cannot reach: coming back from the other thread would otherwise end
            // this at once, and leave the download looking as if it still ran.
            withContext(NonCancellable) {
                watch?.cancelAndJoin()
                val made = engine
                if (made != null && !done) withContext(Dispatchers.IO) {
                    made.close()
                    runCatching { keep?.invoke() }
                }
                if (ours) tunnel.disconnect()
                if (!done) given?.let(stopped)
                val about = activeHash
                activeHash = null
                recorded = false
                running.value = null
                picked = null
                if (_ask.value is DownloadAsk.Pick) _ask.value = null
                _state.value = null
                job = null
                refresh(purge = true, spare = about)
                changed()
            }
        }
    }

    private fun people(count: Int): String = if (count == 1) "1 peer" else "$count peers"

    /** "62% of 1.4 GB · 2.1 MB/s · 14 peers · 4 min left" */
    private fun progress(status: TorrentEngine.Status): String {
        val percent = if (status.size > 0) (100 * status.done / status.size).toInt() else 0
        val seconds = if (status.rate > 0) (status.size - status.done) / status.rate else Long.MAX_VALUE
        val left = if (seconds < 24 * 3600) " · " + duration(seconds) + " left" else ""
        return "$percent% of ${bytes(status.size)} · ${bytes(status.rate.toLong())}/s · ${people(status.peers)}$left"
    }

    // ------------------------------------------------------------------ what is on the device

    /** Plays a download ([fromStart]: not from where it was stopped), or queues it. One that is not all here is downloaded on. */
    fun play(item: LibraryItem, fromStart: Boolean, queue: Boolean) {
        if (!item.ready) {
            resume(item, queue)
            return
        }
        scope.launch {
            val subtitles = withContext(Dispatchers.IO) { library.subtitlesBeside(item) }
            ready(Ready(item.id, item.name, FileMedia(item.file), subtitles, queue, if (fromStart || queue) 0.0 else item.position))
        }
    }

    /** "Continue downloading". */
    fun resume(item: LibraryItem, queue: Boolean = false) {
        scope.launch {
            val source = if (item.source.isNotEmpty()) TorrentSource.Magnet(item.source) else withContext(Dispatchers.IO) {
                runCatching { TorrentSource.File(File(File(root, item.hash), TorrentEngine.SOURCE).readBytes(), item.name) }.getOrNull()
            }
            if (source == null) say("\"${item.name}\" can no longer be continued: its torrent is not kept. Add the link again.", true)
            else start(DownloadRequest(source, item.name, queue, item.index))
        }
    }

    fun delete(item: LibraryItem) {
        when {
            item.hash == activeHash -> say("\"${item.name}\" is being downloaded: cancel the download first.", true)
            item.id in inUse() -> say("\"${item.name}\" is on the TV or in the queue: stop it first.", true)
            else -> scope.launch {
                withContext(Dispatchers.IO) { folders.withLock { library.delete(item) } }
                deleted(item.id)
                say("Deleted \"${item.name}\".", false)
                refresh()
            }
        }
    }

    /** Where it was stopped on the TV. */
    fun played(id: String, position: Double) {
        scope.launch {
            withContext(Dispatchers.IO) { library.played(id, position, now()) }
            refresh()
        }
    }

    companion object {
        const val FINDING = "Finding the torrent…"
        const val CONNECTING = "Connecting the VPN…"
        const val LATER = "starts on the TV when it is all here (its sound is converted for the TV first)"
        const val SOON = "starts on the TV at 5% (its sound is converted for the TV as it comes in)"
        private const val LIVE_SHARE = 0.05  // of a video that is converted as it arrives, before it starts on the TV
        const val VPN_PAUSED = "The VPN disconnected. The download is paused until it is back; it does not carry on without it."
        private const val MAX_TORRENT_FILE = 8 * 1024 * 1024
        private const val MAX_LINK_NAME = 120  // of the name a link to a .torrent file gives its download
        private const val FETCH_MS = 60_000L  // for all of a .torrent file from its site
        private const val MAX_HOPS = 5        // addresses a site may send on to, one after the other
        private const val SUBTITLE_WAIT_MS = 5_000L  // for a subtitle file of the torrent, once the video could start
        private const val LOOKS_A_SECOND = 10        // for what a magnet link's torrent holds, while it is asked for
        private const val FIRST_ROUNDS = 5           // of a download: looked at often, whoever is connected
        private const val SPARE = 1L shl 30
        private const val BRING_BACK_S = 30   // seconds between two tries to bring the app's own VPN back (and before the first)
        private const val LOW = 256L shl 20   // free room under which a running download is stopped

        fun bytes(count: Long): String = when {
            count >= 1L shl 30 -> "%.1f GB".format(count / (1L shl 30).toDouble())
            count >= 1L shl 20 -> "%.1f MB".format(count / (1L shl 20).toDouble())
            else -> "${count / 1024} KB"
        }

        fun duration(seconds: Long): String = when {
            seconds >= 3600 -> "${seconds / 3600} h ${seconds / 60 % 60} min"
            seconds >= 60 -> "${seconds / 60} min"
            else -> "$seconds s"
        }
    }
}
