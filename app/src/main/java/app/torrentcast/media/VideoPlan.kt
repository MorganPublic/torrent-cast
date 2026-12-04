package app.torrentcast.media

import app.torrentcast.SubtitleTrack
import app.torrentcast.shownName
import org.json.JSONObject

/** What is inside a video file, as ffprobe reports it. */
data class Probe(val duration: Double, val streams: List<Stream>) {
    data class Stream(
        val index: Int,
        val kind: String,            // "video", "audio" or "subtitle"
        val codec: String,
        val channels: Int = 0,
        val pixels: String = "",     // the picture's pixel format ("yuv420p10le"), where ffprobe can tell it
        val profile: String = "",    // the picture's profile, as ffprobe names it ("High 10")
        val language: String = "",   // the language tag, as written in the file
        val title: String = "",
        val default: Boolean = false,
        val forced: Boolean = false,
        val cover: Boolean = false,  // a picture attached to the file, not the video
    )

    val video: Stream? get() = streams.firstOrNull { it.kind == "video" && !it.cover }

    val sounds: List<Stream> get() = streams.filter { it.kind == "audio" }

    /** The sound that is to play: the [chosen] track, else the one marked as the default, else the first. */
    fun sound(chosen: Int? = null): Stream? =
        sounds.firstOrNull { it.index == chosen } ?: sounds.firstOrNull { it.default } ?: sounds.firstOrNull()

    companion object {
        /**
         * From ffprobe's report as JSON (its format and its streams); null when that holds no stream. The
         * names in it are the video's own words: they are cut to size here, before they are shown anywhere.
         */
        fun parse(json: String): Probe? = try {
            val root = JSONObject(json)
            val list = root.optJSONArray("streams") ?: return null
            val streams = ArrayList<Stream>()
            for (i in 0 until minOf(list.length(), MAX_STREAMS)) {
                val raw = list.optJSONObject(i) ?: continue
                val index = raw.opt("index") as? Int ?: continue
                val flags = raw.optJSONObject("disposition")
                val tags = HashMap<String, String>()
                raw.optJSONObject("tags")?.let { all -> for (key in all.keys()) tags[key.lowercase()] = all.optString(key) }
                streams += Stream(
                    index = index,
                    kind = raw.optString("codec_type").take(MAX_WORD),
                    codec = shownName(raw.optString("codec_name"), MAX_WORD),
                    channels = raw.optInt("channels", 0).coerceIn(0, 64),
                    pixels = raw.optString("pix_fmt").take(MAX_WORD),
                    profile = shownName(raw.optString("profile"), MAX_WORD),
                    language = shownName(tags["language"].orEmpty(), MAX_WORD),
                    title = shownName(tags["title"].orEmpty(), MAX_TITLE),
                    default = flags?.optInt("default", 0) == 1,
                    forced = flags?.optInt("forced", 0) == 1,
                    cover = flags?.optInt("attached_pic", 0) == 1,
                )
            }
            if (streams.isEmpty()) return null
            val duration = root.optJSONObject("format")?.optString("duration")?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0 } ?: 0.0
            Probe(duration, streams)
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            null  // nested deeper than any report of ffprobe's
        }

        private const val MAX_STREAMS = 200
        private const val MAX_WORD = 32
        private const val MAX_TITLE = 80
    }
}

/** The last few of something, by a key. */
class Recent<T>(private val most: Int) {
    private val kept = LinkedHashMap<String, T>()

    operator fun get(key: String): T? = kept[key]

    operator fun set(key: String, value: T) {
        kept.remove(key)
        kept[key] = value
        while (kept.size > most) kept.remove(kept.keys.first())
    }
}

/**
 * What has to be done to a video before a TV's Cast player plays it, and what its tracks are called. The
 * picture is never converted, only the sound and the kind of file.
 */
object VideoPlan {
    /** What a Cast player plays as it is. */
    private val CONTAINERS = setOf("mkv", "mp4", "m4v", "webm")
    private val VIDEO = setOf("h264", "hevc", "vp8", "vp9", "av1")
    private val AUDIO = setOf("aac", "mp3", "opus", "vorbis", "flac", "ac3", "eac3")

    /** Subtitles that are text. The others are pictures, which cannot be sent to a TV as a track. */
    private val TEXT = setOf("subrip", "srt", "ass", "ssa", "mov_text", "webvtt", "text")

    /** ffmpeg's one-thread AAC encoder is well over twice as quick with its "fast" coder. */
    private val AAC_STEREO = listOf("-c:a", "aac", "-aac_coder", "fast", "-b:a", "192k")

    /** The id of the subtitle track made from the file's stream [index]. */
    const val INSIDE = 2000

    /**
     * Whether a Cast player shows this picture. If not, this app cannot help: it does not convert pictures.
     *
     * Of H.264 such a player shows the kind with 8 bits a colour only. Which kind a file holds is told by its
     * profile ("High 10", "High 4:2:2", "High 4:4:4 Predictive" are the others): the ffprobe inside the app
     * has no video decoder, and without one it names no pixel format.
     */
    fun pictureOk(probe: Probe): Boolean {
        val video = probe.video ?: return true
        if (video.codec !in VIDEO) return false
        if (video.codec != "h264") return true
        val profile = video.profile
        val deep = profile.startsWith("High 10") || "4:2:2" in profile || "4:4:4" in profile
        return !deep && "p10" !in video.pixels
    }

    /**
     * Whether the sound is AAC with more than two channels (5.1). Some TVs' Cast players refuse that: they
     * start the video and give up at once.
     */
    fun surroundAac(probe: Probe, chosen: Int? = null): Boolean =
        probe.sound(chosen)?.let { it.codec == "aac" && it.channels > 2 } == true

    /**
     * The sound track a TV's Cast player starts by itself, where that is certain. Such a player starts the
     * first one it can play, whatever the file marks as its main one: where those are not one and the same
     * track, none is certain (null), and the video is written anew with the wanted sound alone in it.
     */
    private fun byItself(probe: Probe): Probe.Stream? {
        val first = probe.sounds.firstOrNull() ?: return null
        val marked = probe.sounds.firstOrNull { it.default }
        return first.takeIf { it.codec in AUDIO && (marked == null || marked.index == it.index) }
    }

    /** Whether a file of this name is of a kind a Cast player takes. */
    fun castFile(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in CONTAINERS

    /**
     * ffmpeg's arguments (between its input and its output, a Matroska file) that make the video playable
     * by a Cast player; null when it plays as it is. [name]: the file's name, for the kind of file it is.
     * [stereoAac]: the TV in use refuses AAC surround sound. [chosen]: the sound track to keep, when it is
     * not the one a TV would play by itself.
     */
    fun arguments(probe: Probe, name: String, stereoAac: Boolean = false, chosen: Int? = null): List<String>? {
        val video = probe.video ?: return null
        val audio = probe.sound(chosen)
        val toStereo = stereoAac && surroundAac(probe, chosen)
        val audioOk = audio == null || (audio.codec in AUDIO && !toStereo)
        val another = audio != null && probe.sounds.size > 1 && audio.index != byItself(probe)?.index
        val container = castFile(name)
        if (audioOk && container && !another) return null
        val args = mutableListOf("-map", "0:${video.index}", "-c:v", "copy")
        if (audio != null) {
            args += listOf("-map", "0:${audio.index}")
            when {
                audioOk -> args += listOf("-c:a", "copy")
                toStereo -> args += AAC_STEREO + listOf("-ac", "2")  // stereo AAC: what every Cast player plays
                audio.channels > 2 -> {  // surround is kept: every TV that plays Dolby sound plays AC-3
                    args += listOf("-c:a", "ac3", "-b:a", "640k")
                    if (audio.channels > 6) args += listOf("-ac", "6")
                }
                else -> args += AAC_STEREO
            }
        }
        return args + listOf("-sn", "-dn", "-map_chapters", "-1")
    }

    /** The subtitle tracks inside the file, text and picture-based, not yet read ([SubtitleTrack.vtt] is empty). */
    fun subtitles(probe: Probe): List<SubtitleTrack> = probe.streams.filter { it.kind == "subtitle" }.map { stream ->
        val named = stream.language.lowercase()
        // A language this app has no name for is still a language: it keeps its code, so that such a track is
        // never taken for one "in no particular language" and switched on by itself.
        val other = if (Regex("[a-z]{2,3}").matches(named) && named !in setOf("und", "mul", "mis", "zxx")) named else ""
        val language = Languages.of(named, tag = true).ifEmpty { other }.ifEmpty { Languages.of(stream.title) }
        val forced = stream.forced || "forced" in stream.title.lowercase()
        val text = stream.codec in TEXT
        var label = if (language.isNotEmpty()) Languages.name(language) else stream.title.ifEmpty { "Subtitles" }
        if (stream.title.isNotEmpty() && language.isNotEmpty() && !Languages.onlyNames(stream.title, language)) {
            label += " (${stream.title})"
        }
        if (forced && "forced" !in label.lowercase()) label += " (forced)"
        if (!text) label += " - picture-based"
        SubtitleTrack(INSIDE + stream.index, label, language, forced, vtt = "", inside = stream.index, text = text, default = stream.default)
    }

    /**
     * The track to show from the start: the best one in the [wanted] language, else one that names no
     * language; null when every usable track is in some other language (they stay in the menu). A track
     * that only translates the parts spoken in another language ("forced") is never shown by itself: it
     * would stand in for the subtitles of the whole film.
     */
    fun default(tracks: List<SubtitleTrack>, wanted: String): Int? {
        fun rank(track: SubtitleTrack): List<Int> = listOf(
            if (track.language == wanted) 2 else if (track.language.isEmpty()) 1 else 0,
            if (track.inside == null) 1 else 0,
            if (track.default) 1 else 0,
        )
        val order = Comparator<SubtitleTrack> { a, b ->
            rank(a).zip(rank(b)).firstOrNull { it.first != it.second }?.let { it.first - it.second } ?: 0
        }
        val best = tracks.filter { it.text && !it.forced && !it.unreadable }.maxWithOrNull(order) ?: return null
        return best.id.takeIf { rank(best)[0] > 0 }
    }

    /** What a sound track is called in the Sound menu: "English - AC-3 5.1 (Commentary)". */
    fun soundLabel(stream: Probe.Stream, number: Int): String {
        val language = Languages.of(stream.language.lowercase(), tag = true)
        val codec = when (stream.codec) {
            "ac3" -> "AC-3"
            "eac3" -> "E-AC-3"
            "dts" -> "DTS"
            "truehd" -> "TrueHD"
            else -> stream.codec.uppercase()
        }
        val layout = when (stream.channels) {
            0 -> ""
            1 -> " mono"
            2 -> " stereo"
            6 -> " 5.1"
            8 -> " 7.1"
            else -> " ${stream.channels} channels"
        }
        val name = if (language.isNotEmpty()) Languages.name(language) else stream.language.uppercase().ifEmpty { "Track $number" }
        val title = stream.title.takeIf { it.isNotEmpty() && (language.isEmpty() || !Languages.onlyNames(it, language)) }
        return "$name - $codec$layout" + (title?.let { " ($it)" } ?: "")
    }
}
