package app.torrentcast.media

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Each line of what a program prints, with what is beyond [most] bytes of a line dropped: a video can carry
 * a title of any length, and that is not to be held in memory whole.
 */
internal fun lines(stream: InputStream, most: Int = 64_000, each: (String) -> Unit) {
    val input = stream.buffered()
    val line = ByteArrayOutputStream()
    while (true) {
        val byte = input.read()
        if (byte < 0 || byte == '\n'.code) {
            if (byte >= 0 || line.size() > 0) each(line.toString("UTF-8").trimEnd('\r'))
            line.reset()
            if (byte < 0) return
        } else if (line.size() < most) {
            line.write(byte)
        }
    }
}

/**
 * The most that the conversion of a video of [size] bytes and [duration] seconds may write. Its picture is
 * copied and its sound comes to 640 kbit/s at most, so what is written is about as large as the video was. A
 * file can be made so that what is read out of it is hundreds of times its own size (parts of it are packed,
 * and are written out unpacked): this is where such a one is stopped. The length a file gives for itself
 * counts for half a day at most.
 */
internal fun mostConverted(size: Long, duration: Double): Long {
    val seconds = if (duration > 0) min(duration, 12 * 3600.0) else 12 * 3600.0
    return 2 * size + (seconds * 100_000).toLong() + (64L shl 20)
}

/**
 * ffprobe and ffmpeg: to see what is inside a video, to read its text subtitles out as WebVTT, and to give
 * it sound a TV plays. They are programs of their own, started from the app's library folder
 * (tools/build-ffmpeg.sh builds them, with only what is used here in them).
 *
 * They are never given a file: they read the video from this app's own [MediaServer] over 127.0.0.1, the
 * way a TV would. So a file that was picked, a download and a torrent that is still arriving are all read
 * the same way, and an ffmpeg that outlives the app finds nothing to read. They are told to read nothing
 * but that address, and only as a video file (a "video" that is really a playlist must not make them
 * fetch what it lists).
 */
class VideoTools(context: Context) {
    private val folder = File(context.applicationInfo.nativeLibraryDir)
    private val ffmpeg = File(folder, "libffmpeg.so")
    private val ffprobe = File(folder, "libffprobe.so")
    private val scratch = File(context.cacheDir, "subtitles")

    /** False on a device the programs were not built for: videos are then cast as they are. */
    val available: Boolean get() = ffmpeg.canExecute() && ffprobe.canExecute()

    /** At the app's start, when neither program runs: removes what a run that was cut short left of subtitles. */
    fun sweep() {
        scratch.deleteRecursively()
    }

    /** What is inside [media]; null when it cannot be read as a video. */
    suspend fun probe(media: ServedMedia, limitMs: Long = 90_000): Probe? = served(media) { link ->
        val done = runCatching {
            run(ffprobe, listOf("-v", "error") + INPUT + listOf("-print_format", "json", "-show_entries", ENTRIES, link), limitMs)
        }.getOrElse { if (it is IOException) return@served null else throw it }
        Probe.parse(done.output)
    }

    /**
     * Text subtitle tracks of [media], each as WebVTT, in one reading of the file: the first [MAX_AT_ONCE] of
     * [streams] (a video can hold hundreds of tracks), so what is wanted most goes first in that list. For
     * each track that was read for: its text, or "" where that could not be read whole, is more than a
     * film's subtitles are, or would bring what is kept of one video past [MAX_ALL_SUBTITLES]. A track that
     * is not in the answer was not read for. [progress]: how far through the video, 0 to 1.
     */
    suspend fun subtitles(media: ServedMedia, streams: List<Int>, duration: Double, progress: (Float) -> Unit): Map<Int, String> {
        val asked = streams.distinct().take(MAX_AT_ONCE)
        if (asked.isEmpty()) return emptyMap()
        val out = File(scratch, java.lang.Long.toHexString(System.nanoTime()))
        return try {
            served(media) { link ->
                withContext(Dispatchers.IO) { out.mkdirs() }
                suspend fun pass(streams: List<Int>): Int {
                    val args = ArrayList(START + INPUT + listOf("-i", link))
                    for (stream in streams) {
                        // No track is written out past the size one may have: a video can hold one of any size.
                        args += listOf(
                            "-map", "0:$stream", "-c:s", "webvtt", "-fs", (MAX_SUBTITLES + 1).toString(), "-f", "webvtt", File(out, "$stream.vtt").path,
                        )
                    }
                    return run(ffmpeg, args + PROGRESS, 30 * 60_000L) { line -> fraction(line, duration)?.let(progress) }.code
                }
                var answered = asked
                var code = pass(asked)
                if (code != 0 && asked.size > 1) {
                    // One track that cannot be read ends the reading of them all with an error, which says
                    // nothing about the others. The one that is wanted most is read once more, by itself,
                    // and only that one is answered for: the others were not read for.
                    withContext(Dispatchers.IO) { for (stream in asked) File(out, "$stream.vtt").delete() }
                    answered = asked.take(1)
                    code = pass(answered)
                }
                withContext(Dispatchers.IO) {
                    val read = HashMap<Int, String>()
                    var kept = 0L
                    for (stream in answered) {
                        val file = File(out, "$stream.vtt")
                        val size = file.length()
                        val fits = code == 0 && size <= MAX_SUBTITLES && kept + size <= MAX_ALL_SUBTITLES
                        // What ffmpeg wrote is the video's own text: it goes to the TV as any subtitle file does.
                        val text = if (fits) runCatching { Subtitles.toVtt(file.name, file.readBytes()) }.getOrNull() else null
                        if (text != null) kept += size
                        read[stream] = text.orEmpty()
                    }
                    read
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { out.deleteRecursively() }
        }
    }

    /**
     * Writes [media] to [target] as a Matroska file, changed by [arguments] ([VideoPlan.arguments]).
     * [target] is there only when this returns; an [IOException] says why it is not.
     *
     * [growing]: for a video that is itself still arriving (a torrent's). It is given the file the result is
     * written to, which can be read from its start while it grows ([GrowingFile]); this then returns when
     * the video has arrived and been converted to its end, however long that takes.
     *
     * [room]: the room left on the device, in bytes. The conversion is stopped before it takes the last of
     * it, and when it writes far more than a video of that size comes to ([mostConverted]).
     */
    suspend fun convert(
        media: ServedMedia,
        arguments: List<String>,
        target: File,
        duration: Double,
        growing: ((File) -> Unit)? = null,
        room: () -> Long = { Long.MAX_VALUE },
        progress: (Float) -> Unit,
    ) {
        // A name of its own: a conversion that was cancelled tidies up after another has begun.
        val part = File(target.path + "." + java.lang.Long.toHexString(System.nanoTime()) + ".part")
        try {
            served(media) { link ->
                withContext(Dispatchers.IO) { target.parentFile?.mkdirs() }
                // A file that is read while it is written says at its start how long the video is: the player
                // is not sent the end of the file, where that would otherwise be put right.
                val length = if (growing != null && duration > 0) listOf("-metadata", "DURATION=" + String.format(Locale.US, "%.3f", duration)) else emptyList()
                val args = START + INPUT + listOf("-i", link) + arguments + length + PROGRESS + listOf("-f", "matroska", part.path)
                growing?.invoke(part)
                val most = mostConverted(media.length, duration)
                val halt = {
                    when {
                        part.length() > most -> "what came out of it is far more than a video of its size holds"
                        room() < FLOOR -> "this device is running out of room"
                        else -> null
                    }
                }
                val done = run(ffmpeg, args, if (growing != null) 7 * 24 * 3600_000L else 12 * 3600_000L, halt) { line ->
                    fraction(line, duration)?.let(progress)
                }
                if (done.code != 0) {
                    // An .avi gives its pictures no times of their own, only their order in the file. Where they
                    // are stored out of the order they are shown in (B-frames), no Matroska file can be written
                    // from that, and times that are made up would show them in the wrong order.
                    if ("unknown timestamp" in done.errors) throw IOException("the file gives its pictures no time stamps (an .avi with B-frames)")
                    throw IOException(done.errors.lineSequence().lastOrNull { it.isNotBlank() }?.take(200) ?: "ffmpeg stopped (${done.code})")
                }
                if (growing != null) {
                    // ffmpeg takes a video that stopped arriving for one that has ended, and says nothing. One
                    // that did arrive is said to be complete a moment after its last part was read.
                    var waited = 0
                    while (!media.complete && waited++ < 150) delay(200)
                    if (!media.complete) throw IOException("the download stopped before all of the video was here")
                }
                withContext(Dispatchers.IO) {
                    if (part.length() == 0L || !part.renameTo(target)) throw IOException("the converted video could not be kept")
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { part.delete() }
        }
    }

    /** Serves [media] to this device alone for as long as [work] takes. */
    private suspend fun <T> served(media: ServedMedia, work: suspend (link: String) -> T): T {
        val server = MediaServer(media, emptyList(), emptySet())
        try {
            withContext(Dispatchers.IO) { server.start() }
            return work("http://127.0.0.1:${server.port}${server.mediaPath}")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { server.close() }
        }
    }

    private class Done(val code: Int, val output: String, val errors: String)

    /**
     * Runs one of the programs to its end. It is stopped when this is cancelled, when it takes longer than
     * [limitMs], or when [halt] gives a reason to stop it, which is asked five times a second (each of the
     * last two an [IOException]). [onLine]: given each line it prints, instead of collecting them.
     */
    private suspend fun run(
        tool: File,
        args: List<String>,
        limitMs: Long,
        halt: (() -> String?)? = null,
        onLine: ((String) -> Unit)? = null,
    ): Done =
        withContext(Dispatchers.IO) {
            val builder = ProcessBuilder(listOf(tool.path) + args)
            builder.environment()["LD_LIBRARY_PATH"] = folder.path  // the programs' own libraries are beside them
            builder.directory(scratch.also { it.mkdirs() })
            val process = try {
                builder.start()
            } catch (error: IOException) {
                throw IOException("${tool.name} could not be started on this device", error)
            }
            runCatching { process.outputStream.close() }
            // Written by the two threads below and read here: these keep that in order by themselves.
            val output = StringBuffer()
            val errors = StringBuffer()
            val readers = listOf(
                thread(name = "tool-out", isDaemon = true) {
                    runCatching {
                        lines(process.inputStream) { line ->
                            if (onLine != null) onLine(line) else if (output.length < MAX_OUTPUT) output.append(line).append('\n')
                        }
                    }
                },
                thread(name = "tool-err", isDaemon = true) {
                    runCatching { lines(process.errorStream) { if (errors.length < 8000) errors.append(it).append('\n') } }
                },
            )
            try {
                val deadline = System.nanoTime() + limitMs * 1_000_000
                while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    ensureActive()
                    if (System.nanoTime() > deadline) throw IOException("${tool.name} took too long")
                    halt?.invoke()?.let { throw IOException(it) }
                }
                readers.forEach { it.join(3000) }
                Done(process.exitValue(), output.toString(), errors.toString())
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }

    companion object {
        /** The largest subtitle file that is read, whether it came with a video or out of one. */
        const val MAX_SUBTITLES = 5L shl 20      // one subtitle track, or file
        const val MAX_ALL_SUBTITLES = 8L shl 20  // what is kept of the tracks inside one video, in all
        const val MAX_AT_ONCE = 24               // tracks read out of a video in one go
        private const val MAX_OUTPUT = 2_000_000
        private const val FLOOR = 128L shl 20    // room on the device under which a conversion is stopped

        /** What ffprobe is asked to say of a video: no more than is used here ([Probe.parse]). */
        private const val ENTRIES = "format=duration:stream=index,codec_type,codec_name,profile,channels,pix_fmt:" +
            "stream_tags=language,title:stream_disposition=default,forced,attached_pic"

        /** Read only from this device itself, and only what is a video file. */
        private val INPUT = listOf(
            "-protocol_whitelist", "http,tcp",
            "-format_whitelist", "matroska,webm,mov,mp4,m4a,3gp,3g2,mj2,avi,mpegts,mpeg",
        )
        private val START = listOf("-hide_banner", "-nostdin", "-y", "-v", "error")
        private val PROGRESS = listOf("-progress", "pipe:1", "-nostats")

        /** A line of ffmpeg's progress report, as a part of the whole. */
        private fun fraction(line: String, duration: Double): Float? {
            if (duration <= 0 || !(line.startsWith("out_time_us=") || line.startsWith("out_time_ms="))) return null
            val micros = line.substringAfter('=').trim().toLongOrNull() ?: return null
            return (micros / 1e6 / duration).toFloat().coerceIn(0f, 1f)
        }
    }
}
