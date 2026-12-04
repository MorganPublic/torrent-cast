package app.torrentcast

import app.torrentcast.net.CarriedOffException
import app.torrentcast.net.HomeNetwork
import app.torrentcast.net.LanTls
import app.torrentcast.net.LocalNetwork
import app.torrentcast.net.NotTheDeviceException
import app.torrentcast.net.Way
import app.torrentcast.remote.RemoteIdentity
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * What a TV is to this app's remote, as far as the handshake goes: it presents a certificate of its own making
 * and asks whoever calls for theirs. [asked] is the certificate the caller presented, once it has.
 */
private class TlsTv(identity: RemoteIdentity) : Closeable {
    val asked = AtomicReference<X509Certificate?>()
    private val server: SSLServerSocket

    init {
        val password = "test".toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("tv", identity.privateKey, password, arrayOf(identity.certificate))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        val anyone = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                asked.set(chain?.firstOrNull())
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(anyone), null) }
        server = context.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        server.needClientAuth = true
    }

    val port: Int get() = server.localPort

    /** Takes one caller and, once the handshake with it is through, does [then] with the connection. */
    fun serve(then: (SSLSocket) -> Unit): Thread = thread(isDaemon = true) {
        runCatching {
            (server.accept() as SSLSocket).use { caller ->
                caller.startHandshake()
                then(caller)
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
    }
}

class LanTlsTest {
    @Test(timeout = 30_000)
    fun theDeviceThatIsKnownIsShownThisDevicesCertificateAndHearsWhatIsSaid() {
        val tv = RemoteIdentity.generate("atvremote/TV")
        val phone = RemoteIdentity.generate("Torrent Cast")
        TlsTv(tv).use { server ->
            val heard = AtomicInteger(-2)
            val serving = server.serve { caller -> heard.set(caller.getInputStream().read()) }
            LanTls.connect("127.0.0.1", server.port, 5_000, phone.keyManagers(), known = { it == tv.certificate }).use { line ->
                assertEquals(tv.certificate, line.socket.session.peerCertificates.first())
                line.socket.getOutputStream().run {
                    write(7)
                    flush()
                }
                serving.join(10_000)
            }
            assertEquals(7, heard.get())
            assertEquals(phone.certificate, server.asked.get())
        }
    }

    @Test(timeout = 30_000)
    fun whatIsNotTheKnownDeviceIsNotShownThisDevicesCertificate() {
        val tv = RemoteIdentity.generate("atvremote/TV")
        val impostor = RemoteIdentity.generate("atvremote/TV")
        val phone = RemoteIdentity.generate("Torrent Cast")
        TlsTv(impostor).use { server ->
            val through = AtomicBoolean()
            val serving = server.serve { through.set(true) }
            try {
                LanTls.connect("127.0.0.1", server.port, 5_000, phone.keyManagers(), known = { it == tv.certificate }).close()
                fail("the handshake went through")
            } catch (error: IOException) {
                assertTrue("$error", error is NotTheDeviceException)
            }
            serving.join(10_000)
            assertFalse("the handshake went through at the other end", through.get())
            assertNull("this device's certificate was presented", server.asked.get())
        }
    }

    @Test(timeout = 60_000)
    fun closingDoesNotWaitForADeviceThatHasStoppedReading() {
        TlsTv(RemoteIdentity.generate("atvremote/TV")).use { server ->
            // The handshake, and then it reads nothing and keeps the connection open.
            val over = CountDownLatch(1)
            server.serve { over.await(50, TimeUnit.SECONDS) }
            val line = LanTls.connect("127.0.0.1", server.port, 5_000, RemoteIdentity.generate("Torrent Cast").keyManagers())
            val written = AtomicLong()
            val writer = thread(isDaemon = true) {
                runCatching {
                    val out = line.socket.getOutputStream()
                    val block = ByteArray(64 * 1024)
                    while (true) {
                        out.write(block)
                        out.flush()
                        written.addAndGet(block.size.toLong())
                    }
                }
            }
            // Until nothing more goes out: the writer is then held in a write.
            var last = -1L
            while (written.get() != last || last == 0L) {
                last = written.get()
                Thread.sleep(700)
                if (!writer.isAlive) break
            }
            assertTrue("the write ended by itself", writer.isAlive)
            val began = System.nanoTime()
            line.close()
            val took = (System.nanoTime() - began) / 1_000_000
            assertTrue("closing took $took ms", took < 5_000)
            writer.join(10_000)
            assertFalse("the write is still held", writer.isAlive)
            over.countDown()
        }
    }

    @Test(timeout = 20_000)
    fun aHandshakeThatDribblesInIsEndedInItsTime() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { peer ->
                        // The start of a handshake message of twelve thousand bytes, and then a byte of it now
                        // and then: no wait for the next byte is long, and the whole has no end.
                        val out = peer.getOutputStream()
                        out.write(byteArrayOf(0x16, 0x03, 0x03, 0x30, 0x00))
                        out.flush()
                        repeat(150) {
                            out.write(0)
                            out.flush()
                            Thread.sleep(100)
                        }
                    }
                }
            }
            val began = System.nanoTime()
            try {
                LanTls.connect("127.0.0.1", server.localPort, connectTimeoutMs = 3_000, handshakeTimeoutMs = 700).close()
                fail("the handshake was taken for done")
            } catch (error: IOException) {
                val took = (System.nanoTime() - began) / 1_000_000
                assertTrue("it ended after $took ms with: $error", error is SocketTimeoutException)
                assertTrue("it ended after $took ms", took in 600..6_000)
            }
        }
    }

    @Test(timeout = 20_000)
    fun nothingIsSaidOverAConnectionThatAVpnTook() {
        val heard = AtomicInteger(-2)
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val listener = thread(isDaemon = true) {
                runCatching { server.accept().use { peer -> heard.set(peer.getInputStream().read()) } }
            }
            val before = LocalNetwork.home
            LocalNetwork.home = object : HomeNetwork {
                override fun way(from: InetAddress?, to: InetAddress?) = Way.VPN
            }
            try {
                LanTls.connect("127.0.0.1", server.localPort, connectTimeoutMs = 3_000).close()
                fail("the handshake was begun")
            } catch (error: IOException) {
                assertTrue(error.message, error.message!!.contains("VPN app"))
            } finally {
                LocalNetwork.home = before
            }
            listener.join(10_000)
            assertTrue("the other end was sent something: ${heard.get()}", heard.get() == -1)
        }
    }

    @Test(timeout = 30_000)
    fun aTvThatAVpnAppKeepsOutOfReachIsSaidToBeThat() {
        // Nothing listens there. With what is sent to it going into a VPN, that is why: it is not taken for a TV that is off.
        val free = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val before = LocalNetwork.home
        try {
            LocalNetwork.home = object : HomeNetwork {
                override fun way(from: InetAddress?, to: InetAddress?) = Way.VPN
            }
            try {
                LanTls.connect("127.0.0.1", free, connectTimeoutMs = 3_000).close()
                fail("something answered")
            } catch (error: IOException) {
                assertTrue("$error", error is CarriedOffException)
                assertTrue(error.message, error.message!!.contains("VPN app"))
            }
            LocalNetwork.home = before
            try {
                LanTls.connect("127.0.0.1", free, connectTimeoutMs = 3_000).close()
                fail("something answered")
            } catch (error: IOException) {
                assertFalse("$error", error is CarriedOffException)
            }
        } finally {
            LocalNetwork.home = before
        }
    }

    @Test
    fun onlyAnAddressAtHomeIsConnectedTo() {
        try {
            LanTls.connect("203.0.113.5", 8009, connectTimeoutMs = 500).close()
            fail("an address out on the internet was connected to")
        } catch (error: IOException) {
            assertTrue(error.message, error.message!!.contains("home network"))
        }
    }
}
