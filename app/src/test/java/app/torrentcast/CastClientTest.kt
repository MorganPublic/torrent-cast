package app.torrentcast

import app.torrentcast.cast.APP_MEDIA_RECEIVER
import app.torrentcast.cast.CastChannel
import app.torrentcast.cast.CastClient
import app.torrentcast.cast.CastException
import app.torrentcast.cast.CastMessage
import app.torrentcast.cast.LoadRequest
import app.torrentcast.cast.LoadTrack
import app.torrentcast.cast.MediaStatus
import app.torrentcast.cast.NS_CONNECTION
import app.torrentcast.cast.NS_HEARTBEAT
import app.torrentcast.cast.NS_MEDIA
import app.torrentcast.cast.NS_RECEIVER
import app.torrentcast.cast.ReceiverStatus
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A receiver just real enough to check what the client sends and how it reads the answers: one app at a time,
 * one media session, answers carry the request's id as a TV's do.
 */
class MiniReceiver(
    private val channel: CastChannel,
    private val refuseLoad: Boolean = false,
    private val launchError: String? = null,  // the reason it gives for opening no app, when it is to refuse that
) {
    val received = CopyOnWriteArrayList<Pair<CastMessage, JSONObject>>()
    private var app: JSONObject? = null
    private var media: JSONObject? = null
    private var volume = JSONObject().put("level", 0.5).put("muted", false)

    fun start() = thread(isDaemon = true, name = "mini-receiver") {
        runCatching {
            while (true) {
                val message = channel.read() ?: break
                val data = JSONObject(message.payload)
                received += message to data
                handle(message, data)
            }
        }
    }

    fun push(namespace: String, source: String, data: JSONObject) = channel.send(CastMessage(source, "*", namespace, data.toString()))

    fun close() = channel.close()

    fun types(namespace: String) = received.filter { it.first.namespace == namespace }.map { it.second.getString("type") }

    private fun receiverStatus(requestId: Int) = JSONObject().put("type", "RECEIVER_STATUS").put("requestId", requestId)
        .put("status", JSONObject().put("volume", volume).put("applications", app?.let { JSONArray().put(it) } ?: JSONArray()))

    private fun mediaStatus(requestId: Int) = JSONObject().put("type", "MEDIA_STATUS").put("requestId", requestId)
        .put("status", media?.let { JSONArray().put(it) } ?: JSONArray())

    private fun handle(message: CastMessage, data: JSONObject) {
        val id = data.optInt("requestId", 0)
        fun reply(namespace: String, answer: JSONObject) = channel.send(CastMessage(message.destination, message.source, namespace, answer.toString()))
        when (message.namespace) {
            NS_HEARTBEAT -> if (data.getString("type") == "PING") reply(NS_HEARTBEAT, JSONObject().put("type", "PONG"))
            NS_RECEIVER -> when (data.getString("type")) {
                "GET_STATUS" -> reply(NS_RECEIVER, receiverStatus(id))
                "SET_VOLUME" -> {
                    val wanted = data.getJSONObject("volume")
                    wanted.keys().forEach { volume.put(it, wanted.get(it)) }
                    reply(NS_RECEIVER, receiverStatus(id))
                }
                "LAUNCH" -> if (launchError != null) {
                    reply(NS_RECEIVER, JSONObject().put("type", "LAUNCH_ERROR").put("requestId", id).put("reason", launchError))
                } else {
                    app = JSONObject().put("appId", data.getString("appId")).put("displayName", "Default Media Receiver")
                        .put("sessionId", "session-1").put("transportId", "transport-1").put("statusText", "Ready")
                        .put("namespaces", JSONArray().put(JSONObject().put("name", NS_MEDIA)))
                    reply(NS_RECEIVER, receiverStatus(id))
                }
                "STOP" -> {
                    app = null
                    media = null
                    channel.send(CastMessage("transport-1", message.source, NS_CONNECTION, """{"type":"CLOSE"}"""))
                    reply(NS_RECEIVER, receiverStatus(id))
                }
            }
            NS_MEDIA -> when (data.getString("type")) {
                "GET_STATUS" -> reply(NS_MEDIA, mediaStatus(id))
                "LOAD" -> if (refuseLoad) {
                    reply(NS_MEDIA, JSONObject().put("type", "LOAD_FAILED").put("requestId", id).put("detailedErrorCode", 104))
                } else {
                    val sent = data.getJSONObject("media")
                    media = JSONObject().put("mediaSessionId", 7).put("playerState", "PLAYING")
                        .put("currentTime", data.optDouble("currentTime", 0.0)).put("playbackRate", 1)
                        .put("supportedMediaCommands", 12303)
                        .put("activeTrackIds", data.optJSONArray("activeTrackIds") ?: JSONArray())
                        .put("media", JSONObject(sent.toString()).put("duration", 600.0))
                    reply(NS_MEDIA, mediaStatus(id))
                }
                "PAUSE", "PLAY", "SEEK", "EDIT_TRACKS_INFO" -> {
                    val now = media!!
                    now.remove("media")  // a TV names the video only when it changes
                    when (data.getString("type")) {
                        "PAUSE" -> now.put("playerState", "PAUSED")
                        "PLAY" -> now.put("playerState", "PLAYING")
                        "SEEK" -> now.put("currentTime", data.getDouble("currentTime"))
                        else -> now.put("activeTrackIds", data.getJSONArray("activeTrackIds"))
                    }
                    reply(NS_MEDIA, mediaStatus(id))
                }
            }
        }
    }
}

class CastClientTest {
    private fun session(
        refuseLoad: Boolean = false,
        launchError: String? = null,
        body: suspend (CastClient, MiniReceiver, () -> Unit) -> Unit,
    ) {
        Wire().use { wire ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var now = 1000L
            val receiver = MiniReceiver(CastChannel(wire.far.getInputStream(), wire.far.getOutputStream(), wire.far), refuseLoad, launchError)
            receiver.start()
            val client = CastClient(CastChannel(wire.near.getInputStream(), wire.near.getOutputStream(), wire.near), scope, { now })
            try {
                runBlocking {
                    withTimeout(15_000) {
                        client.start()
                        body(client, receiver) { now += 10_000 }
                    }
                    client.close()
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun connectsAndReadsTheTvsState() = session { client, tv, _ ->
        assertEquals("CONNECT", tv.received[0].second.getString("type"))
        assertEquals("receiver-0", tv.received[0].first.destination)
        assertEquals("sender-0", tv.received[0].first.source)
        val status = client.receiver.value!!
        assertEquals(0.5, status.volumeLevel!!, 0.0)
        assertFalse(status.muted)
        assertNull(status.app)
        assertNull(client.media.value)
        assertTrue(client.mediaKnown.value)  // no app on the TV: it is known that nothing plays
        client.setVolume(0.3)
        client.setMuted(true)
        assertEquals(0.3, client.receiver.value!!.volumeLevel!!, 1e-9)
        assertTrue(client.receiver.value!!.muted)
    }

    @Test
    fun loadNamesEveryTrackAndTheOneToShow() = session { client, tv, tick ->
        val request = LoadRequest(
            contentId = "http://192.168.1.5:4000/Film.mkv", contentType = "video/x-matroska", title = "Film",
            startAt = 90.0, activeTrackId = 2,
            tracks = listOf(LoadTrack(1, "http://192.168.1.5:4000/sub1.vtt", "English", "en"),
                LoadTrack(2, "http://192.168.1.5:4000/sub2.vtt", "Spanish", "es")),
        )
        client.load(request)
        val launch = tv.received.first { it.second.getString("type") == "LAUNCH" }.second
        assertEquals(APP_MEDIA_RECEIVER, launch.getString("appId"))
        // the app's own address is greeted before anything is sent to it
        val toApp = tv.received.filter { it.first.destination == "transport-1" }.map { it.second.getString("type") }
        assertEquals("CONNECT", toApp.first())
        val load = tv.received.first { it.second.getString("type") == "LOAD" }.second
        assertEquals("session-1", load.getString("sessionId"))
        assertEquals(90.0, load.getDouble("currentTime"), 0.0)
        assertTrue(load.getBoolean("autoplay"))
        assertEquals("[2]", load.getJSONArray("activeTrackIds").toString())
        val media = load.getJSONObject("media")
        assertEquals("BUFFERED", media.getString("streamType"))
        assertEquals("Film", media.getJSONObject("metadata").getString("title"))
        assertEquals(2, media.getJSONArray("tracks").length())
        val track = media.getJSONArray("tracks").getJSONObject(1)
        assertEquals("text/vtt", track.getString("trackContentType"))
        assertEquals("TEXT", track.getString("type"))
        assertEquals("SUBTITLES", track.getString("subtype"))
        assertEquals("es", track.getString("language"))
        assertEquals("OUTLINE", media.getJSONObject("textTrackStyle").getString("edgeType"))

        val playing = client.media.value!!
        assertTrue(client.mediaKnown.value)
        assertEquals("PLAYING", playing.playerState)
        assertEquals("Film", playing.title)
        assertEquals(600.0, playing.duration!!, 0.0)
        assertEquals(listOf(2), playing.activeTrackIds)
        assertEquals(2, playing.tracks.size)
        assertEquals(90.0, playing.position(playing.stampMs), 0.0)
        assertEquals(100.0, playing.position(playing.stampMs + 10_000), 0.0)
        assertEquals(600.0, playing.position(playing.stampMs + 3_600_000), 0.0)

        tick()
        client.pause()
        val paused = client.media.value!!
        assertEquals("PAUSED", paused.playerState)
        // the answer did not name the video again: it is still the same one
        assertEquals("Film", paused.title)
        assertEquals(request.contentId, paused.contentId)
        assertEquals(600.0, paused.duration!!, 0.0)
        assertEquals(2, paused.tracks.size)
        assertEquals(paused.currentTime, paused.position(paused.stampMs + 60_000), 0.0)

        client.seek(300.0)
        assertEquals(300.0, client.media.value!!.currentTime, 0.0)
        client.setActiveTracks(emptyList())
        assertEquals(emptyList<Int>(), client.media.value!!.activeTrackIds)
        client.setActiveTracks(listOf(1))
        assertEquals(listOf(1), client.media.value!!.activeTrackIds)
        val edits = tv.received.filter { it.second.getString("type") == "EDIT_TRACKS_INFO" }.map { it.second }
        assertEquals(7, edits[0].getInt("mediaSessionId"))
        assertEquals("[]", edits[0].getJSONArray("activeTrackIds").toString())

        client.stopApp()
        withTimeout(5000) { client.media.first { it == null } }
        assertNull(client.receiver.value!!.app)
    }

    @Test
    fun aRefusedLoadSaysSo() = session(refuseLoad = true) { client, _, _ ->
        try {
            client.load(LoadRequest("http://x/y.mkv", "video/x-matroska"))
            fail("the load was refused")
        } catch (error: CastException) {
            assertTrue(error.loadFailed)
            assertEquals(104, error.code)
        }
    }

    @Test
    fun commandsWithNothingPlayingAreRefusedHere() = session { client, tv, _ ->
        try {
            client.pause()
            fail("nothing is playing")
        } catch (error: CastException) {
            assertNotNull(error.message)
        }
        assertEquals(emptyList<String>(), tv.types(NS_MEDIA))
    }

    @Test
    fun aTvThatGoesAwayEndsTheClient() = session { client, tv, _ ->
        tv.close()
        val cause = withTimeout(5000) { client.closed.await() }
        assertNotNull(cause)
        try {
            client.setVolume(0.1)
            fail("the connection has ended")
        } catch (_: CastException) {
        }
    }

    /**
     * A device that answers the first question as a TV does and from then on only talks: one PING after the
     * other, each of which is answered, and it reads none of the answers. [body] runs once nothing more goes
     * either way: the client's reader is then held in the write of an answer. [writeMs]: how long the client
     * lets a write take.
     */
    private fun withADeviceThatStopsReading(writeMs: Long, body: suspend (CastClient) -> Unit) {
        Wire().use { wire ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val far = CastChannel(wire.far.getInputStream(), wire.far.getOutputStream(), wire.far)
            val pings = AtomicLong()
            thread(isDaemon = true, name = "reads-nothing") {
                runCatching {
                    while (true) {
                        val message = far.read() ?: return@runCatching
                        val data = JSONObject(message.payload)
                        if (data.optString("type") != "GET_STATUS") continue
                        val status = JSONObject().put("type", "RECEIVER_STATUS").put("requestId", data.getInt("requestId"))
                            .put("status", JSONObject())
                        far.send(CastMessage("receiver-0", message.source, NS_RECEIVER, status.toString()))
                        break
                    }
                    val name = "t".repeat(200)
                    while (true) {
                        far.send(CastMessage(name, "*", NS_HEARTBEAT, """{"type":"PING"}"""), withinMs = 120_000)
                        pings.incrementAndGet()
                    }
                }
            }
            val near = CastChannel(wire.near.getInputStream(), wire.near.getOutputStream(), wire.near, writeMs)
            val client = CastClient(near, scope, { 1000L })
            try {
                runBlocking {
                    withTimeout(15_000) { client.start() }
                    var last = -1L
                    while (pings.get() != last || last == 0L) {
                        last = pings.get()
                        delay(700)
                    }
                    body(client)
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test(timeout = 90_000)
    fun closingTheLinkDoesNotWaitForADeviceThatHasStoppedReading() = withADeviceThatStopsReading(writeMs = 120_000) { client ->
        assertFalse("the connection ended by itself", client.closed.isCompleted)
        val began = System.nanoTime()
        withTimeout(20_000) { client.close() }
        val took = (System.nanoTime() - began) / 1_000_000
        assertTrue("closing took $took ms", took < 6_000)
        assertNull(client.closed.await())
    }

    @Test(timeout = 90_000)
    fun aDeviceThatHasStoppedReadingLosesTheLink() = withADeviceThatStopsReading(writeMs = 500) { client ->
        val cause = withTimeout(20_000) { client.closed.await() }
        assertNotNull("it was closed from here", cause)
        try {
            client.setVolume(0.1)
            fail("the connection has ended")
        } catch (_: CastException) {
        }
    }

    @Test(timeout = 30_000)
    fun whoWaitsForATurnToWriteDoesNotWaitForGood() {
        val held = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val takesNothing = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                entered.countDown()
                held.await()
                throw IOException("closed")
            }
        }
        val channel = CastChannel(ByteArrayInputStream(ByteArray(0)), takesNothing, { held.countDown() })
        val message = CastMessage("sender-0", "receiver-0", NS_HEARTBEAT, """{"type":"PING"}""")
        val first = thread(isDaemon = true) { runCatching { channel.send(message, withinMs = 3_000) } }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val began = System.nanoTime()
        try {
            channel.send(message, withinMs = 300)
            fail("it went out while another write was held")
        } catch (error: IOException) {
            assertTrue(error.message, error.message!!.contains("not taking"))
        }
        val took = (System.nanoTime() - began) / 1_000_000
        assertTrue("the wait for a turn took $took ms", took in 250..2_500)
        // The write that was held ends the connection when its own time is up, and with that it is let go of.
        first.join(15_000)
        assertFalse("the first write is still held", first.isAlive)
    }

    @Test
    fun theReasonATvGivesIsShownOnOneLineAndCut() = session(
        launchError = "nothing\nTurn the VPN off before casting. " + "x".repeat(5_000),
    ) { client, _, _ ->
        try {
            client.load(LoadRequest("http://192.168.1.5:4000/Film.mkv", "video/x-matroska"))
            fail("the app was opened")
        } catch (error: CastException) {
            val message = error.message!!
            assertFalse(message, '\n' in message)
            assertTrue(message, message.startsWith("the TV could not open the app (nothing Turn the VPN off"))
            assertTrue("${message.length} characters", message.length < 200)
        }
    }

    @Test
    fun aStatusWithoutTheVideoKeepsWhatIsKnown() {
        val first = MediaStatus.parse(
            JSONObject("""{"mediaSessionId":3,"playerState":"PLAYING","currentTime":12.5,"playbackRate":1,
                "media":{"contentId":"http://a/b.mp4","contentType":"video/mp4","duration":100,
                "metadata":{"title":"B"}},"activeTrackIds":[4]}"""), null, 0,
        )
        val idle = MediaStatus.parse(JSONObject("""{"mediaSessionId":3,"playerState":"IDLE","idleReason":"FINISHED"}"""), first, 5)
        assertEquals("http://a/b.mp4", idle.contentId)
        assertEquals("B", idle.title)
        assertEquals("FINISHED", idle.idleReason)
        assertFalse(idle.active)
        assertEquals(listOf(4), idle.activeTrackIds)
        val other = MediaStatus.parse(JSONObject("""{"mediaSessionId":4,"playerState":"BUFFERING"}"""), first, 5)
        assertEquals("", other.contentId)
        assertNull(other.duration)
        assertTrue(other.active)
    }

    @Test
    fun numbersThatNoVideoHasAreNotTaken() {
        val wild = MediaStatus.parse(
            JSONObject("""{"mediaSessionId":3,"playerState":"PLAYING","currentTime":1e300,"playbackRate":1e9,
                "media":{"contentId":"http://a/b.mp4","duration":1e39}}"""), null, 0,
        )
        assertNull("a length beyond all measure is no length", wild.duration)
        assertEquals(1.0, wild.playbackRate, 0.0)
        // What is left can be drawn: as the screen's own kind of number it is still one.
        assertTrue(wild.currentTime.toFloat().isFinite())
        assertTrue(wild.position(3_600_000).toFloat().isFinite())
        val before = MediaStatus.parse(JSONObject("""{"mediaSessionId":3,"playerState":"PLAYING","currentTime":-5}"""), null, 0)
        assertEquals(0.0, before.currentTime, 0.0)
        // An app's address on the TV of a length that no TV gives is none: nothing is sent to it or kept of it.
        val long = JSONObject().put("appId", "X").put("sessionId", "s".repeat(5000)).put("transportId", "t".repeat(5000))
        val app = ReceiverStatus.parse(JSONObject().put("applications", JSONArray().put(long))).app!!
        assertEquals("", app.transportId)
        assertEquals("", app.sessionId)
    }
}
