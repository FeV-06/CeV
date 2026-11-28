package com.fev.cev.ui.screens

import android.content.res.Configuration
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fev.cev.data.MediaSnapshot
import com.fev.cev.data.NiriSnapshot
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.nativecore.NiriActions
import com.fev.cev.ui.components.MediaStrip
import com.fev.cev.ui.theme.CeVColors

private data class DeckBtn(
    val label: String,
    val actionId: Int,
    val argI32: Int = 0,
    val argStr: String = "",
    val accent: Boolean = false,
    val danger: Boolean = false,
)

@Composable
fun NiriDeckScreen(
    snapshot: NiriSnapshot,
    media: MediaSnapshot,
    haptics: Boolean,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var moveMode by remember { mutableStateOf(false) }

    fun tick(strong: Boolean = false) {
        if (haptics) {
            view.performHapticFeedback(
                if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.KEYBOARD_TAP,
            )
        }
    }

    fun fire(btn: DeckBtn) {
        tick(btn.danger || btn.accent)
        NativeCore.sendNiriAction(btn.actionId, btn.argI32, btn.argStr)
    }

    val isHypr = snapshot.isHyprland

    val navRows = if (!moveMode) {
        if (isHypr) {
            listOf(
                listOf(
                    DeckBtn("PREV WIN", NiriActions.CYCLE_PREV_WINDOW),
                    DeckBtn("WIN ↑", NiriActions.FOCUS_WINDOW_UP),
                    DeckBtn("WS ↑", NiriActions.FOCUS_WORKSPACE_UP),
                    DeckBtn("NEXT WIN", NiriActions.CYCLE_NEXT_WINDOW),
                ),
                listOf(
                    DeckBtn("WIN ←", NiriActions.FOCUS_COLUMN_OR_MONITOR_LEFT, accent = true),
                    DeckBtn("WIN ↓", NiriActions.FOCUS_WINDOW_DOWN),
                    DeckBtn("WS ↓", NiriActions.FOCUS_WORKSPACE_DOWN),
                    DeckBtn("WIN →", NiriActions.FOCUS_COLUMN_OR_MONITOR_RIGHT, accent = true),
                ),
                listOf(
                    DeckBtn("MON ←", NiriActions.FOCUS_MONITOR_LEFT),
                    DeckBtn("LAST WIN", NiriActions.FOCUS_WINDOW_PREVIOUS),
                    DeckBtn("PREV WS", NiriActions.FOCUS_WORKSPACE_PREVIOUS),
                    DeckBtn("MON →", NiriActions.FOCUS_MONITOR_RIGHT),
                ),
            )
        } else {
            listOf(
                listOf(
                    DeckBtn("COL FIRST", NiriActions.FOCUS_COLUMN_FIRST),
                    DeckBtn("WIN ↑", NiriActions.FOCUS_WINDOW_UP),
                    DeckBtn("WS ↑", NiriActions.FOCUS_WORKSPACE_UP),
                    DeckBtn("COL LAST", NiriActions.FOCUS_COLUMN_LAST),
                ),
                listOf(
                    DeckBtn("COL ←", NiriActions.FOCUS_COLUMN_OR_MONITOR_LEFT, accent = true),
                    DeckBtn("WIN ↓", NiriActions.FOCUS_WINDOW_DOWN),
                    DeckBtn("WS ↓", NiriActions.FOCUS_WORKSPACE_DOWN),
                    DeckBtn("COL →", NiriActions.FOCUS_COLUMN_OR_MONITOR_RIGHT, accent = true),
                ),
                listOf(
                    DeckBtn("MON ←", NiriActions.FOCUS_MONITOR_LEFT),
                    DeckBtn("PREV WIN", NiriActions.FOCUS_WINDOW_PREVIOUS),
                    DeckBtn("PREV WS", NiriActions.FOCUS_WORKSPACE_PREVIOUS),
                    DeckBtn("MON →", NiriActions.FOCUS_MONITOR_RIGHT),
                ),
            )
        }
    } else {
        if (isHypr) {
            listOf(
                listOf(
                    DeckBtn("GRP ←", NiriActions.CONSUME_OR_EXPEL_LEFT),
                    DeckBtn("MOVE ↑", NiriActions.MOVE_WINDOW_UP),
                    DeckBtn("→ WS ↑", NiriActions.MOVE_WINDOW_TO_WORKSPACE_UP),
                    DeckBtn("GRP →", NiriActions.CONSUME_OR_EXPEL_RIGHT),
                ),
                listOf(
                    DeckBtn("MOVE ←", NiriActions.MOVE_COLUMN_LEFT, accent = true),
                    DeckBtn("MOVE ↓", NiriActions.MOVE_WINDOW_DOWN),
                    DeckBtn("→ WS ↓", NiriActions.MOVE_WINDOW_TO_WORKSPACE_DOWN),
                    DeckBtn("MOVE →", NiriActions.MOVE_COLUMN_RIGHT, accent = true),
                ),
                listOf(
                    DeckBtn("→ MON ←", NiriActions.MOVE_COLUMN_TO_MONITOR_LEFT),
                    DeckBtn("SWAP ←", NiriActions.SWAP_WINDOW_LEFT),
                    DeckBtn("SWAP →", NiriActions.SWAP_WINDOW_RIGHT),
                    DeckBtn("→ MON →", NiriActions.MOVE_COLUMN_TO_MONITOR_RIGHT),
                ),
            )
        } else {
            listOf(
                listOf(
                    DeckBtn("CONSUME ←", NiriActions.CONSUME_OR_EXPEL_LEFT),
                    DeckBtn("MOVE WIN ↑", NiriActions.MOVE_WINDOW_UP),
                    DeckBtn("WIN → WS ↑", NiriActions.MOVE_WINDOW_TO_WORKSPACE_UP),
                    DeckBtn("EXPEL →", NiriActions.CONSUME_OR_EXPEL_RIGHT),
                ),
                listOf(
                    DeckBtn("MOVE COL ←", NiriActions.MOVE_COLUMN_LEFT, accent = true),
                    DeckBtn("MOVE WIN ↓", NiriActions.MOVE_WINDOW_DOWN),
                    DeckBtn("WIN → WS ↓", NiriActions.MOVE_WINDOW_TO_WORKSPACE_DOWN),
                    DeckBtn("MOVE COL →", NiriActions.MOVE_COLUMN_RIGHT, accent = true),
                ),
                listOf(
                    DeckBtn("COL → MON ←", NiriActions.MOVE_COLUMN_TO_MONITOR_LEFT),
                    DeckBtn("SWAP ←", NiriActions.SWAP_WINDOW_LEFT),
                    DeckBtn("SWAP →", NiriActions.SWAP_WINDOW_RIGHT),
                    DeckBtn("COL → MON →", NiriActions.MOVE_COLUMN_TO_MONITOR_RIGHT),
                ),
            )
        }
    }

    @Composable
    fun FocusedWindowCard() {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(CeVColors.SurfaceCard)
                .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = snapshot.focusedWindow?.appId ?: if (snapshot.niriAvailable) "NO FOCUSED WINDOW" else "${snapshot.compositorLabel} IPC OFFLINE",
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = snapshot.focusedWindow?.title ?: "Connect to desktop to stream live ${snapshot.compositorLabel} state",
                    color = CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (snapshot.overviewOpen) CeVColors.Amber else CeVColors.AmberSubtle)
                    .border(1.dp, CeVColors.Amber, RoundedCornerShape(10.dp))
                    .clickable {
                        tick(true)
                        NativeCore.sendNiriAction(NiriActions.TOGGLE_OVERVIEW, 0, "")
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (snapshot.overviewOpen) "OVERVIEW ON" else "OVERVIEW",
                    color = if (snapshot.overviewOpen) CeVColors.BgApp else CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
            }
        }
    }

    @Composable
    fun NavigationAndLayoutSection() {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel(if (moveMode) "MOVE WINDOW / COLUMN" else "FOCUS NAVIGATION")
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (moveMode) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
                    .border(1.dp, if (moveMode) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(8.dp))
                    .clickable { tick(); moveMode = !moveMode }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = if (moveMode) "MODE: MOVE" else "MODE: FOCUS",
                    color = if (moveMode) CeVColors.Amber else CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
            }
        }

        for (row in navRows) {
            DeckRow(row, ::fire)
        }

        SectionLabel("LAYOUT & WINDOW")
        if (isHypr) {
            DeckRow(
                listOf(
                    DeckBtn("SPLIT", NiriActions.TOGGLE_SPLIT),
                    DeckBtn("MAXIMIZE", NiriActions.MAXIMIZE_COLUMN, accent = true),
                    DeckBtn("FULLSCR", NiriActions.FULLSCREEN_WINDOW),
                    DeckBtn("FLOAT", NiriActions.TOGGLE_WINDOW_FLOATING),
                ),
                ::fire,
            )
            DeckRow(
                listOf(
                    DeckBtn("W -10%", NiriActions.SET_COLUMN_WIDTH, argStr = "-10%"),
                    DeckBtn("W +10%", NiriActions.SET_COLUMN_WIDTH, argStr = "+10%"),
                    DeckBtn("CENTER", NiriActions.CENTER_COLUMN),
                    DeckBtn("GROUP", NiriActions.TOGGLE_COLUMN_TABBED),
                ),
                ::fire,
            )
            DeckRow(
                listOf(
                    DeckBtn("H -10%", NiriActions.SET_WINDOW_HEIGHT, argStr = "-10%"),
                    DeckBtn("H +10%", NiriActions.SET_WINDOW_HEIGHT, argStr = "+10%"),
                    DeckBtn("PIN", NiriActions.PIN_WINDOW),
                    DeckBtn("CLOSE WIN", NiriActions.CLOSE_WINDOW, danger = true),
                ),
                ::fire,
            )
            DeckRow(
                listOf(
                    DeckBtn("SCRATCH", NiriActions.TOGGLE_SPECIAL_WORKSPACE, argStr = "scratch", accent = true),
                    DeckBtn("→ SCRATCH", NiriActions.MOVE_TO_SPECIAL_WORKSPACE, argStr = "scratch"),
                ),
                ::fire,
            )
        } else {
            DeckRow(
                listOf(
                    DeckBtn("PRESET W", NiriActions.SWITCH_PRESET_COLUMN_WIDTH),
                    DeckBtn("MAX COL", NiriActions.MAXIMIZE_COLUMN, accent = true),
                    DeckBtn("FULLSCR", NiriActions.FULLSCREEN_WINDOW),
                    DeckBtn("FLOAT", NiriActions.TOGGLE_WINDOW_FLOATING),
                ),
                ::fire,
            )
            DeckRow(
                listOf(
                    DeckBtn("W -10%", NiriActions.SET_COLUMN_WIDTH, argStr = "-10%"),
                    DeckBtn("W +10%", NiriActions.SET_COLUMN_WIDTH, argStr = "+10%"),
                    DeckBtn("CENTER", NiriActions.CENTER_COLUMN),
                    DeckBtn("TABBED", NiriActions.TOGGLE_COLUMN_TABBED),
                ),
                ::fire,
            )
            DeckRow(
                listOf(
                    DeckBtn("H -10%", NiriActions.SET_WINDOW_HEIGHT, argStr = "-10%"),
                    DeckBtn("H +10%", NiriActions.SET_WINDOW_HEIGHT, argStr = "+10%"),
                    DeckBtn("EXPAND", NiriActions.EXPAND_COLUMN),
                    DeckBtn("CLOSE WIN", NiriActions.CLOSE_WINDOW, danger = true),
                ),
                ::fire,
            )
        }

        SectionLabel("DISPLAY ROTATION & SYSTEM")
        DeckRow(
            listOf(
                DeckBtn("ROT 0°", NiriActions.OUTPUT_TRANSFORM, argStr = "normal"),
                DeckBtn("ROT 90°", NiriActions.OUTPUT_TRANSFORM, argStr = "90"),
                DeckBtn("ROT 180°", NiriActions.OUTPUT_TRANSFORM, argStr = "180"),
                DeckBtn("ROT 270°", NiriActions.OUTPUT_TRANSFORM, argStr = "270"),
                DeckBtn("CYCLE ↻", NiriActions.OUTPUT_TRANSFORM, argStr = "cycle", accent = true),
            ),
            ::fire,
        )
        DeckRow(
            listOf(
                DeckBtn("SHOT UI", NiriActions.SCREENSHOT),
                DeckBtn("SHOT SCR", NiriActions.SCREENSHOT_SCREEN),
                DeckBtn("MON OFF", NiriActions.POWER_OFF_MONITORS),
                DeckBtn("MON ON", NiriActions.POWER_ON_MONITORS),
            ),
            ::fire,
        )
    }

    @Composable
    fun MacrosSection() {
        if (snapshot.macros.isNotEmpty()) {
            SectionLabel("MACROS (~/.config/cev/config.toml)")
            val chunked = snapshot.macros.chunked(3)
            for (row in chunked) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (m in row) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(CeVColors.SurfaceCard)
                                .border(1.dp, CeVColors.Border, RoundedCornerShape(10.dp))
                                .clickable {
                                    tick()
                                    NativeCore.sendMacro(m.name)
                                }
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = m.label,
                                color = CeVColors.TextPrimary,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    repeat(3 - row.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }

    if (isLandscape) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(0.9f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MediaStrip(media = media, haptics = haptics)
                FocusedWindowCard()
                MacrosSection()
            }
            Column(
                modifier = Modifier
                    .weight(1.1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NavigationAndLayoutSection()
            }
        }
    } else {
        Column(
            modifier = modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MediaStrip(media = media, haptics = haptics)
            FocusedWindowCard()
            NavigationAndLayoutSection()
            MacrosSection()
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = CeVColors.TextMuted,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        letterSpacing = 0.8.sp,
    )
}

@Composable
private fun DeckRow(buttons: List<DeckBtn>, onClick: (DeckBtn) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (b in buttons) {
            val bg = when {
                b.danger -> CeVColors.Offline.copy(alpha = 0.14f)
                b.accent -> CeVColors.AmberSubtle
                else -> CeVColors.SurfaceCard
            }
            val border = when {
                b.danger -> CeVColors.Offline.copy(alpha = 0.6f)
                b.accent -> CeVColors.AmberStroke
                else -> CeVColors.Border
            }
            val fg = when {
                b.danger -> CeVColors.Offline
                b.accent -> CeVColors.Amber
                else -> CeVColors.TextPrimary
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(bg)
                    .border(1.dp, border, RoundedCornerShape(10.dp))
                    .clickable { onClick(b) }
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = b.label,
                    color = fg,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
