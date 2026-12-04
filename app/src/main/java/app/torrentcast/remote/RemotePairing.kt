package app.torrentcast.remote

import app.torrentcast.net.CarriedOffException
import app.torrentcast.net.LanLine
import app.torrentcast.net.LanTls
import app.torrentcast.net.NotTheDeviceException
import app.torrentcast.proto.ProtoMessage
import app.torrentcast.proto.ProtoWriter
import app.torrentcast.proto.readDelimited
import app.torrentcast.proto.writeDelimited
import app.torrentcast.shownName
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLException
import javax.security.auth.x500.X500Principal

/** The TV would not have this device as its remote: never paired, the pairing was removed on the TV, or a wrong code. */
open class NotPairedException(message: String) : IOException(message)

/** What answered at the TV's address is not a TV this device was paired with: nothing is sent to it. */
class UnknownTvException : NotPairedException("the TV at this address is not one this device was paired with: press Pair…")

/** The TV did not answer on its remote-control port (off, another address, not a Google TV / Android TV). */
class RemoteUnreachableException(message: String, cause: Throwable? = null) : IOException(message, cause)

const val PAIRING_PORT = 6467
const val REMOTE_PORT = 6466

/**
 * Pairing with a Google TV / Android TV (the "polo" protocol, version 2), worked out after the
 * androidtvremote2 package: the TV shows a code of six hexadecimal characters, and typing it here proves
 * to the TV that whoever holds this device can see its screen.
 *
 * Messages are polo.proto OuterMessage: 1 protocol_version, 2 status, 10 pairing_request {1 service_name,
 * 2 client_name}, 11 pairing_request_ack, 20 options {1 input_encodings {1 type, 2 symbol_length},
 * 3 preferred_role}, 30 configuration {1 encoding, 2 client_role}, 31 configuration_ack, 40 secret {1 secret},
 * 41 secret_ack.
 */
class RemotePairing(
    private val input: InputStream,
    private val output: OutputStream,
    private val clientCertificate: X509Certificate,
    val serverCertificate: X509Certificate,
    private val closer: Closeable,
    private val setReadTimeout: (Int) -> Unit = {},
) : Closeable {

    /** Asks the TV to show its code. Returns once it is on the screen. */
    fun start(clientName: String) {
        send(outer().message(10, ProtoWriter().string(1, "atvremote").string(2, clientName)))
        // A TV gets there in three answers. What is not a TV could keep this going for ever, one answer at a time.
        repeat(MAX_ANSWERS) {
            val message = read()
            when {
                message.has(11) -> send(
                    outer().message(20, ProtoWriter().message(1, hexEncoding()).int(3, ROLE_INPUT))
                )
                message.has(20) -> send(
                    outer().message(30, ProtoWriter().message(1, hexEncoding()).int(2, ROLE_INPUT))
                )
                message.has(31) -> return
                else -> throw IOException("the TV answered the pairing with something unexpected")
            }
        }
        throw IOException("the TV did not get to the point of showing a code")
    }

    /** Whether this can be the code the TV shows (its first two characters check the rest): nothing is sent. */
    fun matches(code: String): Boolean = secretFor(code, clientCertificate, serverCertificate) != null

    /** Gives the TV the code it shows. Throws NotPairedException when the code is not the one. */
    fun finish(code: String) {
        val secret = secretFor(code, clientCertificate, serverCertificate)
            ?: throw NotPairedException("that is not the code the TV shows")
        send(outer().message(40, ProtoWriter().bytes(1, secret)))
        val answer = try {
            read()
        } catch (error: NotPairedException) {
            throw error
        } catch (error: IOException) {
            // A TV that does not like the code simply hangs up.
            throw NotPairedException("the TV did not accept the code")
        }
        if (!answer.has(41)) throw NotPairedException("the TV did not accept the code")
    }

    private fun send(message: ProtoWriter) = writeDelimited(output, message.toByteArray())

    private fun read(): ProtoMessage {
        setReadTimeout(PAIRING_TIMEOUT_MS)
        val raw = try {
            readDelimited(input)
        } catch (error: SocketTimeoutException) {
            throw IOException("no answer from the TV within ${PAIRING_TIMEOUT_MS / 1000} seconds")
        } ?: throw IOException("the TV ended the pairing")
        val message = ProtoMessage.parse(raw)
        when (val status = message.int(2)) {
            STATUS_OK -> return message
            STATUS_BAD_SECRET -> throw NotPairedException("the TV did not accept the code")
            else -> throw IOException("the TV refused the pairing (status $status)")
        }
    }

    override fun close() {
        runCatching { closer.close() }
    }

    companion object {
        private const val PAIRING_TIMEOUT_MS = 10_000
        private const val MAX_ANSWERS = 8
        private const val STATUS_OK = 200
        private const val STATUS_BAD_SECRET = 402
        private const val ROLE_INPUT = 1
        private const val ENCODING_HEXADECIMAL = 3

        private fun outer() = ProtoWriter().int(1, 2).int(2, STATUS_OK)

        private fun hexEncoding() = ProtoWriter().int(1, ENCODING_HEXADECIMAL).int(2, 6)

        fun open(host: String, identity: RemoteIdentity, connectTimeoutMs: Int = 8000): RemotePairing {
            val line = connectTo(host, PAIRING_PORT, identity, connectTimeoutMs)
            try {
                val socket = line.socket
                val server = runCatching { socket.session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                    ?: throw RemoteUnreachableException("the TV did not say who it is")
                return RemotePairing(socket.getInputStream(), socket.getOutputStream(), identity.certificate, server, line) {
                    socket.soTimeout = it
                }
            } catch (error: Throwable) {
                line.close()
                throw error
            }
        }

        /**
         * A connection to one of the TV's two ports, with this device's certificate presented to it. [known]:
         * whether the certificate the TV presents is that of a TV this device was paired with. With it, what
         * answers there and is no such TV is not shown this device's certificate (UnknownTvException). Pairing
         * itself gives none: any TV may be paired with, and the code on its screen is what ties the two.
         */
        internal fun connectTo(
            host: String,
            port: Int,
            identity: RemoteIdentity,
            connectTimeoutMs: Int,
            known: ((X509Certificate) -> Boolean)? = null,
        ): LanLine = try {
            LanTls.connect(host, port, connectTimeoutMs, identity.keyManagers(), known = known)
        } catch (error: SSLException) {
            throw error
        } catch (error: NotTheDeviceException) {
            throw UnknownTvException()
        } catch (error: CarriedOffException) {
            throw RemoteUnreachableException(error.message.orEmpty(), error)
        } catch (error: IOException) {
            throw RemoteUnreachableException(
                "no answer. Is the TV on, on the same network as this device, and is its address right?", error
            )
        }

        /**
         * What is sent back for a code: the SHA-256 of both certificates' RSA numbers and the code's last
         * four characters. Its first byte must equal the code's first two characters; null when it does not
         * (a mistyped code is caught here, before the TV is asked).
         */
        fun secretFor(code: String, client: X509Certificate, server: X509Certificate): ByteArray? {
            val cleaned = code.filter { it.isLetterOrDigit() }
            if (cleaned.length != 6) return null
            val bytes = try {
                ByteArray(3) { cleaned.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            } catch (_: NumberFormatException) {
                return null
            }
            val clientKey = client.publicKey as? RSAPublicKey ?: return null
            val serverKey = server.publicKey as? RSAPublicKey ?: return null
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(unsigned(clientKey.modulus))
            digest.update(unsigned(clientKey.publicExponent))
            digest.update(unsigned(serverKey.modulus))
            digest.update(unsigned(serverKey.publicExponent))
            digest.update(bytes, 1, 2)
            val hash = digest.digest()
            return if (hash[0] == bytes[0]) hash else null
        }

        /** A positive number as its bytes, big-endian, without the sign byte BigInteger may put in front. */
        private fun unsigned(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()
            return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
        }

        /**
         * The TV's name and network card address, which its certificate carries. In the two examples that
         * androidtvremote2's source gives: "CN=atvremote/darcy/darcy/SHIELD Android TV/XX:XX:XX:XX:XX:XX", or on
         * some "dnQualifier=fugu/fugu/Nexus Player" with "CN=atvremote/XX:XX:XX:XX:XX:XX".
         */
        fun nameAndMac(certificate: X509Certificate): Pair<String, String> {
            val subject = certificate.subjectX500Principal.getName(X500Principal.RFC2253, mapOf("2.5.4.46" to "DNQ"))
            val commonName = attribute(subject, "CN")
            val qualifier = attribute(subject, "DNQ")
            val commonParts = commonName.split("/")
            val name = when {
                qualifier.isNotEmpty() -> qualifier.split("/").last()
                commonParts.size > 1 -> commonParts[commonParts.size - 2]
                else -> commonName
            }
            val mac = commonParts.last().takeIf { Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$").matches(it) } ?: ""
            // The name is the TV's own word for itself: cut to size before it is shown or kept.
            return shownName(name, 80) to mac
        }

        private fun attribute(subject: String, key: String): String {
            // RFC 2253: attributes separated by commas, with a backslash before a comma that is part of a value.
            val match = Regex("(?:^|,)$key=((?:\\\\.|[^,])*)").find(subject) ?: return ""
            return match.groupValues[1].replace(Regex("\\\\(.)"), "$1")
        }
    }
}
