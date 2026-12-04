package app.torrentcast

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.torrentcast.ui.LocalNetworkDialog
import app.torrentcast.ui.MainScreen
import app.torrentcast.ui.MainViewModel
import app.torrentcast.ui.Tab
import app.torrentcast.ui.TorrentCastTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()
    private val controller: Controller get() = (application as TorrentCastApp).controller

    private var networkAllowed by mutableStateOf(true)
    private var explaining by mutableStateOf(false)
    private var askedAt = 0L

    // One of Android's two questions is open. A second one asked then is answered at once with "no", which is
    // not a refusal: so none is asked, neither by a second press nor by the other question's turn coming up.
    private var asking = false

    private val askNetwork = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        asking = false
        val allowed = hasLocalNetwork()
        if (allowed && !networkAllowed) controller.refresh()
        networkAllowed = allowed
        // Once it has been refused for good, Android no longer shows its question and answers at once: the
        // switch is then in the app's page of Android's settings, and that page is opened instead.
        if (!allowed && SystemClock.elapsedRealtime() - askedAt < NO_QUESTION_MS) {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        }
    }

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { asking = false }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        model.hasKeyboard = resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY
        networkAllowed = hasLocalNetwork()
        if (savedInstanceState == null) {
            take(intent)
            // The first time: a word about why, then Android's own question.
            if (!networkAllowed && !controller.settings.value.askedLocalNetwork) explaining = true
        } else {
            // Android makes this screen anew now and then (when the device's colours change, say): that word
            // is still up afterwards if it was before.
            explaining = !networkAllowed && savedInstanceState.getBoolean(EXPLAINING)
        }
        lifecycleScope.launch {
            // With this screen in front and something to say in the notification for the first time.
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                controller.backgroundWork.first { it }
                allowNotifications()
            }
        }
        setContent {
            TorrentCastTheme {
                MainScreen(controller, model, networkAllowed, ::allowNetwork)
                if (explaining) {
                    LocalNetworkDialog(
                        onAllow = {
                            explaining = false
                            allowNetwork()
                        },
                        onLater = {
                            explaining = false
                            controller.markAskedLocalNetwork()
                        },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(EXPLAINING, explaining)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    override fun onResume() {
        super.onResume()
        val allowed = hasLocalNetwork()  // it may have been given in Android's settings meanwhile
        if (allowed && !networkAllowed) controller.refresh()
        networkAllowed = allowed
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        model.hasKeyboard = newConfig.keyboard == Configuration.KEYBOARD_QWERTY
    }

    // ------------------------------------------------------------------ permissions

    /** From Android 17 an app needs the user's word before it may talk to devices on the home network. */
    private fun hasLocalNetwork(): Boolean =
        Build.VERSION.SDK_INT < LOCAL_NETWORK_SINCE ||
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun allowNetwork() {
        if (hasLocalNetwork() || asking) return
        controller.markAskedLocalNetwork()
        asking = true
        askedAt = SystemClock.elapsedRealtime()
        runCatching { askNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }.onFailure { asking = false }
    }

    /**
     * Android 13 and later: the notification that says what is on the TV, with its buttons, needs the user's
     * word. Asked for once, when there is first something to say in it; after that the switch is in Android's
     * settings. Nothing but the notification depends on it.
     */
    private fun allowNotifications() {
        if (Build.VERSION.SDK_INT < 33 || explaining || asking || controller.settings.value.askedNotifications) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        controller.markAskedNotifications()
        asking = true
        runCatching { askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }.onFailure { asking = false }
    }

    // ------------------------------------------------------------------ what other apps hand over

    /**
     * A link shared from a browser or YouTube; a video opened with Torrent Cast from a file manager. Any app can
     * send one, with anything in it: one that cannot be read is left alone.
     */
    private fun take(intent: Intent?) {
        runCatching { taken(intent) }
    }

    private var describing: Job? = null

    private fun taken(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().take(4096)
                val link = (Regex("""magnet:\?\S+""").find(text) ?: Regex("""https?://\S+""").find(text))?.value ?: text.trim()
                if (link.isNotEmpty()) {
                    model.file = null
                    model.link = link
                    model.tab = Tab.CAST
                }
            }
            // Any app can send this, so only what it may hand over is taken: a file it shares through Android
            // (never a path, which could name this app's own files), or a web link.
            Intent.ACTION_VIEW -> intent.data?.let { uri ->
                when (uri.scheme?.lowercase()) {
                    "content" -> {
                        // The last file handed over is the one that counts: an earlier one is no longer waited for.
                        describing?.cancel()
                        describing = lifecycleScope.launch {
                            // Kept open: this app may read it only for as long as this screen lives.
                            val file = controller.describe(uri, hold = true) ?: return@launch
                            model.file = file
                            model.tab = Tab.CAST
                        }
                    }
                    "magnet" -> {
                        model.file = null
                        model.link = uri.toString().take(4096)
                        model.tab = Tab.CAST
                    }
                    "http", "https" -> {
                        model.file = null
                        model.link = uri.toString().take(4096)
                        model.tab = Tab.CAST
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ keys

    /**
     * With a keyboard, the keys steer the TV: while the remote is on the screen, no
     * text box has the cursor, and the remote can take them. Everything else is left to Android.
     */
    @android.annotation.SuppressLint("RestrictedApi")  // lint takes the override for a call into androidx's own
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (steers(event)) {
            val action = keyAction(event.keyCode)
            if (action != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount % 3 == 0) action()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun steers(event: KeyEvent): Boolean =
        model.keyboardSteers && !model.typing && !explaining &&
            (model.wide && model.tab == Tab.CAST || model.tab == Tab.REMOTE) &&
            event.source and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD &&
            event.device?.isVirtual == false &&
            !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed

    private fun keyAction(code: Int): (() -> Unit)? {
        val connected = controller.remoteState.value == RemoteLinkState.CONNECTED
        fun key(name: String, label: String): (() -> Unit)? = if (connected) ({ controller.key(name, label) }) else null
        return when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> key("DPAD_UP", "Up")
            KeyEvent.KEYCODE_DPAD_DOWN -> key("DPAD_DOWN", "Down")
            KeyEvent.KEYCODE_DPAD_LEFT -> key("DPAD_LEFT", "Left")
            KeyEvent.KEYCODE_DPAD_RIGHT -> key("DPAD_RIGHT", "Right")
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> key("DPAD_CENTER", "OK")
            KeyEvent.KEYCODE_DEL -> key("BACK", "Back")
            KeyEvent.KEYCODE_ESCAPE -> key("HOME", "Home")
            KeyEvent.KEYCODE_SPACE -> ({ controller.transport(Transport.TOGGLE) })
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD, KeyEvent.KEYCODE_EQUALS -> ({ controller.volumeStep(true) })
            KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> ({ controller.volumeStep(false) })
            KeyEvent.KEYCODE_M -> ({ controller.toggleMute() })
            else -> null
        }
    }

    private companion object {
        const val LOCAL_NETWORK_SINCE = 37
        const val NO_QUESTION_MS = 600L  // no one answers a question that fast: it was not shown
        const val EXPLAINING = "explaining"
    }
}
