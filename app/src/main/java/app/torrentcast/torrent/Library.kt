package app.torrentcast.torrent

import app.torrentcast.cast.Links
import app.torrentcast.media.ServedMedia
import app.torrentcast.media.Subtitles
import app.torrentcast.media.VideoTools
import app.torrentcast.shownFileName
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONArray
import org.json.JSONObject

/** One downloaded (or partly downloaded) video. */
data class LibraryItem(
    val id: String,          // "<torrent>-<number of the file in it>"
    val hash: String,
    val index: Int,
    val name: String,
    val file: File,
    val size: Long,
    val source: String,      // the magnet link it came from; "" for a .torrent file (which is kept beside it)
    val added: Long,
    val updated: Long,
    val completed: Boolean,
    val progress: Double,    // 0..1
    val position: Double,    // where it was last stopped on the TV, in seconds
    val lastPlayed: Long,
    val subtitles: List<File> = emptyList(),  // the torrent's subtitle files that came with it, as written down when it was done
) {
    /** All of it is on the device. */
    val ready: Boolean get() = completed && file.length() == size

    val lastUsed: Long get() = maxOf(added, updated, lastPlayed)

    /** Days until it is removed; null when downloads are kept for good. */
    fun daysLeft(now: Long, keepDays: Int): Int? =
        if (keepDays <= 0) null else (keepDays - (now - lastUsed) / DAY_MS).toInt().coerceAtLeast(0)

    companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}

/**
 * What has been downloaded: a folder per torrent in the downloads folder. In it, the torrent's own files in a
 * folder to themselves ([TorrentEngine.FILES]), and beside that folder a small record for each video: no name
 * that a torrent gives a file can be taken for a record, or stand where one is to be written. A record also
 * says which of the torrent's subtitle files came with its video: no other file in the folder is taken for one.
 * A download is removed [keepDays] days after it was last downloaded to or played.
 */
class Library(val root: File) {
    @Synchronized
    fun list(): List<LibraryItem> {
        val items = ArrayList<LibraryItem>()
        for (folder in root.listFiles().orEmpty()) {
            if (!folder.isDirectory) continue
            for (record in folder.listFiles().orEmpty()) {
                val index = RECORD.matchEntire(record.name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                read(folder, index, record)?.let(items::add)
            }
        }
        return items.sortedByDescending { it.lastUsed }
    }

    private fun read(folder: File, index: Int, record: File): LibraryItem? = runCatching {
        val raw = JSONObject(record.readText(Charsets.UTF_8))
        val path = raw.getString("file")
        val files = File(folder, TorrentEngine.FILES)
        val file = File(files, path)
        // A record edited by hand may name anything: only a file among the torrent's own counts.
        if (!file.canonicalPath.startsWith(files.canonicalPath + File.separator)) return null
        val written = raw.optJSONArray("subtitles")
        val subtitles = (0 until minOf(written?.length() ?: 0, MAX_WRITTEN)).mapNotNull { at ->
            File(files, written!!.optString(at)).takeIf {
                Links.extension(it.name) in Subtitles.EXTENSIONS && it.canonicalPath.startsWith(files.canonicalPath + File.separator)
            }
        }
        LibraryItem(
            id = "${folder.name}-$index",
            hash = folder.name,
            index = index,
            name = shownFileName(raw.optString("name")).ifEmpty { file.name },
            file = file,
            size = raw.getLong("size"),
            source = raw.optString("source"),
            added = raw.optLong("added"),
            updated = raw.optLong("updated"),
            completed = raw.optBoolean("completed"),
            progress = raw.optDouble("progress", 0.0),
            position = raw.optDouble("position", 0.0),
            lastPlayed = raw.optLong("last_played"),
            subtitles = subtitles,
        )
    }.getOrNull()

    fun find(id: String): LibraryItem? = list().firstOrNull { it.id == id }

    /**
     * The record of a download as it stands now: made when it starts, and brought up to date as it goes.
     * False when it could not be written: a download without its record is listed nowhere.
     * [subtitles]: where in the torrent the subtitle files lie that came with it, once that is known (when
     * the download is done); null leaves what was written down before.
     */
    @Synchronized
    fun record(
        hash: String, file: TorrentFile, source: String, progress: Double, completed: Boolean, now: Long,
        subtitles: List<String>? = null,
    ): Boolean {
        val record = File(File(root, hash), "item-${file.index}.json")
        val old = runCatching { JSONObject(record.readText(Charsets.UTF_8)) }.getOrNull()
        val raw = (old ?: JSONObject().put("added", now))
            .put("name", file.name)
            .put("file", file.path)
            .put("size", file.size)
            .put("updated", now)
            .put("progress", progress)
            .put("completed", completed)
        if (source.isNotEmpty()) raw.put("source", source)
        if (subtitles != null) raw.put("subtitles", JSONArray(subtitles))
        return write(record, raw)
    }

    /** Where it was stopped on the TV (0 when it played to its end). */
    @Synchronized
    fun played(id: String, position: Double, now: Long) {
        val item = find(id) ?: return
        val record = File(File(root, item.hash), "item-${item.index}.json")
        val raw = runCatching { JSONObject(record.readText(Charsets.UTF_8)) }.getOrNull() ?: return
        write(record, raw.put("position", position).put("last_played", now))
    }

    private fun write(record: File, raw: JSONObject): Boolean = runCatching {
        record.parentFile?.mkdirs()
        val work = File(record.path + ".tmp")
        work.writeText(raw.toString(2), Charsets.UTF_8)
        if (work.renameTo(record)) return true
        record.delete()
        if (work.renameTo(record)) return true
        work.delete()
        false
    }.getOrDefault(false)

    /**
     * Removes a video, and the subtitle files that came with it (but for one that another video of the
     * torrent has as well); its torrent's folder goes with the last video in it.
     */
    @Synchronized
    fun delete(item: LibraryItem) {
        val folder = File(root, item.hash)
        File(folder, "item-${item.index}.json").delete()
        item.file.delete()
        val others = folder.listFiles().orEmpty().any { RECORD.matches(it.name) }
        if (!others) {
            remove(folder)
        } else {
            val shared = list().filter { it.hash == item.hash }.flatMap { it.subtitles }.map { it.path }.toSet()
            for (file in item.subtitles) if (file.path !in shared) file.delete()
        }
    }

    /** Removes a folder with all that is in it. A link in it goes as a link: what it points at is left alone. */
    private fun remove(folder: File) {
        runCatching {
            Files.walkFileTree(folder.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, error: IOException): FileVisitResult = FileVisitResult.CONTINUE

                override fun postVisitDirectory(directory: Path, error: IOException?): FileVisitResult {
                    runCatching { Files.deleteIfExists(directory) }
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    /**
     * Removes the folders no video was ever chosen from (a torrent that was dropped at "Which video?", or
     * before it was found): they are listed nowhere, so they go a day after they were last written to.
     */
    @Synchronized
    private fun sweep(now: Long, busy: Set<String>) {
        for (folder in root.listFiles().orEmpty()) {
            if (!folder.isDirectory || folder.name in busy) continue
            val chosen = folder.listFiles().orEmpty().any { RECORD.matches(it.name) }
            if (!chosen && now - folder.lastModified() > LibraryItem.DAY_MS) remove(folder)
        }
    }

    /** Removes what has not been used for [keepDays] days (0: no download is removed), except [busy]. */
    fun purge(now: Long, keepDays: Int, busy: Set<String>): Int {
        sweep(now, busy)
        if (keepDays <= 0) return 0
        val old = list().filter { it.id !in busy && it.hash !in busy && now - it.lastUsed > keepDays * LibraryItem.DAY_MS }
        old.forEach(::delete)
        return old.size
    }

    /**
     * The subtitle files that came with a downloaded video: the ones written down for it when its download
     * was done, each of which had arrived whole then (see [TorrentEngine.subtitlesFor] for which of a
     * torrent's files those are, and how much of them). Nothing else that lies in the folder is taken for
     * one: not what another video of the torrent left there, and not a file that never arrived whole. Plain
     * files among the torrent's own only: a link is not followed, and so nothing outside the torrent's folder
     * is ever read as a subtitle file.
     */
    fun subtitlesBeside(item: LibraryItem): List<File> {
        var bytes = 0L
        return item.subtitles.filter { file ->
            val size = runCatching {
                if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) file.length() else 0L
            }.getOrDefault(0L)
            val fits = size in 1..VideoTools.MAX_SUBTITLES && bytes + size <= VideoTools.MAX_ALL_SUBTITLES
            if (fits) bytes += size
            fits
        }
    }

    companion object {
        private val RECORD = Regex("""item-(\d+)\.json""")
        private const val MAX_WRITTEN = 32  // subtitle files read out of one record: more than are ever written down
    }
}

/** A finished download, as the TV's player reads it. */
class FileMedia(private val file: File) : ServedMedia {
    override val name: String = file.name
    override val contentType: String = Links.contentTypeByName(file.name) ?: "video/mp4"
    override val length: Long = file.length()
    override val lastModified: Long = file.lastModified()

    override fun open(offset: Long): InputStream {
        val stream = FileInputStream(file)
        try {
            stream.channel.position(offset)
            return stream
        } catch (error: Throwable) {
            runCatching { stream.close() }
            throw error
        }
    }
}
