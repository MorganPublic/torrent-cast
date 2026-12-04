package app.torrentcast

import app.torrentcast.remote.KnownTvs
import app.torrentcast.remote.RemoteConnection
import app.torrentcast.remote.RemoteIdentity
import app.torrentcast.remote.forgetIdentity
import java.io.File
import java.net.SocketException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KnownTvsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val tv = RemoteIdentity.generate("atvremote/Living Room TV").certificate
    private val other = RemoteIdentity.generate("atvremote/Impostor").certificate
    private val third = RemoteIdentity.generate("atvremote/Third").certificate

    @Test
    fun onlyAPairedTvIsAccepted() {
        val dir = folder.root
        assertFalse(KnownTvs.accepts(dir, "192.168.1.20", tv))  // never paired: nothing is known

        KnownTvs.paired(dir, "192.168.1.20", tv)
        assertTrue(KnownTvs.accepts(dir, "192.168.1.20", tv))
        assertTrue(KnownTvs.accepts(dir, "192.168.1.77", tv))   // the same TV at a new address
        assertFalse(KnownTvs.accepts(dir, "192.168.1.20", other))
        assertFalse(KnownTvs.accepts(dir, "192.168.1.77", other))
    }

    @Test
    fun theFirstConnectionAfterAPairingSettlesTheRemotePortsCertificate() {
        val dir = folder.root
        KnownTvs.paired(dir, "192.168.1.20", tv)
        assertFalse(KnownTvs.accepts(dir, "192.168.1.99", other))  // only at the address that was paired with
        assertTrue(KnownTvs.accepts(dir, "192.168.1.20", other))   // once: the remote port's own certificate
        assertTrue(KnownTvs.accepts(dir, "192.168.1.20", other))
        assertTrue(KnownTvs.accepts(dir, "192.168.1.20", tv))
        assertFalse(KnownTvs.accepts(dir, "192.168.1.20", third))  // and then the list is closed
    }

    @Test
    fun aMatchingFirstConnectionClosesTheListToo() {
        val dir = folder.root
        KnownTvs.paired(dir, "192.168.1.20", tv)
        assertTrue(KnownTvs.accepts(dir, "192.168.1.20", tv))
        assertFalse(KnownTvs.accepts(dir, "192.168.1.20", other))
        assertEquals(1, File(dir, KnownTvs.FILE).readLines().count { it.isNotBlank() })
    }

    @Test
    fun forgettingThePairingForgetsTheTv() {
        val dir = folder.root
        KnownTvs.paired(dir, "192.168.1.20", tv)
        forgetIdentity(dir)
        assertFalse(KnownTvs.accepts(dir, "192.168.1.20", tv))
    }

    @Test
    fun aLineThatWentDownIsNotTakenForARefusal() {
        assertTrue(RemoteConnection.hungUp(SSLException("Read error: ssl=0x7: I/O error during system call, Connection reset by peer")))
        assertTrue(RemoteConnection.hungUp(SSLHandshakeException("Handshake failed").apply { initCause(SocketException("Software caused connection abort")) }))
        assertFalse(RemoteConnection.hungUp(SSLHandshakeException("Read error: SSLV3_ALERT_CERTIFICATE_UNKNOWN")))
        assertFalse(RemoteConnection.hungUp(SSLException("Connection closed by peer")))
    }

    @Test
    fun whatAPairingLeavesOpenClosesByItself() {
        val dir = folder.root
        KnownTvs.paired(dir, "192.168.1.20", tv, now = 1_000_000)
        // Too late: what answers there with another certificate is no longer taken.
        assertFalse(KnownTvs.accepts(dir, "192.168.1.20", other, now = 1_000_001 + KnownTvs.PENDING_MS))
        // A clock that was set back does not keep it open for longer than it ever was.
        assertFalse(KnownTvs.accepts(dir, "192.168.1.20", other, now = 1_000_000 - 10 * KnownTvs.PENDING_MS))
        assertTrue(KnownTvs.accepts(dir, "192.168.1.20", tv, now = 1_000_001 + KnownTvs.PENDING_MS))
    }

    @Test
    fun aNewPairingEndsWhatAnEarlierOneLeftOpen() {
        val dir = folder.root
        KnownTvs.paired(dir, "192.168.1.20", tv, now = 1_000_000)
        KnownTvs.paired(dir, "192.168.1.30", third, now = 1_000_500)
        assertFalse(KnownTvs.accepts(dir, "192.168.1.20", other, now = 1_001_000))
        assertTrue(KnownTvs.accepts(dir, "192.168.1.30", other, now = 1_001_000))
        assertTrue(KnownTvs.accepts(dir, "192.168.1.20", tv, now = 1_001_000))
    }
}
