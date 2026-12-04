package app.torrentcast.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.torrentcast.Dot

// Torrent Cast's own colours (the blue of its icon), the same on every device: light by day, dark by night.

private val Dark = darkColorScheme(
    primary = Color(0xFF8FB1FF),
    onPrimary = Color(0xFF0A2463),
    primaryContainer = Color(0xFF24408F),
    onPrimaryContainer = Color(0xFFDCE5FF),
    secondary = Color(0xFFB9C5E8),
    onSecondary = Color(0xFF222F4D),
    secondaryContainer = Color(0xFF2A3654),
    onSecondaryContainer = Color(0xFFD9E2FF),
    tertiary = Color(0xFF7FD6C2),
    onTertiary = Color(0xFF00382E),
    tertiaryContainer = Color(0xFF0F4F43),
    onTertiaryContainer = Color(0xFFA6F2DE),
    background = Color(0xFF0F1419),
    onBackground = Color(0xFFE3E6EC),
    surface = Color(0xFF0F1419),
    onSurface = Color(0xFFE3E6EC),
    surfaceVariant = Color(0xFF2A313C),
    onSurfaceVariant = Color(0xFFB4BCC9),
    surfaceContainerLowest = Color(0xFF0B0F13),
    surfaceContainerLow = Color(0xFF151B22),
    surfaceContainer = Color(0xFF1A212A),
    surfaceContainerHigh = Color(0xFF222A35),
    surfaceContainerHighest = Color(0xFF2B3441),
    outline = Color(0xFF7E8796),
    outlineVariant = Color(0xFF353D49),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF7A1410),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val Light = lightColorScheme(
    primary = Color(0xFF2F5BD3),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE5FF),
    onPrimaryContainer = Color(0xFF0A2463),
    secondary = Color(0xFF55607D),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDFE5F7),
    onSecondaryContainer = Color(0xFF1B2540),
    tertiary = Color(0xFF0E6B5A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFB5F0E0),
    onTertiaryContainer = Color(0xFF00201A),
    background = Color(0xFFF4F6FB),
    onBackground = Color(0xFF171B22),
    surface = Color(0xFFF4F6FB),
    onSurface = Color(0xFF171B22),
    surfaceVariant = Color(0xFFDEE2EC),
    onSurfaceVariant = Color(0xFF444B59),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFECEFF6),
    surfaceContainerHigh = Color(0xFFE5E9F2),
    surfaceContainerHighest = Color(0xFFDDE2EC),
    outline = Color(0xFF747B8A),
    outlineVariant = Color(0xFFC6CBD8),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE4E1),
    onErrorContainer = Color(0xFF5F120D),
)

/** The colours of the status dots: by day, and lighter ones on the dark background. */
@Immutable
data class StatusColors(val green: Color, val red: Color, val amber: Color, val grey: Color) {
    fun of(dot: Dot): Color = when (dot) {
        Dot.GREEN -> green
        Dot.RED -> red
        Dot.AMBER -> amber
        Dot.GREY -> grey
    }
}

private val LightStatus = StatusColors(Color(0xFF1E8E3E), Color(0xFFB3261E), Color(0xFFB06000), Color(0xFF8A8A8A))
private val DarkStatus = StatusColors(Color(0xFF5BD07A), Color(0xFFFF7A70), Color(0xFFF2B24A), Color(0xFF8A93A0))

val LocalStatusColors = staticCompositionLocalOf { LightStatus }

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private val AppTypography = Typography().let { base ->
    base.copy(
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = 17.sp),
        titleSmall = base.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold),
    )
}

@Composable
fun TorrentCastTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalStatusColors provides if (dark) DarkStatus else LightStatus) {
        MaterialTheme(
            colorScheme = if (dark) Dark else Light,
            typography = AppTypography,
            shapes = AppShapes,
            content = content,
        )
    }
}
