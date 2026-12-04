package app.torrentcast.net

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Torrent Cast's own VPN: a WireGuard connection made from a file of the user's VPN provider.
 * It carries this app only (the rest of the device is left alone), and not the home network
 * (see [TunnelRoutes]), so the TV stays reachable. All of IPv6 goes into it, also with a file made for IPv4
 * alone, and names are looked up at the file's name server: nothing of this app's is left to go around it.
 * Android shows its own question the first time ([consent]), and allows one VPN on the device at a time:
 * connecting this one ends another app's.
 *
 * The file holds a private key. It is kept in the app's private storage, is never logged or shown, and
 * none of the app's storage goes into a backup.
 */
class BuiltInVpn(context: Context, private val scope: CoroutineScope) {
    sealed interface State {
        /** No WireGuard file has been added. */
        data object NoFile : State

        /** Not connected. [problem]: why the last try failed, if it did. */
        data class Off(val problem: String? = null) : State

        data object Connecting : State

        /** Connected. [answered]: the VPN's server has been heard from (it only speaks once something is sent). */
        data class On(val answered: Boolean) : State
    }

    private val context = context.applicationContext
    private val file = File(this.context.filesDir, "vpn/tunnel.conf")
    private val _state = MutableStateFlow<State>(if (file.isFile) State.Off() else State.NoFile)
    val state: StateFlow<State> = _state

    private val work = Mutex()
    private var backend: GoBackend? = null
    private var watch: Job? = null

    private val tunnel = object : Tunnel {
        override fun getName(): String = "torrentcast"

        override fun onStateChange(newState: Tunnel.State) {
            // Android took the VPN away (another VPN app connected, or the user ended it in Android's settings).
            if (newState == Tunnel.State.DOWN && _state.value.let { it is State.On || it is State.Connecting }) {
                _state.value = State.Off()
            }
        }
    }

    val hasFile: Boolean get() = _state.value != State.NoFile

    /** Connected, or on its way there. */
    val isOn: Boolean get() = _state.value.let { it is State.On || it is State.Connecting }

    /** Android's own "connection request" question, when it has not been answered yet; null when it has. */
    fun consent(): Intent? = runCatching { VpnService.prepare(context) }.getOrNull()

    /** Takes a WireGuard file. Returns what is wrong with it, or null when it has been kept. */
    suspend fun add(bytes: ByteArray): String? = work.withLock {
        withContext(Dispatchers.IO) {
            val text = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull()
            if (bytes.size > MAX_FILE || text == null || !text.contains("[Interface]", ignoreCase = true)) {
                return@withContext "That is not a WireGuard file (one from your VPN provider, ending in .conf)."
            }
            try {
                prepare(text)
            } catch (error: BadConfigException) {
                return@withContext "That WireGuard file cannot be read: ${describe(error)}."
            } catch (error: Unfit) {
                return@withContext "That WireGuard file ${error.why}"
            } catch (error: Exception) {
                return@withContext "That WireGuard file cannot be read."
            }
            try {
                // Written beside it and then moved into place: a half-written file never stands in for the old one.
                file.parentFile?.mkdirs()
                val fresh = File(file.path + ".new")
                fresh.writeText(text, Charsets.UTF_8)
                if (!fresh.renameTo(file)) {
                    fresh.delete()
                    return@withContext "The WireGuard file could not be kept on this device."
                }
            } catch (error: Exception) {
                return@withContext "The WireGuard file could not be kept on this device."
            }
            if (_state.value == State.NoFile) _state.value = State.Off()
            null
        }
    }

    /** Disconnects and forgets the file. */
    suspend fun remove() = work.withLock {
        down()
        withContext(Dispatchers.IO) {
            file.delete()
            File(file.path + ".new").delete()  // a copy left behind by a write that was cut short: it holds the same key
        }
        _state.value = State.NoFile
    }

    /** Connects. Returns what went wrong, or null when the connection is up. Needs [consent] to be null. */
    suspend fun connect(): String? = work.withLock {
        if (_state.value is State.On) return@withLock null
        if (!file.isFile) return@withLock "No WireGuard file has been added."
        _state.value = State.Connecting
        val problem = withContext(Dispatchers.IO) {
            try {
                val config = prepare(file.readText(Charsets.UTF_8))
                val engine = backend ?: GoBackend(context).also { backend = it }
                engine.setState(tunnel, Tunnel.State.UP, config)
                null
            } catch (error: BackendException) {
                when (error.reason) {
                    BackendException.Reason.VPN_NOT_AUTHORIZED -> "Android has not allowed Torrent Cast to connect a VPN yet."
                    BackendException.Reason.DNS_RESOLUTION_FAILURE -> "the VPN server's name could not be looked up (is this device online?)."
                    else -> "Android would not start it (${error.reason.name.lowercase().replace('_', ' ')})."
                }
            } catch (error: BadConfigException) {
                "the WireGuard file cannot be read: ${describe(error)}."
            } catch (error: Unfit) {
                "the WireGuard file ${error.why}"
            } catch (error: LinkageError) {
                "its engine could not be loaded on this device."
            } catch (error: Exception) {
                // The kind of error only: its own text is not shown, in case it quotes the file.
                "${error.javaClass.simpleName}."
            }
        }
        if (problem != null) {
            val message = "The VPN did not connect: $problem"
            _state.value = State.Off(message)
            return@withLock message
        }
        _state.value = State.On(answered = false)
        watch?.cancel()
        watch = scope.launch { listen() }
        null
    }

    suspend fun disconnect() = work.withLock { down() }

    private suspend fun down() {
        watch?.cancel()
        watch = null
        val engine = backend
        if (engine != null && _state.value.let { it is State.On || it is State.Connecting }) {
            withContext(Dispatchers.IO) { runCatching { engine.setState(tunnel, Tunnel.State.DOWN, null) } }
        }
        if (_state.value != State.NoFile) _state.value = State.Off()
    }

    /** While connected: notes when the VPN's server has answered. */
    private suspend fun listen() {
        while (scope.isActive && _state.value is State.On) {
            val answered = withContext(Dispatchers.IO) {
                runCatching {
                    val statistics = backend?.getStatistics(tunnel) ?: return@runCatching false
                    statistics.peers().any { (statistics.peer(it)?.latestHandshakeEpochMillis() ?: 0L) > 0L }
                }.getOrDefault(false)
            }
            val now = _state.value
            if (now is State.On && now.answered != answered) _state.value = State.On(answered)
            delay(3000)
        }
    }

    /**
     * The file as this app uses it: for this app alone, without the home network, and with all of IPv6 taken
     * in (see [TunnelRoutes.plan]). Throws [Unfit] for a file that would let something go around the VPN.
     */
    private fun prepare(text: String): Config {
        val parsed = Config.parse(text.byteInputStream(Charsets.UTF_8))
        val from = parsed.`interface`
        // Names are looked up at the file's name server, inside the VPN. Without one Android asks the home
        // network's instead, outside the VPN: which sites and trackers are looked up would show there.
        if (from.dnsServers.isEmpty()) {
            throw Unfit(
                "names no name server (a DNS line under [Interface]): names would be looked up outside the VPN. " +
                    "Add the line your VPN provider gives for it."
            )
        }
        // IPv6 does not work where packets may be smaller than 1280 bytes: it could not be taken into such a VPN.
        if (from.mtu.isPresent && from.mtu.get() < IPV6_MIN_MTU) {
            throw Unfit(
                "sets an MTU under $IPV6_MIN_MTU, which leaves no room for IPv6: IPv6 could not be kept inside the VPN. " +
                    "Set MTU = $IPV6_MIN_MTU, or take the line out."
            )
        }
        val own = Interface.Builder()
            .addAddresses(from.addresses)
            .addDnsServers(from.dnsServers)
            .addDnsSearchDomains(from.dnsSearchDomains)
            .setKeyPair(from.keyPair)
            .includeApplication(context.packageName)
        // An IPv6 address of its own where the file gives none: what this app sends to an IPv6 address then
        // leaves from that one, into the VPN, and Android tries a site's IPv4 address first.
        if (from.addresses.none { it.address is Inet6Address }) own.addAddress(InetNetwork.parse(spareIpv6()))
        from.listenPort.ifPresent { own.setListenPort(it) }
        from.mtu.ifPresent { own.setMtu(it) }
        val dns = from.dnsServers.mapNotNull { it.hostAddress }
        val config = Config.Builder().setInterface(own.build())
        val routes = ArrayList<TunnelRoutes.Route>()
        val plan = TunnelRoutes.plan(parsed.peers.map { peer -> peer.allowedIps.map { it.toString() } }, dns)
        for ((index, peer) in parsed.peers.withIndex()) {
            val carried = plan[index]
            carried.mapNotNullTo(routes) { entry -> TunnelRoutes.parse(entry)?.let { TunnelRoutes.Route(it) } }
            val copy = Peer.Builder().setPublicKey(peer.publicKey).addAllowedIps(carried.map { InetNetwork.parse(it) })
            peer.endpoint.ifPresent { copy.setEndpoint(it) }
            peer.persistentKeepalive.ifPresent { copy.setPersistentKeepalive(it) }
            peer.preSharedKey.ifPresent { copy.setPreSharedKey(it) }
            config.addPeer(copy.build())
        }
        // A name server at a home address that the file does not send through the VPN stays outside it (see
        // TunnelRoutes.carried): Android would ask it over the home network, where names are not to be looked up.
        for (server in from.dnsServers) {
            val address = (server as? Inet4Address)?.hostAddress?.let(TunnelRoutes::parse) ?: continue
            if (routes.none { it.net.holds(address.address) }) {
                throw Unfit(
                    "names a name server that its AllowedIPs do not send through the VPN: names would be looked up outside it. " +
                        "Use the DNS line your VPN provider gives, with AllowedIPs = 0.0.0.0/0."
                )
            }
        }
        // Torrents are tied to this connection: one that takes only some addresses would let the rest go beside it.
        if (!TunnelRoutes.carriesInternet(routes)) {
            throw Unfit(
                "does not send all internet traffic through the VPN (its AllowedIPs would be 0.0.0.0/0 for that): " +
                    "torrents could go around it."
            )
        }
        return config.build()
    }

    /**
     * An IPv6 address of the kind a private network gives itself, drawn anew each time: nobody on the
     * internet has it, and it is the same for no two connections.
     */
    private fun spareIpv6(): String {
        val drawn = ByteArray(7).also { SecureRandom().nextBytes(it) }
        val hex = drawn.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return "fd${hex.substring(0, 2)}:${hex.substring(2, 6)}:${hex.substring(6, 10)}:${hex.substring(10, 14)}::1/128"
    }

    /** Where in the file the trouble is, without anything of the file itself (it holds a key). */
    private fun describe(error: BadConfigException): String =
        "${error.reason.name.lowercase().replace('_', ' ')} in ${error.location.name.lowercase().replace('_', ' ')} of [${error.section.name.lowercase()}]"

    /** A file that can be read but must not be used. [why] ends the sentence "the WireGuard file …". */
    private class Unfit(val why: String) : Exception()

    private companion object {
        const val MAX_FILE = 64 * 1024
        const val IPV6_MIN_MTU = 1280
    }
}
