package app.torrentcast

import java.security.MessageDigest

/**
 * A name that came from somewhere else (a torrent, a device on the network, another app), as it is shown and
 * kept: on one line, without control characters, without the marks that turn the direction of writing around
 * (with those a name can read as something it is not), and no longer than [max] characters.
 */
fun shownName(text: String, max: Int = 200): String {
    val out = StringBuilder(minOf(text.length, max))
    var index = 0
    while (index < text.length) {
        val code = text.codePointAt(index)
        index += Character.charCount(code)
        when {
            turnsText(code) -> continue
            breaksLine(code) -> if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
            else -> {
                if (out.length + Character.charCount(code) > max) break
                out.appendCodePoint(code)
            }
        }
    }
    return out.toString().trim()
}

/**
 * A file's name that came from somewhere else, as [shownName] makes it. When it has to be cut it keeps its
 * ending (".mkv"): what kind of file it is goes by that.
 */
fun shownFileName(text: String, max: Int = 200): String {
    val plain = shownName(text, max)
    if (plain == shownName(text, 2 * max)) return plain  // all of it fits
    val tail = shownName(text.takeLast(24), 24)  // an ending is short, and at the end however long the name is
    val ending = tail.substringAfterLast('.', "").takeIf { '.' in tail && it.length in 1..10 && it.all(Char::isLetterOrDigit) }
        ?: return plain
    return shownName(plain, max - ending.length - 1).trimEnd('.', ' ') + "." + ending
}

/**
 * The paragraphs of a text that was written for a page of fixed width, with a line break every 80 characters:
 * each as one line, for a screen to break where it has to. A blank line ends a paragraph, and so does a line
 * that starts an item of a list. A row of = across the page comes out as "" (a part ends there); other rows of
 * = or - are left out.
 */
fun paragraphs(text: String): List<String> {
    val out = ArrayList<String>()
    val open = StringBuilder()
    fun close() {
        if (open.isNotEmpty()) out += open.toString()
        open.clear()
    }
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        when {
            line.isEmpty() -> close()
            line.length >= 3 && line.all { it == '=' || it == '-' } -> {
                close()
                if (line.length >= 40 && line.all { it == '=' }) out += ""
            }
            LIST_ITEM.containsMatchIn(line) -> {
                close()
                open.append(line)
            }
            else -> {
                if (open.isNotEmpty()) open.append(' ')
                open.append(line)
            }
        }
    }
    close()
    return out
}

/** Bytes as text: two of the signs 0-9 and a-f for each. */
fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** The SHA-256 of [bytes], as text. */
fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

/** How an item of a list starts: "* ", "- ", "1. ", "a) " or "(a) ". */
private val LIST_ITEM = Regex("""^([*+-]|[0-9]{1,2}[.)]|[a-z]\)|\([a-z0-9]{1,3}\)) """)

private fun breaksLine(code: Int): Boolean = when (Character.getType(code)) {
    Character.CONTROL.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> true
    else -> false
}

/** Marks without a shape of their own that reorder or hide what is around them, and halves of a character left alone. */
private fun turnsText(code: Int): Boolean =
    code in 0x202A..0x202E || code in 0x2066..0x2069 || code == 0x200E || code == 0x200F || code == 0x061C || code == 0xFEFF ||
        Character.getType(code) == Character.SURROGATE.toInt()
