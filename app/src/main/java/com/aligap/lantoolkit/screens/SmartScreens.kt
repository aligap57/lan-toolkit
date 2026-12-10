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
import kotlin.concurrent.thread

@Composable
fun MqttScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: "") }
    var port by remember { mutableStateOf("1883") }
    var tls by remember { mutableStateOf(false) }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var subTopic by remember { mutableStateOf("#") }
    var pubTopic by remember { mutableStateOf("lantoolkit/test") }
    var payload by remember { mutableStateOf("hello") }
    var qos by remember { mutableStateOf(0) }
    var retain by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val kept by com.aligap.lantoolkit.data.KeptSessions.others.collectAsState()
    val ms = remember(kept) { kept.filterIsInstance<com.aligap.lantoolkit.data.MqttSession>().lastOrNull() }
    val client = ms?.mqtt
    val log = ms?.log?.collectAsState()?.value ?: emptyList()
    ToolScaffold(stringResource(R.string.t_mqtt), nav::back) {
        if (client == null) {
            Row { Field(host, { host = it }, "Broker", Modifier.weight(1f)); Gap(); Field(port, { port = it }, stringResource(R.string.port), Modifier.weight(0.4f), number = true) }
            SwitchRow("TLS (ssl://)", tls, { tls = it; port = if (it) "8883" else "1883" })
            Field(user, { user = it }, stringResource(R.string.username)); Field(pass, { pass = it }, stringResource(R.string.password), password = true)
            Field(clientId, { clientId = it }, "Client ID", placeholder = "auto")
            ButtonRow { MetalButton(stringResource(R.string.connect), { t.run {
                val ns = com.aligap.lantoolkit.data.MqttSession(host.trim(), port.toIntOrNull() ?: 1883)
                ns.mqtt = Mqtt(host.trim(), port.toIntOrNull() ?: 1883, tls, clientId, user, pass) { ns.event(it) }
                com.aligap.lantoolkit.data.KeptSessions.add(ctx.applicationContext, ns)
            } }, icon = Icons.Filled.Link, enabled = !t.running && host.isNotBlank()) }
        } else {
            val c = client!!
            MetalCard(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.subscribe), color = Mtf.Accent)
                Field(subTopic, { subTopic = it }, "Topic filter (+, #)")
                ButtonRow { (0..2).forEach { q -> Chip("QoS $q", qos == q, { qos = q }) } }
                ButtonRow { MetalButton(stringResource(R.string.subscribe), { t.run { c.subscribe(subTopic, qos) } }); MetalOutlinedButton(stringResource(R.string.unsubscribe), { t.run { c.unsubscribe(subTopic) } }) }
            }
            VGap()
            MetalCard(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.publish), color = Mtf.Accent)
                Field(pubTopic, { pubTopic = it }, "Topic"); Field(payload, { payload = it }, "Payload", singleLine = false)
                SwitchRow("Retain", retain, { retain = it })
                ButtonRow { MetalButton(stringResource(R.string.publish), { t.run { c.publish(pubTopic, payload, qos, retain) } }, icon = Icons.Filled.Send); MetalOutlinedButton(stringResource(R.string.disconnect), { ms?.disconnect(ctx.applicationContext) }) }
            }
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        OutputBox(log.take(300).joinToString("\n"), minHeight = 100)
        Note(stringResource(R.string.mqtt_note))
    }
}

@Composable
fun CoapScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: "") }
    var port by remember { mutableStateOf("5683") }
    var path by remember { mutableStateOf("/.well-known/core") }
    var method by remember { mutableStateOf("GET") }
    var payload by remember { mutableStateOf("") }
    var con by remember { mutableStateOf(true) }
    var out by remember { mutableStateOf("") }
    ToolScaffold(stringResource(R.string.t_coap), nav::back) {
        Row { Field(host, { host = it }, stringResource(R.string.host), Modifier.weight(1f)); Gap(); Field(port, { port = it }, stringResource(R.string.port), Modifier.weight(0.4f), number = true) }
        ButtonRow { listOf("GET", "POST", "PUT", "DELETE").forEach { m -> Chip(m, method == m, { method = m }) } }
        Field(path, { path = it }, "Path (with ?query)")
        if (method == "POST" || method == "PUT") Field(payload, { payload = it }, "Payload", singleLine = false)
        SwitchRow(stringResource(R.string.coap_confirmable), con, { con = it })
        ButtonRow {
            MetalButton(stringResource(R.string.send), { t.run { out = Coap.send(host.trim(), port.toIntOrNull() ?: 5683, Coap.Request(method, path, payload.ifBlank { null }, con, if (payload.isNotBlank()) 0 else null)).joinToString("\n\n") { it.pretty() }.ifBlank { "No response" } } }, icon = Icons.Filled.Send, enabled = !t.running && host.isNotBlank())
            MetalOutlinedButton(stringResource(R.string.coap_discover), { t.run { out = Coap.send("224.0.1.187", 5683, Coap.Request("GET", "/.well-known/core", null, false), 3000).joinToString("\n\n") { it.pretty() }.ifBlank { "No CoAP devices answered" } } }, enabled = !t.running)
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        OutputBox(out)
    }
}

@Composable
fun OnvifScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    val cams = remember { mutableStateListOf<WsDiscovery.Match>() }
    var xaddr by remember { mutableStateOf(args.host ?: "") }
    var user by remember { mutableStateOf("admin") }
    var pass by remember { mutableStateOf("") }
    var info by remember { mutableStateOf<Onvif.Info?>(null) }
    val profiles = remember { mutableStateListOf<Onvif.Profile>() }
    var media by remember { mutableStateOf("") }
    var uri by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { if (args.host == null) t.run { cams += WsDiscovery.probe(ctx, "dn:NetworkVideoTransmitter") } }
    ToolScaffold(stringResource(R.string.t_onvif), nav::back) {
        ButtonRow { MetalButton(stringResource(R.string.discover), { cams.clear(); t.run { cams += WsDiscovery.probe(ctx, "dn:NetworkVideoTransmitter") } }, icon = Icons.Filled.Search, enabled = !t.running) }
        if (cams.isNotEmpty()) SectionTitle(stringResource(R.string.cameras, cams.size))
        cams.forEach { c -> ListRow(c.scope("name") ?: c.ip, listOfNotNull(c.ip, c.scope("hardware"), c.xaddrs.firstOrNull()).joinToString(" · "), leading = { IconBadge(Icons.Filled.Videocam, size = 34.dp) }) { xaddr = c.xaddrs.firstOrNull() ?: "http://${c.ip}/onvif/device_service" } }
        SectionTitle(stringResource(R.string.onvif_connect))
        Field(xaddr, { xaddr = it }, "Device service URL", placeholder = "http://192.168.1.64/onvif/device_service")
        Field(user, { user = it }, stringResource(R.string.username)); Field(pass, { pass = it }, stringResource(R.string.password), password = true)
        ButtonRow {
            MetalButton(stringResource(R.string.onvif_get_streams), {
                profiles.clear(); uri = null
                t.run {
                    val x = if (xaddr.contains("://")) xaddr.trim() else "http://${xaddr.trim()}/onvif/device_service"
                    info = runCatching { Onvif.info(x, user, pass) }.getOrNull()
                    media = Onvif.mediaUrl(x, user, pass)
                    profiles += Onvif.profiles(media, user, pass)
                    if (profiles.isEmpty()) error("No media profiles (wrong credentials?)")
                }
            }, enabled = !t.running && xaddr.isNotBlank())
        }
        if (t.running) Progress(null)
        ErrorText(t.error)
        info?.let { i -> MetalCard(Modifier.fillMaxWidth()) { KeyValue(stringResource(R.string.vendor), i.manufacturer); KeyValue("Model", i.model); KeyValue("Firmware", i.firmware); KeyValue("Serial", i.serial) } }
        profiles.forEach { p -> ListRow(p.name.ifBlank { p.token }, "token ${p.token}", leading = { IconBadge(Icons.Filled.LiveTv, size = 34.dp) }) {
            t.run { uri = Onvif.withCredentials(Onvif.streamUri(media, user, pass, p.token), user, pass) } } }
        uri?.let { u ->
            MetalCard(Modifier.fillMaxWidth()) { Text(u.replace(Regex("//[^@/]*@"), "//***@"), style = MaterialTheme.typography.bodySmall)
                ButtonRow { MetalButton(stringResource(R.string.play), { nav.tool("rtsp", u) }, icon = Icons.Filled.PlayArrow); MetalOutlinedButton(stringResource(R.string.copy), { copy(ctx, u) }) } }
        }
    }
}

@Composable
fun RtspScreen(args: ToolArgs) {
    val nav = LocalNav.current
    var url by remember { mutableStateOf(args.host ?: "rtsp://") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var tcp by remember { mutableStateOf(true) }
    var playing by remember { mutableStateOf<String?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    ToolScaffold(stringResource(R.string.t_rtsp), nav::back) {
        playing?.let { u -> MediaPlayerBox(u, tcp, onError = { err = it }); VGap() }
        Field(url, { url = it }, "URL (rtsp://, http://, .m3u8)")
        Row { Field(user, { user = it }, stringResource(R.string.username), Modifier.weight(1f)); Gap(); Field(pass, { pass = it }, stringResource(R.string.password), Modifier.weight(1f), password = true) }
        SwitchRow(stringResource(R.string.rtsp_tcp), tcp, { tcp = it })
        ButtonRow {
            MetalButton(stringResource(R.string.play), { err = null; playing = null; playing = Onvif.withCredentials(url.trim(), user, pass) }, icon = Icons.Filled.PlayArrow)
            if (playing != null) MetalOutlinedButton(stringResource(R.string.stop), { playing = null })
        }
        ErrorText(err)
        SectionTitle(stringResource(R.string.rtsp_patterns))
        val ip = Regex("://(?:[^@/]*@)?([^:/]+)").find(url)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: "IP"
        Onvif.RTSP_PATTERNS.forEach { (brand, pat) -> ListRow(brand, pat) { url = pat.replace("IP", ip) } }
    }
}

@Composable
fun CastScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    val devices = remember { mutableStateListOf<Dial.Device>() }
    var sel by remember { mutableStateOf<Dial.Device?>(null) }
    var video by remember { mutableStateOf("") }
    var out by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { t.run { devices += Dial.discover(ctx) } }
    ToolScaffold(stringResource(R.string.t_cast), nav::back, actions = { IconButton({ devices.clear(); t.run { devices += Dial.discover(ctx) } }) { Icon(Icons.Filled.Refresh, null) } }) {
        if (t.running) Progress(null)
        ErrorText(t.error)
        Note(stringResource(R.string.found_n, devices.size))
        devices.forEach { d -> ListRow(d.name, listOfNotNull(d.ip, d.model, d.source, d.extra).joinToString(" · "), leading = { IconBadge(Icons.Filled.CastConnected, size = 34.dp) }) { sel = d } }
        sel?.let { d ->
            SectionTitle(d.name)
            MetalCard(Modifier.fillMaxWidth()) {
                if (d.appUrl != null) {
                    KeyValue("DIAL app URL", d.appUrl)
                    ButtonRow { listOf("YouTube", "Netflix", "ChromeCast").forEach { app -> MetalOutlinedButton(app, { t.run { out = "$app: " + Dial.appState(d.appUrl, app) } }) } }
                    Field(video, { video = it }, stringResource(R.string.cast_youtube), placeholder = "https://youtu.be/dQw4w9WgXcQ")
                    MetalButton(stringResource(R.string.cast_launch_yt), { t.run {
                        val id = Regex("(?:v=|youtu\\.be/|shorts/)([A-Za-z0-9_-]{6,})").find(video)?.groupValues?.get(1) ?: video.trim()
                        out = "Launch YouTube: HTTP " + Dial.launch(d.appUrl, "YouTube", "v=$id") } }, icon = Icons.Filled.PlayArrow, enabled = video.isNotBlank())
                } else Note(stringResource(R.string.cast_no_dial))
                ButtonRow { MetalOutlinedButton(stringResource(R.string.t_ports), { nav.tool("ports", d.ip) }); MetalOutlinedButton(stringResource(R.string.t_web), { nav.tool("web", "http://${d.ip}:8008/setup/eureka_info") }) }
            }
            if (out.isNotEmpty()) OutputBox(out, minHeight = 30)
        }
        Note(stringResource(R.string.cast_note))
    }
}
