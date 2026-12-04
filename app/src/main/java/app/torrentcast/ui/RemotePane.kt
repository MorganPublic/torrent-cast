package app.torrentcast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
        // The keys in one block of a remote's width, in the middle of the box however wide that is. They keep
        // their places where writing runs from right to left: Left is on the left of every remote.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(
                Modifier.align(Alignment.CenterHorizontally).widthIn(max = 340.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    RoundKey(
                        AppIcons.Power, "Power", { controller.key("POWER", "Power") }, label = "Power",
                        container = MaterialTheme.colorScheme.errorContainer, content = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    RoundKey(AppIcons.Input, "Input", { controller.key("TV_INPUT", "Input") }, label = "Input")
                    RoundKey(AppIcons.Settings, "The TV's settings", { controller.key("SETTINGS", "Settings") }, label = "Settings")
                }
                Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                    DPad(controller)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    RoundKey(AppIcons.Back, "Back", { controller.key("BACK", "Back") }, label = "Back")
                    RoundKey(AppIcons.Home, "Home", { controller.key("HOME", "Home") }, label = "Home")
                    RoundKey(AppIcons.Menu, "Menu", { controller.key("MENU", "Menu") }, label = "Menu")
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    RoundKey(AppIcons.VolumeDown, "Volume down", { controller.volumeStep(false) }, label = "Vol −")
                    RoundKey(
                        if (volume.muted) AppIcons.VolumeOff else AppIcons.VolumeUp,
                        "Mute",
                        controller::toggleMute,
                        label = volume.percent?.let { if (volume.muted) "Muted" else "$it" } ?: "Mute",
                        container = if (volume.muted) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                    RoundKey(AppIcons.VolumeUp, "Volume up", { controller.volumeStep(true) }, label = "Vol +")
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    RoundKey(AppIcons.Rewind, "Back 30 seconds", { controller.transport(Transport.REWIND) }, label = "« 30 s")
                    RoundKey(
                        if (playing.playing) AppIcons.Pause else AppIcons.Play,
                        "Play / Pause",
                        { controller.transport(Transport.TOGGLE) },
                        label = "Play / Pause",
                    )
                    RoundKey(AppIcons.Forward, "Forward 30 seconds", { controller.transport(Transport.FORWARD) }, label = "30 s »")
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

/** The ring of arrows with OK in the middle. */
@Composable
private fun DPad(controller: Controller) {
    Box(
        Modifier.size(228.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Arrow(AppIcons.Up, "Up", Modifier.align(Alignment.TopCenter)) { controller.key("DPAD_UP", "Up") }
        Arrow(AppIcons.Down, "Down", Modifier.align(Alignment.BottomCenter)) { controller.key("DPAD_DOWN", "Down") }
        Arrow(AppIcons.Left, "Left", Modifier.align(Alignment.CenterStart)) { controller.key("DPAD_LEFT", "Left") }
        Arrow(AppIcons.Right, "Right", Modifier.align(Alignment.CenterEnd)) { controller.key("DPAD_RIGHT", "Right") }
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
            modifier = Modifier.size(88.dp),
        ) {
            Box(contentAlignment = Alignment.Center) { Text("OK", style = MaterialTheme.typography.titleLarge) }
        }
    }
}

@Composable
private fun Arrow(icon: ImageVector, description: String, modifier: Modifier, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Box(
        modifier
            .size(70.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, modifier = Modifier.size(38.dp), tint = MaterialTheme.colorScheme.onSurface)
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
