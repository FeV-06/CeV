package com.fev.cev.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Immutable
data class CeVPalette(
    val bgApp: Color,
    val surfaceRecessed: Color,
    val surfaceCard: Color,
    val surfaceElevated: Color,
    val border: Color,
    val borderSubtle: Color,
    val amber: Color,
    val amberDark: Color,
    val amberGlow: Color,
    val amberSubtle: Color,
    val amberStroke: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val online: Color,
    val offline: Color,
    val isAmoled: Boolean,
)

val ObsidianPalette = CeVPalette(
    bgApp = Color(0xFF0C0A09),
    surfaceRecessed = Color(0xFF141210),
    surfaceCard = Color(0xFF1C1917),
    surfaceElevated = Color(0xFF262220),
    border = Color(0xFF292524),
    borderSubtle = Color(0xFF24201E),
    amber = Color(0xFFF59E0B),
    amberDark = Color(0xFFCA8A04),
    amberGlow = Color(0xFFFEF3C7),
    amberSubtle = Color(0xFF261B0E),
    amberStroke = Color(0xFF78350F),
    textPrimary = Color(0xFFF5E6D3),
    textSecondary = Color(0xFFA89A8E),
    textMuted = Color(0xFF78716C),
    online = Color(0xFF22C55E),
    offline = Color(0xFFEF4444),
    isAmoled = false,
)

val AmoledPalette = CeVPalette(
    bgApp = Color(0xFF000000),
    surfaceRecessed = Color(0xFF000000),
    surfaceCard = Color(0xFF0A0A0A),
    surfaceElevated = Color(0xFF141414),
    border = Color(0xFF1F1F1F),
    borderSubtle = Color(0xFF141414),
    amber = Color(0xFFD97706),
    amberDark = Color(0xFFB45309),
    amberGlow = Color(0xFFFDE68A),
    amberSubtle = Color(0xFF1A1105),
    amberStroke = Color(0xFF5C2D0C),
    textPrimary = Color(0xFFD6C7B6),
    textSecondary = Color(0xFF8C7F73),
    textMuted = Color(0xFF57534E),
    online = Color(0xFF16A34A),
    offline = Color(0xFFDC2626),
    isAmoled = true,
)

val LocalCeVPalette = staticCompositionLocalOf { ObsidianPalette }

object CeVColors {
    val palette: CeVPalette
        @Composable get() = LocalCeVPalette.current

    val BgApp: Color @Composable get() = LocalCeVPalette.current.bgApp
    val SurfaceCard: Color @Composable get() = LocalCeVPalette.current.surfaceCard
    val SurfaceElevated: Color @Composable get() = LocalCeVPalette.current.surfaceElevated
    val SurfaceRecessed: Color @Composable get() = LocalCeVPalette.current.surfaceRecessed
    val Border: Color @Composable get() = LocalCeVPalette.current.border
    val BorderSubtle: Color @Composable get() = LocalCeVPalette.current.borderSubtle
    val Amber: Color @Composable get() = LocalCeVPalette.current.amber
    val AmberDark: Color @Composable get() = LocalCeVPalette.current.amberDark
    val AmberGlow: Color @Composable get() = LocalCeVPalette.current.amberGlow
    val AmberSubtle: Color @Composable get() = LocalCeVPalette.current.amberSubtle
    val AmberStroke: Color @Composable get() = LocalCeVPalette.current.amberStroke
    val TextPrimary: Color @Composable get() = LocalCeVPalette.current.textPrimary
    val TextSecondary: Color @Composable get() = LocalCeVPalette.current.textSecondary
    val TextMuted: Color @Composable get() = LocalCeVPalette.current.textMuted
    val Online: Color @Composable get() = LocalCeVPalette.current.online
    val Offline: Color @Composable get() = LocalCeVPalette.current.offline
}

private val CeVTypography = Typography(
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        letterSpacing = 0.2.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
    ),
)

@Composable
fun CeVTheme(
    amoled: Boolean = false,
    content: @Composable () -> Unit,
) {
    val pal = if (amoled) AmoledPalette else ObsidianPalette
    val scheme = darkColorScheme(
        primary = pal.amber,
        onPrimary = pal.bgApp,
        primaryContainer = pal.amberSubtle,
        onPrimaryContainer = pal.amberGlow,
        secondary = pal.amberDark,
        onSecondary = pal.bgApp,
        background = pal.bgApp,
        onBackground = pal.textPrimary,
        surface = pal.surfaceCard,
        onSurface = pal.textPrimary,
        surfaceVariant = pal.surfaceElevated,
        onSurfaceVariant = pal.textSecondary,
        outline = pal.border,
        error = pal.offline,
    )
    CompositionLocalProvider(LocalCeVPalette provides pal) {
        MaterialTheme(
            colorScheme = scheme,
            typography = CeVTypography,
            content = content,
        )
    }
}
