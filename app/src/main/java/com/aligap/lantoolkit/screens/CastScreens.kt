package com.aligap.lantoolkit.screens

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.data.CastService
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** Opens the system screen-mirroring UI: Samsung Smart View first, then Android cast / wireless-display settings. */
fun openScreenMirroring(ctx: Context): Boolean {
    val pkg = "com.samsung.android.smartmirroring"
    val candidates = listOfNotNull(
        Intent().setComponent(ComponentName(pkg, "$pkg.CastingDialog")),
        Intent().setComponent(ComponentName(pkg, "$pkg.CastingActivity")),
        ctx.packageManager.getLaunchIntentForPackage(pkg),
        Intent(Settings.ACTION_CAST_SETTINGS),
        Intent("android.settings.WIFI_DISPLAY_SETTINGS"),
        Intent(Settings.ACTION_WIRELESS_SETTINGS),
    )
    for (i in candidates) {
        try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true } catch (_: ActivityNotFoundException) {} catch (_: SecurityException) {} catch (_: Exception) {}
    }
    return false
}

fun deviceIcon(d: CastDevice): ImageVector = when { d.isTv -> Icons.Filled.Tv; d.isSpeaker -> Icons.Filled.Speaker; else -> Icons.Filled.Cast }

/** Device picker: discovers DLNA/UPnP MediaRenderers, remembers the last one, and starts casting [items] from [start]. */
@Composable
fun CastPickerDialog(items: List<CastItem>, start: Int = 0, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val last = remember { CastDevice.last(ctx) }
    val found = remember { mutableStateListOf<CastDevice>() }
    val airplay = remember { mutableStateListOf<AirPlayDevice>() }
    var searching by remember { mutableStateOf(true) }
    var round by remember { mutableIntStateOf(0) }
    LaunchedEffect(round) {
        searching = true
        val ap = launch(Dispatchers.IO) {
            val l = runCatching { AirPlayDiscovery.discover(ctx) }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) { l.forEach { d -> if (airplay.none { it.key == d.key }) airplay.add(d) } }
        }
        withContext(Dispatchers.IO) {
            Renderers.discover(ctx) { d -> android.os.Handler(android.os.Looper.getMainLooper()).post { if (found.none { it.location == d.location || (it.ip == d.ip && it.name == d.name) }) found.add(d) } }
        }
        ap.join()
        searching = false
    }
    val notifGate = com.aligap.lantoolkit.ui.rememberNotificationGate()
    fun pick(d: CastDevice) {
        if (NetInfo.snapshot(ctx).ip == null) { toast(ctx, ctx.getString(R.string.cast_need_wifi)); return }
        notifGate { CastService.start(ctx, d, items, start); onDismiss(); nav.tool("playon") }
    }
    fun pickAirPlay(d: AirPlayDevice) {
        if (NetInfo.snapshot(ctx).ip == null) { toast(ctx, ctx.getString(R.string.cast_need_wifi)); return }
        val item = items.getOrNull(start) ?: items.firstOrNull() ?: return
        AirPlaySession.select(ctx, d)
        Thread { AirPlaySession.castItem(ctx, item) }.start()
        onDismiss(); nav.tool("airplay")
    }
    val list = buildList {
        val lastLive = last?.let { l -> found.firstOrNull { it.location == l.location || (it.ip == l.ip && it.name == l.name) } }
        if (last != null) add((lastLive ?: last) to true)
        found.filter { f -> last == null || !(f.location == last.location || (f.ip == last.ip && f.name == last.name)) }.forEach { add(it to false) }
    }
    AlertDialog(onDismiss, containerColor = Color(0xFF0B0C0F), shape = RoundedCornerShape(22.dp), title = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.cast_pick), Modifier.weight(1f))
            if (searching) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Mtf.Accent)
            else IconButton({ round++ }) { Icon(Icons.Filled.Refresh, stringResource(R.string.cast_search_again), tint = Mtf.Accent) }
        }
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(if (items.size == 1) items[0].name else stringResource(R.string.cast_n_items, items.size), style = MaterialTheme.typography.bodySmall, color = Mtf.Highlight, maxLines = 1, overflow = TextOverflow.Ellipsis)
            VGap(8.dp)
            list.forEach { (d, isLast) ->
                val online = !isLast || found.any { it.location == d.location || (it.ip == d.ip && it.name == d.name) }
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(14.dp)).background(CardBrush).metallicBorder(RoundedCornerShape(14.dp), 1.dp)
                    .clickable { pick(d) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(deviceIcon(d), size = 40.dp); Gap(12.dp)
                    Column(Modifier.weight(1f)) {
                        Text(d.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(d.sub + (if (d.sub != d.ip) " · ${d.ip}" else ""), style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (isLast) TagPill(stringResource(if (online || searching) R.string.cast_last_used else R.string.cast_offline))
                }
            }
            airplay.forEach { d ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(14.dp)).background(CardBrush).metallicBorder(RoundedCornerShape(14.dp), 1.dp)
                    .clickable { pickAirPlay(d) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(Icons.Filled.Airplay, size = 40.dp); Gap(12.dp)
                    Column(Modifier.weight(1f)) {
                        Text(d.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(airPlayCaps(d) + " · ${d.ip}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TagPill(stringResource(R.string.ap_badge))
                }
            }
            if (list.isEmpty() && airplay.isEmpty() && !searching) Text(stringResource(R.string.cast_none), color = Color(0xFF8A8F98), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 10.dp))
            if (list.isEmpty() && airplay.isEmpty() && searching) Text(stringResource(R.string.cast_searching), color = Color(0xFF8A8F98), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 10.dp))
            VGap(10.dp)
            HorizontalDivider(color = Color(0xFF1C1E22))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable {
                if (!openScreenMirroring(ctx)) toast(ctx, ctx.getString(R.string.cast_mirror_none)) else onDismiss()
            }.padding(vertical = 12.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ScreenShare, null, tint = Mtf.Accent); Gap(12.dp)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.cast_mirror), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.cast_mirror_sub), style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8))
                }
            }
        }
    }, confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } })
}

/** Playback control screen for the current cast session. */
@Composable
fun PlayOnScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val active by CastSession.active.collectAsState()
    val device by CastSession.device.collectAsState()
    val queue by CastSession.queue.collectAsState()
    val index by CastSession.index.collectAsState()
    val transport by CastSession.transport.collectAsState()
    val pos by CastSession.position.collectAsState()
    val dur by CastSession.duration.collectAsState()
    val vol by CastSession.volume.collectAsState()
    val muted by CastSession.muted.collectAsState()
    val err by CastSession.error.collectAsState()
    val busy by CastSession.busy.collectAsState()
    val slide by CastSession.slideshowSec.collectAsState()
    var seeking by remember { mutableStateOf<Float?>(null) }
    var volDrag by remember { mutableStateOf<Float?>(null) }
    var picker by remember { mutableStateOf(false) }
    ToolScaffold(stringResource(R.string.t_playon), { nav.back() }) {
        if (!active || device == null) {
            MetalCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(Icons.Filled.Cast, size = 48.dp); Gap(12.dp)
                    Text(stringResource(R.string.cast_idle), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                }
                VGap(10.dp)
                MetalButton(stringResource(R.string.cast_open_fm), { nav.tool("filemanager") }, Modifier.fillMaxWidth(), Icons.Filled.Folder)
                VGap(6.dp)
                MetalOutlinedButton(stringResource(R.string.cast_mirror), { if (!openScreenMirroring(ctx)) toast(ctx, ctx.getString(R.string.cast_mirror_none)) }, Modifier.fillMaxWidth(), Icons.Filled.ScreenShare)
            }
            Note(stringResource(R.string.cast_how))
            return@ToolScaffold
        }
        val d = device!!
        val item = queue.getOrNull(index)
        MetalCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(deviceIcon(d), size = 46.dp); Gap(12.dp)
                Column(Modifier.weight(1f)) {
                    Text(d.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${d.ip} · " + stateLabel(transport), style = MaterialTheme.typography.bodySmall, color = if (transport == "PLAYING") Mtf.Ok else Mtf.Highlight)
                }
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Mtf.Accent)
            }
        }
        VGap(10.dp)
        MetalCard(Modifier.fillMaxWidth()) {
            val kindIcon = when (item?.kind) { MediaKind.AUDIO -> Icons.Filled.MusicNote; MediaKind.IMAGE -> Icons.Filled.Image; else -> Icons.Filled.Movie }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(kindIcon, null, tint = Mtf.Accent, modifier = Modifier.size(30.dp)); Gap(10.dp)
                Column(Modifier.weight(1f)) {
                    Text(item?.name ?: "—", style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(item?.mime, item?.size?.takeIf { it > 0 }?.let { fmtBytes(it) }, if (queue.size > 1) "${index + 1}/${queue.size}" else null).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8))
                }
            }
            if (item?.kind != MediaKind.IMAGE) {
                VGap(10.dp)
                val max = dur.coerceAtLeast(1).toFloat()
                Slider(seeking ?: pos.toFloat().coerceAtMost(max), { seeking = it }, valueRange = 0f..max, enabled = dur > 0,
                    onValueChangeFinished = { seeking?.let { CastSession.seek(it.toLong()) }; seeking = null },
                    colors = SliderDefaults.colors(thumbColor = Mtf.Accent, activeTrackColor = Mtf.Accent, inactiveTrackColor = Color(0xFF2A2E35)))
                Row { Text(CastMedia.hms((seeking?.toLong() ?: pos)), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)); Text(if (dur > 0) CastMedia.hms(dur) else "--:--", style = MaterialTheme.typography.bodySmall) }
            }
            VGap(8.dp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                CtlButton(Icons.Filled.SkipPrevious, stringResource(R.string.cast_prev), queue.size > 1 || item?.kind != MediaKind.IMAGE) { CastSession.prev() }
                if (item?.kind != MediaKind.IMAGE) CtlButton(Icons.Filled.Replay10, "-10s") { CastSession.seek(pos - 10) }
                Box(Modifier.size(66.dp).clip(RoundedCornerShape(33.dp)).background(BlueGlossBrush).metallicBorder(RoundedCornerShape(33.dp)).clickable { CastSession.playPause() }, contentAlignment = Alignment.Center) {
                    Icon(if (transport == "PLAYING") Icons.Filled.Pause else Icons.Filled.PlayArrow, stringResource(if (transport == "PLAYING") R.string.cast_pause else R.string.cast_play), Modifier.size(36.dp), tint = Color.White)
                }
                if (item?.kind != MediaKind.IMAGE) CtlButton(Icons.Filled.Forward30, "+30s") { CastSession.seek(pos + 30) }
                CtlButton(Icons.Filled.SkipNext, stringResource(R.string.cast_next), index < queue.lastIndex) { CastSession.next() }
            }
            VGap(8.dp)
            if (d.rcUrl != null) Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton({ CastSession.toggleMute() }) { Icon(if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp, stringResource(R.string.cast_mute), tint = if (muted) Mtf.Danger else Mtf.Accent) }
                Slider(volDrag ?: (vol ?: 0).toFloat(), { volDrag = it }, Modifier.weight(1f), valueRange = 0f..100f,
                    onValueChangeFinished = { volDrag?.let { CastSession.setVolume(it.toInt()) }; volDrag = null },
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Mtf.Accent, inactiveTrackColor = Color(0xFF2A2E35)))
                Text("${(volDrag ?: vol?.toFloat() ?: 0f).toInt()}", Modifier.width(34.dp), textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall)
            }
            VGap(4.dp)
            MetalButton(stringResource(R.string.stop), { CastSession.stop() }, Modifier.fillMaxWidth(), Icons.Filled.Stop, danger = true)
        }
        ErrorText(err)
        if (queue.any { it.kind == MediaKind.IMAGE } && queue.size > 1) {
            VGap(6.dp)
            Dropdown(stringResource(R.string.cast_slideshow), listOf(0, 3, 5, 8, 10, 15, 30), slide, { CastSession.slideshowSec.value = it },
                { if (it == 0) ctx.getString(R.string.cast_slideshow_off) else "${it}s" })
        }
        if (queue.size > 1) {
            SectionTitle(stringResource(R.string.cast_queue))
            queue.forEachIndexed { i, q ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (i == index) Mtf.ChipFill else Color.Transparent).clickable { CastSession.playAt(i) }.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (i == index) Icons.AutoMirrored.Filled.QueueMusic else when (q.kind) { MediaKind.AUDIO -> Icons.Filled.MusicNote; MediaKind.IMAGE -> Icons.Filled.Image; else -> Icons.Filled.Movie },
                        null, tint = if (i == index) Mtf.Accent else Color(0xFF9AA0A8)); Gap(10.dp)
                    Text(q.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (i == index) FontWeight.Bold else FontWeight.Normal, fontSize = 14.sp)
                }
            }
        }
        VGap(8.dp)
        MetalOutlinedButton(stringResource(R.string.cast_switch_device), { picker = true }, Modifier.fillMaxWidth(), Icons.Filled.Cast)
        Note(stringResource(R.string.cast_bg_note))
    }
    if (picker) CastPickerDialog(queue, index) { picker = false }
}

@Composable
private fun stateLabel(s: String) = when (s) {
    "PLAYING" -> stringResource(R.string.cast_st_playing); "PAUSED_PLAYBACK" -> stringResource(R.string.cast_st_paused)
    "STOPPED" -> stringResource(R.string.cast_st_stopped); "TRANSITIONING" -> stringResource(R.string.cast_st_loading); "NO_MEDIA_PRESENT" -> stringResource(R.string.cast_st_nomedia)
    else -> s.ifBlank { "…" }
}

@Composable
private fun CtlButton(icon: ImageVector, desc: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled, modifier = Modifier.size(50.dp)) { Icon(icon, desc, Modifier.size(30.dp), tint = if (enabled) Color.White else Color(0xFF4A4E55)) }
}
