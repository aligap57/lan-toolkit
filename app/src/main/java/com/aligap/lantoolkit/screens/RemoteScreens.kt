package com.aligap.lantoolkit.screens

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.webkit.HttpAuthHandler
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.aligap.lantoolkit.data.TerminalSessions
import com.aligap.lantoolkit.data.KeptSessions
import com.aligap.lantoolkit.data.VncSession
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.data.WolStore
import com.aligap.lantoolkit.data.WolTarget
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.concurrent.thread

// ---------------------------------------------------------------- Wake-on-LAN

@Composable
fun WolScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val net = remember { NetInfo.snapshot(ctx) }
    val defBcast = net.ip?.let { Ip.broadcast(it, net.prefix) } ?: "255.255.255.255"
    var list by remember { mutableStateOf(WolStore.load(ctx)) }
    var name by remember { mutableStateOf(args.host ?: "") }
    var mac by remember { mutableStateOf(args.extra ?: "") }
    var bcast by remember { mutableStateOf(defBcast) }
    var port by remember { mutableStateOf("9") }
    var secure by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun wake(m: String, b: String, p: Int, s: String?) = scope.launch {
        val r = withContext(Dispatchers.IO) { runCatching { Wol.send(m, b, p, s) } }
        toast(ctx, r.fold({ ctx.getString(R.string.wol_sent, m) }, { "Error: ${it.message}" }))
    }
    ToolScaffold(stringResource(R.string.t_wol), nav::back) {
        if (list.isNotEmpty()) {
            SectionTitle(stringResource(R.string.saved_devices))
            list.forEach { w ->
                ListRow(w.name, "${w.mac}  ·  ${w.broadcast}:${w.port}${w.ip?.let { "  ·  $it" } ?: ""}", leading = { IconBadge(Icons.Filled.PowerSettingsNew, size = 36.dp) },
                    trailing = { IconButton({ list = list - w; WolStore.save(ctx, list) }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete), tint = Mtf.Highlight) } }) { wake(w.mac, w.broadcast, w.port, null) }
            }
        }
        SectionTitle(stringResource(R.string.wol_new))
        Field(name, { name = it }, stringResource(R.string.name))
        Field(mac, { mac = it }, "MAC", placeholder = "AA:BB:CC:DD:EE:FF")
        Row { Field(bcast, { bcast = it }, "Broadcast", Modifier.weight(1f)); Gap(); Field(port, { port = it }, stringResource(R.string.port), Modifier.weight(0.4f), number = true) }
        Field(secure, { secure = it }, stringResource(R.string.wol_secureon))
        ButtonRow {
            MetalButton(stringResource(R.string.wake), { wake(mac, bcast, port.toIntOrNull() ?: 9, secure.ifBlank { null }) }, icon = Icons.Filled.PowerSettingsNew, enabled = Oui.normalize(mac).length == 12)
            MetalOutlinedButton(stringResource(R.string.save), {
                list = list + WolTarget(name.ifBlank { mac }, mac.uppercase(), bcast, port.toIntOrNull() ?: 9, args.host); WolStore.save(ctx, list)
            }, icon = Icons.Filled.Save, enabled = Oui.normalize(mac).length == 12)
        }
        Note(stringResource(R.string.wol_note))
    }
}

// ---------------------------------------------------------------- SSH / Telnet / raw TCP terminal

@Composable
fun TerminalScreen(args: ToolArgs, initial: String) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    val toolId = if (initial == "ssh") "ssh" else "telnet"
    var mode by remember { mutableStateOf(initial) }
    var host by remember { mutableStateOf(args.host ?: "") }
    var port by remember { mutableStateOf(args.extra ?: if (initial == "ssh") "22" else "23") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    val sessions by TerminalSessions.sessions.collectAsState()
    val session = remember(sessions, toolId) { TerminalSessions.forTool(toolId) }
    val connected = session?.connected?.collectAsState()?.value ?: false
    val screen = session?.text?.collectAsState()?.value ?: ""
    var input by remember { mutableStateOf("") }
    val scroll = rememberScrollState()
    LaunchedEffect(screen) { scroll.scrollTo(scroll.maxValue) }
    fun send(bytes: ByteArray) { session?.send(bytes) }
    val title = when (mode) { "ssh" -> stringResource(R.string.t_ssh); "raw" -> "Raw TCP"; else -> stringResource(R.string.t_telnet) }
    ToolScaffold(title, nav::back, scroll = session == null, actions = {
        if (session != null && connected) IconButton({ session.close(ctx.applicationContext) }) { Icon(Icons.Filled.LinkOff, stringResource(R.string.disconnect)) }
    }) {
        if (session == null) {
            ButtonRow { Chip("SSH", mode == "ssh", { mode = "ssh"; port = "22" }); Chip("Telnet", mode == "telnet", { mode = "telnet"; port = "23" }); Chip("Raw TCP", mode == "raw", { mode = "raw" }) }
            Row { Field(host, { host = it }, stringResource(R.string.host), Modifier.weight(1f)); Gap(); Field(port, { port = it }, stringResource(R.string.port), Modifier.weight(0.4f), number = true) }
            if (mode == "ssh") {
                Field(user, { user = it }, stringResource(R.string.username)); Field(pass, { pass = it }, stringResource(R.string.password), password = true)
                Field(key, { key = it }, stringResource(R.string.private_key), singleLine = false, minLines = 2, placeholder = "-----BEGIN OPENSSH PRIVATE KEY----- (optional)")
            }
            ButtonRow {
                MetalButton(stringResource(R.string.connect), {
                    val m = mode; val h = host.trim()
                    t.run {
                        val b: TerminalBackend = when (m) {
                            "ssh" -> SshBackend(h, port.toIntOrNull() ?: 22, user, pass, key.ifBlank { null }, if (key.isNotBlank()) pass else null)
                            "raw" -> RawTcpBackend(h, port.toIntOrNull() ?: 80)
                            else -> TelnetBackend(h, port.toIntOrNull() ?: 23)
                        }
                        TerminalSessions.open(ctx.applicationContext, m, h, port.toIntOrNull() ?: (if (m == "ssh") 22 else if (m == "raw") 80 else 23), b)
                    }
                }, icon = Icons.Filled.Link, enabled = !t.running && host.isNotBlank())
            }
            if (t.running) Progress(null)
            ErrorText(t.error)
            if (mode == "telnet") Note(stringResource(R.string.telnet_note))
        } else {
            val sm = session.mode
            Text(session.label + if (connected) "" else "  ·  " + stringResource(R.string.term_ended), style = MaterialTheme.typography.bodySmall, color = if (connected) Mtf.Ok else Mtf.Warn)
            Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF020203)).metallicBorder(androidx.compose.foundation.shape.RoundedCornerShape(10.dp)).padding(8.dp)) {
                SelectionContainer {
                    Text(screen, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 15.sp, color = Color(0xFFD8F5DC),
                        modifier = Modifier.fillMaxSize().verticalScroll(scroll).horizontalScroll(rememberScrollState()))
                }
            }
            if (connected) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Tab" to byteArrayOf(9), "Esc" to byteArrayOf(27), "^C" to byteArrayOf(3), "^D" to byteArrayOf(4), "^Z" to byteArrayOf(26), "^L" to byteArrayOf(12),
                        "↑" to "\u001b[A".toByteArray(), "↓" to "\u001b[B".toByteArray(), "←" to "\u001b[D".toByteArray(), "→" to "\u001b[C".toByteArray(), "⏎" to byteArrayOf(13)).forEach { (l, b) ->
                        Chip(l, false, { send(b) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Field(input, { input = it }, stringResource(R.string.command), Modifier.weight(1f))
                    IconButton({ send((input + if (sm == "raw") "\r\n" else "\r").toByteArray()); input = "" }) { Icon(Icons.AutoMirrored.Filled.Send, stringResource(R.string.send), tint = Mtf.Accent) }
                }
            } else {
                ButtonRow { MetalButton(stringResource(R.string.term_new), { TerminalSessions.forget(session) }, icon = Icons.Filled.Link) }
            }
        }
    }
}

// ---------------------------------------------------------------- VNC

@Composable
fun VncScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: "") }
    var port by remember { mutableStateOf(args.extra ?: "5900") }
    var pass by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    val vncSessions by KeptSessions.others.collectAsState()
    val vs = remember(vncSessions) { vncSessions.filterIsInstance<VncSession>().lastOrNull() }
    val client = vs?.client
    val frame = vs?.frame?.collectAsState()?.value
    var zoom by remember { mutableStateOf(1f) }
    var text by remember { mutableStateOf("") }
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }
        ToolScaffold(client?.name?.ifBlank { null } ?: stringResource(R.string.t_vnc), nav::back, scroll = client == null,
        actions = { if (vs != null) IconButton({ vs.disconnect(ctx.applicationContext) }) { Icon(Icons.Filled.LinkOff, stringResource(R.string.disconnect)) } }) {
        val c = client
        if (c == null) {
            Row { Field(host, { host = it }, stringResource(R.string.host), Modifier.weight(1f)); Gap(); Field(port, { port = it }, stringResource(R.string.port), Modifier.weight(0.4f), number = true) }
            Field(pass, { pass = it }, stringResource(R.string.password), password = true)
            ButtonRow {
                MetalButton(stringResource(R.string.connect), {
                    t.run {
                        val v = VncClient(host.trim(), port.toIntOrNull() ?: 5900, pass); v.connect()
                        val ns = VncSession(host.trim(), port.toIntOrNull() ?: 5900, v)
                        KeptSessions.add(ctx.applicationContext, ns); ns.start(ctx.applicationContext)
                    }
                }, icon = Icons.Filled.Link, enabled = !t.running && host.isNotBlank())
            }
            if (t.running) Progress(null)
            ErrorText(t.error)
            Note(stringResource(R.string.vnc_note))
        } else {
            val screenW = LocalConfiguration.current.screenWidthDp
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                val bmp = frame
                if (bmp != null) Image(bmp.asImageBitmap(), null, contentScale = ContentScale.FillBounds,
                    modifier = Modifier.width((screenW * zoom).dp).aspectRatio(bmp.width.toFloat() / bmp.height)
                        .onSizeChanged { boxSize = it }
                        .pointerInput(c) {
                            detectTapGestures(
                                onTap = { o -> val x = (o.x / boxSize.width * c.width).toInt(); val y = (o.y / boxSize.height * c.height).toInt(); thread { c.pointer(x, y, 0); c.pointer(x, y, 1); c.pointer(x, y, 0) } },
                                onDoubleTap = { o -> val x = (o.x / boxSize.width * c.width).toInt(); val y = (o.y / boxSize.height * c.height).toInt(); thread { repeat(2) { c.pointer(x, y, 1); c.pointer(x, y, 0) } } },
                                onLongPress = { o -> val x = (o.x / boxSize.width * c.width).toInt(); val y = (o.y / boxSize.height * c.height).toInt(); thread { c.pointer(x, y, 4); c.pointer(x, y, 0) } },
                            )
                        }
                        .pointerInput(c, zoom) {
                            detectDragGestures(onDragEnd = { }, onDrag = { ch, _ ->
                                val o = ch.position; val x = (o.x / boxSize.width * c.width).toInt(); val y = (o.y / boxSize.height * c.height).toInt()
                                thread { c.pointer(x, y, if (zoom <= 1f) 1 else 0) }
                            })
                        })
                else Progress(null)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Zoom", style = MaterialTheme.typography.labelMedium); Gap()
                Slider(zoom, { zoom = it }, valueRange = 1f..4f, modifier = Modifier.weight(1f), colors = SliderDefaults.colors(thumbColor = Mtf.Accent, activeTrackColor = Mtf.GradTop))
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Esc" to VncClient.K_ESC, "Tab" to VncClient.K_TAB, "⌫" to VncClient.K_BACKSPACE, "Del" to VncClient.K_DELETE, "⏎" to VncClient.K_ENTER,
                    "←" to VncClient.K_LEFT, "↑" to VncClient.K_UP, "→" to VncClient.K_RIGHT, "↓" to VncClient.K_DOWN, "Win" to VncClient.K_SUPER).forEach { (l, k) -> Chip(l, false, { thread { c.tapKey(k) } }) }
                Chip("Ctrl+Alt+Del", false, { thread { c.key(VncClient.K_CTRL, true); c.key(VncClient.K_ALT, true); c.tapKey(VncClient.K_DELETE); c.key(VncClient.K_ALT, false); c.key(VncClient.K_CTRL, false) } })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(text, { text = it }, stringResource(R.string.type_text), Modifier.weight(1f))
                IconButton({ val s = text; text = ""; thread { c.typeText(s) } }) { Icon(Icons.AutoMirrored.Filled.Send, null, tint = Mtf.Accent) }
            }
        }
    }
}

// ---------------------------------------------------------------- RDP (hand-off)

@Composable
fun RdpScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var host by remember { mutableStateOf(args.host ?: "") }
    var port by remember { mutableStateOf("3389") }
    var user by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    ToolScaffold(stringResource(R.string.t_rdp), nav::back) {
        Note(stringResource(R.string.rdp_note))
        Row { Field(host, { host = it }, stringResource(R.string.host), Modifier.weight(1f)); Gap(); Field(port, { port = it }, stringResource(R.string.port), Modifier.weight(0.4f), number = true) }
        Field(user, { user = it }, stringResource(R.string.username))
        ButtonRow {
            MetalOutlinedButton(stringResource(R.string.rdp_check), { t.run { val (alive, open) = tcpAlive(host.trim(), port.toIntOrNull() ?: 3389, 2500); status = if (open) "✔ RDP port open" else if (alive) "✖ Host up, RDP port closed" else "✖ No response" } }, enabled = host.isNotBlank())
            MetalButton(stringResource(R.string.rdp_open), {
                val addr = host.trim() + if (port != "3389") ":$port" else ""
                val uri = Uri.parse("rdp://full%20address=s:$addr" + if (user.isNotBlank()) "&username=s:${Uri.encode(user)}" else "")
                try { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: ActivityNotFoundException) {
                    val f = File(ctx.cacheDir, "export").apply { mkdirs() }.let { File(it, "${host.trim()}.rdp") }
                    f.writeText("full address:s:$addr\r\nusername:s:$user\r\nprompt for credentials:i:1\r\n")
                    try { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f), "application/x-rdp").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                    catch (_: ActivityNotFoundException) { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.microsoft.rdc.androidx"))) }.onFailure {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.microsoft.rdc.androidx"))) } }
                }
            }, icon = Icons.Filled.OpenInNew, enabled = host.isNotBlank())
        }
        status?.let { Text(it, color = if (it.startsWith("✔")) Mtf.Ok else Mtf.Warn) }
        ErrorText(t.error)
    }
}

// ---------------------------------------------------------------- in-app browser for device web UIs

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebScreen(args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val start = args.host ?: NetInfo.snapshot(ctx).gateway?.let { "http://$it" } ?: "http://192.168.1.1"
    var url by remember { mutableStateOf(start) }
    var progress by remember { mutableStateOf(0) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var ssl by remember { mutableStateOf<Pair<SslErrorHandler, SslError>?>(null) }
    var auth by remember { mutableStateOf<Pair<HttpAuthHandler, String>?>(null) }
    var authUser by remember { mutableStateOf("") }
    var authPass by remember { mutableStateOf("") }
    BackHandler(web?.canGoBack() == true) { web?.goBack() }
    ToolScaffold(stringResource(R.string.t_web), nav::back, scroll = false, actions = {
        IconButton({ web?.goBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }
        IconButton({ web?.goForward() }) { Icon(Icons.AutoMirrored.Filled.ArrowForward, null) }
        IconButton({ web?.reload() }) { Icon(Icons.Filled.Refresh, null) }
    }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Field(url, { url = it }, "URL", Modifier.weight(1f))
            IconButton({ web?.loadUrl(if (url.contains("://")) url else "http://$url") }) { Icon(Icons.AutoMirrored.Filled.Send, null, tint = Mtf.Accent) }
        }
        if (progress in 1..99) Progress(progress / 100f)
        AndroidView(factory = { c ->
            WebView(c).apply {
                settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.builtInZoomControls = true; settings.displayZoomControls = false
                settings.useWideViewPort = true; settings.loadWithOverviewMode = true
                webChromeClient = object : WebChromeClient() { override fun onProgressChanged(view: WebView?, p: Int) { progress = p } }
                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, u: String?, favicon: Bitmap?) { u?.let { url = it } }
                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler, error: SslError) { ssl = handler to error }
                    override fun onReceivedHttpAuthRequest(view: WebView?, handler: HttpAuthHandler, host: String?, realm: String?) { auth = handler to "${host ?: ""} ${realm ?: ""}" }
                }
                loadUrl(start); web = this
            }
        }, modifier = Modifier.weight(1f).fillMaxWidth())
    }
    ssl?.let { (h, e) ->
        AlertDialog(onDismissRequest = { h.cancel(); ssl = null }, title = { Text(stringResource(R.string.ssl_title)) },
            text = { Text(stringResource(R.string.ssl_text, e.url ?: "")) },
            confirmButton = { TextButton({ h.proceed(); ssl = null }) { Text(stringResource(R.string.proceed)) } },
            dismissButton = { TextButton({ h.cancel(); ssl = null }) { Text(stringResource(R.string.cancel)) } })
    }
    auth?.let { (h, realm) ->
        AlertDialog(onDismissRequest = { h.cancel(); auth = null }, title = { Text(stringResource(R.string.login)) },
            text = { Column { Text(realm); Field(authUser, { authUser = it }, stringResource(R.string.username)); Field(authPass, { authPass = it }, stringResource(R.string.password), password = true) } },
            confirmButton = { TextButton({ h.proceed(authUser, authPass); auth = null }) { Text(stringResource(R.string.login)) } },
            dismissButton = { TextButton({ h.cancel(); auth = null }) { Text(stringResource(R.string.cancel)) } })
    }
}
