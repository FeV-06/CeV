package com.fev.cev.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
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
    titleLarge = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
    ),
)

@Composable
fun cevSliderColors(activeTrack: Color = CeVColors.Amber): SliderColors = SliderDefaults.colors(
    thumbColor = CeVColors.Amber,
    activeTrackColor = activeTrack,
    inactiveTrackColor = CeVColors.Border,
    activeTickColor = CeVColors.BgApp,
    inactiveTickColor = CeVColors.TextMuted,
)

@Composable
fun cevSwitchColors(): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = CeVColors.BgApp,
    checkedTrackColor = CeVColors.Amber,
    checkedBorderColor = CeVColors.Amber,
    uncheckedThumbColor = CeVColors.TextSecondary,
    uncheckedTrackColor = CeVColors.SurfaceElevated,
    uncheckedBorderColor = CeVColors.Border,
)

@Composable
fun cevTextFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = CeVColors.TextPrimary,
    unfocusedTextColor = CeVColors.TextPrimary,
    cursorColor = CeVColors.Amber,
    focusedBorderColor = CeVColors.Amber,
    unfocusedBorderColor = CeVColors.Border,
    focusedContainerColor = CeVColors.SurfaceRecessed,
    unfocusedContainerColor = CeVColors.SurfaceRecessed,
    focusedPlaceholderColor = CeVColors.TextMuted,
    unfocusedPlaceholderColor = CeVColors.TextMuted,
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
        secondaryContainer = pal.amberSubtle,
        onSecondaryContainer = pal.amberGlow,
        tertiary = pal.online,
        onTertiary = pal.bgApp,
        background = pal.bgApp,
        onBackground = pal.textPrimary,
        surface = pal.surfaceCard,
        onSurface = pal.textPrimary,
        surfaceVariant = pal.surfaceElevated,
        onSurfaceVariant = pal.textSecondary,
        surfaceContainerLowest = pal.bgApp,
        surfaceContainerLow = pal.surfaceRecessed,
        surfaceContainer = pal.surfaceCard,
        surfaceContainerHigh = pal.surfaceElevated,
        surfaceContainerHighest = pal.surfaceElevated,
        outline = pal.border,
        outlineVariant = pal.borderSubtle,
        error = pal.offline,
        onError = pal.bgApp,
    )
    CompositionLocalProvider(LocalCeVPalette provides pal) {
        MaterialTheme(
            colorScheme = scheme,
            typography = CeVTypography,
            content = content,
        )
    }
}
