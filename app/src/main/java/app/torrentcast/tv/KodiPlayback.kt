package app.torrentcast.tv

import app.torrentcast.cast.Links
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** How a video that Kodi was given came to its end. */
enum class KodiEnd {
    PLAYED,         // to its end
    STOPPED,        // stopped on the TV, or another video took its place there
    NEVER_STARTED,  // Kodi took the link and did not get to play it
    LOST,           // Kodi stopped answering
}

/**
 * One video in Kodi, from start to end: brings Kodi to the front on the TV, has it open the link, and follows
 * what it does with the video until that is over.
 */
class KodiPlayback(
    private val kodi: KodiClient,
    private val link: String,
    /** A part of the link that only this video has ([markOf] for a video elsewhere). Kodi may write the rest its own way. */
    private val mark: String,
    /** Where to go on from, in seconds; 0 for the start. */
    private val startAt: Double,
    /** Sends a link to the TV for one of its apps to open (the remote's connection). False when that is not up. */
    private val launch: suspend (String) -> Boolean,
    /** Each look at Kodi: what it does with this video; null while it plays nothing of ours. */
    private val onStatus: (KodiStatus?) -> Unit,
    private val pace: Pace = Pace(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    class Pace(
        val pingMs: Long = 1_000,     // between two tries while Kodi starts
        val wakeMs: Long = 20_000,    // how long Kodi gets to start
        val settleMs: Long = 1_500,   // after it first answers: a Kodi that has just started is not ready at once
        val fastMs: Long = 1_000,     // between two looks until it plays
        val slowMs: Long = 2_000,     // and after that
        val neverMs: Long = 180_000,  // how long it gets to start playing (a torrent's first parts can be slow)
        val lostMs: Long = 30_000,    // how long it may stay silent
    )

    /** When Kodi was first seen playing it (on [clock]); 0 until then. */
    @Volatile var playingAt = 0L
        private set

    /** What Kodi last said of this video. */
    @Volatile var last: KodiStatus? = null
        private set

    /** Kodi was told to open it, or is being told: from then on it may come on there. */
    @Volatile var told = false
        private set

    /** It is where it was to go on from: false until one that starts further in has been sent there. */
    @Volatile var resumed = startAt < 1.0
        private set

    suspend fun run(): KodiEnd {
        wake()
        told = true
        io { kodi.open(link) }
        return follow()
    }

    /** Whether it had all but played out when Kodi was last asked. */
    fun nearEnd(): Boolean {
        val status = last ?: return false
        return status.duration > 0 && status.position >= status.duration - max(4.0, min(20.0, 0.1 * status.duration))
    }

    private suspend fun wake() {
        // Brought to the front even when it answers: behind another app it would play to nobody.
        val sent = launch(KODI_LINK)
        if (io { kodi.ping() }) return
        if (sent && answers(pace.wakeMs)) return
        // A Kodi from before it had a link of its own: the TV is asked for the app by its name instead.
        if (sent && launch(KODI_APP) && answers(pace.wakeMs)) return
        throw KodiException(
            if (sent) {
                "Kodi on the TV is not answering at ${kodi.address}. Open Kodi and look under Settings, Services, Control: " +
                    "\"Allow remote control via HTTP\" has to be on, with the port set here."
            } else {
                "Kodi on the TV is not answering at ${kodi.address}, and the remote connection is not up to start it. " +
                    "Open Kodi on the TV, then try again."
            }
        )
    }

    private suspend fun answers(withinMs: Long): Boolean {
        val until = clock() + withinMs
        while (true) {
            delay(pace.pingMs)
            if (io { kodi.ping() }) {
                delay(pace.settleMs)
                return true
            }
            if (clock() >= until) return false
        }
    }

    private suspend fun follow(): KodiEnd {
        val begun = clock()
        var seen = false
        var misses = 0
        var skips = 0  // times it was sent to where it is to go on from
        var silentSince = 0L
        while (true) {
            val status = try {
                io { kodi.status() }
            } catch (error: IOException) {
                if (error is KodiException && error.refused) throw error
                // No answer, or one that makes no sense: neither says that the video is over.
                val now = clock()
                if (silentSince == 0L) silentSince = now
                if (now - silentSince >= pace.lostMs) return KodiEnd.LOST
                delay(pace.fastMs)
                continue
            }
            silentSince = 0
            // Another video, one that was on before or that somebody put on at the TV, is not this one.
            val ours = status?.takeIf { it.file.isEmpty() || named(mark, it.file) }
            when {
                ours != null -> {
                    misses = 0
                    seen = true
                    var shown: KodiStatus = ours
                    if (playingAt == 0L && ours.speed != 0 && ours.position > 0) playingAt = clock()
                    if (!resumed && playingAt != 0L && ours.duration > 0) {
                        val to = min(startAt, max(0.0, ours.duration - 10))
                        when {
                            // It is there already (someone skipped ahead at the TV): there is nothing to send it to.
                            ours.position >= to -> resumed = true
                            // A skip that Kodi did not take is sent again at the next looks, a few times. Until one
                            // is taken the video is not where it was to go on from: its first seconds are then not
                            // kept as its place (see the Controller).
                            skips < MAX_SKIPS -> {
                                skips++
                                if (runCatching { io { kodi.seek(ours.player, to) } }.isSuccess) {
                                    // Where it was sent is where it is from now on: not the first seconds it played before that.
                                    shown = ours.copy(position = to)
                                    resumed = true
                                }
                            }
                        }
                    }
                    last = shown
                    onStatus(shown)
                }
                // One look that shows nothing is not an end: during a skip Kodi has no player for a moment.
                seen -> if (++misses >= 2) {
                    onStatus(null)
                    return if (nearEnd()) KodiEnd.PLAYED else KodiEnd.STOPPED
                }
                else -> {
                    onStatus(null)
                    if (clock() - begun >= pace.neverMs) return KodiEnd.NEVER_STARTED
                }
            }
            delay(if (playingAt == 0L) pace.fastMs else pace.slowMs)
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    companion object {
        /** How often a video is sent to where it is to go on from, when Kodi does not take that. */
        internal const val MAX_SKIPS = 5

        /** Kodi's own link: starts it, or brings it to the front. */
        const val KODI_LINK = "kodi://launch"

        /** The TV's way to open an app by its name, for a Kodi that does not know its own link. */
        const val KODI_APP = "market://launch?id=org.xbmc.kodi"

        /**
         * The mark of a video elsewhere, which Kodi fetches by the link it was given: what follows the name of
         * the server in that link, or the link without its "http://" when that is next to nothing.
         */
        fun markOf(link: String): String {
            val rest = link.trim().substringAfter("://").substringBefore('#')
            val after = rest.substringAfter('/', "")
            return Links.decode(if (after.length >= 3) after else rest)
        }

        /**
         * Whether [file], which is what Kodi says it plays, is the video with this mark: the mark is in it, from
         * the start of a part of its path (so "film.mkv" is not found in "other-film.mkv").
         */
        fun named(mark: String, file: String): Boolean {
            if (mark.isEmpty()) return false
            val part = "/$mark"
            return part in file || part in Links.decode(file)
        }
    }
}
