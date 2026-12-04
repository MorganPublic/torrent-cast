package app.torrentcast.net

import android.annotation.SuppressLint
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * What was sent to the TV went into a VPN app's tunnel, or would have: that app takes the home network's
 * addresses in. Nothing was said over such a connection, and the TV itself may be as it should.
 */
class CarriedOffException(cause: Throwable? = null) :
    IOException("a VPN app on this device carries off what is sent to the TV (allow local network access in the VPN app)", cause)

/**
 * What answered at the address is not the device that was to be there (see [LanTls.connect]). The handshake
 * was ended at that point: this device had not yet presented a certificate of its own.
 */
class NotTheDeviceException : IOException("what answered at that address is not the device that was expected there")

/**
 * A TLS connection to a device on the home network, and the plain connection it runs over.
 *
 * [close] ends it at once and without a goodbye, by closing the plain connection first. A TLS socket says
 * goodbye when it is closed, and to say it waits for as long as the other end does not read: a device that has
 * stopped reading would hold whoever closes the connection, and whoever is writing to it, for as long as it
 * liked.
 */
class LanLine internal constructor(val socket: SSLSocket, private val under: Socket) : Closeable {
    override fun close() {
        runCatching { under.close() }
        runCatching { socket.close() }
    }
}

/**
 * TLS to a device on the home network (the TV's Cast port, its remote-control ports, its setup page).
 *
 * Such a device presents a certificate it made itself, for no name: there is no authority to check it
 * against, and the Cast and TV-remote protocols do not ask for that (other clients of these protocols, such as
 * pychromecast and androidtvremote2, do the same). So the certificate is accepted as it comes; the TV remote
 * then holds the TV to the certificate it was paired with (see KnownTvs, and known below). This is used for
 * addresses of a home network only ([connect] refuses any other), never for anything on the internet: those go
 * through the system's normal checks. The connection is kept on the home network while a VPN is up (see
 * [HomeNetwork]).
 */
object LanTls {
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private val acceptAny = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** Lets a handshake go on only with a device whose certificate [known] says yes to. */
    @SuppressLint("CustomX509TrustManager")
    private class Pinned(private val known: (X509Certificate) -> Boolean) : X509TrustManager {
        @Volatile
        var refused = false
            private set

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("this end asks nobody for a certificate")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val presented = chain?.firstOrNull()
            if (presented == null || !runCatching { known(presented) }.getOrDefault(false)) {
                refused = true
                throw CertificateException("not the device that was expected")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    // Ends a handshake that has gone on for too long, by closing the connection under it. The socket's own time
    // limit only bounds each wait for the next bytes: a device that sends one now and then would never run into
    // it, and whoever waits for this connection would wait for as long as that device liked.
    private val watch = Executors.newSingleThreadScheduledExecutor { work -> Thread(work, "handshake-deadline").apply { isDaemon = true } }

    private fun socketFactory(keyManagers: Array<KeyManager>?, trust: X509TrustManager): SSLSocketFactory {
        val context = SSLContext.getInstance("TLS")
        context.init(keyManagers, arrayOf(trust), SecureRandom())
        return context.socketFactory
    }

    /**
     * A connection with the handshake done, within [handshakeTimeoutMs] for all of it. The caller closes it.
     *
     * [known]: whether the certificate the device presents is the one it is to have. It is asked in the middle
     * of the handshake, before this device presents a certificate of its own ([keyManagers]): what is not that
     * device is shown nothing, and [NotTheDeviceException] is thrown. Without it any certificate is taken.
     */
    fun connect(
        host: String,
        port: Int,
        connectTimeoutMs: Int,
        keyManagers: Array<KeyManager>? = null,
        handshakeTimeoutMs: Int = connectTimeoutMs,
        known: ((X509Certificate) -> Boolean)? = null,
    ): LanLine {
        // The certificate is not checked against any authority, so the address has to be: an address out on the
        // internet (one a device on the network gave for itself, or a slip of the hand) is never connected to
        // this way.
        if (!LocalNetwork.isHomeAddress(host) || port !in 1..65535) throw IOException("$host is not an address on a home network")
        val to = InetAddress.getByName(host)  // four numbers, as was just seen to: nothing is looked up
        // The plain connection is made first and the TLS one laid over it, so that it can be ended from under
        // the TLS one (see LanLine).
        val under = Socket()
        var socket: SSLSocket? = null
        try {
            LocalNetwork.home.keep(under, to)
            try {
                under.connect(InetSocketAddress(to, port), connectTimeoutMs)
            } catch (error: IOException) {
                // Nothing answered. Where a VPN app takes the home network's addresses into its tunnel that is
                // why, and it is told apart from a TV that is off.
                throw if (LocalNetwork.towards(host) == Way.VPN) CarriedOffException(error) else error
            }
            // Android does not let every socket be kept at home (see Vpn.keep), and a VPN app can stand between
            // this device and the TV's address in other ways (see Vpn.astray). Nothing is said over such a
            // connection: what answers there is not the TV.
            if (LocalNetwork.home.way(under.localAddress, to) == Way.VPN) throw CarriedOffException()
            val pin = known?.let(::Pinned)
            val made = socketFactory(keyManagers, pin ?: acceptAny).createSocket(under, host, port, true) as SSLSocket
            socket = made
            made.soTimeout = handshakeTimeoutMs
            val expired = AtomicBoolean()
            val late = watch.schedule({
                expired.set(true)
                runCatching { under.close() }
            }, handshakeTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            try {
                made.startHandshake()
            } catch (error: IOException) {
                throw when {
                    pin?.refused == true -> NotTheDeviceException()
                    expired.get() -> SocketTimeoutException("$host took too long over the handshake")
                    else -> error
                }
            } finally {
                late.cancel(false)
            }
            made.soTimeout = 0
            made.tcpNoDelay = true
            return LanLine(made, under)
        } catch (error: Throwable) {
            runCatching { under.close() }
            runCatching { socket?.close() }
            throw error
        }
    }
}
