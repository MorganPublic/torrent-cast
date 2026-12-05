package app.torrentcast.ui

import android.app.Activity
import android.os.Build
import android.view.MotionEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.torrentcast.Controller
import app.torrentcast.Player
import app.torrentcast.Dot
import app.torrentcast.DownloadAsk
import app.torrentcast.Downloads
import app.torrentcast.StatusLine
import app.torrentcast.data.Settings
import app.torrentcast.net.BuiltInVpn
import app.torrentcast.net.Vpn
import app.torrentcast.formatTime
import app.torrentcast.torrent.LibraryItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The download that is running. Nothing when none is. */
@Composable
fun DownloadCard(controller: Controller, modifier: Modifier = Modifier) {
    val state by controller.downloads.state.collectAsStateWithLifecycle()
    val running by controller.downloads.running.collectAsStateWithLifecycle()
    val current by controller.current.collectAsStateWithLifecycle()
    val queue by controller.queue.collectAsStateWithLifecycle()
    val download = state ?: return
    // One that was given to the TV while it downloads, and is not there (or on its way there) any more: it was
    // stopped, or did not get to play. It can be played from what is here, without waiting for the rest.
    val idle = download.handed && running != null && current?.libraryId != running && queue.none { it.libraryId == running }
    Section("Downloading", modifier, trailing = {
        Row {
            if (idle) TextButton(onClick = controller.downloads::playNow) { Text("Play") }
            TextButton(onClick = controller.downloads::cancel) { Text("Cancel") }
        }
    }) {
        Text(download.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val fraction = download.fraction
        if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        Text(
            download.text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (download.paused) LocalStatusColors.current.amber else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (download.paused) FontWeight.Medium else null,
        )
    }
}

/** What has been downloaded to this device. */
@Composable
fun LibraryCard(controller: Controller, modifier: Modifier = Modifier) {
    val items by controller.downloads.items.collectAsStateWithLifecycle()
    val settings by controller.settings.collectAsStateWithLifecycle()
    val running by controller.downloads.running.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<LibraryItem?>(null) }
    val now = System.currentTimeMillis()
    Section("Downloads", modifier) {
        if (items.isEmpty()) {
            Text(
                "Nothing downloaded yet. A torrent (a magnet link, or a .torrent file) that is cast is kept here" +
                    if (settings.keepDays > 0) " for ${days(settings.keepDays)} after it was last played." else ".",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Section
        }
        Column {
            items.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LibraryRow(controller, item, now, settings.keepDays, coming = item.id == running) { deleting = item }
            }
        }
    }
    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this download?") },
            text = {
                // A name can be long, and a screen low.
                Text(
                    "\"${item.name}\" (${Downloads.bytes(item.size)}) is removed from this device.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                Button(onClick = {
                    deleting = null
                    controller.downloads.delete(item)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Keep it") } },
        )
    }
}

/** [coming]: it is the one being downloaded now. How far that is shows in the box above, and it has nothing to press here. */
@Composable
private fun LibraryRow(controller: Controller, item: LibraryItem, now: Long, keepDays: Int, coming: Boolean, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val ready = item.ready
    val words: @Composable (Modifier) -> Unit = { place ->
        Column(place) {
            Text(item.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val left = item.daysLeft(now, keepDays)?.takeIf { !coming }?.let { if (it == 0) "expires today" else "${days(it)} left" }
            Text(
                listOfNotNull(
                    when {
                        coming -> "Downloading now · ${Downloads.bytes(item.size)}"
                        ready -> Downloads.bytes(item.size)
                        else -> "${(item.progress * 100).toInt()}% downloaded of ${Downloads.bytes(item.size)}"
                    },
                    left,
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    val buttons: @Composable () -> Unit = {
        when {
            !ready -> OutlinedButton(onClick = { controller.downloads.resume(item) }, contentPadding = ButtonPadding) { Text("Continue downloading") }
            item.position >= 30 -> FilledTonalButton(onClick = { controller.downloads.play(item, fromStart = false, queue = false) }, contentPadding = ButtonPadding) {
                IconLabel(AppIcons.Play, "Resume at ${formatTime(item.position)}")
            }
            else -> FilledTonalButton(onClick = { controller.downloads.play(item, fromStart = true, queue = false) }, contentPadding = ButtonPadding) {
                IconLabel(AppIcons.Play, "Play")
            }
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(AppIcons.Menu, contentDescription = "More for ${item.name}") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (ready) {
                    DropdownMenuItem(text = { Text("Play from the start") }, onClick = {
                        menu = false
                        controller.downloads.play(item, fromStart = true, queue = false)
                    })
                    DropdownMenuItem(text = { Text("Add to the queue") }, onClick = {
                        menu = false
                        controller.downloads.play(item, fromStart = true, queue = true)
                    })
                }
                DropdownMenuItem(text = { Text("Delete") }, onClick = {
                    menu = false
                    onDelete()
                })
            }
        }
    }
    // In a narrow box (a phone held upright) the button would leave the name a word a line: it goes under it there.
    if (narrowerThan(420.dp)) {
        Column(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = if (coming) 10.dp else 2.dp)) {
            words(Modifier.fillMaxWidth())
            if (!coming) Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) { buttons() }
        }
    } else {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            words(Modifier.weight(1f).padding(end = 8.dp))
            if (!coming) buttons()
        }
    }
}

private fun days(count: Int): String = if (count == 1) "1 day" else "$count days"

/** The questions a download waits on: no VPN, and which video of several. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DownloadDialogs(controller: Controller) {
    val ask by controller.downloads.ask.collectAsStateWithLifecycle()
    // Android's own question, the first time the built-in VPN is connected.
    val allow = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) controller.downloads.answerVpn(true, connect = true)
        else controller.downloads.answerVpn(false)
    }
    var covered by remember(ask) { mutableStateOf(false) }
    when (val question = ask) {
        null -> Unit
        is DownloadAsk.NoVpn -> {
            val buttons: @Composable () -> Unit = {
                if (question.canConnect) {
                    Button(onClick = {
                        val intent = controller.tunnel.consent()
                        if (intent == null) {
                            controller.downloads.answerVpn(true, connect = true)
                        } else {
                            // A device that cannot show Android's question says so, where it would otherwise
                            // end the app; the download is not started without its VPN.
                            runCatching { allow.launch(intent) }.onFailure {
                                controller.downloads.answerVpn(false)
                                controller.vpnNotAllowed()
                            }
                        }
                    }) { Text("Connect the VPN and download") }
                    TextButton(onClick = { controller.downloads.answerVpn(false) }) { Text("Cancel") }
                } else {
                    Button(onClick = { controller.downloads.answerVpn(false) }) { Text("Cancel") }
                }
                // The two that give the protection up are not pressed through another app's window.
                val guard = Modifier.notThroughAnotherApp { covered = true }
                TextButton(onClick = { controller.downloads.answerVpn(true) }, modifier = guard) { Text("Download this once without") }
                TextButton(onClick = { controller.downloads.answerVpn(true, always = true) }, modifier = guard) { Text("Always allow without") }
            }
            // The words are moved up and down where the screen has no room for all of them. On a low screen (a
            // phone held sideways) the buttons, one under the other, would leave the words none at all: there
            // the question takes the width the screen has, and the buttons follow the words side by side and
            // move with them.
            val low = LocalConfiguration.current.screenHeightDp.dp < ScreenLayout.LOW
            AlertDialog(
                onDismissRequest = { controller.downloads.answerVpn(false) },
                modifier = if (low) Modifier.padding(horizontal = 24.dp) else Modifier,
                properties = DialogProperties(usePlatformDefaultWidth = !low),
                title = { Text(if (question.canConnect) "Connect the VPN for this download?" else "Download without a VPN?") },
                text = {
                    NothingOverThisDialog()
                    // A VPN that is up but takes only some addresses (or leaves this app out) is not one for torrents.
                    val none = when {
                        question.partial -> "A VPN is on, but not all of this app's internet traffic goes through it, so torrents are not tied to it."
                        question.other -> "A VPN is on, but it leaves this app out, so torrents do not go through it."
                        else -> "No VPN is connected."
                    }
                    val told = if (question.canConnect) {
                        // Android allows one VPN at a time.
                        val ends = if (question.other) " That ends the VPN that is on now: Android allows one at a time." else ""
                        "$none Torrent Cast can connect its own, from your WireGuard file, for as long as " +
                            "the download takes.$ends Without a VPN, everyone sharing this torrent sees your own internet address."
                    } else {
                        "$none Without one, everyone sharing this torrent sees your own " +
                            "internet address. To use one, press Cancel, then add a WireGuard file under Settings or " +
                            "connect your VPN app (set to carry all traffic), and cast the link again: the download then " +
                            "goes through the VPN, and waits whenever it drops."
                    }
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(if (covered) "$told\n\n$COVERED" else told, style = MaterialTheme.typography.bodyMedium)
                        if (low) {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { buttons() }
                        }
                    }
                },
                confirmButton = { if (!low) Column(horizontalAlignment = Alignment.End) { buttons() } },
            )
        }
        is DownloadAsk.Pick -> AlertDialog(
            onDismissRequest = { controller.downloads.pick(null) },
            title = { Text("Which video?") },
            text = {
                Column {
                    Text("\"${question.name}\" holds several.", style = MaterialTheme.typography.bodyMedium)
                    // All of them, however many (a season, a collection): the list is moved up and down.
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(question.files) { file ->
                            Row(
                                Modifier.fillMaxWidth().clickable { controller.downloads.pick(file) }.padding(vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(file.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text(Downloads.bytes(file.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { controller.downloads.pick(null) }) { Text("Cancel") } },
        )
    }
}

/**
 * Settings of the player on the TV: the TV's own Cast player or Kodi (the same choice as on the main screen),
 * and for Kodi where its remote control is.
 */
@Composable
fun SettingsPlayer(controller: Controller, model: MainViewModel, modifier: Modifier = Modifier) {
    val settings by controller.settings.collectAsStateWithLifecycle()
    val lastStart by controller.lastStart.collectAsStateWithLifecycle()
    Section("Player on the TV", modifier) {
        PlayerChoice(controller, Modifier.fillMaxWidth())
        Text(
            if (settings.player == Player.KODI) {
                "Videos go to Kodi, an app on the TV that plays a video as it is: nothing is converted for it, and a " +
                    "torrent starts as soon as its first part is here. A YouTube link still opens in the TV's YouTube app."
            } else {
                "Videos go to the TV's own Cast player. It needs a video in a form it plays: other sound is converted on " +
                    "this device first, and a torrent starts once enough of it is here. Kodi, an app on the TV, plays a " +
                    "video as it is."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (settings.player == Player.KODI) KodiBox(controller, settings, model)
        if (lastStart.isNotEmpty()) {
            Text(
                "The last torrent's start. $lastStart",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Settings of torrent downloads: the VPN, playing while downloading, how long downloads are kept. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsDownloads(controller: Controller, pickers: Pickers, modifier: Modifier = Modifier) {
    val settings by controller.settings.collectAsStateWithLifecycle()
    val vpn by controller.vpnAddress.collectAsStateWithLifecycle()
    val tunnel by controller.tunnel.state.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf(false) }
    // A VPN app's connection that is none for torrents. Nothing tells when one that leaves this app out comes
    // or goes, so it is looked for now and then while this is on the screen.
    var idle by remember { mutableStateOf<Vpn.Idle?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                idle = withContext(Dispatchers.IO) { controller.idleVpn() }
                delay(2_000)
            }
        }
    }
    Section("VPN for torrents", modifier) {
        val state = tunnel
        StatusRow(
            when {
                state is BuiltInVpn.State.Connecting -> StatusLine(Dot.AMBER, "VPN: connecting…")
                state is BuiltInVpn.State.On && vpn != null && state.answered ->
                    StatusLine(Dot.GREEN, "VPN: Torrent Cast's own is connected. Torrents go through it, and wait when it drops.")
                state is BuiltInVpn.State.On ->
                    StatusLine(Dot.AMBER, "VPN: Torrent Cast's own is on. Its server has not answered yet (it answers once something is sent).")
                vpn != null -> StatusLine(Dot.GREEN, "VPN: connected by another app. Torrents go through it, and wait when it drops.")
                idle == Vpn.Idle.PARTIAL ->
                    StatusLine(Dot.AMBER, "VPN: one is on, but not all of this app's internet traffic goes through it. Torrents do not use it.")
                idle == Vpn.Idle.APART -> StatusLine(Dot.AMBER, "VPN: one is on, but it leaves this app out. Torrents do not go through it.")
                else -> StatusLine(Dot.GREY, "VPN: none connected on this device.")
            }
        )
        (state as? BuiltInVpn.State.Off)?.problem?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = LocalStatusColors.current.amber)
        }
        Text(
            if (state == BuiltInVpn.State.NoFile) {
                "Torrent Cast can connect a VPN of its own from a WireGuard file of your VPN provider (it ends in .conf). " +
                    "It carries what Torrent Cast itself sends to the internet, and nothing else: the TV, and the other " +
                    "apps on this device, stay outside it. Android allows one VPN at a time, so it takes the place of " +
                    "a VPN app that is connected."
            } else {
                "Torrent Cast's own VPN carries what Torrent Cast itself sends to the internet, and nothing else: the " +
                    "TV, and the other apps on this device, stay outside it. Android allows one VPN at a time, so " +
                    "connecting it ends a VPN app's connection."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when (state) {
                BuiltInVpn.State.NoFile ->
                    FilledTonalButton(onClick = pickers.vpnFile, contentPadding = ButtonPadding) { Text("Add a WireGuard file…") }
                is BuiltInVpn.State.On, BuiltInVpn.State.Connecting ->
                    FilledTonalButton(onClick = controller::disconnectVpn, contentPadding = ButtonPadding) { Text("Disconnect") }
                is BuiltInVpn.State.Off -> {
                    FilledTonalButton(onClick = {
                        val intent = controller.tunnel.consent()
                        if (intent != null) pickers.vpnConsent(intent) else controller.connectVpn()
                    }, contentPadding = ButtonPadding) { Text("Connect") }
                    OutlinedButton(onClick = pickers.vpnFile, contentPadding = ButtonPadding) { Text("Replace the file…") }
                    TextButton(onClick = { removing = true }, contentPadding = ButtonPadding) { Text("Remove") }
                }
            }
        }
        if (state != BuiltInVpn.State.NoFile) {
            Toggle("Connect it by itself when a torrent starts, and end it with the download", settings.vpnAuto, controller::setVpnAuto)
        }
        Toggle(
            "Download without a VPN without asking", settings.withoutVpn == "allow", controller::setWithoutVpn,
            Modifier.notThroughAnotherApp(controller::coveredByAnotherApp),
        )
    }
    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Remove the WireGuard file?") },
            text = { Text("Torrent Cast's own VPN is gone from this device until a file is added again.", style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                Button(onClick = {
                    removing = false
                    controller.removeVpnFile()
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("Keep it") } },
        )
    }
    Section("Torrents", modifier) {
        Toggle("Play a torrent while it downloads", settings.streamTorrents, controller::setStreamTorrents)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (settings.keepDays > 0) "Downloads are deleted ${days(settings.keepDays)} after they were last played"
                else "Downloads are kept until you delete them",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            // Chosen from a list, not stepped through: a press never passes a shorter time on its way to a longer one.
            Box {
                var choosing by remember { mutableStateOf(false) }
                OutlinedButton(onClick = { choosing = true }, contentPadding = ButtonPadding) { Text("Change") }
                DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                    for (count in KEEP) {
                        DropdownMenuItem(
                            text = { Text(if (count == 0) "Keep until I delete them" else "Delete after ${days(count)}") },
                            onClick = {
                                choosing = false
                                controller.setKeepDays(count)
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Kodi on the TV: where its remote control is, and whether it answers there. */
@Composable
private fun KodiBox(controller: Controller, settings: Settings, model: MainViewModel) {
    val focus = LocalFocusManager.current
    var port by rememberSaveable(settings.kodiPort) { mutableStateOf(settings.kodiPort.toString()) }
    var user by rememberSaveable(settings.kodiUser) { mutableStateOf(settings.kodiUser) }
    // Not rememberSaveable: a password does not belong in what Android keeps of the screen.
    var password by remember(settings.kodiPassword) { mutableStateOf(settings.kodiPassword) }
    var wrong by remember { mutableStateOf(false) }
    // Typing in any of the three boxes keeps the hardware keyboard's keys out of the remote.
    val focused = remember { BooleanArray(3) }
    fun typing(box: Int, on: Boolean) {
        focused[box] = on
        model.typing = focused.any { it }
    }
    DisposableEffect(Unit) {
        onDispose { if (focused.any { it }) model.typing = false }
    }
    // Entered for another TV: they are kept, and go to this one only once they are saved for it.
    val elsewhere = settings.device.isNotEmpty() && !settings.kodiKnown
    val changed = elsewhere || port.toIntOrNull() != settings.kodiPort || user.trim() != settings.kodiUser || password != settings.kodiPassword
    Text(
        "To set it up: install Kodi on the TV from the Play Store. In Kodi, under Settings, Services, Control, switch on " +
            "\"Allow remote control via HTTP\" and give it a user name and a password. The port, user name and password " +
            "set there go here. Torrent Cast starts Kodi through the remote, so pair the remote too; without it, open " +
            "Kodi on the TV first.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        OutlinedTextField(
            value = port,
            onValueChange = {
                port = it.filter(Char::isDigit).take(5)
                wrong = false
            },
            modifier = Modifier.weight(1f).onFocusChanged { typing(0, it.isFocused) },
            label = { Text("Port") },
            singleLine = true,
            isError = wrong,
            supportingText = if (wrong) {
                { Text("A number from 1 to 65535") }
            } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = user,
            onValueChange = { user = it.take(64) },
            modifier = Modifier.weight(2f).onFocusChanged { typing(1, it.isFocused) },
            label = { Text("User name") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next, autoCorrectEnabled = false),
        )
    }
    OutlinedTextField(
        value = password,
        onValueChange = { password = it.take(128) },
        modifier = Modifier.fillMaxWidth().onFocusChanged { typing(2, it.isFocused) },
        label = { Text("Password") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done, autoCorrectEnabled = false),
    )
    Text(
        if (elsewhere) {
            "This user name and password were entered for " +
                (if (settings.kodiFor.isEmpty()) "another TV" else "the TV at ${settings.kodiFor}") +
                " and are not sent to the one chosen now. Press Save to use them for this TV."
        } else {
            "Kodi takes the password as it is, not encrypted: it is sent only to this TV, at the address it was saved " +
                "for, and only over the home network. Use one that is for Kodi alone."
        },
        style = MaterialTheme.typography.bodySmall,
        color = if (elsewhere) LocalStatusColors.current.amber else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton(
            onClick = {
                wrong = !controller.setKodi(port, user, password)
                if (!wrong) {
                    // Shown as they were kept: "08080" is 8080, and a name has no spaces around it.
                    port = port.toIntOrNull()?.toString() ?: port
                    user = user.trim()
                    focus.clearFocus()
                }
            },
            enabled = changed,
            contentPadding = ButtonPadding,
        ) { Text("Save") }
        OutlinedButton(onClick = controller::checkKodi, enabled = !changed, contentPadding = ButtonPadding) { Text("Check Kodi") }
    }
}

private val KEEP = listOf(1, 5, 14, 30, 0)

private const val COVERED =
    "Another app is showing something over this screen (a screen filter, or a floating bubble), so that press was " +
        "not taken. Close it, then press again."

// MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED: Android 10 and later set it, and its name is known only from there on.
private const val PARTLY_COVERED = 0x2

/**
 * A press that came through another app's window is not taken, and [covered] is told. An app that may draw
 * over other apps could otherwise lay a picture of its own over this screen and steer a press onto what gives
 * a protection up.
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.notThroughAnotherApp(covered: () -> Unit): Modifier = pointerInteropFilter { event ->
    val through = event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or PARTLY_COVERED) != 0
    if (through && event.actionMasked == MotionEvent.ACTION_DOWN) covered()
    through
}

/** From Android 12 on: other apps' windows are taken off the screen for as long as this dialog is on it. */
@Composable
private fun NothingOverThisDialog() {
    val view = LocalView.current
    DisposableEffect(view) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { (view.parent as? DialogWindowProvider)?.window?.setHideOverlayWindows(true) }
        }
        onDispose { }
    }
}

@Composable
internal fun Toggle(label: String, on: Boolean, set: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().clickable { set(!on) }, verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = on, onCheckedChange = set)
    }
}
