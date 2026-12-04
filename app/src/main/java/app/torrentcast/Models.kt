package app.torrentcast

import app.torrentcast.media.PickedFile
import app.torrentcast.media.ServedMedia

/** The colour of a status dot. */
enum class Dot { GREEN, RED, AMBER, GREY }

data class StatusLine(val dot: Dot, val text: String)

enum class RemoteLinkState { NO_ADDRESS, UNPAIRED, CONNECTING, CONNECTED, OFFLINE }

/** What is on the TV, for the "Now playing" box. */
data class NowPlaying(
    val title: String = "Nothing playing",
    val state: String = "",          // "Playing", "Paused", "Buffering"; "" when nothing is
    val app: String = "",            // the TV app it plays in, when the TV says
    val idle: Boolean = true,
    val playing: Boolean = false,
    val duration: Double? = null,
    val positionBase: Double = 0.0,
    val stampMs: Long = 0,
    val rate: Double = 1.0,
) {
    fun position(nowMs: Long): Double {
        var position = positionBase
        if (playing) position += (nowMs - stampMs) / 1000.0 * rate
        position = position.coerceAtLeast(0.0)
        return duration?.let { position.coerceAtMost(it) } ?: position
    }
}

data class VolumeState(val percent: Int? = null, val muted: Boolean = false, val busy: Boolean = false)

/** A subtitle track of the video that is being cast: WebVTT text, served to the TV for as long as it plays. */
data class SubtitleTrack(
    val id: Int,
    val label: String,
    val language: String,   // a Languages code, "" when the name says none
    val forced: Boolean,
    val vtt: String,            // empty for a track inside the video that has not been read out of it yet
    val inside: Int? = null,    // a track inside the video file: its stream there
    val text: Boolean = true,   // false: picture-based subtitles, which cannot be sent to a TV
    val default: Boolean = false,
    val unreadable: Boolean = false,  // a track inside the video that could not be read out of it
)

/**
 * Which player on the TV a video is given to: the TV's own Cast player, or Kodi (an app on the TV that plays
 * a video as it is). A YouTube link goes to the TV's YouTube app either way.
 */
enum class Player(val label: String) { CAST("Cast"), KODI("Kodi") }

enum class ItemKind { FILE, LINK, YOUTUBE, DOWNLOAD }

/** Something to play: in the queue, or on the TV now. */
data class QueueItem(
    val id: Long,
    val label: String,
    val kind: ItemKind,
    val target: String,                 // a link; for a file, its content address as text
    val file: PickedFile? = null,
    val tracks: List<SubtitleTrack> = emptyList(),
    val local: ServedMedia? = null,     // a download: the video itself, as this device serves it
    val libraryId: String? = null,      // a download: its place under Downloads
    val sound: Int? = null,             // the sound track chosen in the Sound menu: its stream in the file
    val looked: Boolean = false,        // the tracks inside the file have been listed (in [tracks])
    val stereoTry: Boolean = false,     // being cast once more, as stereo, after the TV refused its surround sound
)

/** One sound track inside the video, for the Sound menu. */
data class SoundTrack(val index: Int, val label: String)

/** What the Sound menu shows: nothing unless the video has more than one sound track. */
data class SoundMenu(
    val tracks: List<SoundTrack> = emptyList(),
    val active: Int? = null,
    val note: String = "",  // what choosing another track costs, when it costs something
) {
    companion object {
        const val AGAIN = "Another sound track means the video is prepared again for the TV, which takes a while " +
            "for a long one. It then carries on from where it was."
    }
}

/** What "Cast to TV" and "Add to queue" are given: what is in the box. */
sealed interface Source {
    data class Text(val text: String) : Source
    data class File(val file: PickedFile) : Source
}

/** What the Subtitles menu shows. */
data class SubtitleMenu(
    val enabled: Boolean = false,       // whether a track can be picked or added now
    val note: String = NOTHING_PLAYING,
    val tracks: List<SubtitleTrack> = emptyList(),
    val active: Int? = null,
) {
    val button: String
        get() {
            val shown = tracks.firstOrNull { it.id == active } ?: return "Subtitles: off"
            val name = shown.label.substringBefore(" - ")
            return "Subtitles: " + if (name.length > 24) name.take(23) + "…" else name
        }

    companion object {
        const val NOTHING_PLAYING = "Nothing is playing. Subtitles are listed here once a video is on the TV."
        const val WEB = "Subtitles for web videos come from the site (the TV app shows them, if it has any)"
        const val NONE = "No subtitles yet for this video. Choose a subtitle file to add one."
        const val KODI_OPENING = "Subtitles are listed here once Kodi has opened the video."
    }
}

sealed interface PairingState {
    data object Idle : PairingState
    data object Starting : PairingState
    /** [tries]: codes that were turned away on this device: each is a new state, so that the screen shows it. */
    data class Code(val tvName: String, val wrong: Boolean, val tries: Int = 0) : PairingState
    data object Checking : PairingState
}

data class Message(val text: String = "", val error: Boolean = false, val serial: Long = 0)

enum class Transport(val label: String, val key: String) {
    REWIND("Back 30 s", "MEDIA_REWIND"),
    TOGGLE("Play/Pause", "MEDIA_PLAY_PAUSE"),
    FORWARD("Forward 30 s", "MEDIA_FAST_FORWARD"),
    STOP("Stop", "MEDIA_STOP"),
}

fun formatTime(seconds: Double?): String {
    if (seconds == null || seconds.isNaN() || seconds < 0) return "--:--"
    val whole = seconds.toLong()
    val hours = whole / 3600
    val minutes = whole / 60 % 60
    val secs = whole % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, secs) else "%d:%02d".format(minutes, secs)
}
