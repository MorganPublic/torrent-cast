package app.torrentcast.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.torrentcast.Controller

/**
 * What this app asks another screen for: a file that is chosen there, and Android's own question about the
 * VPN. Asked from one place, which stays as it is for as long as the app's screen does. Asked from inside a
 * pane, an answer has nowhere to go once that pane has been taken down in the meantime: the screen changed
 * between its narrow and its wide layout (the device was turned), or another pane was opened.
 */
class Pickers(
    /** A video, a piece of music or a .torrent file, for the box. */
    val file: () -> Unit,
    /** A subtitle file for what is on the TV. */
    val subtitles: () -> Unit,
    /** A WireGuard file for the built-in VPN. */
    val vpnFile: () -> Unit,
    /** Android's question whether this app may be a VPN, before the built-in one is connected from Settings. */
    val vpnConsent: (Intent) -> Unit,
)

@Composable
fun rememberPickers(controller: Controller, model: MainViewModel): Pickers {
    val context = LocalContext.current
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            // Kept readable for as long as the queue may hold it, also after the app has been away.
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            controller.picked(uri) { model.file = it }
        }
    }
    val subtitles = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) controller.addSubtitleFile(uri)
    }
    val vpnFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) controller.addVpnFile(uri)
    }
    val vpnConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) controller.connectVpn() else controller.vpnNotAllowed()
    }
    return remember(controller, file, subtitles, vpnFile, vpnConsent) {
        // A device without an app that lists files (a TV box, say) says so, where it would otherwise end the app.
        fun choose(open: () -> Unit) {
            runCatching(open).onFailure { controller.noFilePicker() }
        }
        Pickers(
            file = { choose { file.launch(arrayOf("video/*", "audio/*", "application/x-bittorrent")) } },
            subtitles = { choose { subtitles.launch(arrayOf("*/*")) } },
            vpnFile = { choose { vpnFile.launch(arrayOf("*/*")) } },
            vpnConsent = { intent -> runCatching { vpnConsent.launch(intent) }.onFailure { controller.vpnNotAllowed() } },
        )
    }
}
