package com.aligap.lantoolkit.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import com.aligap.lantoolkit.BuildConfig
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.data.Inventory
import com.aligap.lantoolkit.data.KnownDevice
import com.aligap.lantoolkit.data.MonitorWorker
import com.aligap.lantoolkit.data.Prefs
import com.aligap.lantoolkit.data.Security
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val AppScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Last LAN scan, shared by Home / Devices / Security and surviving navigation. */
object ScanState {
    val devices = MutableStateFlow<List<Device>>(emptyList())
    val progress = MutableStateFlow<Float?>(null)
    val error = MutableStateFlow<String?>(null)
    var lastScan = 0L
    private var job: Job? = null
    fun start(ctx: android.content.Context, range: String? = null) {
        if (job?.isActive == true) return
        val app = ctx.applicationContext
        job = AppScope.launch {
            error.value = null; progress.value = 0f
            try {
                val hosts = if (!range.isNullOrBlank()) Ip.parseRange(range) else localHosts(app)
                if (hosts.isEmpty()) error("Not connected to a local network")
                val t = Prefs.int(app, "timeout", 700)
                val list = LanScanner.scan(app, hosts, t) { f, l -> progress.value = f; devices.value = l.map { it.copy() } }
                devices.value = list; lastScan = System.currentTimeMillis()
                Inventory.merge(app, list)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { error.value = e.message } finally { progress.value = null }
        }
    }
    fun stop() { job?.cancel(); progress.value = null }
}

// ---------------------------------------------------------------- Home

@Composable
fun HomeScreen() {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    var net by remember { mutableStateOf(NetInfo.snapshot(ctx)) }
    var pub by remember { mutableStateOf<Map<String, String>?>(null) }
    val devices by ScanState.devices.collectAsState()
    val alerts by Inventory.alerts.collectAsState()
    val appVisible by com.aligap.lantoolkit.ui.rememberAppInForeground()
    LaunchedEffect(Unit) { Inventory.load(ctx) }
    LaunchedEffect(appVisible) {
        if (!appVisible) return@LaunchedEffect
        while (true) { net = withContext(Dispatchers.IO) { NetInfo.snapshot(ctx) }; delay(3000) }
    }
    LaunchedEffect(net.connected) { pub = runCatching { NetInfo.publicIp() }.getOrNull() }
    TopLevelScaffold(stringResource(R.string.app_name)) {
        PermissionGate(wifiPermissions(), stringResource(R.string.perm_wifi)) {}
        MetalCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(if (net.transport == "Wi-Fi") Icons.Filled.Wifi else if (net.connected) Icons.Filled.SettingsEthernet else Icons.Filled.WifiOff, size = 52.dp)
                Gap(14.dp)
                Column(Modifier.weight(1f)) {
                    Text(net.ssid ?: if (net.connected) net.transport else stringResource(R.string.home_not_connected), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(net.frequency?.let { "${WifiChannels.band(it)} · ch ${WifiChannels.channel(it)}" }, net.linkSpeed?.let { "$it Mbps" }, net.rssi?.let { "$it dBm" }).joinToString("  ·  ").ifBlank { net.transport },
                        color = Mtf.Accent, style = MaterialTheme.typography.bodyMedium)
                }
                net.rssi?.let { SignalBars(it) }
            }
            VGap(10.dp)
            KeyValue(stringResource(R.string.ip_address), net.ip?.let { "$it/${net.prefix}" })
            KeyValue(stringResource(R.string.gateway), net.gateway)
            KeyValue("DNS", net.dns.joinToString(", ").ifBlank { null })
            KeyValue(stringResource(R.string.home_public_ip), pub?.get("Public IP") ?: "…")
            pub?.get("ISP")?.let { KeyValue("ISP", it) }
        }
        HomeDashboard(net, pub)
        SectionTitle(stringResource(R.string.home_quick))
        val quick = listOf(
            Triple(R.string.t_scan, Icons.Filled.Radar) { nav.top("devices") },
            Triple(R.string.t_wifi, Icons.Filled.WifiFind) { nav.tool("wifi") },
            Triple(R.string.t_netspeed, Icons.Filled.Speed) { nav.tool("netspeed") },
            Triple(R.string.t_latency, Icons.Filled.NetworkPing) { nav.tool("latency") },
            Triple(R.string.t_ports, Icons.Filled.Lan) { nav.tool("ports", net.gateway) },
            Triple(R.string.home_router, Icons.Filled.Router) { nav.tool("web", net.gateway?.let { "http://$it" }) },
        )
        quick.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { (label, icon, action) ->
                    MetalCard(Modifier.weight(1f).padding(vertical = 5.dp), onClick = action, padding = 12.dp) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            IconBadge(icon); VGap(6.dp)
                            Text(stringResource(label), style = MaterialTheme.typography.labelMedium, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        }
                    }
                }
            }
        }
        SectionTitle(stringResource(R.string.home_status))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard(stringResource(R.string.home_devices), devices.size.toString(), Icons.Filled.Devices, Modifier.weight(1f)) { nav.top("devices") }
            StatCard(stringResource(R.string.home_alerts), alerts.size.toString(), Icons.Filled.NotificationsActive, Modifier.weight(1f)) { nav.top("security") }
        }
        SectionTitle(stringResource(R.string.home_categories))
        Category.entries.forEach { c ->
            ListRow(stringResource(c.title), TOOLS.filter { it.cat == c }.joinToString(" · ") { ctx.getString(it.title) }, leading = { IconBadge(c.icon, size = 38.dp) }) {
                ToolsFilter.category.value = c; nav.top("tools")
            }
        }
    }
}

@Composable
fun SignalBars(rssi: Int) {
    val level = when { rssi >= -55 -> 4; rssi >= -65 -> 3; rssi >= -75 -> 2; rssi >= -85 -> 1; else -> 0 }
    Row(verticalAlignment = Alignment.Bottom) {
        (1..4).forEach { i ->
            Box(Modifier.padding(horizontal = 1.5.dp).width(6.dp).height((6 + i * 5).dp)
                .background(if (i <= level) Mtf.Accent else Color(0xFF2A2C31), androidx.compose.foundation.shape.RoundedCornerShape(2.dp)))
        }
    }
}

@Composable
fun StatCard(label: String, value: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    MetalCard(modifier, onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = Mtf.Accent); Gap(10.dp)
            Column { Text(value, style = MaterialTheme.typography.headlineSmall); Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

// ---------------------------------------------------------------- Tools list + search

object ToolsFilter { val category = MutableStateFlow<Category?>(null) }

@Composable
fun ToolsScreen() {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    var q by remember { mutableStateOf("") }
    val cat by ToolsFilter.category.collectAsState()
    TopLevelScaffold(stringResource(R.string.nav_tools)) {
        Field(q, { q = it }, stringResource(R.string.search_tools), placeholder = stringResource(R.string.search_hint))
        Row(Modifier.fillMaxWidth().horizontalScrollCompat(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(stringResource(R.string.all), cat == null, { ToolsFilter.category.value = null })
            Category.entries.forEach { c -> Chip(stringResource(c.title), cat == c, { ToolsFilter.category.value = if (cat == c) null else c }) }
        }
        val terms = q.trim().lowercase().split(" ").filter { it.isNotEmpty() }
        val list = TOOLS.filter { t -> (cat == null || t.cat == cat) && terms.all { term -> (ctx.getString(t.title) + " " + ctx.getString(t.desc) + " " + t.keywords).lowercase().contains(term) } }
        if (list.isEmpty()) Note(stringResource(R.string.no_results))
        Category.entries.forEach { c ->
            val items = list.filter { it.cat == c }
            if (items.isNotEmpty()) {
                SectionTitle(stringResource(c.title))
                items.forEach { t -> ListRow(stringResource(t.title), stringResource(t.desc), leading = { IconBadge(t.icon, size = 38.dp) }, trailing = { Icon(Icons.Filled.ChevronRight, null, tint = Mtf.Highlight) }) { nav.tool(t.id) } }
            }
        }
    }
}

@Composable
fun Modifier.horizontalScrollCompat() = this.horizontalScroll(androidx.compose.foundation.rememberScrollState())

// ---------------------------------------------------------------- Devices

@Composable
fun DevicesScreen(standalone: Boolean = false) {
    DisposableEffect(Unit) { onDispose { ScanState.stop() } }
    val nav = LocalNav.current
    val body: @Composable ColumnScope.() -> Unit = { DevicesContent() }
    if (standalone) ToolScaffold(stringResource(R.string.t_scan), nav::back, content = body) else TopLevelScaffold(stringResource(R.string.nav_devices), content = body)
}

@Composable
fun ColumnScope.DevicesContent() {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val devices by ScanState.devices.collectAsState()
    val progress by ScanState.progress.collectAsState()
    val err by ScanState.error.collectAsState()
    val inventory by Inventory.devices.collectAsState()
    var range by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    var showInv by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { Inventory.load(ctx); if (devices.isEmpty() && progress == null) ScanState.start(ctx) }
    val net = remember { NetInfo.snapshot(ctx) }
    Field(range, { range = it }, stringResource(R.string.scan_range), placeholder = net.ip?.let { "${Ip.hosts(it, net.prefix).first()}-${Ip.hosts(it, net.prefix).last().substringAfterLast('.')}  (auto)" })
    ButtonRow {
        if (progress == null) MetalButton(stringResource(R.string.scan), { ScanState.start(ctx, range) }, icon = Icons.Filled.Radar)
        else MetalButton(stringResource(R.string.stop), { ScanState.stop() }, icon = Icons.Filled.Stop, danger = true)
        Chip(stringResource(R.string.live_scan), !showInv, { showInv = false })
        Chip(stringResource(R.string.inventory) + " (${inventory.size})", showInv, { showInv = true })
    }
    progress?.let { Progress(it) }
    ErrorText(err)
    SavedServersSection()
    Field(filter, { filter = it }, stringResource(R.string.filter))
    val f = filter.lowercase()
    if (!showInv) {
        Note(stringResource(R.string.devices_found, devices.size) + if (android.os.Build.VERSION.SDK_INT >= 29) "  ·  " + stringResource(R.string.arp_blocked_short) else "")
        devices.filter { f.isEmpty() || listOfNotNull(it.ip, it.displayName, it.vendor, it.mac, it.hostname).any { s -> s.lowercase().contains(f) } }.forEach { d ->
            ListRow(d.displayName + if (d.isSelf) "  (" + stringResource(R.string.this_device) + ")" else if (d.isGateway) "  (" + stringResource(R.string.gateway) + ")" else "",
                listOfNotNull(d.ip, d.mac, d.vendor, d.latencyMs?.let { "%.0f ms".format(it) }).joinToString("  ·  "),
                leading = { IconBadge(kindIcon(d.kind), size = 38.dp) }, trailing = { Row(verticalAlignment = Alignment.CenterVertically) { if (d.airplay) TagPill(stringResource(R.string.ap_badge)); Icon(Icons.Filled.ChevronRight, null, tint = Mtf.Highlight) } }) { nav.device(d.ip) }
        }
    } else {
        ButtonRow {
            MetalOutlinedButton(stringResource(R.string.trust_all), { Inventory.trustAll(ctx) }, icon = Icons.Filled.Verified)
            MetalOutlinedButton(stringResource(R.string.export_csv), { ctx.startActivity(Inventory.shareIntent(ctx, Inventory.exportFile(ctx, true), "text/csv")) }, icon = Icons.Filled.IosShare)
        }
        inventory.filter { f.isEmpty() || listOfNotNull(it.ip, it.name, it.vendor, it.mac, it.label).any { s -> s.lowercase().contains(f) } }.forEach { d -> InventoryRow(d) }
    }
}

fun kindIcon(kind: String): ImageVector = when (kind) {
    "router" -> Icons.Filled.Router; "phone" -> Icons.Filled.Smartphone; "printer" -> Icons.Filled.Print; "tv" -> Icons.Filled.Tv
    "camera" -> Icons.Filled.Videocam; "computer" -> Icons.Filled.Computer; else -> Icons.Filled.DeviceUnknown
}

@Composable
fun InventoryRow(d: KnownDevice) {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val df = remember { java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US) }
    ListRow((d.label ?: d.name), listOfNotNull(d.ip, d.mac, d.vendor, stringResource(R.string.last_seen) + " " + df.format(java.util.Date(d.lastSeen))).joinToString("  ·  "),
        leading = { IconBadge(kindIcon(d.kind), size = 38.dp, brush = if (d.trusted) BlueGlossBrush else androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0xFF8E3434), Color(0xFF3A1010)))) },
        trailing = { TextButton({ Inventory.setTrusted(ctx, d.key, !d.trusted) }) { Text(stringResource(if (d.trusted) R.string.trusted else R.string.unknown), color = if (d.trusted) Mtf.Ok else Mtf.Warn) } }) { nav.device(d.ip) }
}

@Composable
fun DeviceDetailScreen(ip: String) {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val devices by ScanState.devices.collectAsState()
    val inv by Inventory.devices.collectAsState()
    val d = devices.firstOrNull { it.ip == ip }
    val k = inv.firstOrNull { it.ip == ip }
    var label by remember(k?.key) { mutableStateOf(k?.label ?: "") }
    ToolScaffold(d?.displayName ?: k?.name ?: ip, nav::back) {
        MetalCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) { IconBadge(kindIcon(d?.kind ?: k?.kind ?: "device"), size = 52.dp); Gap(12.dp)
                Column { Text(d?.displayName ?: k?.name ?: ip, style = MaterialTheme.typography.titleLarge); Text(ip, color = Mtf.Accent); if (d?.airplay == true) TagPill(stringResource(R.string.ap_badge)) } }
            VGap()
            KeyValue("MAC", d?.mac ?: k?.mac ?: stringResource(R.string.mac_unavailable))
            KeyValue(stringResource(R.string.vendor), d?.vendor ?: k?.vendor)
            KeyValue(stringResource(R.string.hostname), d?.hostname)
            KeyValue("mDNS", d?.mdnsName); KeyValue("NetBIOS", d?.netbios); KeyValue("UPnP", listOfNotNull(d?.upnpName, d?.model).joinToString(" · ").ifBlank { null })
            KeyValue(stringResource(R.string.latency), d?.latencyMs?.let { "%.1f ms".format(it) })
            KeyValue(stringResource(R.string.found_via), d?.sources?.joinToString(", "))
            KeyValue(stringResource(R.string.open_ports), (d?.openPorts?.joinToString(", ") ?: k?.ports)?.ifBlank { null })
            if (!d?.services.isNullOrEmpty()) { VGap(4.dp); Text(stringResource(R.string.services), color = Mtf.Accent, style = MaterialTheme.typography.labelLarge); d!!.services.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) } }
        }
        if (k != null) {
            SectionTitle(stringResource(R.string.inventory))
            MetalCard(Modifier.fillMaxWidth()) {
                SwitchRow(stringResource(R.string.trusted_device), k.trusted, { Inventory.setTrusted(ctx, k.key, it) })
                Field(label, { label = it }, stringResource(R.string.label))
                ButtonRow { MetalOutlinedButton(stringResource(R.string.save), { Inventory.setLabel(ctx, k.key, label); toast(ctx, ctx.getString(R.string.saved)) }); MetalOutlinedButton(stringResource(R.string.forget), { Inventory.remove(ctx, k.key); nav.back() }) }
            }
        }
        SectionTitle(stringResource(R.string.actions))
        val acts = listOf(
            Triple(R.string.t_ping, Icons.Filled.NetworkPing) { nav.tool("ping", ip) },
            Triple(R.string.t_ports, Icons.Filled.Lan) { nav.tool("ports", ip) },
            Triple(R.string.t_web, Icons.Filled.Language) { nav.tool("web", "http://$ip") },
            Triple(R.string.t_trace, Icons.Filled.Route) { nav.tool("trace", ip) },
            Triple(R.string.t_ssh, Icons.Filled.Terminal) { nav.tool("ssh", ip) },
            Triple(R.string.t_telnet, Icons.Filled.Keyboard) { nav.tool("telnet", ip) },
            Triple(R.string.t_vnc, Icons.Filled.DesktopWindows) { nav.tool("vnc", ip) },
            Triple(R.string.t_rdp, Icons.Filled.DesktopMac) { nav.tool("rdp", ip) },
            Triple(R.string.t_smb, Icons.Filled.FolderShared) { nav.tool("smb", ip) },
            Triple(R.string.t_snmp, Icons.Filled.Router) { nav.tool("snmp", ip) },
            Triple(R.string.t_wol, Icons.Filled.PowerSettingsNew) { nav.tool("wol", ip, d?.mac ?: k?.mac) },
            Triple(R.string.t_rtsp, Icons.Filled.LiveTv) { nav.tool("rtsp", "rtsp://$ip:554/") },
            Triple(R.string.copy_ip, Icons.Filled.ContentCopy) { copy(ctx, ip) },
        )
        acts.chunked(2).forEach { row -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { (l, i, a) -> MetalOutlinedButton(stringResource(l), a, Modifier.weight(1f).padding(vertical = 3.dp), i) }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        } }
    }
}

// ---------------------------------------------------------------- Security

@Composable
fun SecurityScreen(standalone: Boolean = false) {
    DisposableEffect(Unit) { onDispose { ScanState.stop() } }
    val nav = LocalNav.current
    val body: @Composable ColumnScope.() -> Unit = { SecurityContent() }
    if (standalone) ToolScaffold(stringResource(R.string.t_monitor), nav::back, content = body) else TopLevelScaffold(stringResource(R.string.nav_security), content = body)
}

@Composable
fun ColumnScope.SecurityContent() {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val alerts by Inventory.alerts.collectAsState()
    val inv by Inventory.devices.collectAsState()
    val progress by ScanState.progress.collectAsState()
    var monitor by remember { mutableStateOf(Prefs.bool(ctx, "monitor", false)) }
    var interval by remember { mutableStateOf(Prefs.int(ctx, "monitor_min", 30)) }
    val monitorGate = com.aligap.lantoolkit.ui.rememberNotificationGate()
    LaunchedEffect(Unit) { Inventory.load(ctx) }
    MetalCard(Modifier.fillMaxWidth()) {
        SwitchRow(stringResource(R.string.sec_monitor), monitor, { on ->
            monitor = on; Prefs.putBool(ctx, "monitor", on)
            if (on) { monitorGate { MonitorWorker.schedule(ctx, interval) } } else MonitorWorker.cancel(ctx)
        }, stringResource(R.string.sec_monitor_desc))
        Dropdown(stringResource(R.string.sec_interval), listOf(15, 30, 60, 180, 360), interval, { interval = it; Prefs.putInt(ctx, "monitor_min", it); if (monitor) MonitorWorker.schedule(ctx, it) }, { "$it min" })
        ButtonRow {
            MetalButton(stringResource(R.string.sec_scan_now), { ScanState.start(ctx) }, icon = Icons.Filled.Radar, enabled = progress == null)
            MetalOutlinedButton(stringResource(R.string.trust_all), { Inventory.trustAll(ctx) }, icon = Icons.Filled.Verified)
        }
        progress?.let { Progress(it) }
    }
    SectionTitle(stringResource(R.string.sec_checks))
    ListRow(stringResource(R.string.t_audit), stringResource(R.string.d_audit), leading = { IconBadge(Icons.Filled.GppMaybe, size = 38.dp) }) { nav.tool("audit") }
    ListRow(stringResource(R.string.t_arp), stringResource(R.string.d_arp), leading = { IconBadge(Icons.Filled.Security, size = 38.dp) }) { nav.tool("arp") }
    SectionTitle(stringResource(R.string.sec_export))
    ButtonRow {
        MetalOutlinedButton(stringResource(R.string.export_csv), { ctx.startActivity(Inventory.shareIntent(ctx, Inventory.exportFile(ctx, true), "text/csv")) }, icon = Icons.Filled.IosShare)
        MetalOutlinedButton(stringResource(R.string.export_json), { ctx.startActivity(Inventory.shareIntent(ctx, Inventory.exportFile(ctx, false), "application/json")) }, icon = Icons.Filled.DataObject)
    }
    SectionTitle(stringResource(R.string.home_alerts) + " (${alerts.size})")
    if (alerts.isEmpty()) Note(stringResource(R.string.sec_no_alerts))
    alerts.reversed().take(50).forEach { a -> MetalCard(Modifier.fillMaxWidth().padding(vertical = 3.dp), padding = 10.dp) { Text(a, style = MaterialTheme.typography.bodySmall) } }
    if (alerts.isNotEmpty()) TextButton({ Inventory.clearAlerts(ctx) }) { Text(stringResource(R.string.clear)) }
    SectionTitle(stringResource(R.string.inventory) + " (${inv.size})")
    val untrusted = inv.filter { !it.trusted }
    if (untrusted.isNotEmpty()) { Text(stringResource(R.string.sec_unknown_devices, untrusted.size), color = Mtf.Warn); untrusted.forEach { InventoryRow(it) } }
    inv.filter { it.trusted }.forEach { InventoryRow(it) }
}

@Composable
fun AuditScreen(args: ToolArgs) {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val t = rememberTask()
    var target by remember { mutableStateOf(args.host ?: "") }
    val findings = remember { mutableStateListOf<String>() }
    var prog by remember { mutableStateOf(0f) }
    ToolScaffold(stringResource(R.string.t_audit), nav::back) {
        Note(stringResource(R.string.audit_note))
        Field(target, { target = it }, stringResource(R.string.audit_target), placeholder = stringResource(R.string.audit_target_hint))
        ButtonRow {
            if (!t.running) MetalButton(stringResource(R.string.start), {
                findings.clear()
                t.run {
                    val hosts = if (target.isNotBlank()) Ip.parseRange(target) else ScanState.devices.value.map { it.ip }.ifEmpty {
                        LanScanner.scan(ctx, localHosts(ctx), 600) { _, _ -> }.map { it.ip } }
                    var risky = 0
                    hosts.forEachIndexed { i, h ->
                        prog = i.toFloat() / hosts.size
                        val open = Ports.tcpScan(h, Ports.RISKY.keys.filter { it != 1900 && it != 161 }, 900, false, 32) { _, _ -> }
                        val udp = listOf(161, 1900).mapNotNull { Ports.udpProbe(h, it, 900) }
                        (open + udp).forEach { r -> risky++; findings += "⚠ $h  ${r.proto.uppercase()} ${r.port} (${r.service}) — ${Ports.RISKY[r.port]}" }
                        if (udp.any { it.port == 161 }) findings += "   ↳ $h answers SNMP with community \"public\" — change the default community."
                    }
                    prog = 1f
                    findings += if (risky == 0) "✔ No risky open ports found on ${hosts.size} host(s)." else "Found $risky risky service(s) on ${hosts.size} host(s)."
                }
            }, icon = Icons.Filled.PlayArrow) else MetalButton(stringResource(R.string.stop), { t.cancel() }, danger = true)
        }
        if (t.running) Progress(prog)
        ErrorText(t.error)
        findings.forEach { f -> MetalCard(Modifier.fillMaxWidth().padding(vertical = 3.dp), padding = 10.dp) { Text(f, style = MaterialTheme.typography.bodySmall, color = if (f.startsWith("⚠")) Mtf.Warn else if (f.startsWith("✔")) Mtf.Ok else Color.Unspecified) } }
    }
}

@Composable
fun ArpCheckScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val t = rememberTask()
    var res by remember { mutableStateOf<Security.Check?>(null) }
    ToolScaffold(stringResource(R.string.t_arp), nav::back) {
        Note(stringResource(R.string.arp_note))
        ButtonRow {
            MetalButton(stringResource(R.string.start), { t.run { res = Security.arpCheck(ctx) } }, icon = Icons.Filled.Security, enabled = !t.running)
            MetalOutlinedButton(stringResource(R.string.reset_baseline), { Security.resetBaseline(ctx); toast(ctx, ctx.getString(R.string.done)) })
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        res?.let { r ->
            MetalCard(Modifier.fillMaxWidth()) {
                Text(r.summary, style = MaterialTheme.typography.titleMedium, color = if (r.danger) Mtf.Danger else Mtf.Ok)
                VGap(); r.details.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp)) }
            }
        }
    }
}

// ---------------------------------------------------------------- Settings

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    var lang by remember { mutableStateOf(Prefs.get(ctx, "lang", "en")) }
    var timeout by remember { mutableStateOf(Prefs.int(ctx, "timeout", 700)) }
    TopLevelScaffold(stringResource(R.string.nav_settings)) {
        SectionTitle(stringResource(R.string.set_language))
        MetalCard(Modifier.fillMaxWidth()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("en" to "English", "fa" to "فارسی", "system" to stringResource(R.string.lang_system)).forEach { (code, name) ->
                    Chip(name, lang == code, {
                        lang = code; Prefs.put(ctx, "lang", code)
                        AppCompatDelegate.setApplicationLocales(if (code == "system") LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(code))
                    })
                }
            }
        }
        SectionTitle(stringResource(R.string.set_scanning))
        MetalCard(Modifier.fillMaxWidth()) {
            Dropdown(stringResource(R.string.set_timeout), listOf(300, 500, 700, 1000, 1500, 2500), timeout, { timeout = it; Prefs.putInt(ctx, "timeout", it) }, { "$it ms" })
            Note(stringResource(R.string.set_timeout_note))
        }
        NotificationSettingsEntry()
        com.aligap.lantoolkit.ui.UpdateSettings()
        com.aligap.lantoolkit.ui.WhatsNewSettings()
        SectionTitle(stringResource(R.string.set_about))
        MetalCard(Modifier.fillMaxWidth()) {
            KeyValue(stringResource(R.string.version), BuildConfig.VERSION_NAME)
            KeyValue(stringResource(R.string.set_theme), "AMOLED · Metallic · MTF Blue #1986E3")
            KeyValue("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            KeyValue(stringResource(R.string.device), "${Build.MANUFACTURER} ${Build.MODEL}")
            VGap(); Note(stringResource(R.string.set_limits))
            Note("Open source libraries: dnsjava, JSch (mwiede), Apache Commons Net, jcifs-ng, Eclipse Paho MQTT, NanoHTTPD, OkHttp, AndroidX Media3, Vazirmatn font (OFL), IEEE OUI database.")
        }
    }
}

/** Settings entry shown while notifications are off (Android 13+ permission or the user disabled them): opens the app's notification settings. */
@Composable
fun NotificationSettingsEntry() {
    val ctx = LocalContext.current
    var enabled by remember { mutableStateOf(com.aligap.lantoolkit.ui.NotifPermission.granted(ctx)) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) enabled = com.aligap.lantoolkit.ui.NotifPermission.granted(ctx) }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    if (enabled) return
    SectionTitle(stringResource(R.string.set_notifications))
    MetalCard(Modifier.fillMaxWidth(), onClick = { com.aligap.lantoolkit.ui.NotifPermission.openSettings(ctx) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(Icons.Filled.NotificationsOff, size = 38.dp); Gap(12.dp)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.set_enable_notifications), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.set_enable_notifications_sub), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Filled.ChevronRight, null, tint = Mtf.Highlight)
        }
    }
}
