package app.torrentcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps Torrent Cast going while something it cast is on the TV and its screen is not in front: the TV fetches
 * a file from this device for as long as it plays, and the queue carries on by itself. Shows what is on, with
 * Play/Pause, Stop and Next, in the notification Android wants such a service to have.
 */
class PlaybackService : Service() {
    private val scope = MainScope()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var shown = false

    private val controller: Controller get() = (application as TorrentCastApp).controller

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_playback), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.channel_playback_description)
                setShowBadge(false)
            }
        )
        show(notification(face(controller.nowPlaying.value, controller.current.value, controller.queue.value.size, controller.downloads.state.value)))
        scope.launch {
            // The TV reports its position every few seconds; the notification is posted again only when what
            // it says has changed.
            combine(controller.nowPlaying, controller.current, controller.queue, controller.downloads.state) { playing, current, queue, download ->
                face(playing, current, queue.size, download)
            }.distinctUntilChanged().collect { show(notification(it)) }
        }
        scope.launch {
            // Taken again while the work goes on: Android lets go of it when its time is up, and a download or
            // a queue can go on for longer than that.
            controller.keepAwake.collectLatest { on ->
                hold(on)
                while (on) {
                    delay(RENEW_MS)
                    hold(true)
                }
            }
        }
        scope.launch {
            // Over only when it has stayed over for a moment: between two videos of the queue it is not.
            controller.backgroundWork.collectLatest { work ->
                if (!work) {
                    delay(1500)
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> controller.transport(Transport.TOGGLE)
            ACTION_STOP -> controller.stop()
            ACTION_NEXT -> controller.next()
            ACTION_CANCEL -> controller.downloads.cancel()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        hold(false)
        super.onDestroy()
    }

    private fun show(notification: Notification) {
        if (!shown) {
            shown = true
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION, notification)
            }
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification)
        }
    }

    /** What the notification says: all of it, and nothing that changes while it says the same. */
    private data class Face(
        val title: String,
        val text: String,
        val locked: String,  // what a locked screen says: that something is on, never what or where
        val playing: Boolean,
        val queued: Int,
        val download: Boolean = false,
    )

    private fun face(playing: NowPlaying, current: QueueItem?, queued: Int, download: DownloadState?): Face {
        // Only a download is going on: the notification is about it (its percentage, not its changing speed).
        if (download != null && current == null && playing.idle) {
            val text = when {
                download.paused -> "Paused: the VPN disconnected"
                download.fraction != null -> "Downloading: ${(download.fraction * 100).toInt()}%"
                else -> "Downloading…"
            }
            return Face(shownName(download.name, MAX_TITLE), text, text, false, 0, download = true)
        }
        // Names come from a TV, a torrent or another app: a notification is given no more of one than it shows.
        val tv = shownName(controller.settings.value.deviceName, MAX_TV).ifEmpty { "the TV" }
        val title = shownName(if (playing.idle) current?.label ?: playing.title else playing.title, MAX_TITLE)
        val state = shownName(playing.state, MAX_TV).ifEmpty { "On" }
        return Face(title, "$state on $tv" + if (queued > 0) " · $queued in the queue" else "", "$state on the TV", playing.playing, queued)
    }

    private fun notification(face: Face): Notification {
        val (title, text, locked, playing, queued, download) = face
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            // On a locked screen: that something is on the TV, not what, and not the name the TV has.
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_cast)
                    .setContentTitle(getString(R.string.app_name))
                    .setContentText(locked)
                    .build()
            )
        if (download) {
            builder.addAction(action("Cancel the download", ACTION_CANCEL, 4))
        } else {
            builder.addAction(action(if (playing) "Pause" else "Play", ACTION_TOGGLE, 1))
            builder.addAction(action("Stop", ACTION_STOP, 2))
            if (queued > 0) builder.addAction(action("Next", ACTION_NEXT, 3))
        }
        return builder.build()
    }

    private fun action(label: String, action: String, code: Int): Notification.Action {
        val intent = PendingIntent.getService(
            this, code,
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, label, intent).build()
    }

    /** Awake and on Wi-Fi for as long as the TV needs this device; let go the moment it does not. */
    private fun hold(on: Boolean) {
        if (on) {
            if (wakeLock == null) {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "torrentcast:serving")
                    .apply { setReferenceCounted(false) }
            }
            if (wifiLock == null) {
                @Suppress("DEPRECATION")  // the newer mode holds only while the screen is on, which is not when it is needed
                wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "torrentcast:serving")
                    .apply { setReferenceCounted(false) }
            }
            runCatching { wakeLock?.acquire(MAX_HOLD_MS) }
            runCatching { wifiLock?.acquire() }
        } else {
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        }
    }

    companion object {
        private const val CHANNEL = "playback"
        private const val NOTIFICATION = 1
        private const val ACTION_TOGGLE = "app.torrentcast.TOGGLE"
        private const val ACTION_STOP = "app.torrentcast.STOP"
        private const val ACTION_NEXT = "app.torrentcast.NEXT"
        private const val ACTION_CANCEL = "app.torrentcast.CANCEL_DOWNLOAD"
        // A safety net, should this service ever end without letting go: the lock is taken again well within it.
        private const val MAX_HOLD_MS = 60 * 60 * 1000L
        private const val RENEW_MS = MAX_HOLD_MS / 2
        private const val MAX_TITLE = 120
        private const val MAX_TV = 40

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, PlaybackService::class.java))
            } catch (_: IllegalStateException) {
                // Android does not let a service start from the background. Nothing is lost while the screen
                // stays open, and it is asked for again when the app next comes to the front; until then a
                // cast that is running carries on until Android puts the app to sleep.
            } catch (_: SecurityException) {
            }
        }
    }
}
