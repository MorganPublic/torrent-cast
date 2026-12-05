package app.torrentcast.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.torrentcast.Controller
import app.torrentcast.PairingState
import app.torrentcast.cast.CAST_PORT
import app.torrentcast.paragraphs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Find…: the TVs on the home network, to choose one; or its address typed in. */
@Composable
fun FindDialog(controller: Controller, onClose: () -> Unit) {
    val found by controller.found.collectAsStateWithLifecycle()
    val searching by controller.searching.collectAsStateWithLifecycle()
    val settings by controller.settings.collectAsStateWithLifecycle()
    var address by rememberSaveable { mutableStateOf("") }
    DisposableEffect(Unit) {
        controller.startSearch()
        onDispose { controller.stopSearch() }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Find the TV") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (searching) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Looking on your home network…", style = MaterialTheme.typography.bodyMedium)
                } else if (found.isEmpty()) {
                    Text(
                        "No TV answered. It has to be on, and on the same Wi-Fi as this device. " +
                            "If it is, type its address below (the TV shows it in Settings, under Network).",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text("Found ${found.size}: choose yours.", style = MaterialTheme.typography.bodyMedium)
                }
                Column {
                    found.forEachIndexed { index, device ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    controller.chooseDevice(device)
                                    onClose()
                                }
                                .padding(vertical = 12.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(AppIcons.Tv, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(device.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                // A port of its own is shown: a group of speakers has one, and so has what
                                // only says that it is the TV at the TV's address.
                                val at = if (device.port == CAST_PORT) device.host else "${device.host}, port ${device.port}"
                                Text(
                                    listOf(device.model, at).filter { it.isNotEmpty() && it != device.name }.joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (device.host == settings.device && device.port == settings.devicePort) {
                                Icon(AppIcons.Check, contentDescription = "The TV chosen now")
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it.filter { c -> c.isDigit() || c == '.' }.take(15) },
                        modifier = Modifier.weight(1f),
                        label = { Text("Or its address") },
                        placeholder = { Text("192.168.1.50") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (controller.chooseAddress(address)) onClose() }),
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { if (controller.chooseAddress(address)) onClose() }, enabled = address.isNotEmpty()) { Text("Use") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = { TextButton(onClick = controller::startSearch, enabled = !searching) { Text("Look again") } },
    )
}

/** Pair…: the TV shows a code of six, typed here once. */
@Composable
fun PairingDialog(controller: Controller, state: PairingState) {
    var code by remember { mutableStateOf("") }
    val message by controller.message.collectAsStateWithLifecycle()
    val focus = remember { FocusRequester() }
    val shown = state as? PairingState.Code
    LaunchedEffect(shown) {
        if (shown != null) {
            if (shown.wrong) code = ""
            runCatching { focus.requestFocus() }
        }
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Pair the remote") },
        text = {
            // Moved up and down where the screen is lower than this is high: a phone held sideways, with its keyboard up.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                when (state) {
                    is PairingState.Code -> {
                        Text(
                            "${state.tvName} is now showing a code of 6 letters and digits on its screen.\n\nType it here:",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedTextField(
                            value = code,
                            onValueChange = { typed -> code = typed.uppercase().filter { it.isDigit() || it in 'A'..'F' }.take(6) },
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            singleLine = true,
                            isError = state.wrong && code.isEmpty(),
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace, fontSize = 28.sp, letterSpacing = 8.sp, textAlign = TextAlign.Center,
                            ),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Characters,
                                keyboardType = KeyboardType.Ascii,
                                imeAction = ImeAction.Done,
                                autoCorrectEnabled = false,
                            ),
                            keyboardActions = KeyboardActions(onDone = { controller.submitPairingCode(code) }),
                        )
                        if (message.error) {
                            Text(message.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    else -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 3.dp)
                        Spacer(Modifier.width(16.dp))
                        Text(
                            if (state == PairingState.Checking) "Checking the code…"
                            else "Asking the TV to show its pairing code… (the TV must be on)",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { controller.submitPairingCode(code) }, enabled = shown != null && code.length == 6) { Text("Pair") }
        },
        dismissButton = { TextButton(onClick = controller::cancelPairing) { Text("Cancel") } },
    )
}

/** The one-time word about why Android asks for the home network. */
@Composable
fun LocalNetworkDialog(onAllow: () -> Unit, onLater: () -> Unit) {
    AlertDialog(
        onDismissRequest = onLater,
        icon = { Icon(AppIcons.Cast, contentDescription = null) },
        title = { Text("Reaching your TV") },
        text = {
            Text(
                "Torrent Cast talks to your TV directly, over your home network. Android asks for your permission " +
                    "before an app may do that. The permission is used for nothing else.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = { Button(onClick = onAllow) { Text("Continue") } },
        dismissButton = { TextButton(onClick = onLater) { Text("Not now") } },
    )
}

/** Licences: what the app is built with besides its own code, and each part's licence in full, as the app carries them. */
@Composable
fun LicencesDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val notices by produceState<List<String>?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.assets.open(NOTICES).bufferedReader().use { paragraphs(it.readText()) } }.getOrDefault(emptyList())
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Licences") },
        text = {
            val shown = notices
            when {
                shown == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                shown.isEmpty() -> Text("This copy of the app has lost its list of licences.", style = MaterialTheme.typography.bodyMedium)
                // Laid out as it is scrolled to: the licences together are some fifty pages of a phone.
                else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(shown) { index, paragraph ->
                        when {
                            paragraph.isEmpty() -> HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
                            index == 0 || shown[index - 1].isEmpty() -> Text(paragraph, style = MaterialTheme.typography.titleSmall)
                            else -> Text(paragraph, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

/** The licences' file among the app's assets. */
private const val NOTICES = "third-party-notices.txt"

/** A warning box across a pane, with one thing to press. */
@Composable
fun Notice(text: String, action: String, onAction: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.errorContainer) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 12.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f).padding(end = 12.dp),
            )
            Button(onClick = onAction) { Text(action) }
        }
    }
}
