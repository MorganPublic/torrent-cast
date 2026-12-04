package app.torrentcast.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.torrentcast.Controller
import app.torrentcast.Message
import app.torrentcast.PairingState

enum class Tab(val label: String, val icon: ImageVector) {
    CAST("Cast", AppIcons.Cast),
    REMOTE("Remote", AppIcons.Remote),
    DOWNLOADS("Downloads", AppIcons.Download),
    SETTINGS("Settings", AppIcons.Settings),
}

/**
 * The whole screen. Narrow (a phone, a small window): one pane at a time, chosen at the bottom. Wide (a
 * tablet, a Chromebook): casting and the remote side by side.
 */
@Composable
fun MainScreen(controller: Controller, model: MainViewModel, networkAllowed: Boolean, onAllowNetwork: () -> Unit) {
    val message by controller.message.collectAsStateWithLifecycle()
    val pairing by controller.pairing.collectAsStateWithLifecycle()
    var finding by rememberSaveable { mutableStateOf(false) }
    val find = { finding = true }
    // Here, above everything that the screen's layout builds anew: see Pickers.
    val pickers = rememberPickers(controller, model)

    val notice: @Composable () -> Unit = {
        if (!networkAllowed) {
            Notice(
                "Torrent Cast may not reach devices on your home network yet, so it cannot find or steer the TV.",
                "Allow",
                onAllowNetwork,
            )
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val wide = maxWidth >= 840.dp
        SideEffect { model.wide = wide }
        if (wide) {
            Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                NavigationRail(containerColor = MaterialTheme.colorScheme.background) {
                    Spacer(Modifier.height(12.dp))
                    for (tab in listOf(Tab.CAST, Tab.DOWNLOADS, Tab.SETTINGS)) {
                        val selected = if (tab == Tab.CAST) model.tab == Tab.CAST || model.tab == Tab.REMOTE else model.tab == tab
                        NavigationRailItem(
                            selected = selected,
                            onClick = { model.tab = tab },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { Text(if (tab == Tab.CAST) "TV" else tab.label) },
                        )
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    if (model.tab == Tab.SETTINGS) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                            Pane(Modifier.widthIn(max = 720.dp)) {
                                SettingsTv(controller, find)
                                SettingsPlayer(controller, model)
                                SettingsVideo(controller)
                                SettingsDevice(controller, model)
                                SettingsDownloads(controller, pickers)
                                SettingsAbout()
                            }
                        }
                    } else if (model.tab == Tab.DOWNLOADS) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                            Pane(Modifier.widthIn(max = 720.dp)) {
                                DownloadCard(controller)
                                LibraryCard(controller)
                            }
                        }
                    } else {
                        Row(Modifier.weight(1f).fillMaxWidth()) {
                            Pane(Modifier.weight(1.25f)) {
                                notice()
                                TvCard(controller, find)
                                SendCard(controller, model, pickers.file)
                                DownloadCard(controller)
                                NowPlayingCard(controller, pickers.subtitles)
                                QueueCard(controller)
                            }
                            Pane(Modifier.weight(1f).widthIn(max = 460.dp), start = 0) {
                                RemoteCard(controller, model)
                            }
                        }
                    }
                    MessageBar(message, controller::clearMessage, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
                }
            }
        } else {
            Column(Modifier.fillMaxSize().imePadding()) {
                Box(
                    Modifier.weight(1f).fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                ) {
                    when (model.tab) {
                        Tab.CAST -> Pane {
                            notice()
                            TvCard(controller, find)
                            SendCard(controller, model, pickers.file)
                            DownloadCard(controller)
                            NowPlayingCard(controller, pickers.subtitles)
                            QueueCard(controller)
                        }
                        Tab.DOWNLOADS -> Pane {
                            DownloadCard(controller)
                            LibraryCard(controller)
                        }
                        Tab.REMOTE -> Pane {
                            notice()
                            RemoteStatus(controller)
                            RemoteCard(controller, model)
                        }
                        Tab.SETTINGS -> Pane {
                            SettingsTv(controller, find)
                            SettingsPlayer(controller, model)
                            SettingsVideo(controller)
                            SettingsDevice(controller, model)
                            SettingsDownloads(controller, pickers)
                            SettingsAbout()
                        }
                    }
                }
                MessageBar(message, controller::clearMessage, Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    for (tab in Tab.entries) {
                        NavigationBarItem(
                            selected = model.tab == tab,
                            onClick = { model.tab = tab },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        }
    }

    if (finding) FindDialog(controller) { finding = false }
    if (pairing != PairingState.Idle) PairingDialog(controller, pairing)
    DownloadDialogs(controller)
}

/** One scrolling column of boxes. */
@Composable
private fun Pane(modifier: Modifier = Modifier, start: Int = 16, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxHeight()
            .verticalScroll(rememberScrollState())
            .padding(start = start.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/** The remote's status line, where the TV's own box is not on the screen (the narrow Remote pane). */
@Composable
private fun RemoteStatus(controller: Controller) {
    val line by controller.remoteLine.collectAsStateWithLifecycle()
    val settings by controller.settings.collectAsStateWithLifecycle()
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (settings.device.isNotEmpty()) {
                Text(settings.deviceName.ifEmpty { settings.device }, style = MaterialTheme.typography.titleSmall)
            }
            StatusRow(line)
        }
    }
}

/**
 * The line that says what just happened, or what went wrong. Four lines of it at most; where there is more
 * (the reason, the advice at its end), a press on it shows all of it, and another the four lines again.
 */
@Composable
private fun MessageBar(message: Message, onClear: () -> Unit, modifier: Modifier = Modifier) {
    if (message.text.isEmpty()) return
    var whole by remember(message.serial) { mutableStateOf(false) }
    var cut by remember(message.serial) { mutableStateOf(false) }
    val container by animateColorAsState(
        if (message.error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        label = "message",
    )
    val content = if (message.error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = container, contentColor = content) {
        Row(Modifier.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(AppIcons.Info, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                message.text,
                Modifier
                    .weight(1f)
                    .clickable(enabled = cut || whole, onClickLabel = if (whole) "Show less of this message" else "Show all of this message") {
                        whole = !whole
                    }
                    .padding(vertical = 10.dp)
                    .then(if (whole) Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()) else Modifier),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (whole) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!whole) cut = it.hasVisualOverflow },
            )
            IconButton(onClick = onClear) {
                Icon(AppIcons.Close, contentDescription = "Clear this message", modifier = Modifier.size(18.dp))
            }
        }
    }
}
