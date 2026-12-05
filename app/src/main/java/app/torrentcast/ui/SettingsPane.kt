package app.torrentcast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.torrentcast.BuildConfig
import app.torrentcast.Controller
import app.torrentcast.RemoteLinkState
import app.torrentcast.media.Languages

/** The TV that is chosen, and the remote's pairing with it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsTv(controller: Controller, onFind: () -> Unit, modifier: Modifier = Modifier) {
    val settings by controller.settings.collectAsStateWithLifecycle()
    val remoteLine by controller.remoteLine.collectAsStateWithLifecycle()
    val remoteState by controller.remoteState.collectAsStateWithLifecycle()
    Section("The TV", modifier) {
        Text(
            if (settings.device.isEmpty()) "No TV chosen yet."
            else settings.deviceName.ifEmpty { "TV" } + " at " + settings.device,
            style = MaterialTheme.typography.bodyLarge,
        )
        StatusRow(remoteLine)
        Text(
            if (settings.mac.isNotEmpty()) "Wake TV knows this TV: it can switch it on from standby."
            else "Wake TV does not know this TV yet. It learns it the first time the remote connects.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilledTonalButton(onClick = onFind, contentPadding = ButtonPadding) { IconLabel(AppIcons.Search, "Find…") }
            if (settings.device.isNotEmpty()) {
                OutlinedButton(onClick = controller::startPairing, contentPadding = ButtonPadding) {
                    IconLabel(AppIcons.Remote, if (remoteState == RemoteLinkState.UNPAIRED) "Pair…" else "Pair again…")
                }
                if (remoteState != RemoteLinkState.UNPAIRED) {
                    TextButton(onClick = controller::forgetPairing) { Text("Forget the pairing") }
                }
            }
        }
    }
}

/** Subtitles that come on by themselves, and sound a TV refuses. */
@Composable
fun SettingsVideo(controller: Controller, modifier: Modifier = Modifier) {
    val settings by controller.settings.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    Section("Subtitles and sound", modifier) {
        Toggle("Show subtitles from the start when a video has them in my language", settings.subtitles, controller::setSubtitlesByDefault)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("My language for subtitles", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Box {
                OutlinedButton(onClick = { open = true }, contentPadding = ButtonPadding) { Text(Languages.name(settings.subtitleLanguage)) }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    for ((code, info) in Languages.INFO) {
                        DropdownMenuItem(
                            text = { Text(info.first) },
                            onClick = {
                                open = false
                                controller.setSubtitleLanguage(code)
                            },
                        )
                    }
                }
            }
        }
        Text(
            "Subtitles that are a file beside the video, or text inside it, can be shown. A video whose sound a TV's " +
                "Cast player does not play (DTS, TrueHD) is given other sound before it is cast; its picture is never changed.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (settings.device.isNotEmpty()) {
            Toggle(
                "Always turn AAC surround sound into stereo for this TV (some TVs refuse it)",
                settings.device in settings.tvStereoAac,
                controller::setStereoAac,
            )
        }
    }
}

/** This device's own address, as the TV fetches a file from it. */
@Composable
fun SettingsDevice(controller: Controller, model: MainViewModel, modifier: Modifier = Modifier) {
    val settings by controller.settings.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    var found by remember { mutableStateOf<String?>(null) }
    var typed by rememberSaveable(settings.ownAddress) { mutableStateOf(settings.ownAddress) }
    var wrong by remember { mutableStateOf(false) }
    val typing = rememberTyping(model)
    LaunchedEffect(settings.device) { found = controller.addressForTv() }
    Section("This device", modifier) {
        Text(
            "To play a file from this device, the TV fetches it from here over your home network. " +
                when {
                    settings.ownAddress.isNotEmpty() -> "It is told to look at ${settings.ownAddress} (set below)."
                    found != null -> "It is told to look at $found, which Torrent Cast found by itself."
                    settings.device.isEmpty() -> "Torrent Cast finds this device's address once a TV is chosen."
                    else -> "Torrent Cast could not find this device's address: is Wi-Fi on?"
                },
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "If files do not start on the TV (a Chromebook can show Android apps another address than its real one), " +
                "type this device's Wi-Fi address here. Leave it empty to have it found.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val box: @Composable (Modifier) -> Unit = { place ->
            OutlinedTextField(
                value = typed,
                onValueChange = {
                    typed = it.filter { c -> c.isDigit() || c == '.' }.take(15)
                    wrong = false
                },
                modifier = place.onFocusChanged { typing(it.isFocused) },
                label = { Text("This device's address") },
                placeholder = { Text(found ?: "192.168.1.20") },
                singleLine = true,
                isError = wrong,
                supportingText = if (wrong) {
                    { Text("That is not an address: it should look like 192.168.1.20") }
                } else null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            )
        }
        val save: @Composable () -> Unit = {
            FilledTonalButton(
                onClick = {
                    wrong = !controller.setOwnAddress(typed)
                    if (!wrong) focus.clearFocus()
                },
                enabled = typed != settings.ownAddress,
            ) { Text("Save") }
        }
        // Save stands beside the box where that leaves the box room for the words in it, and under it otherwise.
        if (narrowerThan(310.dp)) {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                box(Modifier.fillMaxWidth())
                save()
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                box(Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                save()
            }
        }
    }
}

@Composable
fun SettingsAbout(modifier: Modifier = Modifier) {
    var licences by rememberSaveable { mutableStateOf(false) }
    if (licences) LicencesDialog(onClose = { licences = false })
    Section("About", modifier) {
        Text("Torrent Cast ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyLarge)
        Text(
            "It plays YouTube links, direct links to videos, files on this device (with their subtitles and sound " +
                "tracks) and torrents on your TV, by Google Cast or through Kodi; keeps a queue and its downloads; can " +
                "connect a VPN of its own for torrents; and is a remote control for a Google TV or Android TV.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "Not in it: video pages of other sites, and converting a video's picture (its sound is converted " +
                "when a TV needs that). It is built with libtorrent, WireGuard's library for Android and FFmpeg " +
                "(ffmpeg.org, under the LGPL, version 2.1 or later), among others: Licences lists them all.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "A file goes straight from this device to your TV over your home network; a YouTube link reaches the " +
                "TV through YouTube, as with the Cast button of any phone. Torrent Cast has no account, shows no " +
                "advertising and collects nothing. A torrent is downloaded from, and while it downloads shared " +
                "with, other people on the internet; it stops being shared the moment it has finished.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(onClick = { licences = true }, contentPadding = ButtonPadding) { Text("Licences") }
    }
}
