package com.aligap.lantoolkit.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.flow.catch

@Composable
fun PingScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: NetInfo.snapshot(ctx).gateway ?: "8.8.8.8") }
    var count by remember { mutableStateOf("10") }
    var size by remember { mutableStateOf("56") }
    var interval by remember { mutableStateOf("1") }
    var out by remember { mutableStateOf("") }
    val times = remember { mutableStateListOf<Double>() }
    ToolScaffold(stringResource(R.string.t_ping), nav::back) {
        Field(host, { host = it }, stringResource(R.string.host))
        Row { Field(count, { count = it }, stringResource(R.string.count), Modifier.weight(1f), number = true); Gap()
            Field(size, { size = it }, stringResource(R.string.packet_size), Modifier.weight(1f), number = true); Gap()
            Field(interval, { interval = it }, stringResource(R.string.interval_s), Modifier.weight(1f)) }
        ButtonRow {
            if (!t.running) MetalButton(stringResource(R.string.start), {
                out = ""; times.clear()
                t.run {
                    Ping.run(host.trim(), count.toIntOrNull() ?: 4, interval.toDoubleOrNull() ?: 1.0, size.toIntOrNull() ?: 56, onLine = { r -> out += r.line + "\n"; r.ms?.let { times += it } }, isCancelled = { !t.running })
                }
            }, icon = Icons.Filled.PlayArrow) else MetalButton(stringResource(R.string.stop), { t.cancel() }, danger = true)
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        if (times.isNotEmpty()) MetalCard(Modifier.fillMaxWidth()) {
            KeyValue("Min / Avg / Max", "%.1f / %.1f / %.1f ms".format(times.min(), times.average(), times.max()))
            KeyValue(stringResource(R.string.replies), times.size.toString())
            LatencyGraph(times)
        }
        OutputBox(out)
    }
}

@Composable
fun LatencyGraph(values: List<Double>) {
    val max = (values.maxOrNull() ?: 1.0).coerceAtLeast(1.0)
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(80.dp).padding(top = 8.dp)) {
        val w = size.width / values.size.coerceAtLeast(1)
        values.forEachIndexed { i, v ->
            val h = (v / max * size.height).toFloat()
            drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Mtf.Accent, Mtf.GradBottom)), topLeft = androidx.compose.ui.geometry.Offset(i * w + 1, size.height - h), size = androidx.compose.ui.geometry.Size((w - 2).coerceAtLeast(1f), h))
        }
    }
}

@Composable
fun MdnsScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var mode by remember { mutableStateOf("raw") }
    var type by remember { mutableStateOf("_http._tcp.") }
    val raw = remember { mutableStateListOf<Mdns.Service>() }
    var nsd by remember { mutableStateOf<List<Nsd.Found>>(emptyList()) }
    ToolScaffold(stringResource(R.string.t_mdns), nav::back) {
        ButtonRow { Chip(stringResource(R.string.mdns_all), mode == "raw", { mode = "raw" }); Chip("Android NSD", mode == "nsd", { mode = "nsd" }) }
        if (mode == "nsd") {
            Field(type, { type = it }, stringResource(R.string.service_type))
            ButtonRow { listOf("_http._tcp.", "_googlecast._tcp.", "_ipp._tcp.", "_smb._tcp.", "_airplay._tcp.", "_ssh._tcp.", "_hap._tcp.", "_spotify-connect._tcp.").forEach { s -> Chip(s.trimEnd('.'), type == s, { type = s }) } }
        }
        ButtonRow {
            if (!t.running) MetalButton(stringResource(R.string.scan), {
                raw.clear(); nsd = emptyList()
                t.run {
                    if (mode == "raw") Mdns.browseAll(ctx, 2500) { l -> raw.clear(); raw.addAll(l) }
                    else Nsd.browse(ctx, type.trim().let { if (it.endsWith(".")) it else "$it." }).catch { throw it }.collect { nsd = it }
                }
            }, icon = Icons.Filled.Search) else MetalButton(stringResource(R.string.stop), { t.cancel() }, danger = true)
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        if (mode == "raw") {
            Note(stringResource(R.string.found_n, raw.size))
            raw.sortedBy { it.type }.forEach { s ->
                ListRow(s.instance.substringBefore("._"), listOfNotNull(s.type, s.host?.let { "$it:${s.port}" }, s.ips.joinToString(", ").ifBlank { null }, s.txt.take(6).joinToString(" ").ifBlank { null }).joinToString("\n"),
                    leading = { IconBadge(Icons.Filled.Hub, size = 34.dp) }) { s.ips.firstOrNull()?.let { nav.device(it) } }
            }
        } else nsd.forEach { f ->
            ListRow(f.name, listOfNotNull(f.type, f.host?.let { "$it:${f.port}" } ?: "resolving…", f.attrs.entries.take(6).joinToString(" ") { "${it.key}=${it.value}" }.ifBlank { null }).joinToString("\n"),
                leading = { IconBadge(Icons.Filled.Hub, size = 34.dp) })
        }
    }
}

@Composable
fun SsdpScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var st by remember { mutableStateOf("ssdp:all") }
    val rows = remember { mutableStateListOf<Pair<Ssdp.Response, Ssdp.Desc?>>() }
    ToolScaffold(stringResource(R.string.t_ssdp), nav::back) {
        Field(st, { st = it }, "Search target (ST)")
        ButtonRow { listOf("ssdp:all", "upnp:rootdevice", "urn:schemas-upnp-org:device:InternetGatewayDevice:1", "urn:schemas-upnp-org:device:MediaRenderer:1", "urn:dial-multiscreen-org:service:dial:1").forEach { s -> Chip(s.substringAfterLast(':').ifBlank { s }, st == s, { st = s }) } }
        ButtonRow {
            MetalButton(stringResource(R.string.scan), {
                rows.clear()
                t.run {
                    val resp = Ssdp.search(ctx, st, 3500)
                    resp.groupBy { it.location ?: it.ip }.forEach { (loc, l) -> rows += l.first() to (l.first().location?.let { Ssdp.describe(it) }) ; loc }
                }
            }, icon = Icons.Filled.Search, enabled = !t.running)
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        Note(stringResource(R.string.found_n, rows.size))
        rows.forEach { (r, d) ->
            ListRow(d?.friendlyName ?: r.ip, listOfNotNull(r.ip, listOfNotNull(d?.manufacturer, d?.model).joinToString(" ").ifBlank { null }, d?.deviceType, r.server,
                d?.services?.joinToString(", ") { it.type.substringAfter("service:") }?.ifBlank { null }, r.location).joinToString("\n"),
                leading = { IconBadge(Icons.Filled.Cast, size = 34.dp) }) {
                (d?.presentationUrl ?: r.location)?.let { nav.tool("web", it) }
            }
        }
    }
}

@Composable
fun NetbiosScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var range by remember { mutableStateOf(args.host ?: "") }
    var name by remember { mutableStateOf("") }
    val res = remember { mutableStateListOf<NetBios.Result>() }
    var llmnr by remember { mutableStateOf("") }
    ToolScaffold(stringResource(R.string.t_netbios), nav::back) {
        SectionTitle("NetBIOS (NBSTAT)")
        Field(range, { range = it }, stringResource(R.string.scan_range), placeholder = stringResource(R.string.auto_subnet))
        ButtonRow { MetalButton(stringResource(R.string.scan), { res.clear(); t.run { res += NetBios.scan(if (range.isBlank()) localHosts(ctx) else Ip.parseRange(range)) } }, icon = Icons.Filled.Search, enabled = !t.running) }
        res.forEach { r ->
            ListRow(r.computer ?: r.ip, listOfNotNull(r.ip, r.mac?.let { "$it  ${Oui.vendor(ctx, it) ?: ""}" }, r.group?.let { "Workgroup: $it" }, r.names.joinToString(", ") { "${it.first} ${it.second}" }).joinToString("\n"),
                leading = { IconBadge(Icons.Filled.Computer, size = 34.dp) }) { nav.device(r.ip) }
        }
        SectionTitle("LLMNR")
        Field(name, { name = it }, stringResource(R.string.llmnr_name), placeholder = "DESKTOP-PC")
        ButtonRow { MetalButton(stringResource(R.string.resolve), { t.run { llmnr = Llmnr.resolve(ctx, name.trim()).joinToString("\n").ifBlank { "No LLMNR answer" } } }, enabled = !t.running && name.isNotBlank()) }
        if (t.running) Progress(null)
        ErrorText(t.error)
        if (llmnr.isNotEmpty()) OutputBox(llmnr, minHeight = 40)
    }
}

@Composable
fun WsdScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var cams by remember { mutableStateOf(false) }
    val res = remember { mutableStateListOf<WsDiscovery.Match>() }
    ToolScaffold(stringResource(R.string.t_wsd), nav::back) {
        SwitchRow(stringResource(R.string.wsd_cameras_only), cams, { cams = it })
        ButtonRow { MetalButton(stringResource(R.string.scan), { res.clear(); t.run { res += WsDiscovery.probe(ctx, if (cams) "dn:NetworkVideoTransmitter" else null) } }, icon = Icons.Filled.Search, enabled = !t.running) }
        if (t.running) Progress(null)
        ErrorText(t.error)
        Note(stringResource(R.string.found_n, res.size))
        res.forEach { m ->
            ListRow(m.scope("name") ?: m.scope("hardware") ?: m.ip, listOfNotNull(m.ip, m.types, m.xaddrs.joinToString(" "), m.scope("location")?.let { "Location: $it" }).joinToString("\n"),
                leading = { IconBadge(if (m.isCamera) Icons.Filled.Videocam else if (m.isPrinter) Icons.Filled.Print else Icons.Filled.DeviceHub, size = 34.dp) }) {
                if (m.isCamera) nav.tool("onvif", m.xaddrs.firstOrNull()) else m.xaddrs.firstOrNull()?.let { nav.tool("web", it) }
            }
        }
    }
}

@Composable
fun OuiScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    var mac by remember { mutableStateOf(args.extra ?: "") }
    var q by remember { mutableStateOf("") }
    val db = remember { Oui.load(ctx) }
    ToolScaffold(stringResource(R.string.t_oui), nav::back) {
        Note(stringResource(R.string.oui_note, db.size))
        Field(mac, { mac = it }, "MAC (e.g. 3C:5A:B4:12:34:56)")
        if (Oui.normalize(mac).length >= 6) MetalCard(Modifier.fillMaxWidth()) {
            KeyValue(stringResource(R.string.vendor), Oui.vendor(ctx, mac) ?: stringResource(R.string.unknown))
            KeyValue(stringResource(R.string.randomized), if (Oui.isRandomized(mac)) stringResource(R.string.yes) else stringResource(R.string.no))
            KeyValue("Multicast", if ((Oui.normalize(mac).take(2).toIntOrNull(16) ?: 0) and 1 == 1) stringResource(R.string.yes) else stringResource(R.string.no))
        }
        SectionTitle(stringResource(R.string.oui_search_vendor))
        Field(q, { q = it }, stringResource(R.string.vendor), placeholder = "Huawei")
        if (q.length >= 3) db.entries.filter { it.value.contains(q, true) }.take(60).forEach { e ->
            Text("${e.key.chunked(2).joinToString(":")}   ${e.value}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp))
        }
    }
}
