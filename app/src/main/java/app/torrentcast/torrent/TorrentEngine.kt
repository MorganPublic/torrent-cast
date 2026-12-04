package app.torrentcast.torrent

import app.torrentcast.cast.Links
import app.torrentcast.media.Languages
import app.torrentcast.media.ServedMedia
import app.torrentcast.media.Subtitles
import app.torrentcast.media.VideoTools
import app.torrentcast.shownFileName
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.BitSet
import kotlin.math.max
import kotlin.math.min
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.address
import org.libtorrent4j.swig.alert
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.ip_filter
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.peer_info
import org.libtorrent4j.swig.peer_info_vector
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.tcp_endpoint_vector
import org.libtorrent4j.swig.torrent_handle

/** What a torrent is started from: a magnet link, the bytes of a .torrent file, or a link to such a file (fetched first). */
sealed interface TorrentSource {
    data class Magnet(val link: String) : TorrentSource
    class File(val bytes: ByteArray, val name: String) : TorrentSource
    data class Link(val url: String) : TorrentSource
}

/** A file of a torrent. [path] is where it lies in the torrent, as the torrent says; [name] is that, fit to be shown. */
class TorrentFile(val index: Int, val path: String, val size: Long) {
    val name: String = shownFileName(path.substringAfterLast('/')).ifEmpty { "file ${index + 1}" }
}

class TorrentException(message: String) : IOException(message)

/**
 * One torrent download, from start to finish, on the libtorrent engine. It downloads one file of the torrent,
 * in an order that lets the file be played while it comes in, and it never shares after it has finished: the
 * session ends with the download.
 *
 * Everything here blocks: call it off the main thread.
 *
 * A torrent comes from anywhere, and so does what it says it holds. Nothing of it is made on this device
 * before a video is chosen but the videos themselves, as they come in, and then only the chosen one and its
 * subtitle files: see [prepare]. One that holds more files, or folders deeper inside each other, than any
 * video torrent does is turned away ([admit]).
 *
 * [route]: the address of the VPN connection every torrent socket is tied to, or null for any connection.
 * Tied to an address, nothing can be sent once that address is gone from this device; [pause] sees to the
 * time until then, and [fence] to the addresses the VPN has no route for. [dht] and [fenced]: off only in
 * tests, which have the other end on this same device.
 */
class TorrentEngine(
    private val root: File,
    source: TorrentSource,
    route: String?,
    private val dht: Boolean = true,
    private val fenced: Boolean = true,
) : Closeable {
    data class Status(
        val metadata: Boolean,
        val checking: Boolean,
        val done: Long,
        val size: Long,
        val rate: Int,
        val peers: Int,
        val finished: Boolean,
        val error: String?,
    )

    private val session = SessionManager(false)
    @Volatile private var handle: TorrentHandle
    val hash: String
    val folder: File
    private val store: File  // the torrent's own files: in a folder to themselves inside [folder]

    /** What the torrent holds, copied out of the engine once: it is still needed after the session has ended. */
    private class Meta(
        val pieceLength: Long,
        val total: Long,
        val files: List<TorrentFile>,
        val offsets: Map<Int, Long>,
        val fileCount: Int,
        val hashes: ByteArray?,  // the checksum of each part, one after the other, when the torrent has them in this form
    ) {
        fun pieceSize(piece: Int): Int = min(pieceLength, total - piece * pieceLength).toInt()

        /** Whether [digest] is the checksum the torrent gives for [piece]. */
        fun matches(piece: Int, digest: ByteArray): Boolean {
            val all = hashes ?: return false
            val at = piece * HASH_BYTES
            if (digest.size != HASH_BYTES || at < 0 || at + HASH_BYTES > all.size) return false
            return (0 until HASH_BYTES).all { all[at + it] == digest[it] }
        }
    }

    @Volatile private var info: Meta? = null
    @Volatile private var chosen: TorrentFile? = null
    @Volatile private var complete = false
    @Volatile private var closed = false
    private var firstPiece = 0
    private var lastPiece = 0
    private var fileOffset = 0L  // where the chosen file starts in the torrent
    private val verified = BitSet()
    private val whole = HashMap<Int, Long>()             // subtitle files that are all here: when each was first seen so
    @Volatile private var kept: List<TorrentFile>? = null  // once the download is done: the subtitle files that had arrived
    @Volatile private var beside: List<TorrentFile> = emptyList()  // the subtitle files that are fetched with the chosen file
    private val seen = HashMap<Int, Long>()              // parts without a checksum of their own: when each was first seen as arrived
    @Volatile private var ended = false                  // the session has ended, and with it all writing
    private var unseen: String? = null                   // a magnet link met for the first time, until it is known what it holds
    @Volatile private var ordered = false                // the chosen file comes in from its start ([select])
    @Volatile private var endAsked = false               // and its end has been asked for ([end])

    private fun isVerified(piece: Int): Boolean = synchronized(verified) { verified.get(piece) }

    init {
        val error = error_code()
        val params = when (source) {
            is TorrentSource.Magnet -> libtorrent.parse_magnet_uri(source.link, error)
            is TorrentSource.File -> add_torrent_params.load_torrent_buffer(Vectors.bytes2byte_vector(source.bytes), error)
            is TorrentSource.Link -> throw TorrentException("the torrent file was not fetched")
        }
        if (error.value() != 0) throw TorrentException("that is not a torrent this can read (${error.message()})")
        // The older of a torrent's two numbers when it has both: a magnet link may carry only that one, and
        // the same torrent has to land in the same folder however it was added.
        val best = if (params.info_hashes.has_v1()) params.info_hashes.v1 else params.info_hashes.get_best()
        hash = best.to_hex()
        folder = File(root, hash)
        // The torrent's own files get a folder to themselves: whatever a torrent calls its files, none of them
        // can then take the place of what the app keeps beside them (the torrent's description, the records).
        store = File(folder, FILES)
        val saved = File(folder, SOURCE)
        if (source !is TorrentSource.File && saved.isFile) {
            // A magnet link met before: what it describes need not be asked from other people again.
            runCatching { TorrentInfo(saved.readBytes()) }.getOrNull()?.takeIf { it.isValid }?.let { params.set_ti(it.swig()) }
        }
        // What the torrent holds, where that is known before anyone is asked for it: looked at before anything
        // is made for it on this device.
        val described = params.ti_ptr()?.let(::TorrentInfo)?.takeIf { it.isValid }
        if (described == null && source !is TorrentSource.Magnet) throw TorrentException("that is not a torrent this can read")
        if (described != null) admit(described)
        store.mkdirs()
        if (!store.isDirectory) throw TorrentException("the downloads folder cannot be written to")
        if (source is TorrentSource.File) runCatching { saved.writeBytes(source.bytes) }
        prepare(params, described)
        if (described == null) unseen = (source as? TorrentSource.Magnet)?.link
        session.addListener(object : AlertListener {
            override fun types() = intArrayOf(AlertType.METADATA_RECEIVED.swig())
            override fun alert(alert: Alert<*>) = hold()
        })
        session.start(SessionParams(settings(route)))
        fence(route)
        session.swig().async_add_torrent(params)
        var found: TorrentHandle? = null
        for (attempt in 0 until 100) {
            val candidate = session.swig().find_torrent(best)
            if (candidate != null && candidate.is_valid) {
                found = TorrentHandle(candidate)
                break
            }
            Thread.sleep(100)
        }
        if (found == null) {
            session.stop()
            throw TorrentException("the torrent could not be started")
        }
        handle = found
        if (found.status().hasMetadata()) hold()
    }

    /**
     * Until a file is chosen next to nothing is fetched, while the people who have it are kept. A torrent
     * that is known is put into the session so ([prepare]); this says it once more the moment it is known
     * what a torrent holds.
     */
    private fun hold() {
        synchronized(session) {
            if (chosen == null && !closed) runCatching { handle.setDownloadLimit(HOLD_RATE) }
        }
    }

    /**
     * Whether this app takes a torrent at all. One that names more files than any video torrent does, or
     * folders deeper inside each other than any are, is turned away before a single file of it is wanted.
     */
    private fun admit(torrent: TorrentInfo) {
        val storage = torrent.files()
        val count = storage.numFiles()
        if (count > MAX_FILES) throw TorrentException("the torrent holds $count files, more than this app takes ($MAX_FILES at most)")
        for (index in 0 until count) {
            if (storage.filePath(index).count { it == '/' || it == '\\' } > MAX_DEPTH) {
                throw TorrentException("the torrent's folders lie deeper inside each other than this app takes")
            }
        }
    }

    private fun listed(torrent: TorrentInfo): List<TorrentFile> {
        val storage = torrent.files()
        return (0 until storage.numFiles()).filter { !storage.padFileAt(it) }
            .map { TorrentFile(it, storage.filePath(it).replace(File.separatorChar, '/'), storage.fileSize(it)) }
    }

    /**
     * How a torrent is put into the session.
     *
     * In order from the very start: a torrent that is told so only later, or whose wanted files were all left
     * out first, comes in as scattered runs, and its beginning is then complete only at the end. So what may
     * be chosen (the videos) is wanted from the start, and held to next to nothing until one is ([hold]).
     *
     * Nothing else of it is wanted, and so nothing else is made on this device: the engine makes every empty
     * file that is wanted, with all its folders, the moment it learns of it, and every other wanted file as
     * its first bytes arrive. A torrent can name hundreds of thousands of files, each in folders of its own.
     *
     * [described]: what it holds. Null for a magnet link met for the first time: nothing at all is wanted of
     * that one until it is known ([restart]). It is not held back either: its description is all that comes
     * of it, and the limit counts that too (it would take minutes to arrive, not a second).
     */
    private fun prepare(params: add_torrent_params, described: TorrentInfo?) {
        params.save_path = store.absolutePath
        params.flags = params.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        if (described == null) {
            params.flags = params.flags.or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
        } else {
            params.download_limit = HOLD_RATE
            val wanted = ByteArray(described.numFiles()) { Priority.IGNORE.swig() }
            for (video in videos(listed(described))) wanted[video.index] = Priority.DEFAULT.swig()
            params.set_file_priorities(Vectors.bytes2byte_vector(wanted))
        }
    }

    /**
     * A magnet link's torrent, now that it is known what it holds: taken out of the session and put in again
     * with its description, which is how a link that was met before starts. What is wanted of the one that is
     * in is not changed instead: [prepare] says what comes of that. The people it was connected to are asked
     * again at once.
     */
    private fun restart(link: String, described: TorrentInfo) {
        val error = error_code()
        val params = libtorrent.parse_magnet_uri(link, error)
        if (error.value() != 0) throw TorrentException("the torrent could not be started")
        params.set_ti(described.swig())
        prepare(params, described)
        // Told when the one that is taken out is still in, not handed that one.
        params.flags = params.flags.or_(TorrentFlags.DUPLICATE_IS_ERROR)
        val old = handle
        runCatching {
            val known = peer_info_vector()
            old.swig().get_peer_info(known)
            val peers = tcp_endpoint_vector(params.peers)
            for (peer in known) {
                // Those this device called and that answered: where someone called from is not where they can be called.
                val flags = peer.flags
                val called = flags.and_(peer_info.local_connection).non_zero()
                val talking = !flags.and_(peer_info.connecting).non_zero() && !flags.and_(peer_info.handshake).non_zero()
                if (called && talking && peers.size < MAX_CARRIED) peers.add(peer.remote_endpoint())
            }
            params.peers = peers
        }
        session.swig().remove_torrent(old.swig())
        var found: torrent_handle? = null
        for (attempt in 0 until 50) {
            val refused = error_code()
            val candidate = session.swig().add_torrent(params, refused)
            if (refused.value() == 0 && candidate != null && candidate.is_valid) {
                found = candidate
                break
            }
            Thread.sleep(100)
        }
        handle = TorrentHandle(found ?: throw TorrentException("the torrent could not be started"))
    }

    /**
     * While the torrent is tied to a VPN, nobody at an address that is not out on the internet is talked to:
     * not as one of the people sharing it, not as a tracker or a web seed, and nobody from there is let in.
     * A VPN has no route for such addresses (the app's own leaves the home network out, so that the TV stays
     * reachable), and what is sent to an address a VPN has no route for leaves beside it, by Wi-Fi.
     *
     * The engine's way-finding (the DHT) has no such fence: a lookup can still be sent to such an address when
     * another node names it.
     */
    private fun fence(route: String?) {
        session.swig()?.set_ip_filter(if (route != null && fenced) notOutThere() else ip_filter())
    }

    private fun settings(route: String?, finding: Boolean = dht): SettingsPack = SettingsPack().apply {
        listenInterfaces(
            when {
                route == null -> "0.0.0.0:0,[::]:0"
                ':' in route -> "[$route]:0"
                else -> "$route:0"
            }
        )
        setString(settings_pack.string_types.outgoing_interfaces.swigValue(), route.orEmpty())
        // Nothing asks the router to open a port, and nothing is announced on the home network.
        setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
        setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
        setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false)
        setEnableDht(finding)
        // Trackers are held to the fence as the people are (see fence).
        setBoolean(settings_pack.bool_types.apply_ip_filter_to_trackers.swigValue(), true)
        // The people who have it are kept, also at a moment when nothing is wanted from them.
        setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false)
        // Told the moment it is known what the torrent holds (see hold).
        setInteger(settings_pack.int_types.alert_mask.swigValue(), alert.status_notification.or_(alert.error_notification).to_int())
        // One second's worth of requests waits at each person, not three: a part with a deadline ([hurry]) is
        // asked only from someone whose queue is shorter than two seconds, and so from nobody who is fast.
        setInteger(settings_pack.int_types.request_queue_time.swigValue(), 1)
        // What other people send as a magnet link's description is no larger than a .torrent file may be here.
        setInteger(settings_pack.int_types.max_metadata_size.swigValue(), MAX_DESCRIPTION)
    }

    /**
     * Moves every torrent socket to another connection (the VPN came up, came back, or changed its address).
     * The connections to other people that are open are ended first: one opened over the old connection would
     * otherwise stay on it. Leaves the torrent running.
     */
    fun rebind(route: String?) {
        if (complete || closed) return
        session.pause()
        session.applySettings(settings(route))
        fence(route)
        session.resume()
    }

    /**
     * Stops the torrent's traffic, for a VPN that went away, and takes its sockets off the VPN's address: onto
     * this device's own, which leads nowhere, with the way-finding (DHT) off. An address can outlive the
     * connection it belonged to, or come back on another one, while Android sends this app by Wi-Fi: a
     * torrent that is merely paused still has its sockets there. [rebind] puts it on a VPN again.
     */
    fun pause() {
        if (complete || closed) return
        session.pause()
        session.applySettings(settings(NOWHERE, finding = false))
    }

    fun resume() {
        if (!complete && !closed) session.resume()
    }

    /** The torrent's files, once it is known what the torrent holds (null until then: a magnet link asks others). */
    fun files(): List<TorrentFile>? {
        info?.let { return it.files }
        if (closed || !handle.isValid || !handle.status().hasMetadata()) return null
        val fresh = handle.torrentFile() ?: return null
        val link = unseen
        // A magnet link met for the first time: looked at before anything of it is wanted. Until here the
        // engine has made nothing for it on this device, and for one that is turned away it never does.
        if (link != null) admit(fresh)
        val saved = File(folder, SOURCE)
        if (!saved.isFile) runCatching {
            val params = add_torrent_params()
            params.set_ti(fresh.swig())
            saved.writeBytes(Vectors.byte_vector2bytes(libtorrent.write_torrent_file(params, libtorrent.getAllow_missing_piece_layer()).bencode()))
        }
        val storage = fresh.files()
        val files = listed(fresh)
        val meta = Meta(
            pieceLength = fresh.pieceLength().toLong(),
            total = fresh.totalSize(),
            files = files,
            offsets = files.associate { it.index to storage.fileOffset(it.index) },
            fileCount = storage.numFiles(),
            hashes = if (fresh.hasV1()) checksums(fresh) else null,
        )
        if (link != null) {
            // Last, with all that is needed read out of it: the description goes with the one that is taken out.
            restart(link, fresh)
            unseen = null
        }
        info = meta
        hold()
        return meta.files
    }

    /** The checksums of all parts in one block (20 bytes each): a torrent can have hundreds of thousands of parts. */
    private fun checksums(torrent: TorrentInfo): ByteArray? = runCatching {
        val count = torrent.numPieces()
        val all = ByteArray(count * HASH_BYTES)
        for (piece in 0 until count) {
            val one = Vectors.byte_vector2bytes(torrent.hashForPiece(piece).swig().to_bytes())
            if (one.size != HASH_BYTES) return null
            one.copyInto(all, piece * HASH_BYTES)
        }
        all
    }.getOrNull()

    /**
     * Downloads this file (and the subtitle files beside it: see [subtitlesFor], which [language] is for).
     * [inOrder]: from its start to its end, with its first part before anything else and its last parts
     * next, so that it can be played while the rest comes in.
     */
    fun select(file: TorrentFile, inOrder: Boolean, language: String = "") {
        val known = info ?: throw TorrentException("the torrent is not known yet")
        val with = subtitlesFor(file, known.files, language)
        val priorities = Priority.array(Priority.IGNORE, known.fileCount)
        priorities[file.index] = Priority.DEFAULT
        for (other in with) priorities[other.index] = Priority.TOP_PRIORITY
        handle.prioritizeFiles(priorities)
        beside = with
        fileOffset = known.offsets.getValue(file.index)
        val length = known.pieceLength
        firstPiece = (fileOffset / length).toInt()
        lastPiece = ((fileOffset + max(file.size, 1) - 1) / length).toInt()
        ordered = inOrder
        endAsked = false
        if (inOrder) {
            // Its very first part before all else: that is all a full player (Kodi) waits for. The engine
            // fetches what is asked for first in no order of its own, so the more is asked for at once, the
            // later any one part of it is complete. The file's end is asked for when the first part is here
            // ([end]); until then the parts after the first come in their own order, as they are needed
            // anyway. Only once the engine has taken what is wanted now: as it does, it gives every part the
            // importance of its file again, and the first part would be back among the rest.
            taken(priorities)
            handle.setPieceDeadline(firstPiece, 0)
        } else {
            handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        }
        synchronized(session) {
            chosen = file
            handle.setDownloadLimit(0)
        }
    }

    /**
     * The file's end, asked for before the rest: a player looks there for where everything is. Once, when
     * the file's first part is here (see [select]): whoever finds that it is says so.
     */
    private fun end() {
        if (!ordered || endAsked || complete || closed) return
        val known = info ?: return
        endAsked = true
        val tail = (TAIL_BYTES / known.pieceLength).toInt() + 1
        var order = 0
        for (piece in max(firstPiece, lastPiece - tail + 1)..lastPiece) {
            runCatching { handle.setPieceDeadline(piece, 500 + 2000 * order / tail) }
            order++
        }
    }

    /**
     * Waits until the engine has taken a change of what is wanted of the torrent's files. It does so a moment
     * after it is told (hundredths of a second: it is written down first), and is not waited on for long.
     */
    private fun taken(wanted: Array<Priority>) {
        val until = System.nanoTime() + TAKEN_MS * 1_000_000L
        while (!closed && System.nanoTime() < until) {
            val now = runCatching { handle.filePriorities() }.getOrNull()
            if (now != null && now.size == wanted.size && now.indices.all { now[it].swig() == wanted[it].swig() }) return
            Thread.sleep(10)
        }
    }

    /** Where a file of the torrent is (or will be) on this device: never outside the torrent's own folder. */
    fun fileOnDisk(file: TorrentFile): File {
        val target = File(store, file.path)
        if (!target.canonicalPath.startsWith(store.canonicalPath + File.separator)) {
            throw TorrentException("the torrent names a file outside its own folder")
        }
        return target
    }

    fun status(): Status {
        val file = chosen
        if (complete && file != null) return Status(true, false, file.size, file.size, 0, 0, true, null)
        val status = handle.status()
        val problem = status.errorCode()?.takeIf { it.isError }?.message
        val done = if (file == null) 0L else runCatching { handle.fileProgress()[file.index] }.getOrDefault(0L)
        return Status(
            metadata = status.hasMetadata(),
            checking = status.state() == TorrentStatus.State.CHECKING_FILES || status.state() == TorrentStatus.State.CHECKING_RESUME_DATA,
            done = done,
            size = file?.size ?: 0L,
            rate = status.downloadPayloadRate(),
            peers = status.numPeers(),
            // Every part of it checked against its checksum, not only arrived: what has arrived may still be
            // thrown out as wrong. (The parts are gone through only once all of it has arrived.)
            finished = file != null && done >= file.size && (firstPiece..lastPiece).all(::have),
            error = problem,
        )
    }

    /** Asks around again for people who share it (when none has been found for a while). */
    fun askAgain() {
        if (!complete && !closed) runCatching {
            handle.forceReannounce()
            handle.forceDHTAnnounce()
        }
    }

    private fun have(piece: Int): Boolean = complete || isVerified(piece) || (!closed && handle.havePiece(piece))

    /**
     * Whether enough of the file is here for a player to start on it: its beginning, and its very end.
     * [share]: how much of the file its beginning has to be, when that is more than a player needs.
     */
    fun streamable(share: Double = 0.0): Boolean {
        val file = chosen ?: return false
        val known = info ?: return false
        if (complete) return true
        if (!have(firstPiece)) return false
        end()
        for (piece in firstPiece + 1..startEnd(file, known, share)) if (!have(piece)) return false
        val tail = max(firstPiece, lastPiece - (TAIL_BYTES / known.pieceLength).toInt())
        for (piece in tail..lastPiece) if (!have(piece)) return false
        return true
    }

    /**
     * Whether the file's first part is here. That is all a full player (Kodi) needs to be given the
     * file: it asks for the parts it wants, and each such read puts them first ([hurry]).
     */
    fun started(): Boolean {
        if (chosen == null || info == null) return false
        if (complete) return true
        if (!have(firstPiece)) return false
        end()
        return true
    }

    /** The last part of the file's beginning, as [streamable] wants it. */
    private fun startEnd(file: TorrentFile, known: Meta, share: Double): Int {
        val needed = min(file.size, max(max(START_BYTES, file.size / 150), (file.size * share).toLong()))
        return min(lastPiece, ((fileOffset + needed - 1) / known.pieceLength).toInt())
    }

    /**
     * Before any player reads it: what is still missing of the file's beginning ([streamable]) is asked for
     * with a deadline. Among many people one who is slow, or stops sending, is otherwise waited on for up to
     * a minute per part, while everything after that part comes in and the beginning stays incomplete. Not
     * before the first part is here: until then that one alone is asked for so ([select]).
     */
    fun lead(share: Double = 0.0) {
        val file = chosen ?: return
        val known = info ?: return
        if (complete || closed) return
        if (!have(firstPiece)) return
        end()
        val upTo = startEnd(file, known, share)
        val first = (firstPiece..upTo).firstOrNull { !have(it) } ?: return
        hurry(first, upTo)
    }

    /**
     * The subtitle files of the torrent that have arrived in full, for the chosen file: every part of each
     * checked against its checksum (not only arrived: what has arrived may still be thrown out as wrong), and
     * the file at its full length. The engine has a part a moment before it has written it, so a file counts
     * a little after it was first seen whole.
     */
    fun subtitleFiles(): List<File> =
        arrivedSubtitles(SETTLE_NANOS).mapNotNull { runCatching { fileOnDisk(it) }.getOrNull() }.filter { it.isFile }

    /** Whether a subtitle file that goes with the chosen file has still to arrive. Never once the download has ended. */
    fun subtitlesMissing(): Boolean {
        val file = chosen ?: return false
        val known = info ?: return false
        if (complete || closed) return false
        return arrivedSubtitles(SETTLE_NANOS).size < beside.size
    }

    /** Where in the torrent the subtitle files lie that had arrived when the download was done ([finish]). */
    fun keptSubtitles(): List<String> = kept.orEmpty().map { it.path }

    private fun arrivedSubtitles(settle: Long): List<TorrentFile> {
        kept?.let { return it }
        val file = chosen ?: return emptyList()
        val known = info ?: return emptyList()
        if (complete || closed) return emptyList()
        val now = System.nanoTime()
        return synchronized(whole) {
            beside.filter { other ->
                val here = other.size > 0 && runCatching {
                    pieces(other, known).all { handle.havePiece(it) } && fileOnDisk(other).length() == other.size
                }.getOrDefault(false)
                if (!here) {
                    whole.remove(other.index)
                    false
                } else {
                    now - whole.getOrPut(other.index) { now } >= settle
                }
            }
        }
    }

    /** The parts of the torrent a file lies in. */
    private fun pieces(file: TorrentFile, known: Meta): IntRange {
        val start = known.offsets.getValue(file.index)
        return (start / known.pieceLength).toInt()..((start + max(file.size, 1) - 1) / known.pieceLength).toInt()
    }

    /**
     * The download is done: the session ends here, so nothing is shared from now on. The file can still be
     * read through [media].
     */
    fun finish() {
        if (complete || closed) return
        runCatching { handle.flushCache() }
        val wanted = beside
        val arrived = arrivedSubtitles(0)
        kept = arrived
        complete = true
        runCatching { session.remove(handle) }
        session.stop()
        ended = true
        // A subtitle file that did not arrive in full is taken away: found beside the video later, it would be
        // offered as it is, cut off or with gaps.
        for (other in wanted) if (other !in arrived) runCatching { fileOnDisk(other).delete() }
    }

    /** Stops the download where it is; what has arrived stays on the device. */
    override fun close() {
        if (closed) return
        val wasComplete = complete
        closed = true
        if (!wasComplete) {
            runCatching { session.remove(handle) }
            session.stop()
        }
    }

    // ------------------------------------------------------------------ the file, for the TV

    /** The chosen file as the TV's player reads it: a part that has not arrived yet is fetched first, and waited for. */
    fun media(): ServedMedia {
        val file = chosen ?: throw TorrentException("no file of the torrent is chosen")
        return object : ServedMedia {
            override val name: String = file.name
            override val contentType: String = Links.contentTypeByName(file.name) ?: "video/mp4"
            override val length: Long = file.size
            override val lastModified: Long = 0
            override val complete: Boolean get() = this@TorrentEngine.complete
            override fun open(offset: Long): InputStream = Reader(file, offset)
        }
    }

    private inner class Reader(private val file: TorrentFile, private var position: Long) : InputStream() {
        private var disk: RandomAccessFile? = null
        private var windowAt = -1
        @Volatile private var shut = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (position >= file.size) return -1
            val length = info!!.pieceLength
            val piece = ((fileOffset + position) / length).toInt()
            if (piece != windowAt) {
                windowAt = piece
                hurry(piece)
            }
            await(piece) { shut }
            val pieceEnd = min(file.size, (piece + 1) * length - fileOffset)
            val take = min(count.toLong(), pieceEnd - position).toInt()
            synchronized(this) {
                if (shut) throw IOException("closed")
                val open = disk ?: RandomAccessFile(fileOnDisk(file), "r").also { disk = it }
                open.seek(position)
                open.readFully(buffer, offset, take)
            }
            position += take
            return take
        }

        override fun close() {
            shut = true
            synchronized(this) {
                disk?.close()
                disk = null
            }
        }
    }

    /** The parts a player is about to read come before everything else. */
    private fun hurry(from: Int, upTo: Int = lastPiece) {
        if (complete || closed) return
        val length = info!!.pieceLength
        val ahead = min(WINDOW_PIECES, (WINDOW_BYTES / length).toInt() + 1)
        var order = 0
        for (piece in from..min(upTo, from + ahead - 1)) {
            if (!have(piece)) runCatching { handle.setPieceDeadline(piece, 300 * order) }
            order++
        }
    }

    private fun await(piece: Int, shut: () -> Boolean) {
        var tries = 0
        // A reader nobody listens to any more must not wait for ever (a paused download never brings the part).
        val giveUp = System.nanoTime() + WAIT_SECONDS * 1_000_000_000L
        while (true) {
            if (isVerified(piece)) return
            if (closed && !complete) throw IOException("the download was stopped")
            if (shut()) throw IOException("closed")
            if (System.nanoTime() > giveUp) throw IOException("that part of the file has not arrived")
            if (complete || handle.havePiece(piece)) {
                if (written(piece, patient = tries >= 50)) {
                    synchronized(verified) { verified.set(piece) }
                    return
                }
                tries++
            }
            Thread.sleep(200)
        }
    }

    /**
     * Whether the part is in the file yet: the engine has it a moment before it has written it. Told by the
     * part's checksum; for a part shared with a neighbouring file (whose half is not kept), by waiting a little.
     */
    private fun written(piece: Int, patient: Boolean): Boolean {
        val known = info!!
        val file = chosen!!
        val length = known.pieceLength
        val start = piece * length - fileOffset
        val size = known.pieceSize(piece)
        val hashes = known.hashes
        if (hashes == null || start < 0 || start + size > file.size || patient) {
            // No checksum to tell by: it is taken as written a moment after it was first seen to have arrived.
            if (ended) return true
            val now = System.nanoTime()
            val since = synchronized(seen) {
                // Where no part has one, the parts after it are looked at in the same go: reading on does not
                // then wait for each in turn.
                if (hashes == null) {
                    for (next in piece + 1..min(lastPiece, piece + LOOK_AHEAD)) {
                        if (next !in seen && !isVerified(next) && have(next)) seen[next] = now
                    }
                }
                seen.remove(piece) ?: now
            }
            val left = WRITE_MS - (System.nanoTime() - since) / 1_000_000
            if (left > 0) Thread.sleep(left)
            return true
        }
        return try {
            val digest = MessageDigest.getInstance("SHA-1")
            val block = ByteArray(64 * 1024)
            RandomAccessFile(fileOnDisk(file), "r").use {
                it.seek(start)
                var left = size
                while (left > 0) {
                    val got = it.read(block, 0, min(left, block.size))
                    if (got < 0) return false
                    digest.update(block, 0, got)
                    left -= got
                }
            }
            known.matches(piece, digest.digest())
        } catch (_: IOException) {
            false
        }
    }

    companion object {
        const val SOURCE = "source.torrent"

        /** The folder, inside a torrent's own, that the torrent's files go into. */
        const val FILES = "files"
        private const val HOLD_RATE = 1024
        private const val TAKEN_MS = 2000L        // how long the engine is given to take a change of what is wanted
        private const val MAX_FILES = 20_000      // files in a torrent: a collection of a few thousand is the most there is
        private const val MAX_DEPTH = 24          // folders inside each other
        private const val MIN_VIDEO = 64L * 1024  // a file smaller than this is no video, whatever its name
        private const val MAX_BESIDE = 12         // subtitle files fetched with a video
        private const val MAX_CARRIED = 200       // people asked again at once when a magnet link's torrent starts for good
        private const val LOOK_AHEAD = 16         // parts
        private const val WRITE_MS = 300L         // from when a part has arrived until it counts as written, without a checksum
        private const val TAIL_BYTES = 4L * 1024 * 1024
        private const val START_BYTES = 16L * 1024 * 1024
        private const val WINDOW_PIECES = 64
        private const val WINDOW_BYTES = 48L * 1024 * 1024
        private const val WAIT_SECONDS = 600L
        private const val HASH_BYTES = 20
        private const val SETTLE_NANOS = 600_000_000L  // from when a subtitle file is first seen whole until it counts
        private const val MAX_DESCRIPTION = 8 * 1024 * 1024
        private const val NOWHERE = "127.0.0.1"  // where a torrent's sockets are put while its VPN is away
        private const val BLOCKED = 1L           // libtorrent's ip_filter::blocked

        // The first and last address of each range that is not out on the internet: this device, home and
        // provider networks, addresses a device gives itself, and the ones that mean "everyone".
        private val NOT_OUT_THERE = listOf(
            "0.0.0.0" to "0.255.255.255",
            "10.0.0.0" to "10.255.255.255",
            "100.64.0.0" to "100.127.255.255",
            "127.0.0.0" to "127.255.255.255",
            "169.254.0.0" to "169.254.255.255",
            "172.16.0.0" to "172.31.255.255",
            "192.168.0.0" to "192.168.255.255",
            "224.0.0.0" to "255.255.255.255",
            "::" to "::1",
            "fc00::" to "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "fe80::" to "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "ff00::" to "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        )

        /** The fence itself: a filter that turns away every address that is not out on the internet. */
        internal fun notOutThere(): ip_filter {
            val filter = ip_filter()
            for ((first, last) in NOT_OUT_THERE) {
                val error = error_code()
                val from = address.from_string(first, error)
                val to = address.from_string(last, error)
                if (error.value() == 0) filter.add_rule(from, to, BLOCKED)
            }
            return filter
        }

        val VIDEO = setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "mpg", "mpeg", "wmv", "flv")

        /**
         * The video files of a torrent, largest first. A file of next to nothing is no video, whatever its
         * name: what counts as one here is wanted from the moment a torrent is known ([prepare]).
         */
        fun videos(files: List<TorrentFile>): List<TorrentFile> =
            files.filter { it.size >= MIN_VIDEO && Links.extension(it.name) in VIDEO }.sortedByDescending { it.size }

        /**
         * The subtitle files that go with a video: those in its folder (all of them when it is the only video
         * there), a dozen at most and no more than [VideoTools.MAX_ALL_SUBTITLES] in all. Where a torrent
         * brings more, the ones whose name says [language] come first, then those that name no language, then
         * the others, each group in the torrent's own order.
         */
        fun subtitlesFor(video: TorrentFile, files: List<TorrentFile>, language: String = ""): List<TorrentFile> {
            val folder = video.path.substringBeforeLast('/', "")
            val whole = video.name.substringBeforeLast('.')
            val stem = whole.lowercase()
            val alone = videos(files).count { it.path.substringBeforeLast('/', "") == folder } == 1
            val all = files.filter { other ->
                Links.extension(other.name) in Subtitles.EXTENSIONS && other.size in 1..VideoTools.MAX_SUBTITLES &&
                    other.path.startsWith(if (folder.isEmpty()) "" else "$folder/") &&
                    (alone || other.name.lowercase().startsWith(stem))
            }
            fun rank(other: TorrentFile): Int {
                val named = Languages.ofSubtitleName(other.name.substringBeforeLast('.'), whole).first
                return if (named.isEmpty()) 1 else if (named == language) 0 else 2
            }
            val taken = ArrayList<TorrentFile>()
            var bytes = 0L
            // Ranked only where there is a choice to make: what a torrent brings is otherwise listed as it stands there.
            for (other in if (all.size > MAX_BESIDE || all.sumOf { it.size } > VideoTools.MAX_ALL_SUBTITLES) all.sortedBy(::rank) else all) {
                if (taken.size == MAX_BESIDE) break
                if (bytes + other.size > VideoTools.MAX_ALL_SUBTITLES) continue
                bytes += other.size
                taken += other
            }
            return taken
        }
    }
}
