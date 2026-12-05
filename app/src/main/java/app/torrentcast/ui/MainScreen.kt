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
import androidx.compose.runtime.CompositionLocalProvider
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
 * The whole screen, set out for the window it has ([ScreenLayout]). A phone held upright: one pane at a time,
 * chosen at the bottom. A wide and high window (a tablet, a Chromebook): casting and the remote side by side,
 * the destinations at the left. Between the two (a small tablet held upright, a phone held sideways, a window
 * that shares the screen): one pane at a time, in the middle, with the destinations at the left.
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
        val height = roomDown()
        val layout = ScreenLayout.of(roomAcross(), height)
        SideEffect { model.wide = layout.twoPanes }
        // With both panes on the screen the remote has no destination of its own: it is part of the TV's.
        val tabs = if (layout.twoPanes) Tab.entries - Tab.REMOTE else Tab.entries
        val shown = if (layout.twoPanes && model.tab == Tab.REMOTE) Tab.CAST else model.tab
        val rail = layout.rail
        val sides = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
        CompositionLocalProvider(LocalWindowHeight provides height) {
            // One row and one column for both layouts, with the panes at one place in them: what a pane
            // holds (how far it was moved, what was typed into a box) then stays when the destinations go
            // from the bottom to the side, which is what happens when a phone is turned.
            Row(Modifier.fillMaxSize().then(if (rail) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier.imePadding())) {
                if (rail) {
                    NavigationRail(containerColor = MaterialTheme.colorScheme.background) {
                        // Moved up and down where the window is lower than the rail is long (a phone held
                        // sideways with its keyboard up).
                        Column(
                            Modifier.verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Spacer(Modifier.height(12.dp))
                            for (tab in tabs) {
                                NavigationRailItem(
                                    selected = shown == tab,
                                    onClick = { model.tab = tab },
                                    icon = { Icon(tab.icon, contentDescription = null) },
                                    label = { TabLabel(if (layout.twoPanes && tab == Tab.CAST) "TV" else tab.label) },
                                )
                            }
                        }
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Box(
                        Modifier.weight(1f).fillMaxWidth().then(
                            if (rail) Modifier
                            else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        ),
                        contentAlignment = Alignment.TopCenter,
                    ) { Panes(controller, model, layout.twoPanes, pickers, find, notice) }
                    MessageBar(
                        message,
                        controller::clearMessage,
                        if (rail) Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                        else Modifier.windowInsetsPadding(sides).padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    if (!rail) {
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                            for (tab in tabs) {
                                NavigationBarItem(
                                    selected = shown == tab,
                                    onClick = { model.tab = tab },
                                    icon = { Icon(tab.icon, contentDescription = null) },
                                    label = { TabLabel(tab.label) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (finding) FindDialog(controller) { finding = false }
    if (pairing != PairingState.Idle) PairingDialog(controller, pairing)
    DownloadDialogs(controller)
}

/** A destination's name, on one line: larger letters grow by a quarter, which is what "Downloads" has room for. */
@Composable
private fun TabLabel(text: String) {
    LettersUpTo(1.25f) { Text(text, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
}

/** What the chosen destination shows: one pane in the middle, or the TV's and the remote's side by side. */
@Composable
private fun Panes(
    controller: Controller,
    model: MainViewModel,
    twoPanes: Boolean,
    pickers: Pickers,
    find: () -> Unit,
    notice: @Composable () -> Unit,
) {
    val alone = Modifier.widthIn(max = ScreenLayout.PANE)
    val casting: @Composable ColumnScope.() -> Unit = {
        notice()
        TvCard(controller, find)
        SendCard(controller, model, pickers.file)
        DownloadCard(controller)
        NowPlayingCard(controller, pickers.subtitles)
        QueueCard(controller)
    }
    when (model.tab) {
        Tab.CAST, Tab.REMOTE -> when {
            twoPanes -> BoxWithConstraints(Modifier.fillMaxSize()) {
                val (remote, tv) = ScreenLayout.paneWidths(roomAcross())
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center) {
                    Pane(Modifier.width(tv), content = casting)
                    Pane(Modifier.width(remote), start = 0) {
                        RemoteCard(controller, model)
                    }
                }
            }
            model.tab == Tab.CAST -> Pane(alone, content = casting)
            else -> Pane(alone) {
                // In a low window (a phone held sideways) the keys come first: they are what the pane is
                // opened for, and with the line about the remote above them they would begin under the
                // screen's edge. The remote's box stands at one place here, so that it keeps what was typed
                // into it when the phone is turned.
                val low = LocalWindowHeight.current < ScreenLayout.LOW
                notice()
                if (!low) RemoteStatus(controller)
                RemoteCard(controller, model)
                if (low) RemoteStatus(controller)
            }
        }
        Tab.DOWNLOADS -> Pane(alone) {
            DownloadCard(controller)
            LibraryCard(controller)
        }
        Tab.SETTINGS -> Pane(alone) {
            SettingsTv(controller, find)
            SettingsPlayer(controller, model)
            SettingsVideo(controller)
            SettingsDevice(controller, model)
            SettingsDownloads(controller, pickers)
            SettingsAbout()
        }
    }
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
