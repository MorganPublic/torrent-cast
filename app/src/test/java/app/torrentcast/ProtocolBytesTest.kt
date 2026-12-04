package app.torrentcast

import app.torrentcast.cast.CastChannel
import app.torrentcast.cast.CastMessage
import app.torrentcast.cast.NS_CONNECTION
import app.torrentcast.proto.ProtoException
import app.torrentcast.proto.ProtoMessage
import app.torrentcast.proto.ProtoWriter
import app.torrentcast.proto.readDelimited
import app.torrentcast.proto.writeDelimited
import app.torrentcast.remote.RemoteIdentity
import app.torrentcast.remote.RemotePairing
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

fun String.unhex(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/** What the app writes must be, byte for byte, what pychromecast and androidtvremote2 write (tools/vectors.py). */
class ProtocolBytesTest {
    @Test
    fun castMessageMatchesPychromecast() {
        val message = CastMessage("sender-0", "receiver-0", NS_CONNECTION, """{"type":"CONNECT"}""")
        assertEquals(Vectors.CAST_CONNECT, message.encode().hex())
        assertEquals(message, CastMessage.decode(Vectors.CAST_CONNECT.unhex()))
    }

    @Test
    fun castFramingIsFourBytesBigEndian() {
        val wire = ByteArrayOutputStream()
        val message = CastMessage("a", "b", "ns", "x".repeat(300))
        CastChannel(ByteArrayInputStream(ByteArray(0)), wire, {}).send(message)
        val bytes = wire.toByteArray()
        val size = bytes.size - 4
        assertArrayEquals(byteArrayOf(0, 0, (size ushr 8).toByte(), size.toByte()), bytes.copyOf(4))
        val back = CastChannel(ByteArrayInputStream(bytes + bytes), ByteArrayOutputStream(), {})
        assertEquals(message, back.read())
        assertEquals(message, back.read())
        assertNull(back.read())
    }

    @Test
    fun negativeNumbersAndUnknownFieldsSurvive() {
        val bytes = ProtoWriter().int(1, -1).varint(2, Long.MAX_VALUE).string(15, "é✓").bool(16, true).toByteArray()
        assertEquals(10 + 1, bytes.indexOf(0x10.toByte()))  // -1 takes ten bytes after its tag, as protobuf writes it
        val message = ProtoMessage.parse(bytes)
        assertEquals(-1, message.int(1))
        assertEquals(Long.MAX_VALUE, message.long(2))
        assertEquals("é✓", message.string(15))
        assertTrue(message.bool(16))
        assertFalse(message.has(3))
        assertEquals(7, message.int(3, 7))
        assertThrows(ProtoException::class.java) { ProtoMessage.parse(byteArrayOf(0x0A, 0x05, 0x01)) }
    }

    @Test
    fun delimitedMessagesSplitAnywhere() {
        val wire = ByteArrayOutputStream()
        val big = ByteArray(300) { it.toByte() }
        writeDelimited(wire, byteArrayOf(1, 2, 3))
        writeDelimited(wire, big)
        val input = ByteArrayInputStream(wire.toByteArray())
        assertArrayEquals(byteArrayOf(1, 2, 3), readDelimited(input))
        assertArrayEquals(big, readDelimited(input))
        assertNull(readDelimited(input))
    }

    @Test
    fun pairingSecretMatchesAndroidtvremote2() {
        val client = RemoteIdentity.parseCertificate(Base64.getDecoder().decode(Vectors.PAIR_CLIENT_CERT))
        val server = RemoteIdentity.parseCertificate(Base64.getDecoder().decode(Vectors.PAIR_SERVER_CERT))
        assertEquals(Vectors.PAIR_SECRET, RemotePairing.secretFor(Vectors.PAIR_CODE, client, server)?.hex())
        assertEquals(Vectors.PAIR_SECRET, RemotePairing.secretFor(Vectors.PAIR_CODE.lowercase(), client, server)?.hex())
        // one character off: caught before the TV is asked
        val wrong = (if (Vectors.PAIR_CODE[0] == '0') "1" else "0") + Vectors.PAIR_CODE.substring(1)
        assertNull(RemotePairing.secretFor(wrong, client, server))
        assertNull(RemotePairing.secretFor("12345", client, server))
        assertNull(RemotePairing.secretFor("12345G", client, server))
        assertEquals("Test TV" to "AA:BB:CC:DD:EE:FF", RemotePairing.nameAndMac(server))
    }

    @Test
    fun ownCertificateIsOneATvCanRead() {
        val identity = RemoteIdentity.generate("Torrent Cast")
        val certificate = identity.certificate
        certificate.verify(certificate.publicKey)  // signed with its own key
        certificate.checkValidity()
        assertEquals("CN=Torrent Cast", certificate.subjectX500Principal.name)
        assertEquals(certificate.subjectX500Principal, certificate.issuerX500Principal)
        assertEquals(3, certificate.version)
        assertEquals(0, certificate.basicConstraints)
        assertNotNull(RemotePairing.secretFor("000000", certificate, certificate).let { true })
        val dir = java.nio.file.Files.createTempDirectory("identity").toFile()
        try {
            assertFalse(RemoteIdentity.exists(dir))
            identity.save(dir)
            assertTrue(RemoteIdentity.exists(dir))
            val loaded = RemoteIdentity.load(dir)!!
            assertEquals(certificate, loaded.certificate)
            assertArrayEquals(identity.privateKey.encoded, loaded.privateKey.encoded)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aMessageOfCountlessTinyFieldsIsNotOneOfThese() {
        val many = ByteArray(2 * 5000) { if (it % 2 == 0) 0x08 else 0 }  // field 1, the number 0, again and again
        assertThrows(ProtoException::class.java) { ProtoMessage.parse(many) }
        assertNotNull(ProtoMessage.parse(many.copyOf(2 * 1000)))
    }
}
