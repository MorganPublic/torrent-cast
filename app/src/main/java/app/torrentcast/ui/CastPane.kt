package app.torrentcast.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.torrentcast.Controller
import app.torrentcast.Downloads
import app.torrentcast.NowPlaying
import app.torrentcast.Player
import app.torrentcast.RemoteLinkState
import app.torrentcast.Source
import app.torrentcast.Transport
import app.torrentcast.cast.Links
import app.torrentcast.formatTime
import kotlinx.coroutines.delay

/** The TV that is chosen, the two links to it, and what can be done about them. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvCard(controller: Controller, onFind: () -> Unit, modifier: Modifier = Modifier) {
    val settings by controller.settings.collectAsStateWithLifecycle()
    val castLine by controller.castLine.collectAsStateWithLifecycle()
    val remoteLine by controller.remoteLine.collectAsStateWithLifecycle()
    val remoteState by controller.remoteState.collectAsStateWithLifecycle()
    Section("", modifier) {
        val chosen = settings.device.isNotEmpty()
        // Find… stands beside the TV's name where the box has room for both; in a narrow one (a phone held
        // upright) it goes under the two lines, with the other buttons. The words that say to press it are
        // longer than a TV's name and address, so they need a wider box.
        val findBelow = narrowerThan(if (chosen) 280.dp else 340.dp)
        val findButton: @Composable () -> Unit = {
            if (chosen) {
                FilledTonalButton(onClick = onFind, contentPadding = ButtonPadding) { IconLabel(AppIcons.Search, "Find…") }
            } else {
                Button(onClick = onFind, contentPadding = ButtonPadding) { IconLabel(AppIcons.Search, "Find…") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(AppIcons.Tv, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (chosen) settings.deviceName.ifEmpty { settings.device } else "No TV chosen yet",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (chosen) settings.device else "Press Find… to look for it on your home network",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!findBelow) {
                Spacer(Modifier.width(8.dp))
                findButton()
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusRow(castLine)
            StatusRow(remoteLine)
        }
        if (chosen || findBelow) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (findBelow) findButton()
                if (chosen) {
                    OutlinedButton(onClick = controller::refresh, contentPadding = ButtonPadding) { IconLabel(AppIcons.Refresh, "Refresh") }
                    OutlinedButton(onClick = controller::wake, contentPadding = ButtonPadding) { IconLabel(AppIcons.Power, "Wake TV") }
                    if (remoteState == RemoteLinkState.UNPAIRED) {
                        Button(onClick = controller::startPairing, contentPadding = ButtonPadding) { IconLabel(AppIcons.Remote, "Pair…") }
                    }
                }
            }
        }
    }
}

/** "Send to the TV": the box for a link or a file, and what to do with it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SendCard(controller: Controller, model: MainViewModel, onBrowse: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val casting by controller.casting.collectAsStateWithLifecycle()
    val stage by controller.castStage.collectAsStateWithLifecycle()
    val settings by controller.settings.collectAsStateWithLifecycle()

    fun source(): Source = model.file?.let { Source.File(it) } ?: Source.Text(model.link)

    Section("Send to the TV", modifier) {
        val file = model.file
        if (file != null) {
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                Row(Modifier.fillMaxWidth().padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(AppIcons.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(file.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        // Said before any button is pressed: a torrent file is not played, what it describes is downloaded.
                        val about = listOfNotNull(
                            "A torrent file: what it describes is downloaded".takeIf { file.isTorrent },
                            (Downloads.bytes(file.size) + " on this device").takeIf { file.size > 0 },
                        )
                        if (about.isNotEmpty()) {
                            Text(
                                about.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(onClick = { model.file = null }) { Icon(AppIcons.Close, contentDescription = "Take the file out of the box") }
                }
            }
        } else {
            val typing = rememberTyping(model)
            OutlinedTextField(
                value = model.link,
                onValueChange = { typed ->
                    // A link has no line breaks: Enter on a keyboard means "done".
                    model.link = typed.filter { it != '\n' && it != '\r' }
                    if (typed.length != model.link.length) focus.clearFocus()
                },
                modifier = Modifier.fillMaxWidth().onFocusChanged { typing(it.isFocused) },
                placeholder = { Text("Paste a video link, or choose a file") },
                maxLines = 3,
                shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                trailingIcon = if (model.link.isEmpty()) null else {
                    { IconButton(onClick = { model.link = "" }) { Icon(AppIcons.Close, contentDescription = "Empty the box") } }
                },
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(
                onClick = {
                    val text = clipboardText(context)
                    if (text.isNotEmpty()) {
                        model.file = null
                        model.link = text
                    }
                },
                contentPadding = ButtonPadding,
            ) { IconLabel(AppIcons.Paste, "Paste") }
            OutlinedButton(onClick = onBrowse, contentPadding = ButtonPadding) { IconLabel(AppIcons.Folder, "Browse…") }
            if (file == null) {
                OutlinedButton(
                    onClick = {
                        focus.clearFocus()
                        controller.openInTvApp(model.link)
                    },
                    contentPadding = ButtonPadding,
                ) { IconLabel(AppIcons.OpenInNew, "Open in TV app") }
            }
        }
        // Which player on the TV gets it. A YouTube link opens in the TV's YouTube app whichever is chosen.
        val toKodi = settings.player == Player.KODI && (file != null || Links.youTube(model.link.trim()) == null)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Play with", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            PlayerChoice(controller, Modifier.weight(1f))
        }
        val castButton: @Composable (Modifier) -> Unit = { place ->
            Button(
                onClick = {
                    focus.clearFocus()
                    controller.cast(source())
                },
                modifier = place.height(52.dp),
                enabled = !casting,
                contentPadding = ButtonPadding,
            ) {
                if (casting) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.width(10.dp))
                    Text(stage.ifEmpty { "Casting…" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else if (toKodi) {
                    IconLabel(AppIcons.Play, "Play in Kodi")
                } else {
                    IconLabel(AppIcons.Cast, "Cast to TV")
                }
            }
        }
        val queueButton: @Composable (Modifier) -> Unit = { place ->
            FilledTonalButton(
                onClick = {
                    focus.clearFocus()
                    val file = model.file
                    val link = model.link
                    controller.enqueue(source()) {
                        // Once it has been taken (a torrent: once its download has begun), and only what was
                        // given: the box may hold something else by then.
                        if (model.file === file && model.link == link) {
                            model.file = null
                            model.link = ""
                        }
                    }
                },
                modifier = place.height(52.dp),
                contentPadding = ButtonPadding,
            ) { IconLabel(AppIcons.QueueAdd, "Add to queue") }
        }
        // Side by side where both have room for their words; one under the other in a narrow box, where
        // "Add to queue" would be cut short.
        if (narrowerThan(330.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                castButton(Modifier.fillMaxWidth())
                queueButton(Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                castButton(Modifier.weight(1.15f))
                queueButton(Modifier.weight(1f))
            }
        }
    }
}

/**
 * Which player on the TV videos are given to: the TV's own Cast player, or Kodi. The same choice on the main
 * screen and in Settings; it holds for what is played next, and what is on stays where it is.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerChoice(controller: Controller, modifier: Modifier = Modifier) {
    val settings by controller.settings.collectAsStateWithLifecycle()
    SingleChoiceSegmentedButtonRow(modifier.semantics { contentDescription = "Player on the TV" }) {
        Player.entries.forEachIndexed { index, player ->
            SegmentedButton(
                selected = settings.player == player,
                onClick = { controller.setPlayer(player) },
                shape = SegmentedButtonDefaults.itemShape(index, Player.entries.size),
                label = { Text(player.label, maxLines = 1) },
            )
        }
    }
}

/** What is on the TV, where it is, and the buttons that steer it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NowPlayingCard(controller: Controller, onSubtitleFile: () -> Unit, modifier: Modifier = Modifier) {
    val playing by controller.nowPlaying.collectAsStateWithLifecycle()
    val queue by controller.queue.collectAsStateWithLifecycle()
    val menu by controller.subtitleMenu.collectAsStateWithLifecycle()
    val sound by controller.soundMenu.collectAsStateWithLifecycle()
    val volume by controller.volume.collectAsStateWithLifecycle()

    Section("Now playing", modifier) {
        Column {
            Text(
                playing.title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = if (playing.idle && playing.state.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
            val detail = listOf(playing.state, playing.app).filter { it.isNotEmpty() && it != playing.title }.joinToString(" · ")
            if (detail.isNotEmpty()) {
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
        PositionRow(controller, playing)
        // The five keys at their usual size where the box has room for them, and as large as it leaves them
        // in a narrower one (a small phone, half a screen).
        val fit = ((LocalBoxWidth.current - KEYS_APART * 6) / KEYS_WIDE).coerceIn(0.6f, 1f)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Top) {
            RoundKey(AppIcons.Stop, "Stop", { controller.transport(Transport.STOP) }, size = 56.dp * fit, label = "Stop")
            RoundKey(AppIcons.Rewind, "Back 30 seconds", { controller.transport(Transport.REWIND) }, size = 56.dp * fit, label = "« 30 s")
            RoundKey(
                if (playing.playing) AppIcons.Pause else AppIcons.Play,
                "Play / Pause",
                { controller.transport(Transport.TOGGLE) },
                size = 68.dp * fit,
                container = MaterialTheme.colorScheme.primary,
                content = MaterialTheme.colorScheme.onPrimary,
            )
            RoundKey(AppIcons.Forward, "Forward 30 seconds", { controller.transport(Transport.FORWARD) }, size = 56.dp * fit, label = "30 s »")
            RoundKey(AppIcons.Next, "Next in the queue", controller::next, size = 56.dp * fit, label = "Next", enabled = queue.isNotEmpty())
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        VolumeRow(controller, volume.percent, volume.muted, volume.busy)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SubtitlesButton(controller, menu, onSubtitleFile)
            if (sound.tracks.size > 1) SoundButton(controller, sound)
        }
    }
}

/**
 * The five keys under the video's position: how wide they are together at their usual size, and the least
 * that is left between two of them and at either end of the row.
 */
private val KEYS_WIDE = 56.dp * 4 + 68.dp
private val KEYS_APART = 8.dp

/**
 * Where the video is, and the slider that moves it. On its own, so that the clock that moves it twice a
 * second redraws this and not the whole card.
 */
@Composable
private fun PositionRow(controller: Controller, playing: NowPlaying) {
    // Where it is now: the TV says so now and then, and in between the clock does (while the app is on screen).
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(playing.playing, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            now = android.os.SystemClock.elapsedRealtime()
            while (playing.playing) {
                delay(500)
                now = android.os.SystemClock.elapsedRealtime()
            }
        }
    }
    var dragging by remember { mutableStateOf(false) }
    var dragged by remember { mutableFloatStateOf(0f) }
    var sent by remember { mutableStateOf<Float?>(null) }  // held on to until the TV has gone there
    LaunchedEffect(sent) {
        if (sent != null) {
            delay(1500)
            sent = null
        }
    }
    // A length that cannot be drawn (the TV says what it likes) is no length: the slider's own sums fail on one.
    val duration = playing.duration?.takeIf { it > 0 && it.toFloat().isFinite() }
    val position = when {
        dragging -> dragged.toDouble()
        sent != null -> sent!!.toDouble()
        else -> playing.position(maxOf(now, playing.stampMs))
    }
    Column {
        Slider(
            value = if (duration != null && !position.isNaN()) position.toFloat().coerceIn(0f, duration.toFloat()) else 0f,
            onValueChange = {
                dragging = true
                dragged = it
            },
            onValueChangeFinished = {
                if (dragging) {
                    sent = dragged
                    controller.seekTo(dragged.toDouble())
                }
                dragging = false
            },
            valueRange = 0f..(duration?.toFloat()?.coerceAtLeast(1f) ?: 1f),
            enabled = duration != null && !playing.idle,
            modifier = Modifier.semantics { contentDescription = "Position in the video" },
        )
        Row {
            Text(
                if (playing.idle) "--:--" else formatTime(position),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Text(formatTime(duration), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The sound tracks inside the video: shown only when it has more than one. */
@Composable
private fun SoundButton(controller: Controller, menu: app.torrentcast.SoundMenu) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, contentPadding = ButtonPadding) {
            IconLabel(AppIcons.VolumeUp, "Sound: " + (menu.tracks.firstOrNull { it.index == menu.active }?.label?.substringBefore(" - ") ?: "track"))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (menu.note.isNotEmpty()) {
                Text(
                    menu.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(280.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            for (track in menu.tracks) {
                DropdownMenuItem(
                    text = { Text(track.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Mark(menu.active == track.index) },
                    onClick = {
                        open = false
                        controller.setSound(track.index)
                    },
                )
            }
        }
    }
}

@Composable
private fun VolumeRow(controller: Controller, percent: Int?, muted: Boolean, busy: Boolean) {
    var dragging by remember { mutableStateOf(false) }
    var dragged by remember { mutableFloatStateOf(0f) }
    var sent by remember { mutableStateOf<Int?>(null) }  // held on to until the TV reports the new level
    LaunchedEffect(percent, busy) {
        if (!busy && sent != null) {
            delay(1200)
            sent = null
        }
    }
    val shown = when {
        dragging -> dragged
        sent != null -> sent!!.toFloat()
        else -> (percent ?: 0).toFloat()
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = controller::toggleMute) {
            Icon(
                if (muted) AppIcons.VolumeOff else AppIcons.VolumeUp,
                contentDescription = if (muted) "Sound is off: switch it on" else "Mute",
                tint = if (muted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = shown,
            onValueChange = {
                dragging = true
                dragged = it
            },
            onValueChangeFinished = {
                if (dragging) {
                    sent = dragged.toInt()
                    controller.setVolume(dragged.toInt())
                }
                dragging = false
            },
            valueRange = 0f..100f,
            enabled = percent != null,
            modifier = Modifier.weight(1f),
        )
        Text(
            if (percent == null && !dragging) "--" else shown.toInt().toString(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(36.dp).padding(start = 8.dp),
        )
    }
}

@Composable
private fun SubtitlesButton(controller: Controller, menu: app.torrentcast.SubtitleMenu, onFile: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, contentPadding = ButtonPadding) { IconLabel(AppIcons.Subtitles, menu.button) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (menu.note.isNotEmpty()) {
                Text(
                    menu.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(280.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (menu.enabled) {
                if (menu.tracks.isNotEmpty()) {
                    DropdownMenuItem(
                        text = { Text("Off") },
                        leadingIcon = { Mark(menu.active == null) },
                        onClick = {
                            open = false
                            controller.setSubtitles(null)
                        },
                    )
                    for (track in menu.tracks) {
                        DropdownMenuItem(
                            text = { Text(track.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { Mark(menu.active == track.id) },
                            enabled = track.text,
                            onClick = {
                                open = false
                                controller.setSubtitles(track.id)
                            },
                        )
                    }
                    HorizontalDivider()
                }
                DropdownMenuItem(
                    text = { Text("Choose a subtitle file…") },
                    leadingIcon = { Icon(AppIcons.Folder, contentDescription = null) },
                    onClick = {
                        open = false
                        onFile()
                    },
                )
            }
        }
    }
}

@Composable
private fun Mark(on: Boolean) {
    if (on) Icon(AppIcons.Check, contentDescription = "Shown now") else Spacer(Modifier.size(24.dp))
}

/** The queue: what plays after what is on now. */
@Composable
fun QueueCard(controller: Controller, modifier: Modifier = Modifier) {
    val queue by controller.queue.collectAsStateWithLifecycle()
    val held by controller.held.collectAsStateWithLifecycle()
    Section(
        if (queue.isEmpty()) "Queue: empty" else "Queue (${queue.size})",
        modifier,
        trailing = if (queue.isEmpty()) null else {
            { TextButton(onClick = controller::clearQueue) { Text("Clear") } }
        },
    ) {
        if (queue.isEmpty()) {
            Text(
                "Add to queue puts what is in the box after what is on now.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Section
        }
        if (held) {
            Text(
                "Waiting: press Next to carry on.",
                style = MaterialTheme.typography.bodyMedium,
                color = LocalStatusColors.current.amber,
                fontWeight = FontWeight.Medium,
            )
        }
        // In a narrow box the four buttons would leave a name a few letters: they go under it there.
        val under = narrowerThan(400.dp)
        Column {
            queue.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val number: @Composable () -> Unit = {
                    Text(
                        "${index + 1}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(24.dp),
                    )
                }
                val buttons: @Composable () -> Unit = {
                    IconButton(onClick = { controller.playNow(item.id) }) { Icon(AppIcons.Play, contentDescription = "Play now") }
                    IconButton(onClick = { controller.moveInQueue(item.id, -1) }, enabled = index > 0) {
                        Icon(AppIcons.Up, contentDescription = "Move up")
                    }
                    IconButton(onClick = { controller.moveInQueue(item.id, 1) }, enabled = index < queue.size - 1) {
                        Icon(AppIcons.Down, contentDescription = "Move down")
                    }
                    IconButton(onClick = { controller.removeFromQueue(item.id) }) { Icon(AppIcons.Delete, contentDescription = "Remove from the queue") }
                }
                if (under) {
                    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                        Row(verticalAlignment = Alignment.Top) {
                            number()
                            Text(item.label, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        }
                        Row(Modifier.align(Alignment.End)) { buttons() }
                    }
                } else {
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        number()
                        Text(item.label, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        buttons()
                    }
                }
            }
        }
    }
}

/**
 * The text on the clipboard, or the link when a link is what was copied. Never what a clip only points at in
 * another app: that would be fetched from that app here and now, however long it took and however much it sent.
 */
private fun clipboardText(context: Context): String = runCatching {
    val item = context.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
    val text = item?.text?.toString() ?: item?.uri?.takeIf { it.scheme?.lowercase() in PASTED_LINKS }?.toString()
    text.orEmpty().trim().take(MAX_PASTED)
}.getOrDefault("")

private val PASTED_LINKS = setOf("https", "http", "magnet")
private const val MAX_PASTED = 4096  // as for a link that another app shares
