package com.aligap.lantoolkit.screens

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.delay

data class Ap(val ssid: String, val bssid: String, val rssi: Int, val freq: Int, val center: Int, val width: Int, val security: String, val standard: String?) {
    val channel get() = WifiChannels.channel(freq)
    val band get() = WifiChannels.band(freq)
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private fun readAps(wm: WifiManager): List<Ap> = runCatching {
    wm.scanResults.map { r ->
        val width = when (r.channelWidth) { ScanResult.CHANNEL_WIDTH_40MHZ -> 40; ScanResult.CHANNEL_WIDTH_80MHZ -> 80; ScanResult.CHANNEL_WIDTH_160MHZ, ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> 160; 5 -> 320; else -> 20 }
        val center = if (width > 20 && r.centerFreq0 > 0) r.centerFreq0 else r.frequency
        val sec = r.capabilities.let { c -> when { c.contains("SAE") -> "WPA3"; c.contains("WPA2") || c.contains("RSN") -> "WPA2"; c.contains("WPA") -> "WPA"; c.contains("WEP") -> "WEP"; else -> "Open" } + if (c.contains("WPS")) " · WPS" else "" }
        val std = if (Build.VERSION.SDK_INT >= 30) when (r.wifiStandard) { 4 -> "n"; 5 -> "ac"; 6 -> "ax"; 8 -> "be"; 1 -> "legacy"; else -> null } else null
        @Suppress("DEPRECATION") val ssid = r.SSID?.takeIf { it.isNotBlank() } ?: "(hidden)"
        Ap(ssid, r.BSSID ?: "", r.level, r.frequency, center, width, sec, std)
    }.sortedByDescending { it.rssi }
}.getOrDefault(emptyList())

@Composable
fun WifiScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val wm = remember { ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager }
    var aps by remember { mutableStateOf(readAps(wm)) }
    var band by remember { mutableStateOf("2.4 GHz") }
    var net by remember { mutableStateOf(NetInfo.snapshot(ctx)) }
    var throttled by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        val rcv = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { aps = readAps(wm) } }
        ContextCompat.registerReceiver(ctx, rcv, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { runCatching { ctx.unregisterReceiver(rcv) } }
    }
    val appVisible by com.aligap.lantoolkit.ui.rememberAppInForeground()
    LaunchedEffect(appVisible) {
        if (!appVisible) return@LaunchedEffect
        net.frequency?.let { band = WifiChannels.band(it) }
        while (true) { @Suppress("DEPRECATION") throttled = !runCatching { wm.startScan() }.getOrDefault(false); delay(1500); aps = readAps(wm); net = NetInfo.snapshot(ctx); delay(8500) }
    }
    ToolScaffold(stringResource(R.string.t_wifi), nav::back) {
        PermissionGate(wifiPermissions(), stringResource(R.string.perm_wifi)) {}
        if (net.transport == "Wi-Fi") MetalCard(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.wifi_current) + ": " + (net.ssid ?: "?"), style = MaterialTheme.typography.titleMedium)
            KeyValue(stringResource(R.string.signal), net.rssi?.let { "$it dBm (${quality(it)}%)" })
            KeyValue(stringResource(R.string.frequency), net.frequency?.let { "$it MHz · ch ${WifiChannels.channel(it)} · ${WifiChannels.band(it)}" })
            KeyValue(stringResource(R.string.link_speed), listOfNotNull(net.linkSpeed?.let { "$it Mbps" }, net.txSpeed?.let { "TX $it / RX ${net.rxSpeed} Mbps" }).joinToString("  "))
            KeyValue(stringResource(R.string.standard), net.wifiStandard)
            aps.firstOrNull { it.bssid.equals(net.bssid, true) }?.let { KeyValue(stringResource(R.string.channel_width), "${it.width} MHz") }
        }
        if (throttled) Note(stringResource(R.string.wifi_throttled))
        ButtonRow { listOf("2.4 GHz", "5 GHz", "6 GHz").forEach { b -> Chip("$b (${aps.count { it.band == b }})", band == b, { band = b }) } }
        val inBand = aps.filter { it.band == band }
        MetalCard(Modifier.fillMaxWidth(), padding = 8.dp) { ChannelGraph(inBand, band, net.bssid) }
        val best = recommend(inBand, band)
        if (best.isNotEmpty()) MetalCard(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            Text(stringResource(R.string.wifi_best_channels), color = Mtf.Accent, style = MaterialTheme.typography.labelLarge)
            Text(best.take(5).joinToString("   ") { "ch ${it.first}: ${it.second} AP" }, style = MaterialTheme.typography.bodyMedium)
        }
        SectionTitle(stringResource(R.string.wifi_networks, inBand.size))
        inBand.forEach { ap ->
            val mine = ap.bssid.equals(net.bssid, true)
            ListRow((if (mine) "★ " else "") + ap.ssid, "${ap.bssid}  ${Oui.vendor(ctx, ap.bssid) ?: ""}\nch ${ap.channel} · ${ap.freq} MHz · ${ap.width} MHz · ${ap.security}${ap.standard?.let { " · 802.11$it" } ?: ""}",
                leading = { SignalBars(ap.rssi) }, trailing = { Text("${ap.rssi} dBm", color = if (ap.rssi > -60) Mtf.Ok else if (ap.rssi > -75) Mtf.Warn else Mtf.Danger) })
        }
    }
}

fun quality(rssi: Int) = ((rssi + 100) * 2).coerceIn(0, 100)

private fun recommend(aps: List<Ap>, band: String): List<Pair<Int, Int>> {
    val chans = when (band) { "2.4 GHz" -> listOf(1, 6, 11); "5 GHz" -> listOf(36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144, 149, 153, 157, 161, 165); else -> (1..233 step 4).toList() }
    fun freqOf(ch: Int) = when (band) { "2.4 GHz" -> 2407 + ch * 5; "5 GHz" -> 5000 + ch * 5; else -> 5950 + ch * 5 }
    return chans.map { ch -> val f = freqOf(ch); ch to aps.count { ap -> kotlin.math.abs(ap.center - f) < (ap.width / 2 + 10) } }.sortedBy { it.second }
}

@Composable
fun ChannelGraph(aps: List<Ap>, band: String, myBssid: String?) {
    val (fMin, fMax) = when (band) { "2.4 GHz" -> 2400 to 2495; "5 GHz" -> 5150 to 5850; else -> 5925 to 7125 }
    val palette = listOf(Color(0xFF6BA4F5), Color(0xFF4CD787), Color(0xFFFFC857), Color(0xFFFF6B6B), Color(0xFFB48CFF), Color(0xFF4DD0E1), Color(0xFFFF9E6B), Color(0xFFE0E4EA))
    Canvas(Modifier.fillMaxWidth().height(230.dp)) {
        val left = 30f; val bottom = size.height - 26f; val top = 10f
        val w = size.width - left - 6f
        fun x(f: Int) = left + (f - fMin).toFloat() / (fMax - fMin) * w
        fun y(rssi: Int) = bottom - ((rssi + 100).coerceIn(0, 70) / 70f) * (bottom - top)
        val paint = android.graphics.Paint().apply { color = 0xFF8A8D98.toInt(); textSize = 22f; isAntiAlias = true }
        for (db in listOf(-90, -80, -70, -60, -50, -40)) { val yy = y(db); drawLine(Color(0xFF1E2024), Offset(left, yy), Offset(size.width, yy)); drawContext.canvas.nativeCanvas.drawText("$db", 0f, yy + 7, paint) }
        val labels = when (band) { "2.4 GHz" -> (1..13).toList(); "5 GHz" -> listOf(36, 52, 64, 100, 116, 132, 149, 165); else -> listOf(1, 37, 69, 101, 133, 165, 197, 229) }
        for (ch in labels) { val f = when (band) { "2.4 GHz" -> 2407 + ch * 5; "5 GHz" -> 5000 + ch * 5; else -> 5950 + ch * 5 }; drawContext.canvas.nativeCanvas.drawText("$ch", x(f) - 8, size.height - 4, paint) }
        aps.forEachIndexed { i, ap ->
            val c = if (ap.bssid.equals(myBssid, true)) Color.White else palette[i % palette.size]
            val half = ap.width / 2f
            val x0 = x((ap.center - half).toInt()); val x1 = x((ap.center + half).toInt()); val peak = y(ap.rssi)
            val path = Path().apply { moveTo(x0, bottom); cubicTo(x0 + (x1 - x0) * 0.15f, peak, x1 - (x1 - x0) * 0.15f, peak, x1, bottom) }
            drawPath(path, c.copy(alpha = 0.16f)); drawPath(path, c, style = Stroke(if (ap.bssid.equals(myBssid, true)) 4f else 2.5f))
            paint.color = c.toArgb(); drawContext.canvas.nativeCanvas.drawText(ap.ssid.take(14), (x0 + x1) / 2 - 30, peak + 16, paint)
        }
        drawLine(Color(0xFF5E646C), Offset(left, bottom), Offset(size.width, bottom), 2f)
    }
}

// ---------------------------------------------------------------- LAN speed (iPerf-like)

@Composable
fun LanSpeedScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: "") }
    var secs by remember { mutableStateOf("10") }
    var streams by remember { mutableStateOf("4") }
    var live by remember { mutableStateOf(0.0) }
    var serverOn by remember { mutableStateOf(LanSpeed.running) }
    var log by remember { mutableStateOf("") }
    val net = remember { NetInfo.snapshot(ctx) }
    ToolScaffold(stringResource(R.string.t_lanspeed), nav::back) {
        Note(stringResource(R.string.lanspeed_note))
        SectionTitle(stringResource(R.string.server))
        MetalCard(Modifier.fillMaxWidth()) {
            SwitchRow(stringResource(R.string.lanspeed_server), serverOn, { on ->
                serverOn = on
                if (on) runCatching { LanSpeed.startServer(LanSpeed.PORT) { log += it + "\n" } }.onFailure { log += "Error: ${it.message}\n"; serverOn = false } else LanSpeed.stopServer()
            }, "${net.ip ?: "?"} : ${LanSpeed.PORT}")
        }
        SectionTitle(stringResource(R.string.client))
        Field(host, { host = it }, stringResource(R.string.lanspeed_peer))
        Row { Field(secs, { secs = it }, stringResource(R.string.seconds), Modifier.weight(1f), number = true); Gap(); Field(streams, { streams = it }, stringResource(R.string.streams), Modifier.weight(1f), number = true) }
        ButtonRow {
            MetalButton(stringResource(R.string.upload), { t.run { val r = LanSpeed.runClient(host.trim(), LanSpeed.PORT, true, secs.toIntOrNull() ?: 10, streams.toIntOrNull() ?: 4) { live = it }; log += "Upload → $host: %.1f Mbps\n".format(r); live = r } }, icon = Icons.Filled.Upload, enabled = !t.running)
            MetalButton(stringResource(R.string.download), { t.run { val r = LanSpeed.runClient(host.trim(), LanSpeed.PORT, false, secs.toIntOrNull() ?: 10, streams.toIntOrNull() ?: 4) { live = it }; log += "Download ← $host: %.1f Mbps\n".format(r); live = r } }, icon = Icons.Filled.Download, enabled = !t.running)
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        Gauge(live, if (t.running) stringResource(R.string.testing) else stringResource(R.string.result))
        OutputBox(log, minHeight = 60)
    }
}

@Composable
fun Gauge(mbps: Double, label: String) {
    MetalCard(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
            Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                Canvas(Modifier.size(180.dp)) {
                    val stroke = Stroke(18f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                    drawArc(Color(0xFF1A1C20), 150f, 240f, false, style = stroke)
                    val frac = (kotlin.math.log10(mbps.coerceAtLeast(1.0)) / 3.0).coerceIn(0.0, 1.0).toFloat()
                    drawArc(androidx.compose.ui.graphics.Brush.sweepGradient(listOf(Mtf.GradTop, Mtf.Accent, Color.White, Mtf.GradTop)), 150f, 240f * frac, false, style = stroke)
                }
                Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                    Text("%.1f".format(mbps), style = MaterialTheme.typography.displaySmall)
                    Text("Mbps", color = Mtf.Accent)
                }
            }
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ---------------------------------------------------------------- Internet speed test

@Composable
fun NetSpeedScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    var base by remember { mutableStateOf("https://speed.cloudflare.com") }
    var streams by remember { mutableStateOf("4") }
    val running by SpeedRunner.running.collectAsState()
    val appVisible by com.aligap.lantoolkit.ui.rememberAppInForeground()
    LaunchedEffect(appVisible) { if (!appVisible && SpeedRunner.running.value) SpeedRunner.stop() }
    val phase by SpeedRunner.phase.collectAsState()
    val live by SpeedRunner.live.collectAsState()
    val ping by SpeedRunner.ping.collectAsState()
    val down by SpeedRunner.down.collectAsState()
    val up by SpeedRunner.up.collectAsState()
    val err by SpeedRunner.error.collectAsState()
    ToolScaffold(stringResource(R.string.t_netspeed), nav::back) {
        Field(base, { base = it }, stringResource(R.string.netspeed_server))
        Field(streams, { streams = it }, stringResource(R.string.streams), number = true)
        Note(stringResource(R.string.netspeed_note))
        ButtonRow {
            if (!running) MetalButton(stringResource(R.string.start), { SpeedRunner.start(base, streams.toIntOrNull() ?: 4) }, icon = Icons.Filled.Speed)
            else MetalButton(stringResource(R.string.stop), { SpeedRunner.stop() }, icon = Icons.Filled.Stop, danger = true)
        }
        if (running) Progress(null)
        ErrorText(err)
        Gauge(live, phase.ifBlank { stringResource(R.string.result) })
        MetalCard(Modifier.fillMaxWidth()) {
            KeyValue("Ping", ping?.let { "%.0f ms  (jitter %.1f ms)".format(it.first, it.second) } ?: if (phase == "Ping") "…" else null)
            KeyValue(stringResource(R.string.download), down?.let { "%.1f Mbps".format(it) + if (phase == "Download") " …" else "" })
            KeyValue(stringResource(R.string.upload), up?.let { "%.1f Mbps".format(it) + if (phase == "Upload") " …" else "" })
        }
    }
}
