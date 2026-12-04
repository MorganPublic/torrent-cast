package app.torrentcast.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.os.Build
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The VPN connection that carries this app's traffic, as Android reports it: whichever VPN app made it, or
 * this app's own (see BuiltInVpn). Torrent traffic is tied to its address (see TorrentEngine), and the links
 * to the TV are kept off it.
 *
 * A VPN counts for torrents only when it is this app's own way out and its routes take in the whole internet.
 * One that leaves this app out, or one made for an office network alone, does not count: a torrent tied to
 * the address of such a VPN would send its traffic beside it.
 *
 * What cannot be told from here is what a VPN does with the traffic: an app that only filters it on this
 * device (an ad blocker made as a VPN) looks the same as one that hides this device's address.
 */
class Vpn(context: Context) : HomeNetwork {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private var current: Network? = null     // this app's way out, as Android last reported it
    private var tunnelled = false            // it is a VPN
    private var link: LinkProperties? = null
    private var counted: Network? = null     // it is a VPN that counts
    private val _address = MutableStateFlow<String?>(null)

    /** The address on this device of the VPN that counts (IPv4 when it has one, else IPv6); null while there is none. */
    val address: StateFlow<String?> = _address

    /** Goes up whenever a VPN connection comes or goes: one that dropped and came back under the same address shows here. */
    @Volatile
    var generation = 0
        private set

    /** A VPN of some kind is up for this app, whether or not it counts for torrents ([address]). */
    @Volatile
    var present = false
        private set

    /** The VPN connection itself, for a request that has to go through it. */
    val network: Network?
        @Synchronized get() = counted

    /** Whether the VPN that is up is this app's own (see BuiltInVpn). Set by whoever holds both. */
    @Volatile
    var ours: () -> Boolean = { false }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = heard(network)

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            heard(network, vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN))

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = heard(network, properties = properties)

        override fun onLost(network: Network) = lost(network)
    }

    private val around = HashSet<Network>()  // every VPN connection that is up for this app, of whatever kind

    private val any = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = seen(network, true)

        override fun onLost(network: Network) = seen(network, false)
    }

    init {
        // This app's own default connection is what is followed: a VPN that is up but leaves this app out never shows here.
        runCatching { manager?.registerDefaultNetworkCallback(callback) }
        val vpns = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching { manager?.registerNetworkCallback(vpns, any) }
    }

    @Synchronized
    private fun seen(network: Network, up: Boolean) {
        if (up) around += network else around -= network
        present = around.isNotEmpty()
    }

    @Synchronized
    private fun heard(network: Network, vpn: Boolean? = null, properties: LinkProperties? = null) {
        if (network != current) {
            current = network
            tunnelled = false
            link = null
        }
        if (vpn != null) tunnelled = vpn
        if (properties != null) link = properties
        settle()
    }

    @Synchronized
    private fun lost(network: Network) {
        if (network != current) return
        current = null
        tunnelled = false
        link = null
        settle()
    }

    private fun settle() {
        val address = link?.takeIf { tunnelled }?.let(::carrying)?.takeUnless(::elsewhere)
        val network = current?.takeIf { address != null }
        if (network != counted) generation++
        counted = network
        _address.value = address
    }

    /**
     * Whether another connection of this device has that address too (a WireGuard file with the address the
     * home network also hands out, say). A torrent is tied to the VPN by the VPN's address: tied to an address
     * that Wi-Fi has as well, it would go on over Wi-Fi when the VPN ends. Such a VPN does not count.
     */
    private fun elsewhere(address: String): Boolean = runCatching {
        val own = current
        @Suppress("DEPRECATION")
        manager?.allNetworks.orEmpty().any { network ->
            network != own && manager?.getLinkProperties(network)?.linkAddresses.orEmpty().any { held ->
                held.address.hostAddress?.substringBefore('%') == address
            }
        }
    }.getOrDefault(false)

    /** The VPN's own address on this device when its routes take in the whole internet; null when they do not. */
    private fun carrying(properties: LinkProperties): String? {
        val addresses = properties.linkAddresses.map { it.address }
        val routes = properties.routes
        val four = addresses.firstNotNullOfOrNull { (it as? Inet4Address)?.hostAddress }
        if (four != null) {
            val nets = routes.mapNotNull { route ->
                val to = route.destination
                val start = (to.address as? Inet4Address)?.hostAddress ?: return@mapNotNull null
                TunnelRoutes.parse("$start/${to.prefixLength}")?.let { TunnelRoutes.Route(it, leads(route)) }
            }
            return four.takeIf { TunnelRoutes.carriesInternet(nets) }
        }
        val six = addresses.firstNotNullOfOrNull { address ->
            (address as? Inet6Address)?.takeIf { !it.isLinkLocalAddress && !it.isLoopbackAddress }?.hostAddress?.substringBefore('%')
        } ?: return null
        // Without an IPv4 address: every address of the IPv6 internet (2000::/3) under one route, and none kept out.
        val six6 = routes.filter { it.destination.address is Inet6Address }
        val whole = six6.any { leads(it) && it.destination.prefixLength <= 3 && it.destination.contains(GLOBAL_IPV6) }
        return six.takeIf { whole && six6.all(::leads) }
    }

    /** Whether a route leads into the VPN (one that keeps addresses out of it can be told from Android 13 on). */
    private fun leads(route: RouteInfo): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || route.type == RouteInfo.RTN_UNICAST

    /**
     * The kind of address ("IPv6" or "IPv4") that the VPN that counts leaves to go around it; null when it
     * leaves none. Android sends what a VPN has no route for over the network underneath, unless the VPN
     * blocks that kind of address: a VPN app that carries IPv4 alone and blocks nothing leaves IPv6 to go that
     * way, from this device's own address. (The app's own VPN takes both kinds in: see [TunnelRoutes.plan].)
     * A route that blocks is as good here as one that carries.
     *
     * Torrent traffic is tied to the VPN's own address and cannot go that way. This is for what the app asks
     * of a site itself, by the site's name: which of its addresses is then taken is not this app's to say, so
     * the whole kind is judged, not the addresses a name has at the moment.
     */
    fun leftBeside(): String? {
        val routes = synchronized(this) { link?.takeIf { counted != null }?.routes } ?: return null
        val six = routes.filter { it.destination.address is Inet6Address }
        val held = six.any { !thrown(it) && it.destination.prefixLength <= 3 && it.destination.contains(GLOBAL_IPV6) } &&
            six.none { thrown(it) && isGlobal(it.destination.address) }
        if (!held && wayOutBeside(sixth = true)) return "IPv6"
        val four = routes.mapNotNull { route ->
            val to = route.destination
            val start = (to.address as? Inet4Address)?.hostAddress ?: return@mapNotNull null
            TunnelRoutes.parse("$start/${to.prefixLength}")?.let { TunnelRoutes.Route(it, carried = !thrown(route)) }
        }
        if (!TunnelRoutes.carriesInternet(four) && wayOutBeside(sixth = false)) return "IPv4"
        return null
    }

    /** Whether a route keeps its addresses out of the VPN (only from Android 13 on can a VPN have such a route). */
    private fun thrown(route: RouteInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && route.type == RouteInfo.RTN_THROW

    /** An address of the IPv6 internet (2000::/3). */
    private fun isGlobal(address: InetAddress?): Boolean =
        address is Inet6Address && (address.address[0].toInt() and 0xE0) == 0x20

    /**
     * Whether any VPN is up on this device, also one that leaves this app out or belongs to this app itself.
     * Android allows one VPN at a time: connecting the app's own ends another app's.
     */
    fun anyOnDevice(): Boolean = present || runCatching {
        @Suppress("DEPRECATION")
        val networks = manager?.allNetworks.orEmpty()
        networks.any { manager?.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }.getOrDefault(false)

    /** What a VPN that is up on this device, and is none for torrents, does with this app. */
    enum class Idle { PARTIAL, APART }

    /**
     * A VPN that is up on this device and is none for torrents: one that carries only a part of what this
     * app sends ([Idle.PARTIAL]), or one that leaves this app out ([Idle.APART]). Null when there is no such
     * VPN: none is up at all, or the one that is up counts.
     */
    fun idle(): Idle? = when {
        _address.value != null -> null
        present -> Idle.PARTIAL
        anyOnDevice() -> Idle.APART
        else -> null
    }

    /**
     * Whether the VPN that counts names no name server. Android then asks the network underneath, outside
     * the VPN: which sites and trackers are looked up shows there, from this device's own address.
     */
    val nameless: Boolean
        @Synchronized get() = counted != null && link?.dnsServers.isNullOrEmpty()

    /**
     * Whether a network other than a VPN gives this device a way to the internet for that kind of address.
     * Taken for one where it cannot be found out.
     */
    private fun wayOutBeside(sixth: Boolean): Boolean = runCatching {
        @Suppress("DEPRECATION")
        val networks = manager?.allNetworks ?: return@runCatching true
        networks.any { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@any false
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                manager.getLinkProperties(network)?.routes.orEmpty().any { route ->
                    route.isDefaultRoute && (route.destination.address is Inet6Address) == sixth
                }
        }
    }.getOrDefault(true)

    /**
     * Ties a socket for the TV to the home network (Wi-Fi or cable) while a VPN is up: a VPN that takes all
     * traffic would otherwise carry it away from the home network, where the TV is.
     *
     * Android lets an app do that under its own VPN. Under a VPN app that an app may not go around (most are
     * made so) it does not: the socket then stays as it is, and [way] says, once it has connected, where
     * Android sent it. [to]: where the socket is going, for a device that is on several home networks.
     */
    override fun keep(socket: Socket, to: InetAddress?) {
        if (!present) return
        runCatching { home(to)?.bindSocket(socket) }
    }

    override fun keep(socket: DatagramSocket, to: InetAddress?) {
        if (!present) return
        runCatching { home(to)?.bindSocket(socket) }
    }

    /**
     * Ties a socket to the home network (Wi-Fi or cable) whatever else is up, for what must not leave it:
     * Kodi's remote control, whose password is not encrypted. Another app's VPN, or mobile data, would
     * otherwise carry it off. [Tie.NO_HOME] when this device is on no such network: then the socket is not to
     * be used. [Tie.LOOSE] when Android does not allow the tie (see [keep]). Tied or not, nothing is to be
     * written to the socket before [way] has said that it left by a home network: a tie does not hold against
     * a VPN app that has taken the TV's address for itself (see [astray]).
     */
    override fun only(socket: Socket, to: InetAddress?): Tie {
        val network = runCatching { home(to) }.getOrNull() ?: return Tie.NO_HOME
        return if (runCatching { network.bindSocket(socket) }.isSuccess) Tie.TIED else Tie.LOOSE
    }

    /**
     * The connection that holds the address [from]: the one a connected socket left by, [from] being the
     * address it left from (Android gives a socket the address of the connection it sends it out by). A VPN
     * app that leaves the home network's addresses out of its tunnel ("allow local network access") sends a
     * socket for the TV out by the home network; one that takes them in carries it off. This device itself
     * counts as home: what is sent to it goes nowhere.
     *
     * The socket's own address is not all there is to it: with [to], the address it was connected to, a VPN
     * app that stands between this device and that address ([astray]) is told as well.
     */
    override fun way(from: InetAddress?, to: InetAddress?): Way = runCatching {
        if (to != null && astray(to)) return Way.VPN
        if (from == null || from.isAnyLocalAddress) return Way.OTHER
        if (from.isLoopbackAddress) return Way.HOME
        @Suppress("DEPRECATION")
        val networks = manager?.allNetworks.orEmpty().toSet() + synchronized(this) { around.toSet() }
        var way = Way.OTHER
        for (network in networks) {
            if (manager?.getLinkProperties(network)?.linkAddresses.orEmpty().none { it.address == from }) continue
            val capabilities = manager?.getNetworkCapabilities(network) ?: continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return Way.VPN
            if (isHome(capabilities)) way = Way.HOME
        }
        way
    }.getOrDefault(Way.OTHER)

    /**
     * Whether a VPN app on this device stands between it and [address], an address of the home network.
     *
     * A VPN app can give its tunnel any address, the TV's too. That address is then this device's own: what is
     * sent to it never leaves the device, and whichever app listens there answers as the TV. Or its tunnel can
     * have a route for the TV's address: what is sent there goes into the tunnel unless the socket could be
     * tied to Wi-Fi, and the app behind the tunnel can put packets into it that seem to come from the TV. A
     * tie to Wi-Fi keeps neither away, so both are looked for by themselves. For the first, a VPN that leaves
     * this app out is enough; the second takes one that carries this app.
     *
     * The app's own VPN is no such thing: it keeps the home networks out of its routes (see [TunnelRoutes]),
     * and sockets for the TV are tied past it. Its routes are not looked at (a file's own address range may
     * overlap the home network), but an address it holds itself is.
     */
    override fun astray(address: InetAddress?): Boolean {
        if (address == null || address.isLoopbackAddress || address.isAnyLocalAddress) return false
        val mine = synchronized(this) { around.toSet() }
        @Suppress("DEPRECATION")
        val all = runCatching { manager?.allNetworks.orEmpty().toSet() }.getOrDefault(emptySet()) + mine
        val own = runCatching { ours() }.getOrDefault(false)
        val homes = HashSet<String>()
        for (network in all) {
            val capabilities = runCatching { manager?.getNetworkCapabilities(network) }.getOrNull()
            val properties = runCatching { manager?.getLinkProperties(network) }.getOrNull()
            val carries = network in mine
            if (!carries && capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
                if (capabilities != null && isHome(capabilities)) properties?.interfaceName?.let(homes::add)
                continue
            }
            if (properties == null) {
                // A VPN that carries this app and of which nothing can be read is not taken on trust.
                if (carries && !own) return true
                continue
            }
            if (properties.linkAddresses.any { it.address == address }) return true
            if (carries && !own && routed(properties, address)) return true
        }
        // The same asked of the device itself, for a tunnel that Android does not show to this app: an address
        // that a connection other than a home network has is this device's own as well.
        val holder = runCatching { NetworkInterface.getByInetAddress(address) }.getOrNull() ?: return false
        return runCatching { !holder.isLoopback && holder.name !in homes }.getOrDefault(false)
    }

    /** Whether a connection's routes lead [address] into it: the narrowest route that holds the address decides. */
    private fun routed(properties: LinkProperties, address: InetAddress): Boolean {
        val decides = properties.routes
            .filter { route -> runCatching { route.destination.contains(address) }.getOrDefault(false) }
            .maxByOrNull { it.destination.prefixLength } ?: return false
        return leads(decides)
    }

    /** This device's IPv4 addresses on its home networks, each with the size of its network. */
    override fun addresses(): List<LocalNetwork.Address> = runCatching {
        homes().flatMap { network ->
            manager?.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull { link ->
                val address = link.address as? Inet4Address ?: return@mapNotNull null
                LocalNetwork.Address(address, link.prefixLength, LocalNetwork.broadcastOf(address, link.prefixLength))
            }
        }
    }.getOrDefault(emptyList())

    /**
     * The Wi-Fi or cable network this device is on, apart from any VPN over it. Where it is on several (Wi-Fi
     * and a cable, say), the one that [to], the TV's address, lies in: not simply the first.
     */
    private fun home(to: InetAddress? = null): Network? {
        val all = homes()
        if (all.size < 2 || to !is Inet4Address) return all.firstOrNull()
        return all.firstOrNull { network ->
            manager?.getLinkProperties(network)?.linkAddresses.orEmpty().any { held ->
                val own = held.address as? Inet4Address ?: return@any false
                LocalNetwork.sameNetwork(own, to, held.prefixLength)
            }
        } ?: all.first()
    }

    private fun homes(): List<Network> {
        @Suppress("DEPRECATION")
        return manager?.allNetworks.orEmpty().filter { network -> manager?.getNetworkCapabilities(network)?.let(::isHome) == true }
    }

    private fun isHome(capabilities: NetworkCapabilities): Boolean =
        !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))

    private companion object {
        val GLOBAL_IPV6: InetAddress = InetAddress.getByAddress(ByteArray(16).also { it[0] = 0x20 })
    }
}
