package app.torrentcast.media

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Locale

/**
 * Subtitle files made into what a TV takes: UTF-8 WebVTT.
 *
 * A subtitle file comes from anywhere (a torrent brings its own), so nothing of one is passed on as it is.
 * What is written is this app's own WebVTT: each line's times and words and no more. No styles, regions or
 * notes, only the few tags a TV's player knows, and no line that a player would take for the start of
 * another. Reading a file takes time in step with its size, whatever is in it: there is no pattern here
 * that a line written for the purpose can keep busy. And what comes of one file is held to what a film's
 * subtitles are, many times over: a file can be made so that it grows when it is rewritten.
 */
object Subtitles {
    val EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")

    /** A line longer than this is no subtitle line, and is left out. */
    private const val MAX_LINE = 4000

    /** What is kept of one file: its first so many subtitles, and so many characters of their words. The rest is left out. */
    private const val MAX_CUES = 100_000
    private const val MAX_TEXT = 3 * 1024 * 1024

    /** One subtitle: when it shows (thousandths of a second), where (WebVTT's own words for that), and its lines. */
    private class Cue(val start: Long, val end: Long, val settings: String, val lines: List<String>)

    /**
     * The text of a subtitle file: UTF-16 only when its byte-order mark says so (it would "decode" almost
     * anything), then UTF-8, then the older code page that files in [language] (a code of [Languages]) were
     * mostly saved in. A file says nowhere which one it is in: without a language, or for one that has none
     * of its own, it is the Western European one. Lines end with a line feed, however the file ended them.
     */
    fun decode(raw: ByteArray, language: String = ""): String {
        val utf16 = raw.size >= 2 && ((raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) ||
            (raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()))
        val text = (if (utf16) strict(raw, Charsets.UTF_16) else null)
            ?: strict(raw, Charsets.UTF_8)
            ?: nearlyUtf8(raw)
            ?: String(raw, older(language))
        return text.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n')
    }

    /**
     * UTF-8 with a stray byte here and there (files that were put together from several get those): read as
     * UTF-8 all the same, the stray bytes as the sign for one that cannot be read. Null for anything else: in
     * an older code page hardly two bytes in a row happen to be a UTF-8 letter.
     */
    private fun nearlyUtf8(raw: ByteArray): String? {
        var good = 0
        var bad = 0
        var at = 0
        while (at < raw.size) {
            val lead = raw[at].toInt() and 0xFF
            if (lead < 0x80) {
                at++
                continue
            }
            val more = when (lead) {
                in 0xC2..0xDF -> 1
                in 0xE0..0xEF -> 2
                in 0xF0..0xF4 -> 3
                else -> 0
            }
            var following = 0
            while (following < more && at + 1 + following < raw.size && (raw[at + 1 + following].toInt() and 0xC0) == 0x80) following++
            if (more > 0 && following == more) {
                good++
                at += more + 1
            } else {
                bad++
                at++
            }
        }
        return if (good >= 8 && bad <= good / 20) String(raw, Charsets.UTF_8) else null
    }

    /** The code page that subtitle files in a language were mostly saved in before UTF-8. */
    private fun older(language: String): Charset {
        val name = when (language) {
            "rus", "ukr", "bul" -> "windows-1251"
            "pol", "cze", "hun", "rum", "hrv", "srp" -> "windows-1250"
            "gre" -> "windows-1253"
            "tur" -> "windows-1254"
            "heb" -> "windows-1255"
            "ara", "per" -> "windows-1256"
            "tha" -> "windows-874"
            "vie" -> "windows-1258"
            "chi" -> "GB18030"
            "jpn" -> "Shift_JIS"
            "kor" -> "EUC-KR"
            else -> WESTERN
        }
        // Not every device knows every one of them.
        return runCatching { Charset.forName(name) }.getOrElse { Charset.forName(WESTERN) }
    }

    private const val WESTERN = "windows-1252"

    private fun strict(raw: ByteArray, charset: Charset): String? = try {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(raw)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    /** WebVTT for a subtitle file of this name; null when nothing in it is a subtitle line. [language]: see [decode]. */
    fun toVtt(fileName: String, raw: ByteArray, language: String = ""): String? {
        val text = decode(raw, language)
        val cues = when (fileName.substringAfterLast('.', "").lowercase()) {
            "ass", "ssa" -> assCues(text)
            else -> cues(text)  // SubRip and WebVTT are laid out alike
        }
        return if (cues.isEmpty()) null else write(cues)
    }

    private fun write(cues: List<Cue>): String {
        val out = StringBuilder("WEBVTT\n\n")
        for (cue in cues) {
            out.append(vttTime(cue.start)).append(" --> ").append(vttTime(cue.end))
            if (cue.settings.isNotEmpty()) out.append(' ').append(cue.settings)
            out.append('\n')
            for (line in cue.lines) out.append(line).append('\n')
            out.append('\n')
        }
        return out.toString()
    }

    // With the digits 0 to 9 whatever the device's language is: a time in another script's digits is no time to a player.
    private fun vttTime(millis: Long): String =
        String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", millis / 3_600_000, millis / 60_000 % 60, millis / 1000 % 60, millis % 1000)

    // ------------------------------------------------------------------ SubRip and WebVTT

    /**
     * The subtitles of a SubRip or WebVTT text. A line with times in it begins one, an empty line ends it;
     * whatever stands outside one (numbers, names, a WebVTT file's header, notes and styles) is left out.
     */
    private fun cues(text: String): List<Cue> {
        val cues = ArrayList<Cue>()
        var timing: Timing? = null
        var lines = ArrayList<String>()
        fun close() {
            val open = timing ?: return
            if (lines.isNotEmpty()) cues += Cue(open.start, open.end, open.settings, lines)
            timing = null
            lines = ArrayList()
        }
        var kept = 0
        for (raw in text.lineSequence()) {
            if (cues.size >= MAX_CUES || kept > MAX_TEXT) break
            if (raw.length > MAX_LINE) continue
            if (raw.isBlank()) {
                close()
                continue
            }
            val next = if ("-->" in raw) timing(raw) else null
            if (next != null) {
                close()
                timing = next
            } else if (timing != null) {
                val words = words(positions(raw.trimEnd()))
                if (words.isNotBlank()) {
                    lines += words
                    kept += words.length
                }
            }
        }
        close()
        return cues
    }

    private class Timing(val start: Long, val end: Long, val settings: String)

    /** "0:00:01,000 --> 0:00:02,500" and what WebVTT may add after it; null when the line is no such thing. */
    private fun timing(line: String): Timing? {
        val arrow = line.indexOf("-->")
        val start = time(line.substring(0, arrow).trim(), TIME) ?: return null
        val rest = line.substring(arrow + 3).trim().split(' ', '\t').filter { it.isNotEmpty() }
        val end = time(rest.firstOrNull().orEmpty(), TIME) ?: return null
        if (end <= start) return null
        val settings = rest.drop(1).filter { SETTING.matches(it) }.take(5).joinToString(" ")
        return Timing(start, end, settings)
    }

    // Each with its lengths written out: none of them can be kept trying on a line made for that.
    private val TIME = Regex("""(?:(\d{1,3}):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})""")
    private val ASS_TIME = Regex("""(\d{1,3}):(\d{1,2}):(\d{1,2})[.:](\d{1,3})""")
    private val SETTING = Regex("""(?:vertical|line|position|size|align):[A-Za-z0-9%,.\-]{1,16}""")

    /** A time in thousandths of a second; null when it is not one, or not one a film has (99 hours at most). */
    private fun time(text: String, shape: Regex): Long? {
        if (text.length > 16) return null
        val (hours, minutes, seconds, fraction) = shape.matchEntire(text)?.destructured ?: return null
        val h = hours.toIntOrNull() ?: 0
        val m = minutes.toInt()
        val s = seconds.toInt()
        if (h > 99 || m > 59 || s > 59) return null
        return h * 3_600_000L + m * 60_000L + s * 1000L + fraction.padEnd(3, '0').toLong()
    }

    private val KNOWN_TAGS = setOf("i", "b", "u", "c", "v", "ruby", "rt", "lang")

    /**
     * A line of a subtitle's words as WebVTT takes it: the few tags a TV's player knows stay, any other goes,
     * a "<" that opens none is written as the sign it is, and nothing in it reads as the start of a subtitle.
     */
    private fun words(text: String): String {
        if ('<' !in text) return unarrowed(text)
        val out = StringBuilder(text.length + 8)
        var at = 0
        while (true) {
            val open = text.indexOf('<', at)
            if (open < 0) break
            out.append(text, at, open)
            val close = text.indexOf('>', open + 1)
            if (close < 0) {  // no tag ends after this, so none begins here or further on
                out.append(text.substring(open).replace("<", "&lt;"))
                return unarrowed(out.toString())
            }
            val inside = text.substring(open + 1, close)
            if (known(inside)) out.append('<').append(inside).append('>')
            at = close + 1
        }
        return unarrowed(out.append(text, at, text.length).toString())
    }

    /**
     * A line without the arrow that begins a subtitle's time line. Looked for last, in the line as it will
     * be written: taking a tag out can bring one together ("--<x>>"). Its ">" is written as the sign it is,
     * so going over the line once leaves no arrow and makes no new one ("--->").
     */
    private fun unarrowed(line: String): String = if ("-->" in line) line.replace("-->", "--&gt;") else line

    /** Whether what stands between "<" and ">" is one of the tags that stay: "i", "/i", "c.loud", "v Name", "lang en". */
    private fun known(inside: String): Boolean {
        if (inside.length > 80 || '<' in inside) return false
        val name = inside.removePrefix("/").takeWhile { it in 'a'..'z' || it in 'A'..'Z' }
        val after = inside.removePrefix("/").drop(name.length).firstOrNull()
        return name.lowercase() in KNOWN_TAGS && (after == null || !(after.isLetterOrDigit() || after == '_'))
    }

    /** A line without its "{\an8}" and the like (where on the screen it goes, as some SubRip files say it). */
    private fun positions(line: String): String {
        if ('{' !in line) return line
        val out = StringBuilder(line.length)
        var at = 0
        while (true) {
            val open = line.indexOf("{\\", at)
            if (open < 0) break
            val close = line.indexOf('}', open + 2)
            if (close < 0) break  // none ends after this, so there is no other further on
            out.append(line, at, open)
            at = close + 1
        }
        return out.append(line, at, line.length).toString()
    }

    // ------------------------------------------------------------------ Advanced SubStation Alpha

    private val DRAWING = Regex("""\\p[1-9]""")
    private const val MAX_FIELDS = 32

    /** The subtitles of an .ass or .ssa text: each Dialogue line's times and words, in order of time. */
    private fun assCues(text: String): List<Cue> {
        var fields: List<String> = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        var inEvents = false
        val cues = ArrayList<Cue>()
        var kept = 0
        for (rawLine in text.lineSequence()) {
            if (cues.size >= MAX_CUES || kept > MAX_TEXT) break
            if (rawLine.length > 4 * MAX_LINE) continue  // an effect can make a line long; this is not one
            val line = rawLine.trim()
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (line.startsWith("Format:", ignoreCase = true)) {
                fields = line.substringAfter(':').split(',', limit = MAX_FIELDS + 1).take(MAX_FIELDS).map { it.trim().lowercase() }
                continue
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val startAt = fields.indexOf("start")
            val endAt = fields.indexOf("end")
            val textAt = fields.indexOf("text")
            if (startAt < 0 || endAt < 0 || textAt < 0) continue
            val values = line.substringAfter(':').trimStart().split(",", limit = fields.size)
            if (values.size < fields.size) continue
            val start = time(values[startAt].trim(), ASS_TIME) ?: continue
            val end = time(values[endAt].trim(), ASS_TIME) ?: continue
            if (end <= start) continue
            val body = plain(values[textAt]) ?: continue  // a drawing, not words
            val words = body.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
                .lines().map { words(it.trim()) }.filter { it.isNotBlank() }
            if (words.isNotEmpty()) {
                cues += Cue(start, end, "", words)
                kept += words.sumOf { it.length }
            }
        }
        return cues.sortedBy { it.start }
    }

    /** A Dialogue line's words without its "{…}" notes; null when one of them says that a drawing follows. */
    private fun plain(body: String): String? {
        if ('{' !in body) return body
        val out = StringBuilder(body.length)
        var at = 0
        while (true) {
            val open = body.indexOf('{', at)
            if (open < 0) break
            val close = body.indexOf('}', open + 1)
            if (close < 0) break  // none ends after this, so there is no other further on
            if (DRAWING.containsMatchIn(body.substring(open + 1, close))) return null
            out.append(body, at, open)
            at = close + 1
        }
        return out.append(body, at, body.length).toString()
    }
}

/** The languages a subtitle file or track may be named in, and how its name says which. */
object Languages {
    /** code -> (name shown, two-letter code the TV is told, words that name it in file names and track tags) */
    val INFO: Map<String, Triple<String, String, Set<String>>> = linkedMapOf(
        "eng" to Triple("English", "en", setOf("en", "eng", "english")),
        "spa" to Triple("Spanish", "es", setOf("es", "spa", "spanish", "espanol")),
        "fre" to Triple("French", "fr", setOf("fr", "fre", "fra", "french", "francais")),
        "ger" to Triple("German", "de", setOf("de", "ger", "deu", "german", "deutsch")),
        "ita" to Triple("Italian", "it", setOf("it", "ita", "italian", "italiano")),
        "por" to Triple("Portuguese", "pt", setOf("pt", "por", "portuguese", "portugues", "brazilian")),
        "dut" to Triple("Dutch", "nl", setOf("nl", "dut", "nld", "dutch", "nederlands")),
        "rus" to Triple("Russian", "ru", setOf("ru", "rus", "russian")),
        "pol" to Triple("Polish", "pl", setOf("pl", "pol", "polish")),
        "swe" to Triple("Swedish", "sv", setOf("sv", "swe", "swedish")),
        "nor" to Triple("Norwegian", "no", setOf("no", "nor", "nob", "norwegian")),
        "dan" to Triple("Danish", "da", setOf("da", "dan", "danish")),
        "fin" to Triple("Finnish", "fi", setOf("fi", "fin", "finnish")),
        "tur" to Triple("Turkish", "tr", setOf("tr", "tur", "turkish")),
        "ara" to Triple("Arabic", "ar", setOf("ar", "ara", "arabic")),
        "hin" to Triple("Hindi", "hi", setOf("hin", "hindi")),
        "kor" to Triple("Korean", "ko", setOf("ko", "kor", "korean")),
        "chi" to Triple("Chinese", "zh", setOf("zh", "chi", "zho", "chinese", "mandarin", "cantonese")),
        "jpn" to Triple("Japanese", "ja", setOf("ja", "jpn", "japanese")),
        "heb" to Triple("Hebrew", "he", setOf("he", "heb", "hebrew")),
        "gre" to Triple("Greek", "el", setOf("el", "gre", "ell", "greek")),
        "cze" to Triple("Czech", "cs", setOf("cs", "cze", "ces", "czech")),
        "hun" to Triple("Hungarian", "hu", setOf("hu", "hun", "hungarian")),
        "rum" to Triple("Romanian", "ro", setOf("ro", "rum", "ron", "romanian")),
        "bul" to Triple("Bulgarian", "bg", setOf("bg", "bul", "bulgarian")),
        "hrv" to Triple("Croatian", "hr", setOf("hr", "hrv", "croatian")),
        "srp" to Triple("Serbian", "sr", setOf("sr", "srp", "serbian")),
        "ukr" to Triple("Ukrainian", "uk", setOf("uk", "ukr", "ukrainian")),
        "tha" to Triple("Thai", "th", setOf("th", "tha", "thai")),
        "vie" to Triple("Vietnamese", "vi", setOf("vi", "vie", "vietnamese")),
        "ind" to Triple("Indonesian", "id", setOf("id", "ind", "indonesian")),
        "per" to Triple("Persian", "fa", setOf("fa", "per", "fas", "persian", "farsi")),
    )

    private val MARKS = setOf("forced", "sdh", "cc", "hi", "full", "default", "signs", "songs", "sub", "subs", "subtitles")

    /** The words of a name, title or tag in order, accents dropped ("Español" -> "Espanol"). */
    internal fun words(text: String): List<String> {
        val plain = Normalizer.normalize(text, Normalizer.Form.NFKD).filter { it.code < 128 }
        return plain.split(Regex("[^A-Za-z]+")).filter { it.isNotEmpty() }
    }

    /**
     * The code of the language that a file name, a track's title or (tag = true) a language tag names, or "".
     *
     * A language's name counts wherever it stands ("2_English", "Español latino"). A code of two or three
     * letters counts only where one is written as a code: the tag itself, or the end of a name ("Film.en.srt",
     * "Film.pt-BR.forced.srt"). Anywhere else "no", "it" and "ice" are ordinary words, as is a capitalised
     * "No" or "It" even at the end of a film's name.
     */
    fun of(text: String, tag: Boolean = false): String {
        val raw = words(text)
        val lowered = raw.map { it.lowercase() }
        val codes = if (tag) lowered.toMutableSet() else HashSet()
        if (!tag) {
            for (word in raw.asReversed()) {
                if (word.lowercase() in MARKS) continue
                val titled = word.length == 2 && word[0].isUpperCase() && word[1].isLowerCase()
                if (word.length > 3 || titled || codes.size == 2) break
                codes += word.lowercase()
            }
        }
        for ((code, info) in INFO) {
            if (lowered.any { it in info.third && (it.length > 3 || it in codes) }) return code
        }
        return ""
    }

    /**
     * (language, what the subtitle file's name adds to the video's name). Only that addition is looked at:
     * "The.Italian.Holiday.2003.eng" beside "The.Italian.Holiday.2003.1080p" is English, not Italian.
     */
    fun ofSubtitleName(subtitleStem: String, videoStem: String): Pair<String, String> {
        // Counted on the names as they are: a name can grow or shrink when it is put in small letters.
        var shared = 0
        while (shared < subtitleStem.length && shared < videoStem.length &&
            subtitleStem[shared].equals(videoStem[shared], ignoreCase = true)
        ) shared++
        while (shared > 0 && shared < subtitleStem.length &&
            subtitleStem[shared - 1].isLetterOrDigit() && subtitleStem[shared].isLetterOrDigit()
        ) shared--  // not from the middle of a word
        val extra = subtitleStem.substring(shared)
        return of(extra) to extra
    }

    fun isForced(name: String): Boolean = "forced" in words(name).map { it.lowercase() }

    /**
     * Whether a track's title says nothing beyond its language ("English", "eng forced"). A title in another
     * writing ("Дубляж", "简体") is taken to say more: its words are none that are known here, and two tracks of
     * one language are often told apart by nothing else.
     */
    fun onlyNames(title: String, code: String): Boolean {
        val known = INFO[code]?.third.orEmpty()
        // An accent is a mark and no letter, once it is taken off its letter: "Español" is still only a name.
        val elsewhere = Normalizer.normalize(title, Normalizer.Form.NFKD).codePoints().anyMatch { it >= 128 && Character.isLetter(it) }
        return !elsewhere && words(title).all { it.lowercase().let { word -> word in known || word == "forced" } }
    }

    fun name(code: String): String = INFO[code]?.first ?: code.uppercase().ifEmpty { "Unknown language" }

    /** What the TV is told (a two-letter tag); "und" when unknown. */
    fun tag(code: String): String = INFO[code]?.second ?: "und"
}
