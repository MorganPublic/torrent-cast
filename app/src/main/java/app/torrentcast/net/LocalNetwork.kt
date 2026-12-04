package app.torrentcast.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** What came of tying a socket to the home network, before it connects. */
enum class Tie {
    /** It can leave by the home network only. */
    TIED,

    /** Android did not allow it: which way the socket went is asked once it has connected ([HomeNetwork.way]). */
    LOOSE,

    /** This device is on no home network. */
    NO_HOME,
}

/** The connection of this device that a socket left by. */
enum class Way { HOME, VPN, OTHER }

/**
 * What keeps the app's talk with the TV on the home network (Wi-Fi or cable): the app's [Vpn] does, from what
 * Android knows of this device's connections. Where there is no Android (a test), nothing needs keeping.
 */
interface HomeNetwork {
    /** Ties a socket for the TV, which is at [to], to the home network while a VPN is up, before it connects. */
    fun keep(socket: Socket, to: InetAddress? = null) = Unit

    /** The same for a socket that sends single packets. */
    fun keep(socket: DatagramSocket, to: InetAddress? = null) = Unit

    /** Ties a socket that must not leave the home network at all, before it connects to [to]. */
    fun only(socket: Socket, to: InetAddress? = null): Tie = Tie.TIED

    /**
     * The connection of this device that a connected socket left by: [from] is the address it left from, and
     * [to] the address it was connected to. [Way.VPN] also when a VPN app stands between this device and [to]
     * ([astray]), whatever the socket's own address says.
     */
    fun way(from: InetAddress?, to: InetAddress? = null): Way = Way.HOME

    /**
     * Whether a VPN app on this device stands between it and [address], an address of the home network: the
     * app has given its tunnel that very address, or its tunnel has a route for it. What is sent there, and
     * what comes from there, may then be that app and not the TV.
     */
    fun astray(address: InetAddress?): Boolean = false

    /** This device's addresses on its home networks; null where that cannot be told. */
    fun addresses(): List<LocalNetwork.Address>? = null
}

/** This device's place on the home network: its addresses there, and who else may be on it. */
object LocalNetwork {
    data class Address(val address: Inet4Address, val prefix: Int, val broadcast: InetAddress?)

    /** See [HomeNetwork]. */
    @Volatile var home: HomeNetwork = object : HomeNetwork {}

    /** The IPv4 addresses of the network connections that are up (not the loopback, not link-local ones). */
    fun addresses(): List<Address> {
        val found = ArrayList<Address>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return found
        for (network in interfaces) {
            val usable = runCatching { network.isUp && !network.isLoopback }.getOrDefault(false)
            if (!usable) continue
            for (entry in network.interfaceAddresses) {
                val address = entry.address as? Inet4Address ?: continue
                if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                found += Address(address, entry.networkPrefixLength.toInt(), entry.broadcast)
            }
        }
        return found
    }

    /**
     * This device's address as the TV can reach it: the connection whose network holds the TV, else the one
     * that leads to it. Null when neither can be told.
     */
    fun addressFor(tv: String): String? {
        val target = runCatching { InetAddress.getByName(tv) as? Inet4Address }.getOrNull()
        if (target != null) {
            for (own in addresses()) {
                if (sameNetwork(own.address, target, own.prefix)) return own.address.hostAddress
            }
        }
        return runCatching {
            DatagramSocket().use { probe ->
                probe.connect(InetSocketAddress(target ?: InetAddress.getByName("8.8.8.8"), 8009))
                probe.localAddress?.takeIf { !it.isAnyLocalAddress && !it.isLoopbackAddress }?.hostAddress
            }
        }.getOrNull()
    }

    /** Whether this device and the TV are on one network as far as this device's own address says. */
    fun onSameNetwork(tv: String): Boolean {
        val target = runCatching { InetAddress.getByName(tv) as? Inet4Address }.getOrNull() ?: return false
        return addresses().any { sameNetwork(it.address, target, it.prefix) }
    }

    internal fun sameNetwork(a: Inet4Address, b: Inet4Address, prefix: Int): Boolean {
        if (prefix <= 0 || prefix > 32) return false
        val mask = if (prefix == 32) -1 else (-1 shl (32 - prefix))
        return (toInt(a) and mask) == (toInt(b) and mask)
    }

    private fun toInt(address: Inet4Address): Int {
        val bytes = address.address
        return ((bytes[0].toInt() and 0xFF) shl 24) or ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
    }

    /**
     * The other addresses of each home network this device is on: at most the 254 around its own. A VPN's
     * network and the phone network are no home networks, whatever their addresses look like.
     */
    fun neighbours(): List<String> {
        val out = LinkedHashSet<String>()
        for (own in home.addresses() ?: addresses()) {
            if (own.address.isSiteLocalAddress) out += around(own.address, own.prefix)
        }
        return out.toList()
    }

    /**
     * The other addresses of the network that [own] is on with that prefix: all of them for a small network,
     * the 254 around its own for a larger one, and none where there are no others (a connection with one
     * other end only).
     */
    internal fun around(own: Inet4Address, prefix: Int): List<String> {
        if (prefix !in 1..30) return emptyList()
        val self = toInt(own)
        val mask = -1 shl (32 - maxOf(prefix, 24))
        val first = self and mask
        val last = first or mask.inv()
        return (first + 1 until last).filter { it != self }.map(::dotted)
    }

    private fun dotted(address: Int): String =
        "${address ushr 24}.${(address ushr 16) and 0xFF}.${(address ushr 8) and 0xFF}.${address and 0xFF}"

    /** The address that reaches everyone on the network that [own] is on with that prefix; null where there is none. */
    fun broadcastOf(own: Inet4Address, prefix: Int): InetAddress? {
        if (prefix !in 1..30) return null
        val all = toInt(own) or (-1 shl (32 - prefix)).inv()
        return InetAddress.getByAddress(byteArrayOf((all ushr 24).toByte(), (all ushr 16).toByte(), (all ushr 8).toByte(), all.toByte()))
    }

    /**
     * Whether something listens on host:port, for an address of a home network (kept on that network while a
     * VPN is up: what answers from inside a VPN is not counted).
     */
    fun answers(host: String, port: Int, timeoutMs: Int): Boolean = try {
        isHomeAddress(host) && Socket().use {
            val to = InetAddress.getByName(host)
            home.keep(it, to)
            it.connect(InetSocketAddress(to, port), timeoutMs)
            home.way(it.localAddress, to) != Way.VPN
        }
    } catch (_: Exception) {
        false
    }

    /**
     * The connection of this device that what is sent to [host] leaves by, found without sending anything: a
     * socket for single packets that is "connected" only has its way looked up. For saying why nothing
     * answered at an address of the home network: where a VPN app takes those addresses into its tunnel,
     * nothing that is sent there arrives.
     */
    fun towards(host: String): Way = try {
        if (!isHomeAddress(host)) {
            Way.OTHER
        } else {
            DatagramSocket().use { socket ->
                val to = InetAddress.getByName(host)
                home.keep(socket, to)
                socket.connect(InetSocketAddress(to, WAKE_PORTS[0]))
                home.way(socket.localAddress, to)
            }
        }
    } catch (_: Exception) {
        Way.OTHER
    }

    /** The Wake-on-LAN packet for a network card: six FF bytes, then its address sixteen times. */
    fun magicPacket(mac: String): ByteArray {
        val hex = mac.filter { it.isLetterOrDigit() }
        require(hex.length == 12 && hex.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) { "MAC address must be 6 bytes" }
        val raw = ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return ByteArray(6) { 0xFF.toByte() } + ByteArray(96) { raw[it % 6] }
    }

    /**
     * Broadcasts a Wake-on-LAN packet on every home network this device is on. Returns how many times it went
     * out. The packet names the TV's network card, so it goes out by a home network only: not into a VPN, and
     * not into the phone network.
     */
    fun sendWakeOnLan(mac: String): Int {
        val packet = magicPacket(mac)
        var sent = 0
        val targets = LinkedHashSet<InetAddress>()
        (home.addresses() ?: addresses()).mapNotNullTo(targets) { it.broadcast }
        targets += InetAddress.getByName("255.255.255.255")
        for (target in targets) {
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    home.keep(socket, target)
                    // Which way a packet to there would leave: connecting such a socket sends nothing.
                    socket.connect(InetSocketAddress(target, WAKE_PORTS[0]))
                    val way = home.way(socket.localAddress, target)
                    socket.disconnect()
                    if (way != Way.HOME) return@use
                    for (port in WAKE_PORTS) socket.send(DatagramPacket(packet, packet.size, target, port))
                    sent++
                }
            } catch (_: Exception) {
                continue
            }
        }
        return sent
    }

    private val WAKE_PORTS = intArrayOf(9, 7)

    // No number with a zero in front: "010.0.0.1" is 10.0.0.1 to one reader and 8.0.0.1 to another. And the
    // digits 0 to 9 only: Android's patterns take the digits of every script for "\d".
    private val IPV4 = Regex("""^(0|[1-9][0-9]{0,2})(\.(0|[1-9][0-9]{0,2})){3}$""")

    /** Four plain numbers with dots between them, and nothing else. */
    fun isIpv4(text: String): Boolean = IPV4.matches(text) && text.split('.').all { it.toInt() <= 255 }

    /** Whether [host] is an address of a home network (a private one, or this device itself), not one out on the internet. */
    fun isHomeAddress(host: String): Boolean {
        if (!isIpv4(host)) return false
        val (a, b) = host.split('.').map { it.toInt() }
        return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }

    /**
     * Whether [host] can be chosen as the TV: an address of a home network, and not this device's own inner
     * one (127.x), at which whatever answers is an app on this device.
     */
    fun isTvAddress(host: String): Boolean = isHomeAddress(host) && !host.startsWith("127.")
}
