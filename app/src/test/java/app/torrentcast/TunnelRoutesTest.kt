package app.torrentcast

import app.torrentcast.net.TunnelRoutes
import app.torrentcast.net.TunnelRoutes.Net
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelRoutesTest {
    private fun net(text: String): Net = TunnelRoutes.parse(text)!!

    private fun address(text: String): Long = net(text).address

    @Test
    fun networksAreReadAndWrittenBack() {
        assertEquals("10.1.0.0/16", net("10.1.3.4/16").toString())
        assertEquals("8.8.8.8/32", net("8.8.8.8").toString())
        assertEquals("0.0.0.0/0", net(" 0.0.0.0/0 ").toString())
        for (bad in listOf("::/0", "fd00::1", "1.2.3", "1.2.3.4.5", "1.2.3.256", "1.2.3.4/33", "1.2.3.4/x", "a.b.c.d", "")) {
            assertNull(bad, TunnelRoutes.parse(bad))
        }
    }

    @Test
    fun everythingWithoutTheHomeNetworkIsExactlyTheRest() {
        val left = TunnelRoutes.without(net("0.0.0.0/0"))
        for (one in left) for (home in TunnelRoutes.HOME) assertFalse("$one reaches into $home", one.overlaps(home))
        for (a in left) for (b in left) if (a !== b) assertFalse("$a and $b overlap", a.overlaps(b))
        val addresses = left.sumOf { 1L shl (32 - it.prefix) }
        val home = TunnelRoutes.HOME.sumOf { 1L shl (32 - it.prefix) }
        assertEquals("nothing else is lost", (1L shl 32) - home, addresses)

        fun carried(text: String) = left.any { it.holds(address(text)) }
        assertTrue(carried("8.8.8.8"))
        assertTrue(carried("172.15.255.255"))
        assertTrue(carried("172.32.0.0"))
        assertTrue(carried("100.64.0.1"))
        for (stays in listOf("192.168.1.20", "10.0.2.2", "172.16.0.1", "172.31.255.255", "169.254.1.1", "224.0.0.251", "239.255.255.250", "255.255.255.255")) {
            assertFalse("$stays would go into the tunnel", carried(stays))
        }
    }

    @Test
    fun aNetworkOutsideTheHomeOnesIsLeftAsItIs() {
        assertEquals(listOf(net("203.0.113.0/24")), TunnelRoutes.without(net("203.0.113.0/24")))
        assertEquals(emptyList<Net>(), TunnelRoutes.without(net("192.168.7.0/24")))
        assertEquals(listOf("11.0.0.0/8"), TunnelRoutes.without(net("10.0.0.0/7")).map { it.toString() })
    }

    @Test
    fun theVpnsOwnNameServerStillGoesThroughIt() {
        val carried = TunnelRoutes.carried(listOf("0.0.0.0/0", "::/0"), listOf("10.99.0.1", "fd00::1"))
        assertTrue("IPv6 is passed on as it is", "::/0" in carried)
        assertTrue("10.99.0.1/32" in carried)
        assertFalse(carried.any { it.startsWith("192.168.") || it == "10.0.0.0/8" })
        // A name server the file did not send through this peer is not added to it.
        assertFalse("10.99.0.1/32" in TunnelRoutes.carried(listOf("203.0.113.0/24"), listOf("10.99.0.1")))
        // A file that only leads to a private network carries nothing.
        assertEquals(emptyList<String>(), TunnelRoutes.carried(listOf("192.168.8.0/24", "10.8.0.0/24"), emptyList()))
    }

    @Test
    fun aFileForIpv4AloneStillTakesIpv6In() {
        // Left where it is, IPv6 would go around the VPN: the first peer is given all of it.
        val plan = TunnelRoutes.plan(listOf(listOf("0.0.0.0/0")), listOf("10.2.0.1"))
        assertEquals(1, plan.size)
        assertTrue("::/0" in plan[0])
        assertTrue("10.2.0.1/32" in plan[0])
        assertFalse("0.0.0.0/0" in plan[0])
        // A file that names all of IPv6 itself is left as it is, however it writes it and whichever peer has it.
        val own = TunnelRoutes.plan(listOf(listOf("0.0.0.0/0"), listOf("0:0:0:0:0:0:0:0/0")), emptyList())
        assertEquals(1, own.flatten().count(TunnelRoutes::isAllIpv6))
        assertFalse(own[0].any(TunnelRoutes::isAllIpv6))
        // A part of IPv6 is not all of it: the rest would still go around.
        val part = TunnelRoutes.plan(listOf(listOf("0.0.0.0/0", "2000::/3"), listOf("203.0.113.0/24")), emptyList())
        assertTrue("::/0" in part[0] && "2000::/3" in part[0])
        assertEquals(listOf("203.0.113.0/24"), part[1])
        assertEquals(emptyList<List<String>>(), TunnelRoutes.plan(emptyList(), emptyList()))
    }

    @Test
    fun allOfIpv6IsToldFromAPartOfItAndFromIpv4() {
        for (all in listOf("::/0", " ::/0 ", "0:0:0:0:0:0:0:0/0", "::/00")) assertTrue(all, TunnelRoutes.isAllIpv6(all))
        for (other in listOf("0.0.0.0/0", "::/1", "2000::/3", "::", "::/", "fd00::1/128", "")) assertFalse(other, TunnelRoutes.isAllIpv6(other))
    }

    private fun routes(vararg carried: String) = carried.map { TunnelRoutes.Route(net(it)) }

    @Test
    fun aVpnCountsOnlyWhenItCarriesTheInternet() {
        assertTrue(TunnelRoutes.carriesInternet(routes("0.0.0.0/0")))
        assertTrue("the two halves some VPN apps set", TunnelRoutes.carriesInternet(routes("0.0.0.0/1", "128.0.0.0/1")))
        assertTrue("all but the home networks", TunnelRoutes.carriesInternet(TunnelRoutes.without(net("0.0.0.0/0")).map { TunnelRoutes.Route(it) }))
        assertFalse("an office network", TunnelRoutes.carriesInternet(routes("10.0.0.0/8", "192.168.0.0/16")))
        assertFalse("a few sites", TunnelRoutes.carriesInternet(routes("203.0.113.0/24")))
        assertFalse("half of it", TunnelRoutes.carriesInternet(routes("0.0.0.0/1")))
        assertFalse(TunnelRoutes.carriesInternet(emptyList()))
    }

    @Test
    fun whatIsKeptOutOfAVpnIsCounted() {
        // The VPN's own server kept out: not one address may be missing. What a torrent sends to that one
        // would leave beside the VPN, and the torrent engine cannot be kept from asking its way there.
        val spared = routes("0.0.0.0/0") + TunnelRoutes.Route(net("203.0.113.7/32"), carried = false)
        assertEquals(1L, TunnelRoutes.leftOut(spared))
        assertFalse(TunnelRoutes.carriesInternet(spared))
        // A whole network kept out: the narrower route decides for what it holds.
        val split = routes("0.0.0.0/0") + TunnelRoutes.Route(net("203.0.0.0/16"), carried = false)
        assertEquals(65_536L, TunnelRoutes.leftOut(split))
        assertFalse(TunnelRoutes.carriesInternet(split))
        // Home networks kept out count for nothing: they are not the internet.
        val homeOut = routes("0.0.0.0/0") + TunnelRoutes.Route(net("192.168.0.0/16"), carried = false)
        assertEquals(0L, TunnelRoutes.leftOut(homeOut))
        assertTrue(TunnelRoutes.carriesInternet(homeOut))
    }
}
