package app.torrentcast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.torrentcast.StatusLine

/**
 * For a text box: what its onFocusChanged calls with whether it has the cursor. While a box has it, a
 * hardware keyboard's keys are typed there and do not steer the TV ([MainViewModel.typing]). A box that
 * leaves the screen with the cursor in it is not always told that it lost it, so that is said here when it
 * goes: the keys would otherwise stay kept from the TV until some box had been entered and left again.
 */
@Composable
fun rememberTyping(model: MainViewModel): (Boolean) -> Unit {
    val has = remember { booleanArrayOf(false) }
    DisposableEffect(model) {
        onDispose { if (has[0]) model.typing = false }
    }
    return remember(model) {
        { focused: Boolean ->
            has[0] = focused
            model.typing = focused
        }
    }
}

/** One box of the screen, with its heading. */
@Composable
fun Section(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        // What is in the box is told how wide the box is: a row that does not fit a narrow one is set out
        // otherwise there (see narrowerThan), whatever the screen around the box is.
        BoxWithConstraints {
            CompositionLocalProvider(LocalBoxWidth provides roomAcross() - BoxPadding * 2) {
                Column(Modifier.padding(horizontal = BoxPadding, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (title.isNotEmpty() || trailing != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                title,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            trailing?.invoke()
                        }
                    }
                    content()
                }
            }
        }
    }
}

private val BoxPadding = 18.dp

/** A status line with its coloured dot ("Cast: connected — YouTube"). */
@Composable
fun StatusRow(line: StatusLine, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.Top) {
        Box(
            Modifier
                .padding(top = 5.dp)
                .size(10.dp)
                .clip(CircleShape)
                .background(LocalStatusColors.current.of(line.dot))
        )
        Spacer(Modifier.width(10.dp))
        Text(line.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A round button with an icon, and a word under it when one is given: the remote's and the player's keys. */
@Composable
fun RoundKey(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
    label: String? = null,
    container: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    content: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = true,
) {
    val haptics = LocalHapticFeedback.current
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Surface(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
            enabled = enabled,
            shape = CircleShape,
            color = if (enabled) container else container.copy(alpha = 0.4f),
            contentColor = if (enabled) content else content.copy(alpha = 0.4f),
            modifier = Modifier.size(size),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = description, modifier = Modifier.size(size * 0.44f))
            }
        }
        if (label != null) {
            // The word takes the key's width in the row and may reach half a key past it, a quarter at either
            // side: the keys keep their places whatever the word is and however large the letters are set.
            // Words that have no room there ("Play / Pause" under a small key, or in large letters) go on
            // two lines; one word alone is cut short.
            LettersUpTo(1.3f) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = if (' ' in label) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.width(size).wrapContentWidth(unbounded = true).widthIn(max = size * 1.5f),
                )
            }
        }
    }
}

/** An icon and a word side by side, for inside a button. */
@Composable
fun IconLabel(icon: ImageVector, text: String) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = LocalContentColor.current)
    Spacer(Modifier.width(8.dp))
    Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

val ButtonPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
