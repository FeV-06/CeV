package com.fev.cev.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.Inet4Address

val cevJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Immutable
@Serializable
data class SavedHost(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 49152,
    val pskHex: String,
    val tcpOnly: Boolean = false,
    val fallbackHosts: List<String> = emptyList(),
)

@Immutable
@Serializable
data class DiscoveredHost(
    val ip: String,
    val name: String,
    val port: Int,
    val niri: Boolean = false,
    val pairing: Boolean = false,
)

@Immutable
@Serializable
data class WorkspaceInfo(
    val id: Long,
    val idx: Int,
    val name: String? = null,
    val output: String? = null,
    @SerialName("is_active") val isActive: Boolean = false,
    @SerialName("is_focused") val isFocused: Boolean = false,
    @SerialName("is_urgent") val isUrgent: Boolean = false,
)

@Immutable
@Serializable
data class FocusedWindowInfo(
    val id: Long,
    val title: String? = null,
    @SerialName("app_id") val appId: String? = null,
    @SerialName("is_floating") val isFloating: Boolean = false,
)

@Immutable
@Serializable
data class MacroSummary(
    val name: String,
    val label: String,
)

@Immutable
@Serializable
data class NiriSnapshot(
    @SerialName("niri_available") val niriAvailable: Boolean = false,
    val compositor: String = "niri",
    @SerialName("overview_open") val overviewOpen: Boolean = false,
    val workspaces: List<WorkspaceInfo> = emptyList(),
    @SerialName("focused_window") val focusedWindow: FocusedWindowInfo? = null,
    val macros: List<MacroSummary> = emptyList(),
    val capabilities: List<String> = emptyList(),
) {
    val isHyprland: Boolean
        get() = compositor.equals("hyprland", ignoreCase = true)

    val compositorLabel: String
        get() = when {
            isHyprland -> "HYPR"
            niriAvailable -> "NIRI"
            else -> "WM"
        }
}

@Immutable
@Serializable
data class MediaSnapshot(
    @SerialName("volume_pct") val volumePct: Int = 100,
    val muted: Boolean = false,
    @SerialName("mic_muted") val micMuted: Boolean = false,
    val status: String = "Stopped",
    val title: String = "",
    val artist: String = "",
    val player: String = "",
)

@Immutable
@Serializable
data class TextSyncEvent(
    val kind: String = "",
    val reason: String = "",
    val ok: Boolean = true,
    val text: String = "",
    val error: String? = null,
    @SerialName("window_id") val windowId: Long = 0L,
    @SerialName("app_id") val appId: String = "",
)

@Immutable
data class LiveTextState(
    val text: String = "",
    val cursor: Int = 0,
    val desynced: Boolean = false,
    val statusNote: String? = null,
) {
    fun insertAtCursor(s: String): LiveTextState {
        val base = if (desynced) "" else text
        val pos = if (desynced) 0 else cursor.coerceIn(0, base.length)
        val nextRaw = base.substring(0, pos) + s + base.substring(pos)
        var nextCursor = pos + s.length
        val trimmed = if (nextRaw.length > 400) {
            val drop = nextRaw.length - 400
            val safeDrop = if (drop < nextRaw.length && Character.isLowSurrogate(nextRaw[drop])) drop + 1 else drop
            nextCursor = (nextCursor - safeDrop).coerceAtLeast(0)
            nextRaw.substring(safeDrop)
        } else {
            nextRaw
        }
        return LiveTextState(
            text = trimmed,
            cursor = nextCursor.coerceIn(0, trimmed.length),
            desynced = false,
            statusNote = null,
        )
    }

    fun backspaceAtCursor(): LiveTextState {
        if (desynced) {
            return LiveTextState()
        }
        val pos = cursor.coerceIn(0, text.length)
        if (pos == 0) return copy(statusNote = null)
        val cp = text.codePointBefore(pos)
        val count = Character.charCount(cp)
        val nextText = text.removeRange(pos - count, pos)
        return LiveTextState(
            text = nextText,
            cursor = (pos - count).coerceIn(0, nextText.length),
            desynced = false,
            statusNote = null,
        )
    }

    fun moveCursorLeft(): LiveTextState {
        if (desynced || cursor <= 0) return this
        val pos = cursor.coerceIn(0, text.length)
        val cp = text.codePointBefore(pos)
        return copy(cursor = (pos - Character.charCount(cp)).coerceAtLeast(0), statusNote = null)
    }

    fun moveCursorRight(): LiveTextState {
        if (desynced || cursor >= text.length) return this
        val pos = cursor.coerceIn(0, text.length)
        val cp = text.codePointAt(pos)
        return copy(cursor = (pos + Character.charCount(cp)).coerceAtMost(text.length), statusNote = null)
    }

    fun markDesynced(note: String? = null): LiveTextState =
        if (text.isEmpty()) copy(desynced = false, statusNote = note)
        else copy(desynced = true, statusNote = note)
}

@Immutable
@Serializable
data class CeVSettings(
    val pointerSensitivity: Float = 1.35f,
    val scrollSensitivity: Float = 1.0f,
    val gyroSensitivity: Float = 1.4f,
    val naturalScroll: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val pointerAccel: Boolean = true,
    val amoledMode: Boolean = false,
    val keepScreenOn: Boolean = true,
    val keepAliveService: Boolean = true,
    val orientationMode: Int = 0, // 0 = Auto, 1 = Portrait, 2 = Landscape
    val idleDisconnectSecs: Int = 30, // 0 = Never, 30 = 30s idle disconnect
    val adaptiveRefreshRate: Boolean = true,
    val displayMode: Int = 0, // 0 = Split (frame + instrument), 1 = Frame + slide-over pad
    val streamPreset: String = "auto", // auto | ultra | lan | tailscale | balanced | low
    val streamTransport: String = "auto", // auto | tcp | udp
    val streamCodec: String = "auto", // auto | h264 | hevc
)

enum class ModLatch {
    OFF,
    LATCHED,
    LOCKED,
}

@Immutable
data class StickyMods(
    val ctrl: ModLatch = ModLatch.OFF,
    val shift: ModLatch = ModLatch.OFF,
    val alt: ModLatch = ModLatch.OFF,
    val meta: ModLatch = ModLatch.OFF,
) {
    fun toBitmask(): Int {
        var m = 0
        if (ctrl != ModLatch.OFF) m = m or (1 shl 0)
        if (shift != ModLatch.OFF) m = m or (1 shl 1)
        if (alt != ModLatch.OFF) m = m or (1 shl 2)
        if (meta != ModLatch.OFF) m = m or (1 shl 3)
        return m
    }

    fun anyActive(): Boolean =
        ctrl != ModLatch.OFF || shift != ModLatch.OFF || alt != ModLatch.OFF || meta != ModLatch.OFF

    fun consumeLatched(): StickyMods = copy(
        ctrl = if (ctrl == ModLatch.LATCHED) ModLatch.OFF else ctrl,
        shift = if (shift == ModLatch.LATCHED) ModLatch.OFF else shift,
        alt = if (alt == ModLatch.LATCHED) ModLatch.OFF else alt,
        meta = if (meta == ModLatch.LATCHED) ModLatch.OFF else meta,
    )
}

class CeVPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("cev_prefs", Context.MODE_PRIVATE)

    fun loadHosts(): List<SavedHost> {
        val raw = prefs.getString("hosts", null) ?: return emptyList()
        return runCatching { cevJson.decodeFromString<List<SavedHost>>(raw) }.getOrDefault(emptyList())
    }

    fun saveHosts(hosts: List<SavedHost>) {
        prefs.edit().putString("hosts", cevJson.encodeToString(hosts)).apply()
    }

    fun loadLastHostId(): String? = prefs.getString("last_host_id", null)

    fun saveLastHostId(id: String?) {
        prefs.edit().putString("last_host_id", id).apply()
    }

    fun loadLastHost(): SavedHost? {
        val raw = prefs.getString("last_host", null)
        if (raw != null) {
            runCatching { cevJson.decodeFromString<SavedHost>(raw) }.getOrNull()?.let { return it }
        }
        val lastId = loadLastHostId()
        val hosts = loadHosts()
        return hosts.find { it.id == lastId } ?: hosts.firstOrNull()
    }

    fun saveLastHost(host: SavedHost?) {
        prefs.edit().putString("last_host", host?.let { cevJson.encodeToString(it) }).apply()
    }

    fun wasNotifPrompted(): Boolean = prefs.getBoolean("notif_prompted", false)

    fun markNotifPrompted() {
        prefs.edit().putBoolean("notif_prompted", true).apply()
    }

    fun loadSettings(): CeVSettings {
        val raw = prefs.getString("settings", null) ?: return CeVSettings()
        return runCatching { cevJson.decodeFromString<CeVSettings>(raw) }.getOrDefault(CeVSettings())
    }

    fun saveSettings(settings: CeVSettings) {
        prefs.edit().putString("settings", cevJson.encodeToString(settings)).apply()
    }

    fun isOnboardingCompleted(): Boolean {
        if (prefs.contains("onboarding_completed")) {
            return prefs.getBoolean("onboarding_completed", false)
        }
        if (loadHosts().isNotEmpty()) {
            setOnboardingCompleted(true)
            return true
        }
        return false
    }

    fun setOnboardingCompleted(completed: Boolean) {
        prefs.edit().putBoolean("onboarding_completed", completed).apply()
    }
}

private fun ipv4ToInt(ip: String): Int? {
    val parts = ip.split('.')
    if (parts.size != 4) return null
    var acc = 0
    for (p in parts) {
        val v = p.toIntOrNull() ?: return null
        if (v !in 0..255) return null
        acc = (acc shl 8) or v
    }
    return acc
}

fun isTailscaleIp(host: String?): Boolean {
    val ip = ipv4ToInt(host?.trim().orEmpty()) ?: return false
    val a = (ip ushr 24) and 0xFF
    val b = (ip ushr 16) and 0xFF
    return a == 100 && b in 64..127
}

fun isLanPrivateIp(host: String?): Boolean {
    val ip = ipv4ToInt(host?.trim().orEmpty()) ?: return false
    val a = (ip ushr 24) and 0xFF
    val b = (ip ushr 16) and 0xFF
    return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
}

/**
 * Return non-VPN IPv4 subnets across all active networks (Wi-Fi/Ethernet),
 * skipping VPN interfaces like Tailscale so activeNetwork==VPN never hides the LAN subnet.
 */
@Suppress("DEPRECATION")
private fun getLocalSubnets(context: Context): List<Pair<Int, Int>> {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return emptyList()
    val out = mutableListOf<Pair<Int, Int>>()
    for (net in cm.allNetworks) {
        val caps = cm.getNetworkCapabilities(net) ?: continue
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        ) continue
        val lp: LinkProperties = cm.getLinkProperties(net) ?: continue
        for (la in lp.linkAddresses) {
            val addr = la.address
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                val prefix = la.prefixLength.coerceIn(0, 32)
                val ipBytes = addr.address
                val ipInt = ((ipBytes[0].toInt() and 0xFF) shl 24) or
                    ((ipBytes[1].toInt() and 0xFF) shl 16) or
                    ((ipBytes[2].toInt() and 0xFF) shl 8) or
                    (ipBytes[3].toInt() and 0xFF)
                val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
                out.add((ipInt and mask) to mask)
            }
        }
    }
    return out
}

/**
 * Sort connection candidates deterministically so LAN is always tried before Tailscale:
 * 0 = same-subnet non-VPN private LAN IPv4
 * 1 = other RFC1918 private LAN IPv4
 * 2 = other non-Tailscale non-loopback address (hostname / public IP)
 * 3 = Tailscale CGNAT (100.64.0.0/10)
 * 4 = loopback (127.0.0.1)
 */
fun orderHostCandidates(candidates: List<String>, localSubnets: List<Pair<Int, Int>>): List<String> {
    val deduped = linkedSetOf<String>()
    for (c in candidates) {
        val trimmed = c.trim()
        if (trimmed.isNotEmpty()) deduped.add(trimmed)
    }
    fun tier(cand: String): Int {
        if (cand == "127.0.0.1" || cand.equals("localhost", ignoreCase = true)) return 4
        if (isTailscaleIp(cand)) return 3
        val ipInt = ipv4ToInt(cand)
        if (ipInt != null && isLanPrivateIp(cand)) {
            if (localSubnets.any { (net, mask) -> (ipInt and mask) == net }) return 0
            return 1
        }
        return 2
    }
    return deduped.withIndex()
        .sortedWith(compareBy({ tier(it.value) }, { it.index }))
        .map { it.value }
}

fun orderHostCandidates(candidates: List<String>, context: Context?): List<String> {
    val subnets = if (context != null) getLocalSubnets(context) else emptyList()
    return orderHostCandidates(candidates, subnets)
}

fun parseCevUri(raw: String, context: Context? = null): SavedHost? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("cev://")) return null
    val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
    val rawHost = uri.host?.takeIf { it.isNotBlank() } ?: return null
    val port = if (uri.port > 0) uri.port else 49152
    val key = uri.getQueryParameter("k")?.trim() ?: return null
    if (key.length != 64 || !key.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    val name = uri.getQueryParameter("n")?.takeIf { it.isNotBlank() } ?: rawHost

    val candidates = linkedSetOf(rawHost)
    uri.getQueryParameter("ips")
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.forEach { candidates.add(it) }

    val ordered = orderHostCandidates(candidates.toList(), context)
    val primary = ordered.first()
    val fallbacks = ordered.drop(1)
    return SavedHost(
        id = "$primary:$port",
        name = name,
        host = primary,
        port = port,
        pskHex = key.lowercase(),
        tcpOnly = primary == "127.0.0.1",
        fallbackHosts = fallbacks,
    )
}

fun getSubnetBroadcasts(context: Context): String {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return ""
    val net = cm.activeNetwork ?: return ""
    val lp: LinkProperties = cm.getLinkProperties(net) ?: return ""
    val out = mutableListOf<String>()
    for (la in lp.linkAddresses) {
        val addr = la.address
        if (addr is Inet4Address && !addr.isLoopbackAddress) {
            val prefix = la.prefixLength.coerceIn(0, 32)
            val ipBytes = addr.address
            val ipInt = ((ipBytes[0].toInt() and 0xFF) shl 24) or
                ((ipBytes[1].toInt() and 0xFF) shl 16) or
                ((ipBytes[2].toInt() and 0xFF) shl 8) or
                (ipBytes[3].toInt() and 0xFF)
            val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
            val bcast = ipInt or mask.inv()
            val bStr = "${(bcast ushr 24) and 0xFF}.${(bcast ushr 16) and 0xFF}.${(bcast ushr 8) and 0xFF}.${bcast and 0xFF}"
            out.add(bStr)
        }
    }
    return out.joinToString(",")
}
