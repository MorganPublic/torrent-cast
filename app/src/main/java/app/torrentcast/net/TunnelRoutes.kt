package app.torrentcast.net

/**
 * Which addresses the built-in VPN carries. A WireGuard file usually says "everything" (0.0.0.0/0); here the
 * home network is cut out of that, so that the TV, and this device as the TV reaches it, stay where they are.
 * Plain arithmetic on addresses: nothing of Android or of the WireGuard library in it.
 */
object TunnelRoutes {
    /** An IPv4 network: its first address as a number, and how many leading bits are fixed. */
    data class Net(val address: Long, val prefix: Int) {
        val size: Long get() = 1L shl (32 - prefix)

        fun holds(other: Long): Boolean = other >= address && other < address + size

        fun overlaps(other: Net): Boolean = holds(other.address) || other.holds(address)

        fun covers(other: Net): Boolean = prefix <= other.prefix && holds(other.address)

        fun halves(): List<Net> = listOf(Net(address, prefix + 1), Net(address + size / 2, prefix + 1))

        override fun toString(): String =
            "${address shr 24 and 255}.${address shr 16 and 255}.${address shr 8 and 255}.${address and 255}/$prefix"
    }

    /** Never through the tunnel: home networks, addresses a device gives itself, and messages to "everyone here". */
    val HOME = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "224.0.0.0/4", "255.255.255.255/32")
        .map { parse(it)!! }

    /** "10.1.0.0/16" or "10.1.0.1"; null for anything else (an IPv6 network among them). */
    fun parse(text: String): Net? {
        val parts = text.trim().split('/')
        if (parts.size > 2) return null
        val bytes = parts[0].split('.')
        if (bytes.size != 4) return null
        var address = 0L
        for (byte in bytes) {
            val value = byte.toIntOrNull()?.takeIf { it in 0..255 && byte.length <= 3 } ?: return null
            address = address shl 8 or value.toLong()
        }
        val prefix = if (parts.size == 2) parts[1].toIntOrNull()?.takeIf { it in 0..32 } ?: return null else 32
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        return Net(address and mask, prefix)
    }

    /** [net] without the [holes]: the networks that together are exactly what is left. */
    fun without(net: Net, holes: List<Net> = HOME): List<Net> {
        val hit = holes.firstOrNull { it.overlaps(net) } ?: return listOf(net)
        if (hit.covers(net)) return emptyList()
        return net.halves().flatMap { without(it, holes) }
    }

    /**
     * What a peer of the file is given to carry instead of [allowed]: the same without the home network, plus
     * the VPN's own name servers ([dns]) where the file sent them through this peer (they are often at an
     * address that looks like a home one). IPv6 networks are passed on as they are ([plan] adds to them).
     */
    fun carried(allowed: List<String>, dns: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        val nets = ArrayList<Net>()
        for (entry in allowed) {
            val net = parse(entry)
            if (net == null) out += entry.trim() else nets += net
        }
        for (net in nets) without(net).forEach { out += it.toString() }
        for (server in dns) {
            val address = parse(server)?.takeIf { it.prefix == 32 } ?: continue
            if (nets.any { it.holds(address.address) } && HOME.any { it.holds(address.address) }) out += address.toString()
        }
        return out.toList()
    }

    /** All of IPv6, as a network. */
    const val ALL_IPV6 = "::/0"

    /** Whether an entry is all of IPv6, however its address is written ("::/0", "0:0:0:0:0:0:0:0/0"). */
    fun isAllIpv6(entry: String): Boolean {
        val parts = entry.trim().split('/')
        return parts.size == 2 && ':' in parts[0] && parts[1].toIntOrNull() == 0
    }

    /**
     * What each peer of a file is given to carry ([allowed]: what the file allows each of them): [carried] for
     * each, and all of IPv6 for the first where the file gives it to none. A file made for IPv4 alone would
     * otherwise leave IPv6 where it is: what this app sends to an IPv6 address would then go around the VPN,
     * from the device's own address. Sent into the VPN it ends at a server that has no IPv6 for it.
     */
    fun plan(allowed: List<List<String>>, dns: List<String>): List<List<String>> {
        val lists = allowed.map { carried(it, dns) }
        if (lists.isEmpty() || lists.any { list -> list.any(::isAllIpv6) }) return lists
        return listOf(lists[0] + ALL_IPV6) + lists.drop(1)
    }

    /** A route of a VPN: a network, and whether it leads into the VPN ([carried]) or is kept out of it. */
    data class Route(val net: Net, val carried: Boolean = true)

    /** No place on the internet: home networks, and the other addresses nobody out there has. */
    private val NOT_PUBLIC = HOME + listOf("0.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "240.0.0.0/4").map { parse(it)!! }

    /**
     * How many addresses of the internet these routes leave outside the VPN. For each address the narrowest
     * route that holds it decides, as it does where the device sends its traffic.
     */
    fun leftOut(routes: List<Route>): Long {
        val edges = java.util.TreeSet<Long>()
        edges += 0L
        edges += 1L shl 32
        for (net in routes.map { it.net } + NOT_PUBLIC) {
            edges += net.address
            edges += net.address + net.size
        }
        val points = edges.toList()
        var missing = 0L
        for (index in 0 until points.size - 1) {
            val from = points[index]
            if (NOT_PUBLIC.any { it.holds(from) }) continue
            val decides = routes.filter { it.net.holds(from) }.maxByOrNull { it.net.prefix }
            if (decides?.carried != true) missing += points[index + 1] - from
        }
        return missing
    }

    /**
     * Whether a VPN with these routes carries the whole internet: every address of it. One made for an office
     * network, or for a few sites, does not, and neither does one that keeps a single address out (its own
     * server, say): a torrent is tied to the VPN by the VPN's address, and what it sends to an address the
     * VPN has no route for leaves beside the VPN. The torrent engine can be kept from people and trackers at
     * an address, but not from asking its way there (the DHT), so none may be left out.
     */
    fun carriesInternet(routes: List<Route>): Boolean = routes.isNotEmpty() && leftOut(routes) == 0L
}
