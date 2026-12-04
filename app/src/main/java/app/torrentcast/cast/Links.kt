package app.torrentcast.cast

import app.torrentcast.shownName
import java.net.URLDecoder

/** What kinds of thing can be put in the box, and how each is recognised. */
object Links {
    /** Content types by file ending, as the TV is told them, plus the two streaming playlist kinds its player takes. */
    val MIME: Map<String, String> = mapOf(
        "mkv" to "video/x-matroska", "mp4" to "video/mp4", "m4v" to "video/mp4", "webm" to "video/webm",
        "mov" to "video/mp4", "mp3" to "audio/mp3", "m4a" to "audio/mp4", "flac" to "audio/flac",
        "ogg" to "audio/ogg", "opus" to "audio/ogg", "wav" to "audio/wav", "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp",
        "m3u8" to "application/x-mpegURL", "mpd" to "application/dash+xml",
    )

    /** The two kinds among those that are a list of addresses, which the TV's player fetches one by one. */
    private val LISTS = setOf("application/x-mpegURL", "application/dash+xml")

    // What another app may call a file of its own for the TV to be told so (see [fileType]): a video, a piece
    // of music or a picture as such. None of the kinds that a player (the TV's own, or Kodi) takes for a list
    // of addresses is among them; for Kodi those include the Windows Media and RealAudio types.
    private val SAID = MIME.values.filter { it !in LISTS }.toSet() + setOf(
        "audio/mpeg", "audio/aac", "audio/x-wav", "audio/x-flac", "audio/x-m4a", "audio/webm", "audio/opus", "audio/3gpp",
        "video/quicktime", "video/3gpp", "video/x-m4v", "video/mpeg", "video/mp2t", "video/x-msvideo", "video/avi", "video/x-flv",
        "image/bmp", "image/heic", "image/heif", "image/avif",
    )

    // Endings of videos and music that have no entry in MIME (a TV's own player does not take them as they are).
    private val OTHER_MEDIA = setOf("avi", "ts", "m2ts", "mts", "mpg", "mpeg", "wmv", "flv", "3gp", "vob", "divx", "aac", "wma", "mka", "oga", "aiff")

    /** Endings that Kodi reads as a list of addresses to fetch, whatever is in the file. */
    val KODI_LISTS: Set<String> = setOf("m3u", "strm", "pls", "b4s", "wpl", "asx", "ram", "url", "pxml", "xspf")

    private val URL = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*)://([^/?#]*)([^?#]*)(?:\?([^#]*))?(?:#(.*))?$""")

    data class Parts(val scheme: String, val host: String, val path: String, val query: String)

    fun split(link: String): Parts? {
        val match = URL.matchEntire(link.trim()) ?: return null
        val authority = match.groupValues[2].substringAfterLast('@')
        val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
        return Parts(match.groupValues[1].lowercase(), host.lowercase(), match.groupValues[3], match.groupValues[4])
    }

    fun queryValue(query: String, name: String): String? {
        for (pair in query.split('&')) {
            val key = pair.substringBefore('=')
            if (key == name) return decode(pair.substringAfter('=', ""))
        }
        return null
    }

    fun decode(text: String): String = try {
        URLDecoder.decode(text, "UTF-8")
    } catch (_: IllegalArgumentException) {
        text
    }

    fun isWebLink(text: String): Boolean = split(text)?.let { it.scheme == "http" || it.scheme == "https" } == true

    /** A magnet link, a link to a .torrent file, or a bare info-hash: something only a torrent download can play. */
    fun isTorrentSource(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.startsWith("magnet:", ignoreCase = true)) return true
        if (Regex("^[0-9A-Fa-f]{40}$").matches(trimmed)) return true
        val path = split(trimmed)?.path ?: trimmed
        return path.endsWith(".torrent", ignoreCase = true)
    }

    /** The name a torrent link gives itself (dn=), for the queue: whoever made the link chose it. */
    fun torrentLabel(text: String): String {
        val name = Regex("[?&]dn=([^&]+)").find(text)?.groupValues?.get(1)?.let { shownName(decode(it)) }?.takeIf { it.isNotEmpty() }
        return name ?: if (text.startsWith("magnet:", ignoreCase = true)) "Torrent" else shownName(lastSegment(text)).ifEmpty { "Torrent" }
    }

    fun lastSegment(link: String): String {
        val path = split(link)?.path ?: link
        return decode(path.trimEnd('/').substringAfterLast('/'))
    }

    fun extension(nameOrLink: String): String {
        val name = (split(nameOrLink)?.path ?: nameOrLink).substringAfterLast('/')
        return name.substringAfterLast('.', "").lowercase()
    }

    /** The content type a link's ending promises; null when it has none that says. */
    fun contentTypeByName(nameOrLink: String): String? = MIME[extension(nameOrLink)]

    /**
     * The ending of a file's name, as a player sees it at the end of the file's link. A name is not read as a
     * link here: "#" and "?" are part of it, and so is all that comes before them.
     */
    fun fileEnding(name: String): String = name.trim('.', ' ').substringAfterLast('.', "").lowercase()

    /** The content type the ending of a file's name promises; null when it has none that says. */
    fun contentTypeOfFile(name: String): String? = MIME[fileEnding(name)]

    /** Whether a content type is one of the kinds that are a list of addresses for a player to fetch. */
    fun isListType(contentType: String): Boolean = LISTS.any { it.equals(contentType, ignoreCase = true) }

    /**
     * The type the TV is told a file from this device is. [said]: what the app that holds the file calls it.
     *
     * By the ending of its name first, which is what the user sees. Then by the other app's word, when that
     * is plainly a video, a piece of music or a picture. A list of addresses (a streaming playlist) only by
     * the file's own name: on another app's word, what stands under a video's name would have the TV fetch
     * whatever addresses it holds.
     */
    fun fileType(name: String, said: String): String {
        contentTypeOfFile(name)?.let { return it }
        val type = said.substringBefore(';').trim().lowercase()
        return type.takeIf { it in SAID } ?: "video/mp4"
    }

    /**
     * Whether a file from this device is taken for a torrent file. By its name; or by what the app that holds
     * it calls it, when its name does not end as a video, a piece of music or a picture does. What stands
     * under a video's name is played as one: no download starts where the user asked for a video.
     */
    fun isTorrentFile(name: String, said: String): Boolean {
        val ending = fileEnding(name)
        if (ending == "torrent") return true
        return said.substringBefore(';').trim().equals("application/x-bittorrent", ignoreCase = true) &&
            ending !in MIME && ending !in OTHER_MEDIA
    }

    /** Whether the TV's own player can be handed a link of this content type as it is. */
    fun isPlayableType(contentType: String): Boolean {
        val type = contentType.substringBefore(';').trim().lowercase()
        return type.startsWith("video/") || type.startsWith("audio/") || type.startsWith("image/") ||
            type == "application/x-mpegurl" || type == "application/vnd.apple.mpegurl" || type == "application/dash+xml"
    }

    // ------------------------------------------------------------------ YouTube

    data class YouTube(val videoId: String, val listId: String, val startSeconds: Int)

    private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{6,}$")

    /** The video (and playlist, and starting point) a YouTube link names; null for any other link. */
    fun youTube(link: String): YouTube? {
        val parts = split(link) ?: return null
        if (parts.scheme != "http" && parts.scheme != "https") return null
        val host = parts.host.removePrefix("www.").removePrefix("m.").removePrefix("music.")
        val segments = parts.path.trim('/').split('/')
        val video = when {
            host == "youtu.be" -> segments.firstOrNull().orEmpty()
            host == "youtube.com" || host == "youtube-nocookie.com" -> when (segments.firstOrNull()) {
                "watch" -> queryValue(parts.query, "v").orEmpty()
                "shorts", "live", "embed", "v" -> segments.getOrNull(1).orEmpty()
                else -> ""
            }
            else -> return null
        }
        if (!VIDEO_ID.matches(video)) return null
        val start = queryValue(parts.query, "t") ?: queryValue(parts.query, "start") ?: ""
        return YouTube(video, queryValue(parts.query, "list").orEmpty(), seconds(start))
    }

    /** "90", "90s", "1m30s", "1h2m3s" -> seconds; 0 for anything else. */
    fun seconds(text: String): Int {
        if (text.isEmpty()) return 0
        text.toIntOrNull()?.let { return it.coerceAtLeast(0) }
        val match = Regex("^(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?$").matchEntire(text) ?: return 0
        val (hours, minutes, secs) = match.destructured
        return (hours.toIntOrNull() ?: 0) * 3600 + (minutes.toIntOrNull() ?: 0) * 60 + (secs.toIntOrNull() ?: 0)
    }

    /**
     * For "Open in TV app": YouTube's short and share links rewritten to the watch link the TV's app opens
     * directly. Any other link, or an app id, is passed on as it is.
     */
    fun forTvApp(link: String): String {
        val parts = split(link) ?: return link
        val host = parts.host.removePrefix("www.").removePrefix("m.")
        val segments = parts.path.trim('/').split('/')
        val video = when {
            host == "youtu.be" -> segments.firstOrNull().orEmpty()
            host.endsWith("youtube.com") && segments.size >= 2 && segments[0] in setOf("shorts", "live", "embed") -> segments[1]
            else -> ""
        }
        if (video.isEmpty()) return link
        val start = queryValue(parts.query, "t").orEmpty()
        return "https://www.youtube.com/watch?v=$video" + if (start.isNotEmpty()) "&t=$start" else ""
    }
}
