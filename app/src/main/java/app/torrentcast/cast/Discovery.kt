package app.torrentcast.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import app.torrentcast.net.HttpAnswer
import app.torrentcast.net.LanTls
import app.torrentcast.net.LocalNetwork
import app.torrentcast.shownName
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A TV (or Chromecast, or speaker) that takes casts. */
data class CastDevice(val name: String, val host: String, val port: Int = CAST_PORT, val model: String = "")

/**
 * Finding the TVs on the home network: by their own announcements first, by asking every address if that
 * finds none. Anything on the network can announce itself as a TV, under any name and with any address: only
 * addresses of a home network are taken, the names are cut to size, and no more than a screenful is kept.
 */
class Discovery(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    /**
     * The devices that announce themselves (mDNS, "_googlecast._tcp"), as a list that grows while it is
     * collected. The search runs for as long as the flow is collected.
     */
    fun announced(): Flow<List<CastDevice>> = callbackFlow {
        val found = ConcurrentHashMap<String, CastDevice>()  // by announced name and address
        val waiting = ArrayDeque<NsdServiceInfo>()
        val tries = HashMap<String, Int>()
        var resolving = 0  // the number of the look-up that is under way; 0 when none is
        var started = 0

        fun publish() {
            trySend(found.values.sortedWith(compareBy({ it.name.lowercase() }, { it.host })))
        }

        fun resolveNext() {
            val (next, mine) = synchronized(waiting) {
                if (resolving != 0) return
                val info = waiting.removeFirstOrNull() ?: return
                resolving = ++started
                info to resolving
            }

            fun done() {
                val wasMine = synchronized(waiting) { (resolving == mine).also { if (it) resolving = 0 } }
                if (wasMine) resolveNext()
            }

            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    // Android looks up one at a time: one that was turned away for that reason is asked again later.
                    val again = errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && synchronized(waiting) {
                        val count = (tries[info.serviceName] ?: 0) + 1
                        tries[info.serviceName] = count
                        (count <= MAX_TRIES && waiting.size < MAX_WAITING).also { if (it) waiting.addLast(info) }
                    }
                    if (again) launch {
                        delay(RETRY_MS)
                        done()
                    } else done()
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    val device = deviceOf(info)
                    if (device != null && (found.size < MAX_DEVICES || found.containsKey(key(info.serviceName, device.host)))) {
                        found[key(info.serviceName, device.host)] = device
                        publish()
                    }
                    done()
                }
            }
            try {
                @Suppress("DEPRECATION")
                nsd.resolveService(next, listener)
            } catch (_: RuntimeException) {
                done()
                return
            }
            // Android does not always answer: the others are not kept waiting for one that it forgot.
            launch {
                delay(RESOLVE_MS)
                done()
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                close()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                synchronized(waiting) { if (waiting.size < MAX_WAITING) waiting.addLast(info) }
                resolveNext()
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                val prefix = key(info.serviceName, "")
                if (found.keys.removeAll { it.startsWith(prefix) }) publish()
            }
        }
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: RuntimeException) {
            close()
        }
        awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    private fun key(serviceName: String, host: String): String = "$serviceName\u0000$host"

    private fun deviceOf(info: NsdServiceInfo): CastDevice? {
        val addresses = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        // What announces itself can give any address: one that is not on a home network is no TV here.
        val host = addresses.firstNotNullOfOrNull { (it as? Inet4Address)?.hostAddress?.takeIf(LocalNetwork::isTvAddress) } ?: return null
        val text = info.attributes
        val name = shownName(text["fn"]?.toString(Charsets.UTF_8).orEmpty(), MAX_NAME)
            .ifEmpty { shownName(info.serviceName.orEmpty(), MAX_NAME) }
            .ifEmpty { host }
        val model = shownName(text["md"]?.toString(Charsets.UTF_8).orEmpty(), MAX_NAME)
        return CastDevice(name, host, info.port.takeIf { it in 1..65535 } ?: CAST_PORT, model)
    }

    companion object {
        private const val SERVICE_TYPE = "_googlecast._tcp"
        private const val SETUP_PORT = 8443
        private const val MAX_DEVICES = 64
        private const val MAX_WAITING = 64
        private const val MAX_TRIES = 3
        private const val MAX_NAME = 80
        private const val MAX_SETUP_ANSWER = 64 * 1024
        private const val RESOLVE_MS = 8000L
        private const val RETRY_MS = 1000L

        /**
         * Asks every address of the home network whether it takes casts (port 8009), for a network on which
         * announcements do not get through. Takes a few seconds.
         */
        suspend fun scan(): List<CastDevice> = coroutineScope {
            val limit = Semaphore(64)
            LocalNetwork.neighbours().map { host ->
                async(Dispatchers.IO) {
                    limit.withPermit {
                        if (LocalNetwork.answers(host, CAST_PORT, 400)) CastDevice(nameOf(host) ?: host, host) else null
                    }
                }
            }.awaitAll().filterNotNull().sortedBy { it.name.lowercase() }
        }

        /**
         * The name a Cast device at this address gives itself, from its own setup page; null when it does not
         * say (or is no such device). Asked like everything else of the TV: at an address of a home network
         * only, and with an answer of a size and a time it may not go beyond.
         */
        suspend fun nameOf(host: String): String? = withContext(Dispatchers.IO) {
            runCatching {
                LanTls.connect(host, SETUP_PORT, 2500).use { line ->
                    val socket = line.socket
                    socket.soTimeout = 2500
                    val ask = "GET /setup/eureka_info?params=name HTTP/1.1\r\nHost: $host:$SETUP_PORT\r\nAccept: */*\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().run {
                        write(ask.toByteArray(Charsets.ISO_8859_1))
                        flush()
                    }
                    val until = System.nanoTime() + 4_000_000_000L
                    val (code, body) = HttpAnswer.read(BufferedInputStream(HttpAnswer.Timed(socket.getInputStream(), until), 2048), MAX_SETUP_ANSWER)
                    if (code != 200) return@runCatching null
                    shownName(JSONObject(body.toString(Charsets.UTF_8)).optString("name"), MAX_NAME).takeIf { it.isNotEmpty() }
                }
            }.getOrNull()
        }
    }
}
