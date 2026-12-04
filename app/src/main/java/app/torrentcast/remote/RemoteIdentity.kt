package app.torrentcast.remote

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

/**
 * What a TV knows this device by as a remote: a key and a certificate this device made for itself.
 * The TV accepts the certificate once, when the code it shows is typed in (pairing), and recognises it
 * from then on. Both are kept in the app's own storage, which no other app can read and which goes into
 * no backup.
 */
class RemoteIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {

    /** Presents the certificate to the TV whatever the TV says it would like to see. */
    fun keyManagers(): Array<KeyManager> = arrayOf(object : X509ExtendedKeyManager() {
        private val chain = arrayOf(certificate)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String?) = chain
        override fun getPrivateKey(alias: String?) = privateKey
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    })

    companion object {
        private const val ALIAS = "torrent-cast"
        const val CERT_FILE = "tv-remote-cert.der"
        const val KEY_FILE = "tv-remote-key.der"

        fun exists(dir: File): Boolean = File(dir, CERT_FILE).isFile && File(dir, KEY_FILE).isFile

        fun load(dir: File): RemoteIdentity? = try {
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(File(dir, KEY_FILE).readBytes()))
            RemoteIdentity(key, parseCertificate(File(dir, CERT_FILE).readBytes()))
        } catch (_: Exception) {
            null
        }

        /** A new key and certificate, in memory only: [save] keeps it once a TV has accepted it. */
        fun generate(name: String, now: Date = Date()): RemoteIdentity {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            return RemoteIdentity(pair.private, parseCertificate(selfSigned(pair, name, now)))
        }

        fun parseCertificate(der: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

        /** A certificate for [name], signed with its own key, good for ten years. */
        internal fun selfSigned(pair: KeyPair, name: String, now: Date): ByteArray {
            val algorithm = Der.sequence(Der.oid(1, 2, 840, 113549, 1, 1, 11), Der.NULL)  // sha256WithRSAEncryption
            val subject = Der.sequence(Der.set(Der.sequence(Der.oid(2, 5, 4, 3), Der.utf8(name))))  // CN
            val day = 24L * 3600 * 1000
            val validity = Der.sequence(Der.utcTime(Date(now.time - day)), Der.utcTime(Date(now.time + 3650 * day)))
            val basicConstraints = Der.sequence(
                Der.oid(2, 5, 29, 19),
                Der.octets(Der.sequence(Der.TRUE, Der.integer(BigInteger.ZERO))),  // a CA, path length 0
            )
            val body = Der.sequence(
                Der.tagged(0, Der.integer(BigInteger.valueOf(2))),  // version 3
                Der.integer(BigInteger.valueOf(1000)),
                algorithm,
                subject,
                validity,
                subject,
                pair.public.encoded,  // already a SubjectPublicKeyInfo
                Der.tagged(3, Der.sequence(basicConstraints)),
            )
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(pair.private)
                update(body)
                sign()
            }
            return Der.sequence(body, algorithm, Der.bits(signature))
        }
    }

    /** Written under other names first, then renamed: half a pair of files must never look like a pairing. */
    fun save(dir: File) {
        dir.mkdirs()
        val files = listOf(File(dir, KEY_FILE) to privateKey.encoded, File(dir, CERT_FILE) to certificate.encoded)
        try {
            for ((file, bytes) in files) File(dir, file.name + ".tmp").writeBytes(bytes)
            for ((file, _) in files) {
                val work = File(dir, file.name + ".tmp")
                if (!work.renameTo(file)) {
                    file.delete()
                    if (!work.renameTo(file)) throw IOException("could not keep the pairing (${file.name})")
                }
            }
        } finally {
            // Still there only when something went wrong: a copy of the key is not left lying about.
            for ((file, _) in files) File(dir, file.name + ".tmp").delete()
        }
    }
}

fun forgetIdentity(dir: File) {
    for (name in listOf(RemoteIdentity.CERT_FILE, RemoteIdentity.KEY_FILE)) {
        File(dir, name).delete()
        File(dir, "$name.tmp").delete()
    }
    KnownTvs.forget(dir)
}

/** The few pieces of DER needed to write one certificate. */
internal object Der {
    val NULL = byteArrayOf(0x05, 0x00)
    val TRUE = byteArrayOf(0x01, 0x01, 0xFF.toByte())

    fun sequence(vararg parts: ByteArray) = tlv(0x30, join(parts))
    fun set(vararg parts: ByteArray) = tlv(0x31, join(parts))
    fun integer(value: BigInteger) = tlv(0x02, value.toByteArray())
    fun utf8(text: String) = tlv(0x0C, text.toByteArray(Charsets.UTF_8))
    fun octets(content: ByteArray) = tlv(0x04, content)
    fun bits(content: ByteArray) = tlv(0x03, byteArrayOf(0) + content)
    fun tagged(number: Int, content: ByteArray) = tlv(0xA0 or number, content)

    fun utcTime(date: Date): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(0x17, format.format(date).toByteArray(Charsets.US_ASCII))
    }

    fun oid(vararg arcs: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (arc in arcs.drop(2)) {
            val groups = ArrayList<Int>()
            var rest = arc
            do {
                groups.add(rest and 0x7F)
                rest = rest ushr 7
            } while (rest != 0)
            for (index in groups.indices.reversed()) out.write(groups[index] or if (index != 0) 0x80 else 0)
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun join(parts: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach(out::write)
        return out.toByteArray()
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        when {
            content.size < 0x80 -> out.write(content.size)
            content.size < 0x100 -> { out.write(0x81); out.write(content.size) }
            content.size < 0x10000 -> { out.write(0x82); out.write(content.size ushr 8); out.write(content.size and 0xFF) }
            else -> {
                out.write(0x83); out.write(content.size ushr 16); out.write((content.size ushr 8) and 0xFF)
                out.write(content.size and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }
}
