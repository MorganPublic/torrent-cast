package app.torrentcast.media

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.torrentcast.cast.Links
import app.torrentcast.shownFileName
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/**
 * A file the user chose (through Android's file picker, "Open with" or "Share"): its name and size. Both are
 * what the app that holds the file says of it, and that can be any app: the name is cut to size here, before
 * it is shown, kept or sent anywhere.
 *
 * [held]: the file itself, kept open, for one that another app handed over ("Open with"). Android lets this
 * app read such a file only for as long as the screen it was handed to lives; the queue, and what is on the
 * TV, go on longer than that. What is open stays readable. Nothing here closes it: Android does, once nothing
 * knows the file any more.
 */
data class PickedFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val mimeType: String,
    val modified: Long = 0,
    val held: ParcelFileDescriptor? = null,
) {
    /** Whether it is taken for a torrent file: what it describes is downloaded then, not the file played. */
    val isTorrent: Boolean get() = Links.isTorrentFile(name, mimeType)

    companion object {
        /** Asks the app that holds the file, and waits for as long as that app takes: not on a thread others need. */
        fun describe(context: Context, uri: Uri, hold: Boolean = false): PickedFile {
            val resolver = context.contentResolver
            var name = ""
            var size = -1L
            // Asked on its own: an app that does not know the question may refuse to answer any of it.
            val modified = runCatching {
                resolver.query(uri, arrayOf(MODIFIED), null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use 0L
                    cursor.getColumnIndex(MODIFIED).takeIf { it >= 0 && !cursor.isNull(it) }?.let { cursor.getLong(it) } ?: 0L
                }
            }.getOrNull() ?: 0L
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = cursor.getString(it).orEmpty() }
                        cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let { size = cursor.getLong(it) }
                    }
                }
            }
            if (name.isEmpty()) name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty()
            name = shownFileName(name).ifEmpty { "video" }
            val type = runCatching { resolver.getType(uri) }.getOrNull().orEmpty().take(100)
            return PickedFile(uri, name, size, type, modified, if (hold) open(resolver, uri) else null)
        }

        /** The file, open, when it is one that can be read from any point; else null (it is then opened when needed). */
        private fun open(resolver: ContentResolver, uri: Uri): ParcelFileDescriptor? {
            val opened = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
            val fromAnyPoint = runCatching { Os.lseek(opened.fileDescriptor, 0, OsConstants.SEEK_CUR) }.isSuccess
            if (!fromAnyPoint) runCatching { opened.close() }
            return opened.takeIf { fromAnyPoint }
        }

        /** When a document was last changed, where the app that holds it says (DocumentsContract's column). */
        private const val MODIFIED = "last_modified"
    }
}

/**
 * A video on this device, as the media server reads it: through Android's content resolver, from any point.
 * The type the TV is told comes from the file's ending, else from what the app that holds it says it is, as
 * far as that is taken ([Links.fileType]).
 */
class ContentUriMedia(private val resolver: ContentResolver, private val file: PickedFile) : ServedMedia {
    override val name: String = file.name
    override val contentType: String = Links.fileType(file.name, file.mimeType)
    override val lastModified: Long = 0  // not said to the TV: an app's word for it need not be a time
    // With when it was changed, where that is known: another file under the same name is not taken for this one.
    override val key: String get() = "${file.uri}|$length|${file.modified}"

    override val length: Long by lazy {
        if (file.size >= 0) file.size
        else (file.held?.statSize ?: descriptor().use { it.statSize }).takeIf { it >= 0 }
            ?: throw IOException("the size of ${file.name} is not known")
    }

    private fun descriptor(): ParcelFileDescriptor =
        resolver.openFileDescriptor(file.uri, "r") ?: throw FileNotFoundException("${file.name} can no longer be opened")

    override fun open(offset: Long): InputStream {
        file.held?.let { return Held(it, offset) }
        val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor())
        try {
            if (offset > 0) {
                try {
                    stream.channel.position(offset)
                } catch (_: IOException) {  // not a file that can be read from any point: read up to it
                    var left = offset
                    val buffer = ByteArray(64 * 1024)
                    while (left > 0) {
                        val got = stream.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (got < 0) break
                        left -= got
                    }
                }
            }
            return stream
        } catch (error: Throwable) {
            runCatching { stream.close() }
            throw error
        }
    }

    /** Whether the file can still be opened (the permission to it may have gone with a restart). */
    fun readable(): Boolean = file.held != null || runCatching { descriptor().close() }.isSuccess

    /**
     * Reads a file that is kept open, from a place of its own: several readers (the TV asks for parts of a
     * video side by side) do not move each other's place, and closing one leaves the file open.
     */
    private class Held(private val file: ParcelFileDescriptor, private var position: Long) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            val got = try {
                Os.pread(file.fileDescriptor, buffer, offset, count, position)
            } catch (error: ErrnoException) {
                throw IOException(error.message)
            }
            if (got <= 0) return -1
            position += got
            return got
        }
    }
}
