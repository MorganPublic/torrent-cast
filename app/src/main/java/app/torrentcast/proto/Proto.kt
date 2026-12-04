package app.torrentcast.proto

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * The part of the protobuf wire format that the Cast channel and the TV-remote protocol use: varints,
 * length-delimited fields and nested messages. Their messages are small and few, so they are written and read
 * by field number here (the numbers are in the comments beside each use) instead of through generated classes.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long): ProtoWriter {
        writeVarint(out, ((field shl 3) or WIRE_VARINT).toLong())
        writeVarint(out, value)
        return this
    }

    /** An int32/enum; a negative one is sign-extended to ten bytes, as protobuf does. */
    fun int(field: Int, value: Int): ProtoWriter = varint(field, value.toLong())

    fun bool(field: Int, value: Boolean): ProtoWriter = varint(field, if (value) 1 else 0)

    fun bytes(field: Int, value: ByteArray): ProtoWriter {
        writeVarint(out, ((field shl 3) or WIRE_BYTES).toLong())
        writeVarint(out, value.size.toLong())
        out.write(value)
        return this
    }

    fun string(field: Int, value: String): ProtoWriter = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun message(field: Int, value: ProtoWriter): ProtoWriter = bytes(field, value.toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()
}

class ProtoException(message: String) : IOException(message)

/** A decoded message: for each field number, the values in the order they came. */
class ProtoMessage private constructor(private val fields: Map<Int, List<Any>>) {

    fun has(field: Int): Boolean = fields.containsKey(field)

    fun long(field: Int, default: Long = 0): Long = (fields[field]?.lastOrNull() as? Long) ?: default

    fun int(field: Int, default: Int = 0): Int = long(field, default.toLong()).toInt()

    fun bool(field: Int): Boolean = long(field) != 0L

    fun bytes(field: Int): ByteArray? = fields[field]?.lastOrNull() as? ByteArray

    fun string(field: Int, default: String = ""): String = bytes(field)?.toString(Charsets.UTF_8) ?: default

    /** The nested message in this field; null when the field is absent or is not a message. */
    fun message(field: Int): ProtoMessage? = bytes(field)?.let { runCatching { parse(it) }.getOrNull() }

    companion object {
        // The messages of these protocols have a dozen fields at most: one made of tens of thousands of tiny
        // ones is not one of them, and would cost far more memory than its bytes.
        private const val MAX_FIELDS = 1024

        fun parse(data: ByteArray): ProtoMessage {
            val fields = LinkedHashMap<Int, MutableList<Any>>()
            var at = 0
            var count = 0

            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    if (at >= data.size) throw ProtoException("a number runs past the end of the message")
                    val byte = data[at++].toInt()
                    result = result or ((byte and 0x7F).toLong() shl shift)
                    if (byte and 0x80 == 0) return result
                    shift += 7
                    if (shift > 63) throw ProtoException("a number is longer than ten bytes")
                }
            }

            fun fixed(size: Int): Long {
                if (at + size > data.size) throw ProtoException("a field runs past the end of the message")
                var result = 0L
                for (index in 0 until size) result = result or ((data[at + index].toLong() and 0xFF) shl (8 * index))
                at += size
                return result
            }

            while (at < data.size) {
                val tag = varint()
                val field = (tag ushr 3).toInt()
                if (field == 0) throw ProtoException("field number 0")
                val value: Any = when ((tag and 7).toInt()) {
                    WIRE_VARINT -> varint()
                    WIRE_FIXED64 -> fixed(8)
                    WIRE_BYTES -> {
                        val size = varint()
                        if (size < 0 || size > data.size - at) throw ProtoException("a field runs past the end of the message")
                        data.copyOfRange(at, at + size.toInt()).also { at += size.toInt() }
                    }
                    WIRE_FIXED32 -> fixed(4)
                    else -> throw ProtoException("wire type ${tag and 7} is not used by these protocols")
                }
                if (++count > MAX_FIELDS) throw ProtoException("more fields than these protocols have")
                fields.getOrPut(field) { ArrayList(1) }.add(value)
            }
            return ProtoMessage(fields)
        }
    }
}

private const val WIRE_VARINT = 0
private const val WIRE_FIXED64 = 1
private const val WIRE_BYTES = 2
private const val WIRE_FIXED32 = 5

fun writeVarint(out: OutputStream, value: Long) {
    var rest = value
    while (true) {
        if (rest and 0x7FL.inv() == 0L) {
            out.write(rest.toInt())
            return
        }
        out.write(((rest and 0x7F) or 0x80).toInt())
        rest = rest ushr 7
    }
}

/** Reads exactly [size] bytes; EOFException when the stream ends first. */
fun InputStream.readExactly(size: Int): ByteArray {
    val buffer = ByteArray(size)
    var filled = 0
    while (filled < size) {
        val got = read(buffer, filled, size - filled)
        if (got < 0) throw EOFException("the connection ended in the middle of a message")
        filled += got
    }
    return buffer
}

/**
 * One message of a stream in which each is preceded by its length as a varint (the TV-remote protocol).
 * Null at a clean end of the stream, between two messages.
 */
fun readDelimited(input: InputStream, limit: Int = 1 shl 16): ByteArray? {
    var size = 0L
    var shift = 0
    var first = true
    while (true) {
        val byte = input.read()
        if (byte < 0) {
            if (first) return null
            throw EOFException("the connection ended in the middle of a message")
        }
        first = false
        size = size or ((byte and 0x7F).toLong() shl shift)
        if (byte and 0x80 == 0) break
        shift += 7
        if (shift > 35) throw ProtoException("a message length that is not one")
    }
    if (size > limit) throw ProtoException("a message of $size bytes: more than is ever sent")
    return input.readExactly(size.toInt())
}

fun writeDelimited(output: OutputStream, message: ByteArray) {
    val framed = ByteArrayOutputStream(message.size + 5)
    writeVarint(framed, message.size.toLong())
    framed.write(message)
    output.write(framed.toByteArray())  // one write: one TLS record, and never half a message from two threads
    output.flush()
}
