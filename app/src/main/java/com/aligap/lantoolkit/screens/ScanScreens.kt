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

@Composable
fun PortScanScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: NetInfo.snapshot(ctx).gateway ?: "") }
    var preset by remember { mutableStateOf("common") }
    var custom by remember { mutableStateOf("1-1024") }
    var timeout by remember { mutableStateOf("600") }
    var banners by remember { mutableStateOf(true) }
    var udp by remember { mutableStateOf(true) }
    val results = remember { mutableStateListOf<Ports.Result>() }
    var done by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(1) }
    ToolScaffold(stringResource(R.string.t_ports), nav::back) {
        Field(host, { host = it }, stringResource(R.string.host))
        ButtonRow { listOf("common" to stringResource(R.string.ports_common), "1-1024" to "1–1024", "all" to "1–65535", "custom" to stringResource(R.string.custom)).forEach { (k, l) -> Chip(l, preset == k, { preset = k }) } }
        if (preset == "custom") Field(custom, { custom = it }, stringResource(R.string.ports_spec), placeholder = "22,80,443,8000-8100")
        Field(timeout, { timeout = it }, stringResource(R.string.timeout_ms), number = true)
        SwitchRow(stringResource(R.string.grab_banners), banners, { banners = it })
        SwitchRow(stringResource(R.string.udp_probes), udp, { udp = it }, "DNS, NTP, NetBIOS, SNMP, SSDP, mDNS, CoAP, TFTP, IKE, WS-Discovery, LLMNR")
        ButtonRow {
            if (!t.running) MetalButton(stringResource(R.string.start), {
                results.clear(); done = 0
                t.run {
                    val ports = when (preset) { "common" -> Ports.COMMON; "1-1024" -> (1..1024).toList(); "all" -> (1..65535).toList(); else -> Ports.parsePorts(custom) }
                    total = ports.size + if (udp) Ports.UDP_PROBES.size else 0
                    Ports.tcpScan(host.trim(), ports, timeout.toIntOrNull() ?: 600, banners, if (ports.size > 2000) 256 else 128) { n, r -> done = n; if (r != null) results += r }
                    if (udp) Ports.UDP_PROBES.keys.forEach { p -> Ports.udpProbe(host.trim(), p, 1200)?.let { results += it }; done++ }
                }
            }, icon = Icons.Filled.PlayArrow) else MetalButton(stringResource(R.string.stop), { t.cancel() }, danger = true)
        }
        if (t.running) Progress(done.toFloat() / total)
        ErrorText(t.error)
        Note(stringResource(R.string.open_found, results.size) + if (t.running) "  ($done/$total)" else "")
        results.sortedWith(compareBy({ it.proto }, { it.port })).forEach { r ->
            val risk = Ports.RISKY[r.port]
            ListRow("${r.port}/${r.proto}  ${r.service}", listOfNotNull(r.banner, risk?.let { "⚠ $it" }).joinToString("\n").ifBlank { null },
                leading = { IconBadge(if (risk != null) Icons.Filled.GppMaybe else Icons.Filled.Lan, size = 34.dp) }) {
                when (r.port) {
                    80, 8080, 8000, 8081, 8888, 81, 5000, 8123, 3000, 9000 -> nav.tool("web", "http://${host.trim()}:${r.port}")
                    443, 8443, 5001 -> nav.tool("web", "https://${host.trim()}:${r.port}")
                    22 -> nav.tool("ssh", host.trim()); 23 -> nav.tool("telnet", host.trim()); 5900, 5901 -> nav.tool("vnc", host.trim(), r.port.toString())
                    445, 139 -> nav.tool("smb", host.trim()); 21 -> nav.tool("ftp", host.trim()); 554 -> nav.tool("rtsp", "rtsp://${host.trim()}:554/")
                    1883 -> nav.tool("mqtt", host.trim()); 161 -> nav.tool("snmp", host.trim()); 3389 -> nav.tool("rdp", host.trim())
                }
            }
        }
    }
}

@Composable
fun TracerouteScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: "8.8.8.8") }
    var maxHops by remember { mutableStateOf("30") }
    val hops = remember { mutableStateListOf<Ping.Hop>() }
    ToolScaffold(stringResource(R.string.t_trace), nav::back) {
        Field(host, { host = it }, stringResource(R.string.host))
        Field(maxHops, { maxHops = it }, stringResource(R.string.max_hops), number = true)
        ButtonRow {
            if (!t.running) MetalButton(stringResource(R.string.start), { hops.clear(); t.run { Ping.traceroute(host.trim(), maxHops.toIntOrNull() ?: 30, { hops += it }, { !t.running }) } }, icon = Icons.Filled.PlayArrow)
            else MetalButton(stringResource(R.string.stop), { t.cancel() }, danger = true)
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        hops.forEach { h ->
            ListRow("${h.ttl}.  ${h.ip ?: "*"}", listOfNotNull(h.host, h.ms?.let { "%.1f ms".format(it) }, if (h.reached) "destination" else null).joinToString("  ·  ").ifBlank { "no reply" },
                leading = { IconBadge(if (h.reached) Icons.Filled.Flag else Icons.Filled.Route, size = 32.dp) })
        }
        Note(stringResource(R.string.trace_note))
    }
}

@Composable
fun DnsScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    val net = remember { NetInfo.snapshot(ctx) }
    var name by remember { mutableStateOf(args.host ?: "google.com") }
    var type by remember { mutableStateOf("A") }
    var server by remember { mutableStateOf(net.dns.firstOrNull { it.contains('.') } ?: "1.1.1.1") }
    var tcp by remember { mutableStateOf(false) }
    var out by remember { mutableStateOf("") }
    ToolScaffold(stringResource(R.string.t_dns), nav::back) {
        Field(name, { name = it }, stringResource(R.string.dns_name))
        Row(Modifier.horizontalScrollCompat(), horizontalArrangement = Arrangement.spacedBy(6.dp)) { DnsTool.TYPES.forEach { ty -> Chip(ty, type == ty, { type = ty }) } }
        VGap()
        Field(server, { server = it }, stringResource(R.string.dns_server))
        ButtonRow { (net.dns.filter { it.contains('.') } + listOfNotNull(net.gateway) + listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")).distinct().forEach { s -> Chip(s, server == s, { server = s }) } }
        SwitchRow("TCP", tcp, { tcp = it })
        ButtonRow {
            MetalButton(stringResource(R.string.lookup), { t.run { out = if (type == "ALL") "" else DnsTool.lookup(name, type, server.trim(), tcp) } }, icon = Icons.Filled.Search, enabled = !t.running)
            MetalOutlinedButton(stringResource(R.string.dns_all_types), { t.run { out = ""; for (ty in DnsTool.TYPES.filter { it != "ANY" && it != "PTR" }) { out += "===== $ty =====\n" + runCatching { DnsTool.lookup(name, ty, server.trim(), tcp) }.getOrElse { "error: ${it.message}\n" } + "\n" } } }, enabled = !t.running)
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        OutputBox(out)
    }
}

@Composable
fun WhoisScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val t = rememberTask()
    var q by remember { mutableStateOf(args.host ?: "") }
    var out by remember { mutableStateOf("") }
    ToolScaffold(stringResource(R.string.t_whois), nav::back) {
        Field(q, { q = it }, stringResource(R.string.whois_query), placeholder = "example.com / 8.8.8.8")
        ButtonRow { MetalButton(stringResource(R.string.lookup), { t.run { out = Whois.query(q.trim()) } }, icon = Icons.Filled.Search, enabled = !t.running && q.isNotBlank()) }
        if (t.running) Progress(null)
        ErrorText(t.error)
        OutputBox(out)
    }
}

@Composable
fun SnmpScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: NetInfo.snapshot(ctx).gateway ?: "") }
    var community by remember { mutableStateOf("public") }
    var version by remember { mutableStateOf("v2c") }
    var oid by remember { mutableStateOf("1.3.6.1.2.1.1") }
    var port by remember { mutableStateOf("161") }
    val rows = remember { mutableStateListOf<Snmp.VarBind>() }
    ToolScaffold(stringResource(R.string.t_snmp), nav::back) {
        Field(host, { host = it }, stringResource(R.string.host))
        Row { Field(community, { community = it }, "Community", Modifier.weight(1f)); Gap(); Field(port, { port = it }, stringResource(R.string.port), Modifier.weight(0.5f), number = true) }
        ButtonRow { Chip("v1", version == "v1", { version = "v1" }); Chip("v2c", version == "v2c", { version = "v2c" }) }
        Field(oid, { oid = it }, "OID")
        Dropdown(stringResource(R.string.presets), Snmp.PRESETS, Snmp.PRESETS.firstOrNull { it.first == oid } ?: Snmp.PRESETS[0], { oid = it.first }, { it.second })
        val v = if (version == "v1") 0 else 1
        ButtonRow {
            MetalButton("GET", { rows.clear(); t.run { rows += Snmp.request(host.trim(), port.toIntOrNull() ?: 161, v, community, 0xA0, listOf(oid.trim())) } }, enabled = !t.running)
            MetalButton("GET-NEXT", { rows.clear(); t.run { rows += Snmp.request(host.trim(), port.toIntOrNull() ?: 161, v, community, 0xA1, listOf(oid.trim())) } }, enabled = !t.running)
            if (!t.running) MetalButton("WALK", { rows.clear(); t.run { Snmp.walk(host.trim(), port.toIntOrNull() ?: 161, v, community, oid.trim(), 5000, { rows += it }, { !t.running }) } })
            else MetalButton(stringResource(R.string.stop), { t.cancel() }, danger = true)
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        Note(stringResource(R.string.found_n, rows.size))
        if (rows.isNotEmpty()) OutputBox(rows.joinToString("\n") { "${it.oid} = ${it.type}: ${it.value}" })
    }
}

@Composable
fun NetInfoScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    var net by remember { mutableStateOf(NetInfo.snapshot(ctx)) }
    var pub by remember { mutableStateOf<Map<String, String>?>(null) }
    val ifaces = remember { NetInfo.interfaces() }
    LaunchedEffect(Unit) { pub = NetInfo.publicIp() }
    ToolScaffold(stringResource(R.string.t_netinfo), nav::back, actions = { IconButton({ net = NetInfo.snapshot(ctx) }) { Icon(Icons.Filled.Refresh, null) } }) {
        PermissionGate(wifiPermissions(), stringResource(R.string.perm_wifi)) {}
        SectionTitle(stringResource(R.string.local_network))
        MetalCard(Modifier.fillMaxWidth()) {
            KeyValue(stringResource(R.string.connection), net.transport)
            KeyValue("SSID", net.ssid); KeyValue("BSSID", net.bssid?.let { "$it  ${Oui.vendor(ctx, it) ?: ""}" })
            KeyValue(stringResource(R.string.ip_address), net.ip); KeyValue(stringResource(R.string.netmask), "/${net.prefix}  (${Ip.prefixToMask(net.prefix)})")
            net.ip?.let { KeyValue("Broadcast", Ip.broadcast(it, net.prefix)) }
            KeyValue(stringResource(R.string.gateway), net.gateway); KeyValue("DHCP server", net.dhcpServer)
            KeyValue("DNS", net.dns.joinToString("\n").ifBlank { null }); KeyValue("Private DNS", net.privateDns); KeyValue(stringResource(R.string.domain), net.domain)
            KeyValue("Interface", net.iface); KeyValue("MTU", net.mtu?.toString())
            KeyValue("IPv6", net.ipv6.joinToString("\n").ifBlank { null })
        }
        if (net.transport == "Wi-Fi") {
            SectionTitle("Wi-Fi")
            MetalCard(Modifier.fillMaxWidth()) {
                KeyValue(stringResource(R.string.signal), net.rssi?.let { "$it dBm" }); KeyValue(stringResource(R.string.link_speed), net.linkSpeed?.let { "$it Mbps" })
                KeyValue("TX / RX", if (net.txSpeed != null) "${net.txSpeed} / ${net.rxSpeed} Mbps" else null)
                KeyValue(stringResource(R.string.frequency), net.frequency?.let { "$it MHz · ${WifiChannels.band(it)} · ch ${WifiChannels.channel(it)}" })
                KeyValue(stringResource(R.string.standard), net.wifiStandard)
            }
        }
        SectionTitle(stringResource(R.string.internet))
        MetalCard(Modifier.fillMaxWidth()) { if (pub == null) Progress(null) else pub!!.forEach { (k, v) -> KeyValue(k, v) } }
        SectionTitle(stringResource(R.string.interfaces))
        ifaces.forEach { i -> ListRow("${i.name}  ${if (i.up) "UP" else "down"}", listOfNotNull(i.mac?.let { "MAC $it" }, "MTU ${i.mtu}", i.addrs.joinToString("\n").ifBlank { null }).joinToString("\n")) }
    }
}
