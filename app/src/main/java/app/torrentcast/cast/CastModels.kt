package app.torrentcast.cast

import app.torrentcast.shownName
import org.json.JSONObject

const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
const val NS_YOUTUBE = "urn:x-cast:com.google.youtube.mdx"

const val CAST_PORT = 8009

const val APP_MEDIA_RECEIVER = "CC1AD845"  // the Default Media Receiver: plays a link it is given
const val APP_YOUTUBE = "233637DE"

const val SENDER_ID = "sender-0"
const val PLATFORM_ID = "receiver-0"  // the device itself; an app on it has a transport id of its own

/** The app that is open on the TV, as the TV reports it. */
data class CastApp(
    val appId: String,
    val displayName: String,
    val sessionId: String,
    val transportId: String,
    val statusText: String,
    val namespaces: Set<String>,
    val isIdleScreen: Boolean,
)

data class ReceiverStatus(val volumeLevel: Double?, val muted: Boolean, val app: CastApp?) {
    companion object {
        fun parse(status: JSONObject?): ReceiverStatus {
            val volume = status?.optJSONObject("volume")
            val level = volume?.optDouble("level", Double.NaN)?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
            val first = status?.optJSONArray("applications")?.optJSONObject(0)
            val app = first?.let {
                val names = HashSet<String>()
                val listed = it.optJSONArray("namespaces")
                if (listed != null) {
                    for (index in 0 until listed.length()) {
                        listed.optJSONObject(index)?.optString("name")?.takeIf(String::isNotEmpty)?.let(names::add)
                    }
                }
                CastApp(
                    appId = it.optString("appId"),
                    displayName = shownName(it.optString("displayName"), MAX_SHOWN),
                    sessionId = it.optString("sessionId").takeIf { id -> id.length <= MAX_ID }.orEmpty(),
                    // One of a length that no TV gives is none: nothing is sent to it, and nothing is kept of it.
                    transportId = it.optString("transportId").takeIf { id -> id.length <= MAX_ID }.orEmpty(),
                    statusText = shownName(it.optString("statusText"), MAX_SHOWN),
                    namespaces = names,
                    isIdleScreen = it.optBoolean("isIdleScreen", false),
                )
            }
            return ReceiverStatus(level, volume?.optBoolean("muted", false) ?: false, app)
        }
    }
}

data class MediaTrack(val id: Int, val type: String, val name: String, val language: String)

/** What the TV's player says about the video that is on. */
data class MediaStatus(
    val mediaSessionId: Int,
    val playerState: String,        // PLAYING, PAUSED, BUFFERING, IDLE
    val idleReason: String,         // FINISHED, CANCELLED, INTERRUPTED, ERROR; "" when not idle or not said
    val currentTime: Double,
    val stampMs: Long,              // when currentTime was true, on the clock handed to parse()
    val playbackRate: Double,
    val duration: Double?,
    val contentId: String,
    val contentType: String,
    val title: String,
    val activeTrackIds: List<Int>,
    val tracks: List<MediaTrack>,
) {
    val active: Boolean get() = playerState == "PLAYING" || playerState == "PAUSED" || playerState == "BUFFERING"

    /** Where playback is at [nowMs]: the TV reports a position now and then, and in between it moves on. */
    fun position(nowMs: Long): Double {
        var position = currentTime
        if (playerState == "PLAYING") position += (nowMs - stampMs) / 1000.0 * playbackRate
        position = position.coerceAtLeast(0.0)
        return duration?.takeIf { it > 0 }?.let { position.coerceAtMost(it) } ?: position
    }

    companion object {
        /**
         * One entry of a MEDIA_STATUS. The TV names the video (its link, title, tracks) only when that changes:
         * an entry without it, for the session that [previous] describes, is about the same video.
         */
        fun parse(entry: JSONObject, previous: MediaStatus?, nowMs: Long): MediaStatus {
            val session = entry.optInt("mediaSessionId", 0)
            val same = previous?.takeIf { it.mediaSessionId == session }
            val media = entry.optJSONObject("media")
            val tracks = ArrayList<MediaTrack>()
            val listed = media?.optJSONArray("tracks")
            if (listed != null) {
                for (index in 0 until listed.length()) {
                    val track = listed.optJSONObject(index) ?: continue
                    tracks += MediaTrack(
                        id = track.optInt("trackId", -1),
                        type = track.optString("type"),
                        name = shownName(track.optString("name"), MAX_SHOWN),
                        language = shownName(track.optString("language"), MAX_SHOWN),
                    )
                    if (tracks.size >= MAX_TRACKS) break
                }
            }
            val active = ArrayList<Int>()
            val activeIds = entry.optJSONArray("activeTrackIds")
            if (activeIds != null) {
                for (index in 0 until activeIds.length()) active += activeIds.optInt(index, -1)
            }
            // Numbers that no video has (a TV could write any) are none: they would end up on the screen, where
            // one beyond all measure cannot be drawn, and in the commands that are sent back.
            val duration = media?.optDouble("duration", Double.NaN)?.takeIf { it.isFinite() && it > 0 && it <= MAX_SECONDS }
            val metadata = media?.optJSONObject("metadata")
            return MediaStatus(
                mediaSessionId = session,
                playerState = entry.optString("playerState", "UNKNOWN"),
                idleReason = entry.optString("idleReason", ""),
                currentTime = entry.optDouble("currentTime", 0.0).let { if (it.isFinite()) it.coerceIn(0.0, MAX_SECONDS) else 0.0 },
                stampMs = nowMs,
                playbackRate = entry.optDouble("playbackRate", 1.0).let { if (it.isFinite() && it > 0 && it <= MAX_RATE) it else 1.0 },
                duration = if (media != null) duration else same?.duration,
                contentId = if (media != null) media.optString("contentId") else same?.contentId ?: "",
                contentType = if (media != null) media.optString("contentType") else same?.contentType ?: "",
                title = if (media != null) shownName(metadata?.optString("title").orEmpty()) else same?.title ?: "",
                activeTrackIds = if (activeIds != null) active else same?.activeTrackIds ?: emptyList(),
                tracks = if (media != null) tracks else same?.tracks ?: emptyList(),
            )
        }
    }
}

private const val MAX_SHOWN = 120  // of a name the TV gives, on the screen
private const val MAX_TRACKS = 200
internal const val MAX_ID = 256         // of an app's session or transport on the TV; the ones TVs give are some 40 letters
private const val MAX_SECONDS = 1.0e10  // of a place in a video, or its length: beyond any video, and still a number that can be drawn
private const val MAX_RATE = 16.0       // of a speed a video plays at

/** A subtitle track named in a load: the TV fetches [url] (WebVTT) itself. */
data class LoadTrack(val id: Int, val url: String, val name: String, val language: String)

data class LoadRequest(
    val contentId: String,
    val contentType: String,
    val title: String = "",
    val startAt: Double = 0.0,
    val tracks: List<LoadTrack> = emptyList(),
    val activeTrackId: Int? = null,
    val live: Boolean = false,
) {
    /** The LOAD message, written out in full: every track named at once, and the one to show from the start with them. */
    fun toJson(sessionId: String): JSONObject {
        val media = JSONObject()
            .put("contentId", contentId)
            .put("streamType", if (live) "LIVE" else "BUFFERED")
            .put("contentType", contentType)
            .put("metadata", if (title.isEmpty()) JSONObject() else JSONObject().put("metadataType", 0).put("title", title))
        if (tracks.isNotEmpty()) {
            val list = org.json.JSONArray()
            for (track in tracks) {
                list.put(
                    JSONObject()
                        .put("trackId", track.id)
                        .put("trackContentId", track.url)
                        .put("trackContentType", "text/vtt")
                        .put("type", "TEXT")
                        .put("subtype", "SUBTITLES")
                        .put("language", track.language)
                        .put("name", track.name)
                )
            }
            media.put("tracks", list)
            media.put(
                "textTrackStyle",
                JSONObject()
                    .put("backgroundColor", "#00000000")
                    .put("edgeType", "OUTLINE")
                    .put("edgeColor", "#000000FF")
                    .put("foregroundColor", "#FFFFFFFF")
            )
        }
        val message = JSONObject()
            .put("type", "LOAD")
            .put("media", media)
            .put("autoplay", true)
            .put("customData", JSONObject())
            .put("sessionId", sessionId)
        if (startAt >= 1) message.put("currentTime", startAt)
        if (activeTrackId != null) message.put("activeTrackIds", org.json.JSONArray().put(activeTrackId))
        return message
    }
}
