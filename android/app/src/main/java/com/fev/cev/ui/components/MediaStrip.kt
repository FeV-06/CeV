package com.fev.cev.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fev.cev.data.MediaSnapshot
import com.fev.cev.nativecore.MediaCmds
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import kotlin.math.roundToInt

@Composable
fun MediaStrip(
    media: MediaSnapshot,
    haptics: Boolean,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    var sliderVol by remember(media.volumePct) { mutableFloatStateOf(media.volumePct.toFloat()) }
    var dragging by remember { mutableStateOf(false) }

    fun tick() {
        if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Track info + transport controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = media.title.ifBlank { "No active media" },
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        if (media.artist.isNotBlank()) append(media.artist)
                        if (media.player.isNotBlank()) {
                            if (isNotEmpty()) append(" · ")
                            append(media.player)
                        }
                        if (isEmpty()) append(media.status)
                    },
                    color = CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            MediaIconBtn(
                icon = CeVIcons.SkipPrevious,
                desc = "Previous",
                active = false,
            ) {
                tick()
                NativeCore.sendMediaControl(MediaCmds.PREV, 0)
            }
            MediaIconBtn(
                icon = if (media.status.equals("Playing", ignoreCase = true)) CeVIcons.Pause else CeVIcons.PlayArrow,
                desc = "Play/Pause",
                active = media.status.equals("Playing", ignoreCase = true),
            ) {
                tick()
                NativeCore.sendMediaControl(MediaCmds.PLAY_PAUSE, 0)
            }
            MediaIconBtn(
                icon = CeVIcons.SkipNext,
                desc = "Next",
                active = false,
            ) {
                tick()
                NativeCore.sendMediaControl(MediaCmds.NEXT, 0)
            }
        }

        // PipeWire Volume slider + Mute + Mic Mute
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MediaIconBtn(
                icon = if (media.muted) CeVIcons.VolumeOff else CeVIcons.VolumeUp,
                desc = "Mute",
                active = media.muted,
                danger = media.muted,
            ) {
                tick()
                NativeCore.sendMediaControl(MediaCmds.MUTE_TOGGLE, 0)
            }

            Slider(
                value = if (dragging) sliderVol else media.volumePct.toFloat(),
                onValueChange = { v ->
                    dragging = true
                    sliderVol = v
                    NativeCore.sendMediaControl(MediaCmds.SET_VOLUME, v.roundToInt())
                },
                onValueChangeFinished = { dragging = false },
                valueRange = 0f..150f,
                colors = SliderDefaults.colors(
                    thumbColor = CeVColors.Amber,
                    activeTrackColor = if (media.muted) CeVColors.TextMuted else CeVColors.Amber,
                    inactiveTrackColor = CeVColors.Border,
                ),
                modifier = Modifier.weight(1f).height(28.dp),
            )

            Text(
                text = "${(if (dragging) sliderVol.roundToInt() else media.volumePct)}%",
                color = if (media.muted) CeVColors.Offline else CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                modifier = Modifier.widthIn(min = 36.dp),
            )

            MediaIconBtn(
                icon = if (media.micMuted) CeVIcons.MicOff else CeVIcons.Mic,
                desc = "Mic Mute",
                active = media.micMuted,
                danger = media.micMuted,
            ) {
                tick()
                NativeCore.sendMediaControl(MediaCmds.MIC_MUTE_TOGGLE, 0)
            }
        }
    }
}

@Composable
private fun MediaIconBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    desc: String,
    active: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        danger -> CeVColors.Offline.copy(alpha = 0.16f)
        active -> CeVColors.AmberSubtle
        else -> CeVColors.SurfaceElevated
    }
    val border = when {
        danger -> CeVColors.Offline.copy(alpha = 0.6f)
        active -> CeVColors.Amber
        else -> CeVColors.Border
    }
    val tint = when {
        danger -> CeVColors.Offline
        active -> CeVColors.Amber
        else -> CeVColors.TextPrimary
    }
    Box(
        modifier = Modifier
            .size(42.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = desc,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
    }
}
