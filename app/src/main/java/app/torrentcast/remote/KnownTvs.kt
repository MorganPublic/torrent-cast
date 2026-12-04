package app.torrentcast.remote

import app.torrentcast.sha256Hex
import java.io.File
import java.io.IOException
import java.security.cert.X509Certificate

/**
 * The TVs this device has been paired with, each by the fingerprint of the certificate it presents.
 *
 * A TV makes its own certificate, so there is no authority to check it against; what can be checked is that
 * the TV answering today is the one whose screen showed the pairing code. Without that, anything that took
 * the TV's address on the home network would be sent every key press and every word typed for the TV.
 *
 * The fingerprint is taken when the code is accepted. A TV may answer on its remote-control port with another
 * certificate than on its pairing port, so the first connection after a pairing, to the address that was
 * paired with and within [PENDING_MS] of it, may add one more. That it did is written down before the
 * connection is used: it happens once. After that the list is closed until the next pairing.
 *
 * A fingerprint is good at any address: a TV that the router gives a new address stays the TV it is.
 */
object KnownTvs {
    const val FILE = "tv-remote-known.txt"
    private const val PENDING = "pending "
    const val PENDING_MS = 2 * 60_000L
    private const val MOST = 32  // fingerprints kept; the oldest go first

    fun fingerprint(certificate: X509Certificate): String = sha256Hex(certificate.encoded)

    /** The code the TV at [host] showed was accepted: the TV is known from now on. */
    @Synchronized
    fun paired(dir: File, host: String, certificate: X509Certificate, now: Long = System.currentTimeMillis()) {
        val (prints, _) = read(dir, now)
        // One address at a time: a new pairing ends what an earlier one left open.
        write(dir, prints + fingerprint(certificate), mapOf(host to now + PENDING_MS))
    }

    /** Whether what answered at [host] is a TV this device was paired with. */
    @Synchronized
    fun accepts(dir: File, host: String, certificate: X509Certificate, now: Long = System.currentTimeMillis()): Boolean {
        val (prints, pending) = read(dir, now)
        val print = fingerprint(certificate)
        val open = host in pending
        if (print in prints) {
            // The TV that was paired with answers: there is no other certificate to wait for at this address.
            if (open) runCatching { write(dir, prints, pending - host) }
            return true
        }
        if (!open) return false
        // One more certificate, this once: taken only when that could be written down, or it could happen again.
        return runCatching { write(dir, prints + print, pending - host) }.isSuccess
    }

    @Synchronized
    fun forget(dir: File) {
        File(dir, FILE).delete()
        File(dir, "$FILE.tmp").delete()
    }

    /** The fingerprints, oldest first, and the addresses that may still add one, each with the time until when. */
    private fun read(dir: File, now: Long): Pair<Set<String>, Map<String, Long>> {
        val lines = runCatching { File(dir, FILE).readLines() }.getOrDefault(emptyList()).map { it.trim() }
        val pending = LinkedHashMap<String, Long>()
        for (line in lines) {
            if (!line.startsWith(PENDING)) continue
            val parts = line.removePrefix(PENDING).trim().split(' ')
            val until = parts.getOrNull(1)?.toLongOrNull() ?: continue  // one without a time is from long ago
            // Not yet over, and not further away than such a time can be (a clock that was set back).
            if (until > now && until - now <= PENDING_MS) pending[parts[0]] = until
        }
        val prints = lines.filter { it.length == 64 && it.all { char -> char in "0123456789abcdef" } }
        return LinkedHashSet(prints) to pending
    }

    private fun write(dir: File, prints: Set<String>, pending: Map<String, Long>) {
        dir.mkdirs()
        val file = File(dir, FILE)
        val work = File(dir, "$FILE.tmp")
        val lines = prints.toList().takeLast(MOST) + pending.map { (host, until) -> "$PENDING$host $until" }
        try {
            work.writeText(lines.joinToString("\n", postfix = "\n"))
            if (!work.renameTo(file)) {
                file.delete()
                if (!work.renameTo(file)) throw IOException("could not keep which TV was paired with")
            }
        } finally {
            work.delete()  // still there only when it could not be put in place
        }
    }
}
