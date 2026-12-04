package app.torrentcast.data

import app.torrentcast.Player
import app.torrentcast.cast.CAST_PORT
import app.torrentcast.net.LocalNetwork
import app.torrentcast.shownName
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** What Torrent Cast remembers between runs. Kept in the app's own storage, which no other app can read and which goes into no backup. */
data class Settings(
    /** The TV: its address on the home network. "" until one is chosen. */
    val device: String = "",
    val devicePort: Int = CAST_PORT,
    /** What the TV calls itself, for the screen. */
    val deviceName: String = "",
    /** The TV's network card address, for Wake TV. Learned when the remote is paired. */
    val mac: String = "",
    /** Subtitles on by default, when a video has them in the chosen language. */
    val subtitles: Boolean = true,
    val subtitleLanguage: String = "eng",
    /** TVs (addresses) that do not play AAC surround sound: it is converted to stereo for them. */
    val tvStereoAac: List<String> = emptyList(),
    /**
     * This device's address as the TV reaches it, when Torrent Cast cannot tell by itself (a Chromebook
     * runs Android apps behind an address of their own). "" = find it.
     */
    val ownAddress: String = "",
    /** Whether the one-time explanation of the local-network permission has been shown. */
    val askedLocalNetwork: Boolean = false,
    /** Whether Android's question about notifications has been put (it is put once). */
    val askedNotifications: Boolean = false,
    /** A torrent with no VPN connected: "ask" each time, or "allow". */
    val withoutVpn: String = "ask",
    /** Days a download is kept after it was last downloaded to or played; 0 keeps it for good. */
    val keepDays: Int = 5,
    /** Play a torrent while it downloads (it then comes in from start to end). */
    val streamTorrents: Boolean = true,
    /** Connect the built-in VPN by itself when a torrent starts with no VPN up, and end it with the download. */
    val vpnAuto: Boolean = true,
    /**
     * The player on the TV that videos are given to: its own Cast player, or Kodi. Kodi plays what the Cast
     * player refuses, so nothing is converted for it and a torrent is handed over once its first part is here.
     */
    val player: Player = Player.CAST,
    /** Kodi's "Allow remote control via HTTP": its port, user name and password (the first two as Kodi sets them). */
    val kodiPort: Int = 8080,
    val kodiUser: String = "kodi",
    val kodiPassword: String = "",
    /**
     * The TV (its address) that the user name and password were entered for. Kodi is sent them unhidden, as
     * its remote control asks: they go to that address and no other.
     */
    val kodiFor: String = "",
) {
    /** Whether Kodi's user name and password are for the TV that is chosen: only then are they sent. */
    val kodiKnown: Boolean get() = kodiFor == device

    fun toJson(): JSONObject = JSONObject()
        .put("device", device)
        .put("device_port", devicePort)
        .put("device_name", deviceName)
        .put("mac", mac)
        .put("subtitles", subtitles)
        .put("subtitle_language", subtitleLanguage)
        .put("tv_stereo_aac", JSONArray(tvStereoAac))
        .put("own_address", ownAddress)
        .put("asked_local_network", askedLocalNetwork)
        .put("asked_notifications", askedNotifications)
        .put("without_vpn", withoutVpn)
        .put("keep_days", keepDays)
        .put("stream_torrents", streamTorrents)
        .put("vpn_auto", vpnAuto)
        .put("player", player.name.lowercase())
        .put("kodi_port", kodiPort)
        .put("kodi_user", kodiUser)
        .put("kodi_password", kodiPassword)
        .put("kodi_for", kodiFor)

    companion object {
        /** The longest user name or password that is kept for Kodi. */
        const val MAX_SECRET = 200
        private const val MAX_TVS = 32
        private val MAC = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
        private val LANGUAGE = Regex("^[a-z]{2,3}$")

        /** A file that was damaged or changed by hand may hold anything: only values of the right kind count. */
        fun fromJson(raw: JSONObject): Settings {
            fun text(name: String, default: String = "") = (raw.opt(name) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: default
            // An address in here is one that things are sent to: only one of a home network is ever taken.
            fun address(name: String) = text(name).takeIf(LocalNetwork::isHomeAddress).orEmpty()
            val stereo = ArrayList<String>()
            (raw.opt("tv_stereo_aac") as? JSONArray)?.let { list ->
                for (index in 0 until minOf(list.length(), MAX_TVS)) {
                    (list.opt(index) as? String)?.takeIf(LocalNetwork::isHomeAddress)?.let(stereo::add)
                }
            }
            return Settings(
                device = address("device"),
                devicePort = (raw.opt("device_port") as? Int)?.takeIf { it in 1..65535 } ?: CAST_PORT,
                deviceName = shownName(text("device_name"), 80),
                mac = text("mac").takeIf(MAC::matches).orEmpty(),
                subtitles = raw.opt("subtitles") as? Boolean ?: true,
                subtitleLanguage = text("subtitle_language", "eng").lowercase().takeIf(LANGUAGE::matches) ?: "eng",
                tvStereoAac = stereo,
                ownAddress = address("own_address"),
                askedLocalNetwork = raw.opt("asked_local_network") as? Boolean ?: false,
                askedNotifications = raw.opt("asked_notifications") as? Boolean ?: false,
                withoutVpn = text("without_vpn", "ask").takeIf { it == "allow" } ?: "ask",
                // A number of days that cannot be right keeps downloads for good: it is not turned into one that deletes.
                keepDays = when (val days = raw.opt("keep_days")) {
                    null -> 5
                    is Int -> days.takeIf { it in 0..365 } ?: 0
                    else -> 0
                },
                streamTorrents = raw.opt("stream_torrents") as? Boolean ?: true,
                vpnAuto = raw.opt("vpn_auto") as? Boolean ?: true,
                player = if (text("player").lowercase() == "kodi") Player.KODI else Player.CAST,
                kodiPort = (raw.opt("kodi_port") as? Int)?.takeIf { it in 1..65535 } ?: 8080,
                // Not trimmed to a default when empty: a Kodi without a user name or password is asked without one.
                kodiUser = ((raw.opt("kodi_user") as? String)?.trim() ?: "kodi").take(MAX_SECRET),
                kodiPassword = (raw.opt("kodi_password") as? String ?: "").take(MAX_SECRET),
                kodiFor = address("kodi_for"),
            )
        }
    }
}

/**
 * The settings file. Written under another name and put in place in one step, so that a crash never leaves
 * half a file. What is set holds at once; writing it down happens on a thread of its own, in the order it was
 * set (a write can wait a long while behind a download that fills the same storage, and the screen is not to
 * wait with it).
 */
class SettingsStore(private val file: File) {
    /**
     * The file was there and could not be read: it was set aside, and the settings started afresh. What had
     * been chosen is then not known, so downloads are kept until the user chooses again ([Settings.keepDays]
     * is 0): settings that were lost delete nothing.
     */
    var startedAfresh = false
        private set

    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<Settings> = _settings

    val value: Settings get() = _settings.value

    /** Told when the settings could not be written down: they then hold for this run only. On the writing thread. */
    @Volatile var onFailure: (Exception) -> Unit = {}

    private val writer = Executors.newSingleThreadExecutor { task -> Thread(task, "settings").apply { isDaemon = true } }

    init {
        // Written down at once: at the next start there would otherwise be no file, and the usual number of days.
        if (startedAfresh) {
            val fresh = _settings.value
            writer.execute { runCatching { write(fresh) } }
        }
    }

    @Synchronized
    fun update(change: (Settings) -> Settings) {
        val next = change(_settings.value)
        if (next == _settings.value) return
        _settings.value = next
        writer.execute {
            try {
                write(next)
            } catch (error: Exception) {
                onFailure(error)
            }
        }
    }

    /** Returns when everything set so far has been written down (or could not be). */
    fun flush() {
        writer.submit {}.get()
    }

    private fun write(settings: Settings) {
        file.parentFile?.mkdirs()
        val work = File(file.path + ".tmp")
        try {
            FileOutputStream(work).use { out ->
                out.write(settings.toJson().toString(2).toByteArray(Charsets.UTF_8))
                out.fd.sync()  // on the storage itself before it takes the place of what was there
            }
            try {
                Files.move(work.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(work.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            work.delete()  // still there only when it could not be put in place (it holds what the file holds)
        }
    }

    private fun read(): Settings {
        if (!file.exists()) return Settings()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            try {
                file.readText(Charsets.UTF_8)  // once more: what cannot be read is set aside below, and that is for good
            } catch (_: IOException) {
                null
            }
        }
        return try {
            Settings.fromJson(JSONObject(text ?: throw IOException("unreadable")))
        } catch (_: Exception) {
            lost()
        } catch (_: StackOverflowError) {
            lost()
        }
    }

    /** Unreadable: set aside under another name rather than written over, and the settings start afresh. */
    private fun lost(): Settings {
        runCatching { file.renameTo(File(file.path + ".damaged")) }
        startedAfresh = true
        return Settings(keepDays = 0)
    }
}
