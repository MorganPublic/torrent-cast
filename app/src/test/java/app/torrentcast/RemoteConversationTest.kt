package app.torrentcast

import app.torrentcast.proto.ProtoWriter
import app.torrentcast.proto.readDelimited
import app.torrentcast.proto.writeDelimited
import app.torrentcast.remote.NotPairedException
import app.torrentcast.remote.RemoteConnection
import app.torrentcast.remote.RemoteIdentity
import app.torrentcast.remote.RemoteKeys
import app.torrentcast.remote.RemotePairing
import app.torrentcast.remote.RemoteVolume
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A pair of connected sockets on this machine: [near] is the app's end, [far] plays the TV. */
class Wire : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val near = Socket(InetAddress.getLoopbackAddress(), server.localPort)
    val far: Socket = server.accept()

    override fun close() {
        runCatching { near.close() }
        runCatching { far.close() }
        runCatching { server.close() }
    }
}

/** Runs [tv] on its own thread; [join] hands back what it returned, or throws what it threw. */
fun <T> playTv(tv: () -> T): CompletableFuture<T> {
    val result = CompletableFuture<T>()
    thread(isDaemon = true, name = "stand-in-tv") {
        try {
            result.complete(tv())
        } catch (error: Throwable) {
            result.completeExceptionally(error)
        }
    }
    return result
}

fun <T> CompletableFuture<T>.join5(): T = get(5, TimeUnit.SECONDS)

class RemoteConversationTest {
    private val client = RemoteIdentity.parseCertificate(Base64.getDecoder().decode(Vectors.PAIR_CLIENT_CERT))
    private val server = RemoteIdentity.parseCertificate(Base64.getDecoder().decode(Vectors.PAIR_SERVER_CERT))

    private fun pairing(wire: Wire) =
        RemotePairing(wire.near.getInputStream(), wire.near.getOutputStream(), client, server, wire.near)

    /** The TV's side of a pairing up to the code being on its screen; returns what the app sent, in order. */
    private fun tvShowsCode(wire: Wire): List<String> {
        val input = wire.far.getInputStream()
        val output = wire.far.getOutputStream()
        val got = ArrayList<String>()
        got += readDelimited(input)!!.hex()
        writeDelimited(output, Vectors.TV_PAIRING_REQUEST_ACK.unhex())
        got += readDelimited(input)!!.hex()
        // the TV's own options: it shows the code (role OUTPUT)
        val encoding = ProtoWriter().int(1, 3).int(2, 6)
        writeDelimited(output, ProtoWriter().int(1, 2).int(2, 200).message(20, ProtoWriter().message(2, encoding).int(3, 2)).toByteArray())
        got += readDelimited(input)!!.hex()
        writeDelimited(output, Vectors.TV_CONFIGURATION_ACK.unhex())
        return got
    }

    @Test
    fun pairingSendsWhatAndroidtvremote2Sends() = Wire().use { wire ->
        val tv = playTv {
            val got = tvShowsCode(wire)
            val secret = readDelimited(wire.far.getInputStream())!!.hex()
            writeDelimited(wire.far.getOutputStream(), Vectors.TV_SECRET_ACK.unhex())
            got + secret
        }
        val pairing = pairing(wire)
        pairing.start("Torrent Cast")
        pairing.finish(Vectors.PAIR_CODE)
        val sent = tv.join5()
        assertEquals(Vectors.POLO_PAIRING_REQUEST, sent[0])
        assertEquals(Vectors.POLO_OPTIONS, sent[1])
        assertEquals(Vectors.POLO_CONFIGURATION, sent[2])
        val expected = ProtoWriter().int(1, 2).int(2, 200).message(40, ProtoWriter().bytes(1, Vectors.PAIR_SECRET.unhex()))
        assertEquals(expected.toByteArray().hex(), sent[3])
    }

    @Test
    fun secretLayoutMatchesAndroidtvremote2() {
        val expected = ProtoWriter().int(1, 2).int(2, 200).message(40, ProtoWriter().bytes(1, ByteArray(32) { it.toByte() }))
        assertEquals(Vectors.POLO_SECRET, expected.toByteArray().hex())
    }

    @Test
    fun aCodeTheTvRefusesIsNotAPairing() {
        for (refusal in listOf("status", "hangup")) Wire().use { wire ->
            val tv = playTv {
                tvShowsCode(wire)
                readDelimited(wire.far.getInputStream())
                if (refusal == "status") writeDelimited(wire.far.getOutputStream(), Vectors.TV_BAD_SECRET.unhex())
                wire.far.close()
            }
            val pairing = pairing(wire)
            pairing.start("Torrent Cast")
            assertThrows(refusal, NotPairedException::class.java) { pairing.finish(Vectors.PAIR_CODE) }
            tv.join5()
        }
    }

    @Test
    fun aMistypedCodeIsNotSent() = Wire().use { wire ->
        val tv = playTv { tvShowsCode(wire) }
        val pairing = pairing(wire)
        pairing.start("Torrent Cast")
        tv.join5()
        assertThrows(NotPairedException::class.java) { pairing.finish("ZZZZZZ") }
        assertEquals(0, wire.far.getInputStream().available())
    }

    @Test
    fun remoteAnswersTheTvAndSendsKeys() = Wire().use { wire ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val input = wire.far.getInputStream()
            val output = wire.far.getOutputStream()
            val tv = playTv {
                val got = ArrayList<String>()
                writeDelimited(output, Vectors.TV_CONFIGURE.unhex())
                got += readDelimited(input)!!.hex()
                writeDelimited(output, Vectors.TV_SET_ACTIVE.unhex())
                got += readDelimited(input)!!.hex()
                writeDelimited(output, Vectors.TV_VOLUME.unhex())
                writeDelimited(output, Vectors.TV_PING.unhex())
                got += readDelimited(input)!!.hex()
                writeDelimited(output, Vectors.TV_START.unhex())
                got += readDelimited(input)!!.hex()  // the key
                got += readDelimited(input)!!.hex()  // the link
                got
            }
            val remote = RemoteConnection(wire.near.getInputStream(), wire.near.getOutputStream(), wire.near, scope,
                System::currentTimeMillis, enableIme = false)
            remote.start()
            runBlocking {
                assertTrue(remote.awaitStarted(5000))
                remote.key(RemoteKeys.code("up")!!)
                remote.launch("https://www.youtube.com/watch?v=abc")
                val state = withTimeout(5000) { remote.state.first { it.volume != null && it.started } }
                assertEquals(RemoteVolume(23, 100, true), state.volume)
                assertEquals(true, state.isOn)
                assertEquals("Chromecast", state.model)
                assertEquals("Google", state.vendor)
            }
            val sent = tv.join5()
            assertEquals(Vectors.REMOTE_CONFIGURE_REPLY, sent[0])
            assertEquals(Vectors.REMOTE_SET_ACTIVE_REPLY, sent[1])
            assertEquals(Vectors.REMOTE_PING_RESPONSE, sent[2])
            assertEquals(Vectors.REMOTE_KEY_UP, sent[3])
            assertEquals(Vectors.REMOTE_APP_LINK, sent[4])
            runBlocking { remote.close() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun textGoesToTheFieldTheTvNamed() = Wire().use { wire ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val input = wire.far.getInputStream()
            val output = wire.far.getOutputStream()
            val tv = playTv {
                writeDelimited(output, Vectors.TV_IME_KEY_INJECT.unhex())
                writeDelimited(output, Vectors.TV_START.unhex())
                readDelimited(input)!!.hex()
            }
            val remote = RemoteConnection(wire.near.getInputStream(), wire.near.getOutputStream(), wire.near, scope,
                System::currentTimeMillis, enableIme = true)
            remote.start()
            runBlocking {
                assertTrue(remote.awaitStarted(5000))
                assertEquals("com.google.android.youtube.tv", remote.state.value.currentApp)
                remote.text("hi")
            }
            assertEquals(Vectors.REMOTE_TEXT_HI, tv.join5())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aTvThatHangsUpIsNoticed() = Wire().use { wire ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val remote = RemoteConnection(wire.near.getInputStream(), wire.near.getOutputStream(), wire.near, scope,
                System::currentTimeMillis, enableIme = false)
            remote.start()
            wire.far.close()
            runBlocking {
                assertEquals(false, remote.awaitStarted(5000))
                withTimeout(5000) { remote.closed.await() }
                Unit
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aRunOfKeyPressesIsNotTakenForSilence() = Wire().use { wire ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val now = AtomicLong(0)
            writeDelimited(wire.far.getOutputStream(), Vectors.TV_START.unhex())
            val remote = RemoteConnection(wire.near.getInputStream(), wire.near.getOutputStream(), wire.near, scope,
                now::get, enableIme = false)
            remote.start()
            runBlocking {
                assertTrue(remote.awaitStarted(5000))
                // A TV answers no key press and does not ping while keys come in: two presses 15 seconds apart,
                // the second one 30 seconds after the TV was last heard.
                now.addAndGet(15_000)
                remote.key(RemoteKeys.code("up")!!)
                now.addAndGet(15_000)
                remote.key(RemoteKeys.code("up")!!)
                delay(2500)  // the idle check has looked at least once since
                assertEquals("ended in the middle of a run of key presses", false, remote.closed.isCompleted)
                // Nothing either way for longer than a TV stays silent: it has gone.
                now.addAndGet(17_000)
                assertEquals("the TV stopped answering", withTimeout(5000) { remote.closed.await() }?.message)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun keyNames() {
        assertEquals(24, RemoteKeys.code("volup"))
        assertEquals(24, RemoteKeys.code("KEYCODE_VOLUME_UP"))
        assertEquals(23, RemoteKeys.code("OK"))
        assertEquals(178, RemoteKeys.code("tv_input"))
        assertEquals(null, RemoteKeys.code("no-such-key"))
    }
}
