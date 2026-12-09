package com.aligap.lantoolkit.screens

import android.Manifest
import android.content.Context
import android.net.TrafficStats
import android.os.Build
import android.telephony.TelephonyManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.data.Watcher
import com.aligap.lantoolkit.data.WatchTarget
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.roundToInt

// ---------------------------------------------------------------- shared bits

fun latencyColor(ms: Double?): Color = when (latencyLevel(ms)) { 0 -> Mtf.Ok; 1 -> Mtf.Warn; else -> Mtf.Danger }
fun fmtMs(ms: Double?): String = when { ms == null -> "Timeout"; ms < 10 -> "%.1f ms".format(ms); else -> "${ms.roundToInt()} ms" }

/** Runs [onActive] only while the screen is resumed (visible); calls [onInactive] when paused/disposed. */
@Composable
fun WhileVisible(onActive: () -> Unit, onInactive: () -> Unit) {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val active by rememberUpdatedState(onActive); val inactive by rememberUpdatedState(onInactive)
    DisposableEffect(owner) {
        var on = false
        fun start() { if (!on) { on = true; active() } }
        fun stop() { if (on) { on = false; inactive() } }
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) { androidx.lifecycle.Lifecycle.Event.ON_RESUME -> start(); androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> stop(); else -> {} }
        }
        owner.lifecycle.addObserver(obs)
        if (owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) start()
        onDispose { owner.lifecycle.removeObserver(obs); stop() }
    }
}

@Composable
fun LatencyLive() {
    val ctx = LocalContext.current
    WhileVisible({ LatencyMonitor.acquire(ctx.applicationContext) }, { LatencyMonitor.release() })
}

@Composable
fun SquareBadge(text: String, dot: Color?, size: androidx.compose.ui.unit.Dp = 44.dp) {
    Box(Modifier.size(size)) {
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).background(BlueGlossBrush).metallicBorder(RoundedCornerShape(12.dp), 1.dp), contentAlignment = Alignment.Center) {
            Text(text, color = Color.White, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.34f).sp)
        }
        if (dot != null) Box(Modifier.align(Alignment.TopEnd).offset(3.dp, (-3).dp).size(12.dp).clip(CircleShape).background(Color.Black).padding(2.dp).clip(CircleShape).background(dot))
    }
}

@Composable
fun TagPill(text: String) {
    Text(text, color = Mtf.Accent, fontSize = 10.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Mtf.ChipFill).padding(horizontal = 6.dp, vertical = 1.dp))
}

@Composable
private fun ProtoChips(type: ProbeType, onType: (ProbeType) -> Unit, options: List<ProbeType>) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { Chip(if (it == ProbeType.ICMP) "ICMP" else it.name, type == it, { onType(it) }) }
    }
}

// ---------------------------------------------------------------- Latency screen

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LatencyScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    LatencyMonitor.init(ctx.applicationContext)
    LatencyLive()
    val targets by LatencyMonitor.targets.collectAsState()
    val latest by LatencyMonitor.latest.collectAsState()
    val interval by LatencyMonitor.intervalSec.collectAsState()
    val paused by LatencyMonitor.paused.collectAsState()
    val order = remember { mutableStateListOf<LatTarget>() }
    var dragId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(targets) { if (dragId == null) { order.clear(); order.addAll(targets) } }
    var menu by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<LatTarget?>(null) }
    var adding by remember { mutableStateOf(false) }
    var rowMenu by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val heights = remember { mutableStateMapOf<String, Int>() }
    val scope = rememberCoroutineScope()

    ToolScaffold(stringResource(R.string.t_latency), { nav.back() }, scroll = false, actions = {
        Box {
            Column(Modifier.clip(RoundedCornerShape(10.dp)).combinedClickable(onClick = { menu = true }, onLongClick = { scope.launch { LatencyMonitor.refreshOnce() } })
                .padding(horizontal = 10.dp, vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(if (paused) Icons.Filled.PauseCircle else Icons.Filled.Autorenew, stringResource(R.string.lat_interval), tint = if (paused) Mtf.Warn else Color.White)
                Text(if (paused) stringResource(R.string.lat_paused) else "${interval}s", fontSize = 10.sp, color = Mtf.Highlight)
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(if (paused) R.string.lat_resume else R.string.lat_pause)) },
                    leadingIcon = { Icon(if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, null) }, onClick = { LatencyMonitor.paused.value = !paused; menu = false })
                DropdownMenuItem(text = { Text(stringResource(R.string.lat_refresh_now)) }, leadingIcon = { Icon(Icons.Filled.Refresh, null) },
                    onClick = { menu = false; scope.launch { LatencyMonitor.refreshOnce() } })
                HorizontalDivider()
                listOf(1, 2, 3, 5, 10, 30, 60).forEach { s ->
                    DropdownMenuItem(text = { Text(stringResource(R.string.lat_every, s)) }, trailingIcon = { if (s == interval) Icon(Icons.Filled.Check, null, tint = Mtf.Accent) },
                        onClick = { LatencyMonitor.setInterval(ctx, s); LatencyMonitor.paused.value = false; menu = false })
                }
                HorizontalDivider()
                DropdownMenuItem(text = { Text(stringResource(R.string.lat_reset)) }, leadingIcon = { Icon(Icons.Filled.RestartAlt, null) },
                    onClick = { menu = false; LatencyMonitor.setTargets(ctx, LatTargets.DEFAULTS) })
            }
        }
    }) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.lat_hint), style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A8F98))
                VGap(8.dp)
                order.forEach { t ->
                    key(t.id) {
                        val s = latest[t.id]
                        val dragging = dragId == t.id
                        Box(Modifier.zIndex(if (dragging) 1f else 0f).graphicsLayer { translationY = if (dragging) dragOffset else 0f; scaleX = if (dragging) 1.02f else 1f; scaleY = scaleX }
                            .onSizeChanged { heights[t.id] = it.height }.padding(vertical = 4.dp)) {
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CardBrush).metallicBorder(RoundedCornerShape(16.dp), if (dragging) 1.6.dp else 1.dp)
                                .combinedClickable(onClick = { nav.tool("ping", t.host.substringBefore('/')) }, onLongClick = { rowMenu = t.id })
                                .padding(start = 2.dp, end = 14.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.DragIndicator, stringResource(R.string.lat_reorder), tint = Color(0xFF7D838C),
                                    modifier = Modifier.padding(horizontal = 6.dp).size(24.dp).pointerInput(t.id) {
                                        detectDragGestures(onDragStart = { dragId = t.id; dragOffset = 0f },
                                            onDragEnd = { dragId = null; dragOffset = 0f; LatencyMonitor.setTargets(ctx, order.toList()) },
                                            onDragCancel = { dragId = null; dragOffset = 0f; LatencyMonitor.setTargets(ctx, order.toList()) }) { ch, d ->
                                            ch.consume(); dragOffset += d.y
                                            val i = order.indexOfFirst { it.id == t.id }
                                            val h = (heights[t.id] ?: 200).toFloat()
                                            if (dragOffset > h / 2 && i < order.lastIndex) { order.add(i + 1, order.removeAt(i)); dragOffset -= h }
                                            else if (dragOffset < -h / 2 && i > 0) { order.add(i - 1, order.removeAt(i)); dragOffset += h }
                                        }
                                    })
                                SquareBadge(t.abbr, if (s == null) Color(0xFF5E646C) else latencyColor(s.ms))
                                Gap(12.dp)
                                Column(Modifier.weight(1f)) {
                                    Text(t.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TagPill(t.tag); Gap(6.dp)
                                        Text(t.host, style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Gap(8.dp)
                                Text(if (s == null) "…" else fmtMs(s.ms), color = if (s == null) Color(0xFF8A8F98) else latencyColor(s.ms),
                                    fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End)
                            }
                            DropdownMenu(rowMenu == t.id, { rowMenu = null }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.edit)) }, leadingIcon = { Icon(Icons.Filled.Edit, null) }, onClick = { rowMenu = null; editing = t })
                                DropdownMenuItem(text = { Text(stringResource(R.string.lat_open_ping)) }, leadingIcon = { Icon(Icons.Filled.NetworkPing, null) }, onClick = { rowMenu = null; nav.tool("ping", t.host) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.lat_watch)) }, leadingIcon = { Icon(Icons.Filled.Visibility, null) }, onClick = {
                                    rowMenu = null; scope.launch { Watcher.upsert(ctx, WatchTarget(UUID.randomUUID().toString(), t.name, t.host, t.type, t.port)); toast(ctx, ctx.getString(R.string.watch_added)) } })
                                DropdownMenuItem(text = { Text(stringResource(R.string.delete), color = Mtf.Danger) }, leadingIcon = { Icon(Icons.Filled.Delete, null, tint = Mtf.Danger) },
                                    onClick = { rowMenu = null; LatencyMonitor.setTargets(ctx, targets.filterNot { it.id == t.id }) })
                            }
                        }
                    }
                }
                Spacer(Modifier.height(90.dp))
            }
            FloatingActionButton({ adding = true }, Modifier.align(Alignment.BottomEnd).padding(bottom = 18.dp), containerColor = Mtf.Accent, contentColor = Color.Black) {
                Icon(Icons.Filled.Add, stringResource(R.string.lat_add))
            }
        }
    }
    if (adding || editing != null) {
        TargetDialog(editing, onDismiss = { adding = false; editing = null }) { nt ->
            LatencyMonitor.setTargets(ctx, if (editing != null) targets.map { if (it.id == nt.id) nt else it } else targets + nt)
            adding = false; editing = null
            scope.launch { LatencyMonitor.refreshOnce() }
        }
    }
}

@Composable
private fun TargetDialog(initial: LatTarget?, onDismiss: () -> Unit, onSave: (LatTarget) -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var host by remember { mutableStateOf(initial?.host ?: "") }
    var type by remember { mutableStateOf(initial?.type ?: ProbeType.HTTPS) }
    var port by remember { mutableStateOf(initial?.port?.takeIf { it > 0 }?.toString() ?: "") }
    var badge by remember { mutableStateOf(initial?.badge ?: "") }
    AlertDialog(onDismiss, containerColor = Color(0xFF0B0C0F), title = { Text(stringResource(if (initial == null) R.string.lat_add else R.string.edit)) }, text = {
        Column {
            Field(name, { name = it }, stringResource(R.string.name))
            Field(host, { host = it.trim() }, stringResource(R.string.host), placeholder = "example.com / 1.2.3.4")
            ProtoChips(type, { type = it }, listOf(ProbeType.ICMP, ProbeType.HTTPS, ProbeType.TCP))
            if (type != ProbeType.ICMP) Field(port, { port = it.filter(Char::isDigit).take(5) }, stringResource(R.string.port), number = true, placeholder = if (type == ProbeType.TCP) "80" else "443")
            Field(badge, { badge = it.take(2).uppercase() }, stringResource(R.string.lat_badge), placeholder = name.filter { it.isLetterOrDigit() }.take(2).uppercase())
        }
    }, confirmButton = {
        TextButton({ onSave(LatTarget(initial?.id ?: UUID.randomUUID().toString(), name.ifBlank { host }, host, type, port.toIntOrNull() ?: 0, badge)) }, enabled = host.isNotBlank()) { Text(stringResource(R.string.save)) }
    }, dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } })
}

// ---------------------------------------------------------------- Home dashboard

object Dashboard {
    data class Point(val wifi: Int?, val sim: Int?)
    val signal = MutableStateFlow<List<Point>>(emptyList())
    val traffic = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    val gatewayMs = MutableStateFlow<Double?>(null)
    val internetMs = MutableStateFlow<Double?>(null)
    val gatewayOk = MutableStateFlow(false)
    private var lastRx = -1L; private var lastTx = -1L; private var lastT = 0L

    fun simPercent(ctx: Context): Int? = runCatching {
        if (Build.VERSION.SDK_INT < 28) return null
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return null
        val ss = tm.signalStrength ?: return null
        val dbm = if (Build.VERSION.SDK_INT < 29) null else ss.cellSignalStrengths.firstOrNull()?.dbm?.takeIf { it in -150..-20 }
        if (dbm != null) ((dbm + 120) * 2).coerceIn(0, 100) else ss.level * 25
    }.getOrNull()

    fun wifiPercent(rssi: Int?): Int? = rssi?.takeIf { it < 0 && it > -127 }?.let { ((it + 100) * 2).coerceIn(0, 100) }

    fun sampleTraffic() {
        val rx = TrafficStats.getTotalRxBytes(); val tx = TrafficStats.getTotalTxBytes(); val now = System.currentTimeMillis()
        if (rx < 0 || tx < 0) return
        if (lastRx >= 0 && now > lastT) {
            val dt = (now - lastT) / 1000.0
            val d = (((rx - lastRx).coerceAtLeast(0)) / dt).toLong(); val u = (((tx - lastTx).coerceAtLeast(0)) / dt).toLong()
            traffic.value = (traffic.value + (d to u)).takeLast(60)
        }
        lastRx = rx; lastTx = tx; lastT = now
    }
}

/** Starts the dashboard sampling loops (signal, traffic, path pings) while Home is visible. */
@Composable
fun DashboardSampler(net: NetSnapshot) {
    val ctx = LocalContext.current
    var visible by remember { mutableStateOf(false) }
    WhileVisible({ visible = true; LatencyMonitor.acquire(ctx.applicationContext) }, { visible = false; LatencyMonitor.release() })
    val gw by rememberUpdatedState(net.gateway); val rssi by rememberUpdatedState(net.rssi)
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        while (true) {
            Dashboard.sampleTraffic()
            Dashboard.signal.value = (Dashboard.signal.value + Dashboard.Point(Dashboard.wifiPercent(rssi), Dashboard.simPercent(ctx))).takeLast(60)
            delay(1000)
            Dashboard.sampleTraffic()
            val g = gw
            withContext(Dispatchers.IO) {
                val a = async { g?.let { Probe.icmp(it, 1) } }
                val b = async { Probe.icmp("1.1.1.1", 1) ?: Probe.https("1.1.1.1", 443, 1500) }
                Dashboard.gatewayMs.value = a.await(); Dashboard.gatewayOk.value = g != null; Dashboard.internetMs.value = b.await()
            }
            delay(800)
        }
    }
}

@Composable
fun HomeDashboard(net: NetSnapshot, pub: Map<String, String>?) {
    val nav = LocalNav.current
    DashboardSampler(net)
    val gwMs by Dashboard.gatewayMs.collectAsState()
    val inMs by Dashboard.internetMs.collectAsState()
    val targets by LatencyMonitor.targets.collectAsState()
    val latest by LatencyMonitor.latest.collectAsState()
    val history by LatencyMonitor.history.collectAsState()
    val signal by Dashboard.signal.collectAsState()
    val traffic by Dashboard.traffic.collectAsState()

    // Path: phone — router — internet
    MetalCard(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            PathNode(Icons.Filled.Smartphone, Build.MODEL ?: "Phone", net.ip ?: "—", null)
            PathLink(if (net.gateway != null) gwMs else null, net.gateway != null, Modifier.weight(1f))
            PathNode(Icons.Filled.Router, stringResource(R.string.home_router), net.gateway ?: "—",
                net.frequency?.let { WifiChannels.band(it) } ?: if (net.transport != "Wi-Fi" && net.connected) net.transport else null)
            PathLink(inMs, net.connected, Modifier.weight(1f))
            PathNode(Icons.Filled.Public, stringResource(R.string.dash_internet), pub?.get("Public IP") ?: "…", null, pub?.get("ISP"))
        }
    }
    // latency chips
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        SectionTitle(stringResource(R.string.t_latency), Modifier.weight(1f))
        TextButton({ nav.tool("latency") }) { Text(stringResource(R.string.dash_all), color = Mtf.Accent) }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        targets.forEach { t ->
            val s = latest[t.id]
            Row(Modifier.clip(RoundedCornerShape(12.dp)).background(CardBrush).metallicBorder(RoundedCornerShape(12.dp), 1.dp)
                .combinedClickableCompat { nav.tool("latency") }.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                SquareBadge(t.abbr, null, 26.dp); Gap(6.dp)
                Text(if (s == null) "…" else s.ms?.let { "${it.roundToInt()}" } ?: "×", color = if (s == null) Color(0xFF8A8F98) else latencyColor(s.ms), fontWeight = FontWeight.Bold)
            }
        }
    }
    // signal graph
    SectionTitle(stringResource(R.string.dash_signal))
    MetalCard(Modifier.fillMaxWidth()) {
        val w = signal.lastOrNull()?.wifi; val sim = signal.lastOrNull()?.sim
        Row(verticalAlignment = Alignment.CenterVertically) {
            Legend(Mtf.Accent, (net.ssid ?: "Wi-Fi") + " " + (w?.let { "$it%" } ?: "—"), Modifier.weight(1f))
            Legend(Mtf.Warn, "SIM " + (sim?.let { "$it%" } ?: "—"), Modifier.weight(1f))
        }
        VGap(8.dp)
        LineChart(listOf(signal.map { it.wifi?.toFloat() } to Mtf.Accent, signal.map { it.sim?.toFloat() } to Mtf.Warn), maxY = 100f, Modifier.fillMaxWidth().height(110.dp))
    }
    // heatmap
    SectionTitle(stringResource(R.string.dash_heatmap))
    MetalCard(Modifier.fillMaxWidth()) {
        if (history.isEmpty()) Text(stringResource(R.string.dash_collecting), color = Color(0xFF8A8F98), style = MaterialTheme.typography.bodySmall)
        targets.forEach { t ->
            val h = history[t.id].orEmpty().takeLast(30)
            Row(Modifier.padding(vertical = 1.5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t.abbr, fontSize = 10.sp, color = Color(0xFF9AA0A8), modifier = Modifier.width(22.dp), fontWeight = FontWeight.Bold)
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    (0 until 30).forEach { i ->
                        val s = h.getOrNull(i - (30 - h.size))
                        Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(2.dp)).background(if (s == null) Color(0xFF15171B) else latencyColor(s.ms).copy(alpha = 0.85f)))
                    }
                }
            }
        }
        VGap(6.dp)
        Row { Legend(Mtf.Ok, "< 80 ms", Modifier.weight(1f)); Legend(Mtf.Warn, "< 200 ms", Modifier.weight(1f)); Legend(Mtf.Danger, stringResource(R.string.dash_slow), Modifier.weight(1f)) }
    }
    // traffic graph
    SectionTitle(stringResource(R.string.dash_traffic))
    MetalCard(Modifier.fillMaxWidth()) {
        val cur = traffic.lastOrNull()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.ArrowDownward, null, tint = Mtf.Ok, modifier = Modifier.size(18.dp)); Text(fmtBytes(cur?.first ?: 0) + "/s", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Icon(Icons.Filled.ArrowUpward, null, tint = Mtf.Accent, modifier = Modifier.size(18.dp)); Text(fmtBytes(cur?.second ?: 0) + "/s", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        }
        VGap(8.dp)
        val maxY = (traffic.maxOfOrNull { maxOf(it.first, it.second) } ?: 0L).coerceAtLeast(16 * 1024L).toFloat()
        LineChart(listOf(traffic.map { it.first.toFloat() } to Mtf.Ok, traffic.map { it.second.toFloat() } to Mtf.Accent), maxY, Modifier.fillMaxWidth().height(110.dp), fill = true)
        Text(stringResource(R.string.dash_peak, fmtBytes(maxY.toLong()) + "/s"), style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A8F98))
    }
}

private fun Modifier.combinedClickableCompat(onClick: () -> Unit) = this.clickable(onClick = onClick)

@Composable
private fun RowScope.PathNode(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String, badge: String?, sub2: String? = null) {
    Column(Modifier.width(92.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        IconBadge(icon, size = 46.dp)
        VGap(6.dp)
        Text(title, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
        Text(sub, style = MaterialTheme.typography.bodySmall, color = Mtf.Highlight, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp)
        if (badge != null) { VGap(3.dp); TagPill(badge) }
        if (sub2 != null) Text(sub2, style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8), maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 10.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun PathLink(ms: Double?, active: Boolean, modifier: Modifier) {
    Column(modifier.padding(top = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(if (!active) "—" else fmtMs(ms).replace(" ms", "ms"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (!active) Color(0xFF5E646C) else latencyColor(ms), maxLines = 1)
        val c = if (!active) Color(0xFF3A3E44) else latencyColor(ms)
        Canvas(Modifier.fillMaxWidth().height(10.dp)) {
            val y = size.height / 2
            drawLine(c, Offset(0f, y), Offset(size.width, y), strokeWidth = 3f, pathEffect = if (!active || ms == null) androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8f, 8f)) else null)
            drawCircle(c, 4f, Offset(0f, y)); drawCircle(c, 4f, Offset(size.width, y))
        }
    }
}

@Composable
private fun Legend(c: Color, text: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(c)); Gap(6.dp)
        Text(text, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun LineChart(series: List<Pair<List<Float?>, Color>>, maxY: Float, modifier: Modifier, fill: Boolean = false, points: Int = 60) {
    Canvas(modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xFF07080A)).border(1.dp, Color(0xFF1C1F24), RoundedCornerShape(10.dp))) {
        val grid = Color(0xFF1C1F24)
        for (i in 1..3) { val y = size.height * i / 4; drawLine(grid, Offset(0f, y), Offset(size.width, y), 1f) }
        val stepX = size.width / (points - 1)
        series.forEach { (vals, color) ->
            val start = points - vals.size
            val path = Path(); var started = false; var firstX = 0f; var lastX = 0f
            vals.forEachIndexed { i, v ->
                if (v == null) return@forEachIndexed
                val x = (start + i) * stepX; val y = size.height - (v / maxY).coerceIn(0f, 1f) * (size.height - 4f) - 2f
                if (!started) { path.moveTo(x, y); started = true; firstX = x } else path.lineTo(x, y)
                lastX = x
            }
            if (started) {
                if (fill) {
                    val area = Path().apply { addPath(path); lineTo(lastX, size.height); lineTo(firstX, size.height); close() }
                    drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.35f), Color.Transparent)))
                }
                drawPath(path, color, style = Stroke(width = 4f))
            }
        }
    }
}

// ---------------------------------------------------------------- Watcher

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WatcherScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { Watcher.load(ctx) }
    val list by Watcher.targets.collectAsState()
    var minutes by remember { mutableIntStateOf(Watcher.minutes(ctx)) }
    var live by remember { mutableStateOf(com.aligap.lantoolkit.data.Prefs.bool(ctx, "watch_live", true)) }
    var checking by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<WatchTarget?>(null) }
    var adding by remember { mutableStateOf(args.host != null) }
    var rowMenu by remember { mutableStateOf<String?>(null) }
    var visible by remember { mutableStateOf(false) }
    WhileVisible({ visible = true }, { visible = false })
    LaunchedEffect(visible, live, list.size) {
        if (!visible || !live || list.none { it.enabled }) return@LaunchedEffect
        while (true) { checking = true; runCatching { Watcher.checkAll(ctx) }; checking = false; delay(30_000) }
    }
    ToolScaffold(stringResource(R.string.t_watcher), { nav.back() }, scroll = false, actions = {
        IconButton({ scope.launch { checking = true; runCatching { Watcher.checkAll(ctx) }; checking = false } }, enabled = !checking) {
            if (checking) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Mtf.Accent) else Icon(Icons.Filled.Refresh, stringResource(R.string.watch_check_now))
        }
    }) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (Build.VERSION.SDK_INT >= 33) PermissionGate(arrayOf(Manifest.permission.POST_NOTIFICATIONS), stringResource(R.string.watch_perm)) {}
                MetalCard(Modifier.fillMaxWidth()) {
                    Dropdown(stringResource(R.string.watch_bg_interval), listOf(15, 30, 60, 180, 360), minutes, {
                        minutes = it; com.aligap.lantoolkit.data.Prefs.putInt(ctx, "watch_minutes", it); Watcher.reschedule(ctx)
                    }, { ctx.getString(R.string.watch_minutes, it) })
                    SwitchRow(stringResource(R.string.watch_live), live, { live = it; com.aligap.lantoolkit.data.Prefs.putBool(ctx, "watch_live", it) }, stringResource(R.string.watch_live_sub))
                    Note(stringResource(R.string.watch_note))
                }
                if (list.isEmpty()) { VGap(30.dp); Text(stringResource(R.string.watch_empty), color = Color(0xFF8A8F98), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) }
                list.forEach { t ->
                    key(t.id) {
                        Box(Modifier.padding(vertical = 5.dp)) {
                            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CardBrush).metallicBorder(RoundedCornerShape(16.dp), 1.dp)
                                .combinedClickable(onClick = { rowMenu = t.id }, onLongClick = { rowMenu = t.id }).padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val st = when (t.up) { true -> Mtf.Ok; false -> Mtf.Danger; null -> Color(0xFF5E646C) }
                                    SquareBadge(t.name.filter { it.isLetterOrDigit() }.take(2).uppercase().ifBlank { "?" }, st)
                                    Gap(12.dp)
                                    Column(Modifier.weight(1f)) {
                                        Text(t.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (t.enabled) Color.White else Color(0xFF7D838C))
                                        Row(verticalAlignment = Alignment.CenterVertically) { TagPill(t.tag); Gap(6.dp); Text(t.host, style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        val last = t.history.lastOrNull()
                                        Text(when { !t.enabled -> stringResource(R.string.watch_paused); t.up == null -> "…"; t.up -> fmtMs(last?.ms); else -> stringResource(R.string.watch_down) },
                                            color = when { !t.enabled -> Color(0xFF7D838C); t.up == false -> Mtf.Danger; else -> latencyColor(last?.ms) }, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                        t.uptime(24 * 3600_000L)?.let { Text(stringResource(R.string.watch_uptime, "%.1f".format(it)), style = MaterialTheme.typography.bodySmall, color = Mtf.Highlight) }
                                    }
                                }
                                VGap(8.dp)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    val h = t.history.takeLast(40)
                                    (0 until 40).forEach { i ->
                                        val c = h.getOrNull(i - (40 - h.size))
                                        Box(Modifier.weight(1f).height(14.dp).clip(RoundedCornerShape(2.dp)).background(when { c == null -> Color(0xFF15171B); c.up -> Mtf.Ok.copy(alpha = 0.85f); else -> Mtf.Danger }))
                                    }
                                }
                                VGap(4.dp)
                                Row {
                                    Text(if (t.since > 0) stringResource(if (t.up == true) R.string.watch_up_since else R.string.watch_down_since, ago(t.since)) else stringResource(R.string.watch_no_checks),
                                        style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A8F98), modifier = Modifier.weight(1f))
                                    t.uptime(7 * 24 * 3600_000L)?.let { Text("7d %.1f%%".format(it), style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A8F98)) }
                                }
                            }
                            DropdownMenu(rowMenu == t.id, { rowMenu = null }) {
                                DropdownMenuItem(text = { Text(stringResource(if (t.enabled) R.string.watch_pause else R.string.watch_resume)) }, leadingIcon = { Icon(if (t.enabled) Icons.Filled.Pause else Icons.Filled.PlayArrow, null) },
                                    onClick = { rowMenu = null; scope.launch { Watcher.upsert(ctx, t.copy(enabled = !t.enabled)) } })
                                DropdownMenuItem(text = { Text(stringResource(R.string.edit)) }, leadingIcon = { Icon(Icons.Filled.Edit, null) }, onClick = { rowMenu = null; editing = t })
                                DropdownMenuItem(text = { Text(stringResource(R.string.watch_clear)) }, leadingIcon = { Icon(Icons.Filled.DeleteSweep, null) }, onClick = { rowMenu = null; scope.launch { Watcher.clearHistory(ctx, t.id) } })
                                DropdownMenuItem(text = { Text(stringResource(R.string.delete), color = Mtf.Danger) }, leadingIcon = { Icon(Icons.Filled.Delete, null, tint = Mtf.Danger) },
                                    onClick = { rowMenu = null; scope.launch { Watcher.remove(ctx, t.id) } })
                            }
                        }
                    }
                }
                Spacer(Modifier.height(90.dp))
            }
            FloatingActionButton({ adding = true }, Modifier.align(Alignment.BottomEnd).padding(bottom = 18.dp), containerColor = Mtf.Accent, contentColor = Color.Black) {
                Icon(Icons.Filled.Add, stringResource(R.string.watch_add))
            }
        }
    }
    if (adding || editing != null) {
        val init = editing ?: args.host?.let { WatchTarget("", it, it, ProbeType.ICMP) }
        WatchDialog(init, onDismiss = { adding = false; editing = null }) { nt ->
            adding = false; editing = null
            scope.launch { Watcher.upsert(ctx, nt); checking = true; runCatching { Watcher.checkAll(ctx) }; checking = false }
        }
    }
}

private fun ago(t: Long): String {
    val s = (System.currentTimeMillis() - t) / 1000
    return when { s < 60 -> "${s}s"; s < 3600 -> "${s / 60}m"; s < 86400 -> "${s / 3600}h ${(s % 3600) / 60}m"; else -> "${s / 86400}d ${(s % 86400) / 3600}h" }
}

@Composable
private fun WatchDialog(initial: WatchTarget?, onDismiss: () -> Unit, onSave: (WatchTarget) -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var host by remember { mutableStateOf(initial?.host ?: "") }
    var type by remember { mutableStateOf(initial?.type ?: ProbeType.ICMP) }
    var port by remember { mutableStateOf(initial?.port?.takeIf { it > 0 }?.toString() ?: "") }
    AlertDialog(onDismiss, containerColor = Color(0xFF0B0C0F), title = { Text(stringResource(if (initial?.id.isNullOrEmpty()) R.string.watch_add else R.string.edit)) }, text = {
        Column {
            Field(name, { name = it }, stringResource(R.string.name))
            Field(host, { host = it.trim() }, if (type == ProbeType.HTTP) "URL" else stringResource(R.string.host), placeholder = if (type == ProbeType.HTTP) "https://example.com" else "192.168.1.1")
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(ProbeType.ICMP to "Ping", ProbeType.TCP to "TCP", ProbeType.HTTP to "HTTP").forEach { (p, l) -> Chip(l, type == p, { type = p }) }
            }
            if (type == ProbeType.TCP) Field(port, { port = it.filter(Char::isDigit).take(5) }, stringResource(R.string.port), number = true, placeholder = "80")
        }
    }, confirmButton = {
        TextButton({ onSave(WatchTarget(initial?.id?.ifEmpty { null } ?: UUID.randomUUID().toString(), name.ifBlank { host }, host, type, port.toIntOrNull() ?: 0, initial?.enabled ?: true)) },
            enabled = host.isNotBlank()) { Text(stringResource(R.string.save)) }
    }, dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } })
}

// ---------------------------------------------------------------- GeoPing

private val GEO_COUNTRIES = listOf("IR", "TR", "AE", "DE", "NL", "GB", "FR", "FI", "SE", "RU", "US", "CA", "BR", "IN", "SG", "JP", "HK", "AU", "ZA", "EG")
fun flag(cc: String): String = if (cc.length == 2 && cc.all { it in 'A'..'Z' }) String(Character.toChars(0x1F1E6 + (cc[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (cc[1] - 'A'))) else "🌐"

@Composable
fun GeoPingScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: "") }
    val selected = remember { mutableStateListOf<String>() }
    var probes by remember { mutableIntStateOf(10) }
    var packets by remember { mutableIntStateOf(3) }
    var results by remember { mutableStateOf<List<GeoPing.Result>>(emptyList()) }
    ToolScaffold(stringResource(R.string.t_geoping), { nav.back() }) {
        Field(host, { host = it.trim() }, stringResource(R.string.host), placeholder = "google.com / 1.1.1.1")
        SectionTitle(stringResource(R.string.geo_locations))
        FlowRowCompat(selected)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Dropdown(stringResource(if (selected.isEmpty()) R.string.geo_probes else R.string.geo_per_country), if (selected.isEmpty()) listOf(5, 10, 20, 30) else listOf(1, 2, 3), probes.coerceAtMost(if (selected.isEmpty()) 30 else 3),
                { probes = it }, modifier = Modifier.weight(1f))
            Dropdown(stringResource(R.string.geo_packets), listOf(1, 2, 3, 5, 10), packets, { packets = it }, modifier = Modifier.weight(1f))
        }
        VGap(6.dp)
        ButtonRow {
            if (t.running) MetalButton(stringResource(R.string.stop), { t.cancel() }, Modifier.weight(1f), Icons.Filled.Stop, danger = true)
            else MetalButton(stringResource(R.string.start), {
                results = emptyList()
                t.run { GeoPing.run(host, selected.toList(), if (selected.isEmpty()) probes else probes.coerceAtMost(3), packets) { results = it }.let { results = it } }
            }, Modifier.weight(1f), Icons.Filled.Public, enabled = host.isNotBlank())
        }
        if (t.running) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp), color = Mtf.Accent)
        ErrorText(t.error)
        val done = results.filter { it.avg != null }
        if (done.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                KeyValue(stringResource(R.string.geo_best), done.minByOrNull { it.avg!! }?.let { "${flag(it.country)} ${it.city} · ${fmtMs(it.avg)}" }, Modifier.weight(1f))
            }
            KeyValue(stringResource(R.string.geo_avg), fmtMs(done.map { it.avg!! }.average()))
        }
        results.sortedWith(compareBy({ it.avg == null }, { it.avg ?: 0.0 })).forEach { r ->
            MetalCard(Modifier.fillMaxWidth().padding(vertical = 4.dp), padding = 12.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(flag(r.country), fontSize = 26.sp); Gap(10.dp)
                    Column(Modifier.weight(1f)) {
                        Text("${r.city}, ${r.country}", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${r.network} · AS${r.asn}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (r.avg != null) Text("min ${fmtMs(r.min)} · max ${fmtMs(r.max)} · loss ${r.loss?.let { "%.0f%%".format(it) } ?: "—"}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A8F98))
                    }
                    Text(when { r.status == "in-progress" -> "…"; r.avg == null -> if (r.status == "finished") "Timeout" else r.status; else -> fmtMs(r.avg) },
                        color = if (r.status == "in-progress") Color(0xFF8A8F98) else latencyColor(r.avg), fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
            }
        }
        VGap(8.dp)
        Note(stringResource(R.string.geo_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowCompat(selected: SnapshotStateList<String>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Chip("🌐 " + stringResource(R.string.geo_world), selected.isEmpty(), { selected.clear() })
        GEO_COUNTRIES.forEach { cc -> Chip("${flag(cc)} $cc", cc in selected, { if (cc in selected) selected.remove(cc) else selected.add(cc) }) }
    }
}

// ---------------------------------------------------------------- IP calculator

@Composable
fun IpCalcScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    var input by remember { mutableStateOf(args.host?.takeIf { it.isNotBlank() } ?: NetInfo.snapshot(ctx).let { s -> s.ip?.let { "$it/${s.prefix}" } } ?: "192.168.1.10/24") }
    val res = remember(input) { runCatching { IpCalc.calc(input) } }
    ToolScaffold(stringResource(R.string.t_ipcalc), { nav.back() }) {
        Field(input, { input = it.trim() }, stringResource(R.string.ipcalc_input), placeholder = "192.168.1.10/24 · 10.0.0.1/255.0.0.0 · 2001:db8::1/64")
        val r = res.getOrNull()
        val v6 = r?.v6 ?: input.contains(':')
        val base = input.substringBefore('/')
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (if (v6) listOf(48, 56, 64, 96, 112, 128) else listOf(8, 16, 20, 22, 23, 24, 25, 26, 27, 28, 29, 30, 32)).forEach { p ->
                Chip("/$p", r?.prefix == p, { input = "$base/$p" })
            }
        }
        if (r == null) { ErrorText(res.exceptionOrNull()?.message ?: stringResource(R.string.ipcalc_invalid)); return@ToolScaffold }
        MetalCard(Modifier.fillMaxWidth()) {
            Text(if (r.v6) "IPv6" else "IPv4", color = Mtf.Accent, fontWeight = FontWeight.Bold)
            VGap(4.dp)
            r.rows.forEach { row -> Box(Modifier.fillMaxWidth().combinedClickableCompat { copy(ctx, row.value) }) { KeyValue(row.key, row.value) } }
        }
        SectionTitle(stringResource(R.string.ipcalc_binary))
        MetalCard(Modifier.fillMaxWidth()) {
            r.binary.forEach { row ->
                Text(row.key, style = MaterialTheme.typography.labelMedium, color = Color(0xFF9AA0A8))
                var bits = 0
                Text(buildAnnotatedString {
                    row.value.forEach { c ->
                        if (c == '0' || c == '1') { withStyle(SpanStyle(color = if (bits < r.prefix) Mtf.Accent else Color.White)) { append(c) }; bits++ } else withStyle(SpanStyle(color = Color(0xFF5E646C))) { append(c) }
                    }
                }, fontFamily = FontFamily.Monospace, fontSize = if (r.v6) 11.sp else 13.sp, modifier = Modifier.padding(bottom = 8.dp))
            }
            Row { Legend(Mtf.Accent, stringResource(R.string.ipcalc_net_bits), Modifier.weight(1f)); Legend(Color.White, stringResource(R.string.ipcalc_host_bits), Modifier.weight(1f)) }
        }
        Note(stringResource(R.string.ipcalc_tap_copy))
    }
}
