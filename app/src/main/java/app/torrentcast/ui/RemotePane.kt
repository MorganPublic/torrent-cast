package app.torrentcast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.torrentcast.Controller
import app.torrentcast.RemoteLinkState
import app.torrentcast.Transport

/** The TV's remote control: the arrows, the keys around them, the volume, and a box to type into the TV. */
@Composable
fun RemoteCard(controller: Controller, model: MainViewModel, modifier: Modifier = Modifier) {
    val state by controller.remoteState.collectAsStateWithLifecycle()
    val volume by controller.volume.collectAsStateWithLifecycle()
    val playing by controller.nowPlaying.collectAsStateWithLifecycle()
    Section("Remote", modifier) {
        if (state == RemoteLinkState.UNPAIRED) {
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.tertiaryContainer) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "The remote has to be paired with the TV once: the TV shows a code, and you type it here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                    )
                    Button(onClick = controller::startPairing) { Text("Pair…") }
                }
            }
        }
        // The keys keep their places where writing runs from right to left: Left is on the left of every remote.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            val width = LocalBoxWidth.current
            val height = LocalWindowHeight.current
            val ring = RemoteShape.ring(width, height)
            val system: @Composable (Dp) -> Unit = { key ->
                KeyRow {
                    RoundKey(
                        AppIcons.Power, "Power", { controller.key("POWER", "Power") }, size = key, label = "Power",
                        container = MaterialTheme.colorScheme.errorContainer, content = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    RoundKey(AppIcons.Input, "Input", { controller.key("TV_INPUT", "Input") }, size = key, label = "Input")
                    RoundKey(AppIcons.Settings, "The TV's settings", { controller.key("SETTINGS", "Settings") }, size = key, label = "Settings")
                }
            }
            val moving: @Composable (Dp) -> Unit = { key ->
                KeyRow {
                    RoundKey(AppIcons.Back, "Back", { controller.key("BACK", "Back") }, size = key, label = "Back")
                    RoundKey(AppIcons.Home, "Home", { controller.key("HOME", "Home") }, size = key, label = "Home")
                    RoundKey(AppIcons.Menu, "Menu", { controller.key("MENU", "Menu") }, size = key, label = "Menu")
                }
            }
            val sound: @Composable (Dp) -> Unit = { key ->
                KeyRow {
                    RoundKey(AppIcons.VolumeDown, "Volume down", { controller.volumeStep(false) }, size = key, label = "Vol −")
                    RoundKey(
                        if (volume.muted) AppIcons.VolumeOff else AppIcons.VolumeUp,
                        "Mute",
                        controller::toggleMute,
                        size = key,
                        label = volume.percent?.let { if (volume.muted) "Muted" else "$it" } ?: "Mute",
                        container = if (volume.muted) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                    RoundKey(AppIcons.VolumeUp, "Volume up", { controller.volumeStep(true) }, size = key, label = "Vol +")
                }
            }
            val video: @Composable (Dp) -> Unit = { key ->
                KeyRow {
                    RoundKey(AppIcons.Rewind, "Back 30 seconds", { controller.transport(Transport.REWIND) }, size = key, label = "« 30 s")
                    RoundKey(
                        if (playing.playing) AppIcons.Pause else AppIcons.Play,
                        "Play / Pause",
                        { controller.transport(Transport.TOGGLE) },
                        size = key,
                        label = "Play / Pause",
                    )
                    RoundKey(AppIcons.Forward, "Forward 30 seconds", { controller.transport(Transport.FORWARD) }, size = key, label = "30 s »")
                }
            }
            when (RemoteShape.of(width, height)) {
                // One block of a remote's width, in the middle of the box however wide that is.
                RemoteShape.TALL -> Column(
                    Modifier.align(Alignment.CenterHorizontally).widthIn(max = 340.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    val key = keySize(min(width, 340.dp))
                    system(key)
                    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                        DPad(controller, ring)
                    }
                    moving(key)
                    sound(key)
                    video(key)
                }
                // A low window (a phone held sideways): the arrows beside the keys, so that the remote is
                // on the screen without being moved up and down, or nearly so.
                RemoteShape.BESIDE -> Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val keys = min(width - ring - BESIDE_GAP * 2, 240.dp)
                    // Four rows are higher than the ring: the keys are smaller where that brings more of
                    // them onto the screen at once.
                    val key = min(keySize(keys), ((height - 152.dp) / 4 - 20.dp).coerceIn(44.dp, 56.dp))
                    DPad(controller, ring)
                    Column(Modifier.width(keys), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        system(key)
                        moving(key)
                        sound(key)
                        video(key)
                    }
                }
                // A low and wide one: the arrows in the middle, as on a game pad.
                RemoteShape.ACROSS -> Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val keys = min((width - ring - BESIDE_GAP * 2) / 2, 220.dp)
                    val key = keySize(keys)
                    Column(Modifier.width(keys), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        system(key)
                        moving(key)
                    }
                    DPad(controller, ring)
                    Column(Modifier.width(keys), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        sound(key)
                        video(key)
                    }
                }
            }
        }
        TypeBox(controller, model)
        if (model.hasKeyboard) {
            FilterChip(
                selected = model.keyboardSteers,
                onClick = { model.keyboardSteers = !model.keyboardSteers },
                label = { Text("Keyboard steers the TV") },
                leadingIcon = { Icon(AppIcons.Keyboard, contentDescription = null, modifier = Modifier.size(18.dp)) },
            )
            if (model.keyboardSteers) {
                Text(
                    "Arrows move, Enter is OK, Backspace is Back, Esc is Home, Space is Play/Pause, + and − the volume, M mutes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Three keys in a row, the outer two at its ends. */
@Composable
private fun KeyRow(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, content = content)
}

/** How large a key is where three of them share a row [row] wide: its usual size, or what the row has room for. */
private fun keySize(row: Dp): Dp = ((row - 16.dp) / 3).coerceIn(40.dp, 56.dp)

private val BESIDE_GAP = 16.dp

/** The ring of arrows with OK in the middle, [size] across: everything in it is as large as that leaves it. */
@Composable
private fun DPad(controller: Controller, size: Dp = RemoteShape.RING) {
    val scale = size / RemoteShape.RING
    Box(
        Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Arrow(AppIcons.Up, "Up", scale, Modifier.align(Alignment.TopCenter)) { controller.key("DPAD_UP", "Up") }
        Arrow(AppIcons.Down, "Down", scale, Modifier.align(Alignment.BottomCenter)) { controller.key("DPAD_DOWN", "Down") }
        Arrow(AppIcons.Left, "Left", scale, Modifier.align(Alignment.CenterStart)) { controller.key("DPAD_LEFT", "Left") }
        Arrow(AppIcons.Right, "Right", scale, Modifier.align(Alignment.CenterEnd)) { controller.key("DPAD_RIGHT", "Right") }
        val haptics = LocalHapticFeedback.current
        Surface(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                controller.key("DPAD_CENTER", "OK")
            },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            shadowElevation = 3.dp,
            modifier = Modifier.size(88.dp * scale),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text("OK", style = if (scale < 0.75f) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge)
            }
        }
    }
}

@Composable
private fun Arrow(icon: ImageVector, description: String, scale: Float, modifier: Modifier, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Box(
        modifier
            .size(70.dp * scale)
            .clip(CircleShape)
            .clickable(role = Role.Button) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, modifier = Modifier.size(38.dp * scale), tint = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * Types into the text box that has the cursor on the TV: a search box, a sign-in box. What is typed may be a
 * password: it is not put in what Android keeps of the screen, and the keyboard is asked not to correct it.
 */
@Composable
private fun TypeBox(controller: Controller, model: MainViewModel) {
    var text by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val typing = rememberTyping(model)
    fun send() {
        val sent = text
        if (sent.isEmpty()) return
        // The box keeps the text until the TV has it: one that was not sent, or not taken, need not be typed again.
        if (controller.sendText(sent) { if (text == sent) text = "" }) focus.clearFocus()
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        modifier = Modifier.fillMaxWidth().onFocusChanged { typing(it.isFocused) },
        placeholder = { Text("Type into the TV's text box") },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onSend = { send() }),
        trailingIcon = {
            IconButton(onClick = ::send, enabled = text.isNotEmpty()) { Icon(AppIcons.Send, contentDescription = "Send to the TV") }
        },
    )
    Spacer(Modifier.height(0.dp))
}
