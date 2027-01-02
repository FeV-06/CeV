package com.fev.cev.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons

data class StreamOption(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String,
)

val STREAM_PRESET_OPTIONS = listOf(
    StreamOption("auto", "Auto (Recommended)", "Auto", "Best quality for your current network"),
    StreamOption("ultra", "Maximum Quality", "Max", "Full resolution, 120 fps for fast home Wi-Fi"),
    StreamOption("lan", "Home Wi-Fi", "Wi-Fi", "Smooth 1080p, 90 fps on your local network"),
    StreamOption("tailscale", "Remote (Low Latency)", "Remote", "Crisp and responsive over Tailscale"),
    StreamOption("balanced", "Balanced (Stable)", "Balanced", "Smooth 60 fps, steady on mixed networks"),
    StreamOption("low", "Data Saver", "Saver", "720p, 30 fps for mobile data or weak signal"),
)

val STREAM_TRANSPORT_OPTIONS = listOf(
    StreamOption("auto", "Automatic", "Auto", "Fastest path for the selected quality"),
    StreamOption("udp", "Lowest Latency (UDP)", "UDP", "Avoids stalls, best on stable links"),
    StreamOption("tcp", "Most Reliable (TCP)", "TCP", "Prevents glitches when signal drops"),
)

val STREAM_CODEC_OPTIONS = listOf(
    StreamOption("auto", "Automatic", "Auto", "Sharper format when your phone supports it"),
    StreamOption("hevc", "Efficiency (HEVC / H.265)", "HEVC", "Clearer image using less bandwidth"),
    StreamOption("h264", "Compatibility (H.264)", "H.264", "Works on every device"),
)

fun findStreamPreset(id: String): StreamOption =
    STREAM_PRESET_OPTIONS.firstOrNull { it.id == id }
        ?: when (id) {
            "high" -> STREAM_PRESET_OPTIONS[1]
            "ts" -> STREAM_PRESET_OPTIONS[3]
            "bal" -> STREAM_PRESET_OPTIONS[4]
            "saver" -> STREAM_PRESET_OPTIONS[5]
            else -> STREAM_PRESET_OPTIONS[0]
        }

fun findStreamTransport(id: String): StreamOption =
    STREAM_TRANSPORT_OPTIONS.firstOrNull { it.id == id } ?: STREAM_TRANSPORT_OPTIONS[0]

fun findStreamCodec(id: String): StreamOption =
    STREAM_CODEC_OPTIONS.firstOrNull { it.id == id } ?: STREAM_CODEC_OPTIONS[0]

/**
 * Full-width settings dropdown with plain-English label, active description, and checkmark menu.
 */
@Composable
fun OptionDropdownRow(
    fieldLabel: String,
    options: List<StreamOption>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = options.firstOrNull { it.id == selectedId } ?: options.first()

    Box(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (compact) 44.dp else 56.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (expanded) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                .border(
                    width = 1.dp,
                    color = if (expanded) CeVColors.Amber else CeVColors.Border,
                    shape = RoundedCornerShape(10.dp),
                )
                .clickable { expanded = true }
                .padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = fieldLabel,
                    color = CeVColors.TextMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.6.sp,
                    maxLines = 1,
                )
                Text(
                    text = selected.label,
                    color = CeVColors.TextPrimary,
                    fontSize = if (compact) 12.5.sp else 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!compact) {
                    Text(
                        text = selected.description,
                        color = CeVColors.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = CeVIcons.ChevronRight,
                contentDescription = "Choose $fieldLabel",
                tint = if (expanded) CeVColors.Amber else CeVColors.TextSecondary,
                modifier = Modifier
                    .size(18.dp)
                    .rotate(if (expanded) -90f else 90f),
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = 240.dp, max = 320.dp)
                .background(CeVColors.SurfaceCard)
                .border(1.dp, CeVColors.Border, RoundedCornerShape(8.dp)),
        ) {
            options.forEach { opt ->
                val isSelected = opt.id == selected.id
                DropdownMenuItem(
                    text = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(1.dp),
                            ) {
                                Text(
                                    text = opt.label,
                                    color = if (isSelected) CeVColors.Amber else CeVColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                )
                                Text(
                                    text = opt.description,
                                    color = CeVColors.TextMuted,
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp,
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = CeVIcons.CheckCircle,
                                    contentDescription = null,
                                    tint = CeVColors.Amber,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    },
                    onClick = {
                        onSelect(opt.id)
                        expanded = false
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/**
 * Compact pill dropdown for the fullscreen Screen overlay HUD (preserves full-bleed view).
 * Includes both plain-English quality presets and quick connection mode switching.
 */
@Composable
fun OverlayQualityDropdown(
    selectedPreset: String,
    activePreset: String,
    selectedTransport: String,
    onSelectPreset: (String) -> Unit,
    onSelectTransport: (String) -> Unit,
    onMenuVisibilityChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) { onMenuVisibilityChange(expanded) }
    val displayOption = findStreamPreset(activePreset.ifBlank { selectedPreset })

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .height(28.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(if (expanded) CeVColors.AmberSubtle else Color.White.copy(alpha = 0.08f))
                .border(
                    width = 1.dp,
                    color = if (expanded) CeVColors.Amber else Color.White.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(7.dp),
                )
                .clickable { expanded = true }
                .padding(start = 9.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = displayOption.shortLabel,
                color = if (expanded) CeVColors.Amber else CeVColors.TextPrimary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Icon(
                imageVector = CeVIcons.ChevronRight,
                contentDescription = "Screen quality",
                tint = if (expanded) CeVColors.Amber else CeVColors.TextSecondary,
                modifier = Modifier
                    .size(14.dp)
                    .rotate(if (expanded) -90f else 90f),
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = 250.dp, max = 300.dp)
                .background(CeVColors.SurfaceCard)
                .border(1.dp, CeVColors.Border, RoundedCornerShape(8.dp)),
        ) {
            Text(
                text = "SCREEN QUALITY",
                color = CeVColors.TextMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.6.sp,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
            STREAM_PRESET_OPTIONS.forEach { opt ->
                val isSelected = opt.id == selectedPreset
                DropdownMenuItem(
                    text = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = opt.label,
                                    color = if (isSelected) CeVColors.Amber else CeVColors.TextPrimary,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                )
                                Text(
                                    text = opt.description,
                                    color = CeVColors.TextMuted,
                                    fontSize = 10.5.sp,
                                    lineHeight = 13.sp,
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = CeVIcons.CheckCircle,
                                    contentDescription = null,
                                    tint = CeVColors.Amber,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    },
                    onClick = {
                        onSelectPreset(opt.id)
                        expanded = false
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            HorizontalDivider(color = CeVColors.BorderSubtle, modifier = Modifier.padding(vertical = 4.dp))
            Text(
                text = "CONNECTION MODE",
                color = CeVColors.TextMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.6.sp,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                STREAM_TRANSPORT_OPTIONS.forEach { opt ->
                    val isSelected = opt.id == selectedTransport
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isSelected) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                            .border(
                                1.dp,
                                if (isSelected) CeVColors.Amber else CeVColors.Border,
                                RoundedCornerShape(8.dp),
                            )
                            .clickable {
                                onSelectTransport(opt.id)
                                expanded = false
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = opt.shortLabel,
                            color = if (isSelected) CeVColors.Amber else CeVColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
