package com.aligap.lantoolkit.screens

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------------------------------------------------------------- shared media player (HTTP, HLS, RTSP)

@OptIn(UnstableApi::class)
@Composable
fun MediaPlayerBox(url: String, rtspTcp: Boolean = false, modifier: Modifier = Modifier, onError: (String) -> Unit = {}) {
    val ctx = LocalContext.current
    val player = remember(url, rtspTcp) {
        ExoPlayer.Builder(ctx).build().apply {
            addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) { onError(error.errorCodeName + ": " + (error.cause?.message ?: error.message ?: "")) }
            })
            if (url.startsWith("rtsp", true)) setMediaSource(RtspMediaSource.Factory().setForceUseRtpTcp(rtspTcp).setTimeoutMs(8000).createMediaSource(MediaItem.fromUri(url)))
            else setMediaItem(MediaItem.fromUri(url))
            prepare(); playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(factory = { PlayerView(it).apply { this.player = player; setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS) } }, update = { it.player = player },
        modifier = modifier.fillMaxWidth().aspectRatio(16f / 9f).metallicBorder(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)))
}

fun mimeOf(name: String): String = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

fun uriName(ctx: Context, uri: Uri): Pair<String, Long> {
    var name = uri.lastPathSegment ?: "file"; var size = -1L
    ctx.contentResolver.query(uri, null, null, null, null)?.use { c -> if (c.moveToFirst()) {
        c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
        c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) } } }
    return name to size
}

// ---------------------------------------------------------------- SMB / FTP / SFTP / WebDAV browser

@Composable
fun FileBrowserScreen(args: ToolArgs, initial: String) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var proto by remember { mutableStateOf(initial) }
    var host by remember { mutableStateOf(args.host ?: "") }
    var port by remember { mutableStateOf("") }
    var share by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var tls by remember { mutableStateOf(false) }
    var fs by remember { mutableStateOf<RemoteFs?>(null) }
    var path by remember { mutableStateOf("") }
    var files by remember { mutableStateOf<List<RFile>>(emptyList()) }
    var selected by remember { mutableStateOf<RFile?>(null) }
    var playing by remember { mutableStateOf<String?>(null) }
    var newFolder by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { fs?.let { f -> Thread { f.close() }.start() } } }
    fun load(p: String) { val f = fs ?: return; t.run { files = f.list(p); path = p } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val f = fs ?: return@rememberLauncherForActivityResult
        if (uri != null) t.run {
            val (name, size) = uriName(ctx, uri)
            status = ctx.getString(R.string.uploading, name)
            ctx.contentResolver.openInputStream(uri)!!.use { f.upload(path, name, it, size) }
            status = ctx.getString(R.string.uploaded, name); files = f.list(path)
        }
    }
    BackHandler(fs != null) { val p = fs?.parent(path); if (p != null) load(p) else { fs?.let { f -> Thread { f.close() }.start() }; fs = null } }
    val titles = mapOf("SMB" to R.string.t_smb, "FTP" to R.string.t_ftp, "SFTP" to R.string.t_sftp, "WebDAV" to R.string.t_webdav)
    ToolScaffold(fs?.title ?: stringResource(titles[proto] ?: R.string.t_smb), nav::back, actions = {
        if (fs != null) {
            IconButton({ picker.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.Upload, stringResource(R.string.upload)) }
            IconButton({ newFolder = "" }) { Icon(Icons.Filled.CreateNewFolder, stringResource(R.string.new_folder)) }
            IconButton({ load(path) }) { Icon(Icons.Filled.Refresh, null) }
            IconButton({ fs?.let { f -> Thread { f.close() }.start() }; fs = null }) { Icon(Icons.Filled.LinkOff, stringResource(R.string.disconnect)) }
        }
    }) {
        val f = fs
        if (f == null) {
            ButtonRow { listOf("SMB", "FTP", "SFTP", "WebDAV").forEach { p -> Chip(p, proto == p, { proto = p }) } }
            Field(host, { host = it }, if (proto == "WebDAV") "URL (http(s)://host/path)" else stringResource(R.string.host))
            if (proto != "SMB" && proto != "WebDAV") Field(port, { port = it }, stringResource(R.string.port) + " (" + (if (proto == "SFTP") "22" else "21") + ")", number = true)
            if (proto == "SMB") Field(share, { share = it }, stringResource(R.string.smb_share), placeholder = stringResource(R.string.smb_share_hint))
            Field(user, { user = it }, stringResource(R.string.username), placeholder = if (proto == "SFTP") null else stringResource(R.string.blank_guest))
            Field(pass, { pass = it }, stringResource(R.string.password), password = true)
            if (proto == "SMB") Field(domain, { domain = it }, stringResource(R.string.smb_domain))
            if (proto == "FTP") SwitchRow("FTPS (explicit TLS)", tls, { tls = it })
            ButtonRow {
                MetalButton(stringResource(R.string.connect), {
                    t.run {
                        val h = host.trim()
                        val r: RemoteFs = when (proto) {
                            "SMB" -> SmbFs(h.removePrefix("smb://").trim('/'), share, user, pass, domain)
                            "FTP" -> FtpFs(h, port.toIntOrNull() ?: 21, user, pass, tls)
                            "SFTP" -> SftpFs(h, port.toIntOrNull() ?: 22, user, pass, null)
                            else -> WebDavFs(if (h.contains("://")) h else "http://$h", user, pass)
                        }
                        files = r.list(r.root); path = r.root; fs = r
                    }
                }, icon = Icons.Filled.Link, enabled = !t.running && host.isNotBlank())
            }
            if (t.running) Progress(null)
            ErrorText(t.error)
            Note(stringResource(R.string.files_note))
        } else {
            Text(path, color = Mtf.Accent, style = MaterialTheme.typography.bodySmall)
            f.parent(path)?.let { p -> ListRow("..", stringResource(R.string.up), leading = { IconBadge(Icons.Filled.ArrowUpward, size = 34.dp) }) { load(p) } }
            if (t.running) Progress(null)
            ErrorText(t.error)
            status?.let { Note(it) }
            playing?.let { u -> MediaPlayerBox(u, onError = { t.error = it }); TextButton({ playing = null }) { Text(stringResource(R.string.close)) } }
            val df = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US) }
            files.forEach { rf ->
                ListRow(rf.name, if (rf.dir) null else listOfNotNull(fmtBytes(rf.size), rf.modified.takeIf { it > 0 }?.let { df.format(Date(it)) }).joinToString("  ·  "),
                    leading = { IconBadge(if (rf.dir) Icons.Filled.Folder else fileIcon(rf.name), size = 34.dp) }) { if (rf.dir) load(rf.path) else selected = rf }
            }
            if (files.isEmpty() && !t.running) Note(stringResource(R.string.empty_folder))
        }
    }
    selected?.let { rf ->
        val fsys = fs
        AlertDialog(onDismissRequest = { selected = null }, title = { Text(rf.name) }, text = { Text(fmtBytes(rf.size)) },
            confirmButton = {
                Column {
                    TextButton({ selected = null; if (fsys != null) t.run {
                        status = ctx.getString(R.string.downloading, rf.name)
                        val target = Downloads.open(ctx, rf.name, mimeOf(rf.name)); target.stream.use { o -> fsys.open(rf).use { it.copyTo(o, 256 * 1024) } }
                        status = ctx.getString(R.string.saved_to, target.where)
                    } }) { Text(stringResource(R.string.download)) }
                    TextButton({ selected = null; if (fsys != null) t.run {
                        val dir = File(ctx.cacheDir, "open").apply { mkdirs() }; val out = File(dir, rf.name)
                        out.outputStream().use { o -> fsys.open(rf).use { it.copyTo(o, 256 * 1024) } }
                        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", out)
                        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeOf(rf.name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), rf.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } }) { Text(stringResource(R.string.open)) }
                    fsys?.streamUrl(rf)?.let { u -> if (mimeOf(rf.name).let { it.startsWith("video") || it.startsWith("audio") }) TextButton({ selected = null; playing = u }) { Text(stringResource(R.string.stream)) } }
                    TextButton({ selected = null; if (fsys != null) t.run { fsys.delete(rf); files = fsys.list(path) } }) { Text(stringResource(R.string.delete), color = Mtf.Danger) }
                }
            }, dismissButton = { TextButton({ selected = null }) { Text(stringResource(R.string.cancel)) } })
    }
    newFolder?.let { nf ->
        AlertDialog(onDismissRequest = { newFolder = null }, title = { Text(stringResource(R.string.new_folder)) }, text = { Field(nf, { newFolder = it }, stringResource(R.string.name)) },
            confirmButton = { TextButton({ val n = nf; newFolder = null; fs?.let { fsys -> t.run { fsys.mkdir(path, n); files = fsys.list(path) } } }) { Text(stringResource(R.string.create)) } },
            dismissButton = { TextButton({ newFolder = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

fun fileIcon(name: String) = mimeOf(name).let { m -> when {
    m.startsWith("image") -> Icons.Filled.Image; m.startsWith("video") -> Icons.Filled.Movie; m.startsWith("audio") -> Icons.Filled.MusicNote
    m.contains("pdf") -> Icons.Filled.PictureAsPdf; m.contains("zip") || m.contains("rar") || m.contains("7z") -> Icons.Filled.FolderZip
    else -> Icons.AutoMirrored.Filled.InsertDriveFile } }

// ---------------------------------------------------------------- DLNA

@Composable
fun DlnaScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val t = rememberTask()
    var servers by remember { mutableStateOf<List<Dlna.Server>>(emptyList()) }
    var renderers by remember { mutableStateOf<List<Dlna.Renderer>>(emptyList()) }
    var server by remember { mutableStateOf<Dlna.Server?>(null) }
    var renderer by remember { mutableStateOf<Dlna.Renderer?>(null) }
    val stack = remember { mutableStateListOf<Pair<String, String>>() }
    var items by remember { mutableStateOf<List<Dlna.Item>>(emptyList()) }
    var playing by remember { mutableStateOf<String?>(null) }
    var castUrl by remember { mutableStateOf("") }
    var volume by remember { mutableStateOf(30f) }
    fun open(s: Dlna.Server, id: String, title: String) { t.run { items = Dlna.browse(s, id); stack += id to title } }
    LaunchedEffect(Unit) { t.run { val (s, r) = Dlna.discover(ctx); servers = s; renderers = r } }
    BackHandler(server != null) { if (stack.size > 1) { stack.removeAt(stack.lastIndex); val (id, _) = stack.removeAt(stack.lastIndex); server?.let { open(it, id, "") } } else { server = null; stack.clear(); items = emptyList() } }
    ToolScaffold(server?.name ?: stringResource(R.string.t_dlna), nav::back, actions = { IconButton({ t.run { val (s, r) = Dlna.discover(ctx); servers = s; renderers = r } }) { Icon(Icons.Filled.Refresh, null) } }) {
        if (t.running) Progress(null)
        ErrorText(t.error)
        SectionTitle(stringResource(R.string.dlna_renderers, renderers.size))
        if (renderers.isEmpty()) Note(stringResource(R.string.dlna_no_renderers))
        ButtonRow { Chip(stringResource(R.string.this_phone), renderer == null, { renderer = null }); renderers.forEach { r -> Chip(r.name, renderer == r, { renderer = r }) } }
        renderer?.let { r ->
            MetalCard(Modifier.fillMaxWidth()) {
                ButtonRow {
                    MetalOutlinedButton("▶", { t.run { Dlna.control(r, "Play") } }); MetalOutlinedButton("⏸", { t.run { Dlna.control(r, "Pause") } }); MetalOutlinedButton("⏹", { t.run { Dlna.control(r, "Stop") } })
                }
                if (r.rcUrl != null) Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.VolumeUp, null); Slider(volume, { volume = it }, valueRange = 0f..100f, onValueChangeFinished = { t.run { Dlna.volume(r, volume.toInt()) } }) }
                Field(castUrl, { castUrl = it }, stringResource(R.string.dlna_cast_url))
                MetalButton(stringResource(R.string.cast), { t.run { Dlna.cast(r, castUrl.trim(), castUrl.substringAfterLast('/'), mimeOf(castUrl)) } }, enabled = castUrl.isNotBlank())
                if (Servers.http != null && Shares.files.isNotEmpty()) {
                    Note(stringResource(R.string.dlna_cast_shared))
                    Shares.files.forEachIndexed { i, sf -> TextButton({ t.run { Dlna.cast(r, "http://${NetInfo.snapshot(ctx).ip}:${Servers.httpPort}/f/$i/${Uri.encode(sf.name)}", sf.name, sf.mime) } }) { Text("⇪ ${sf.name}") } }
                }
            }
        }
        playing?.let { u -> MediaPlayerBox(u, onError = { t.error = it }); TextButton({ playing = null }) { Text(stringResource(R.string.close)) } }
        val s = server
        if (s == null) {
            SectionTitle(stringResource(R.string.dlna_servers, servers.size))
            if (servers.isEmpty() && !t.running) Note(stringResource(R.string.dlna_no_servers))
            servers.forEach { sv -> ListRow(sv.name, sv.ip, leading = { IconBadge(Icons.Filled.VideoLibrary, size = 36.dp) }) { server = sv; stack.clear(); open(sv, "0", sv.name) } }
        } else {
            items.forEach { it2 ->
                ListRow(it2.title, if (it2.container) null else listOfNotNull(it2.extra, it2.mime).joinToString(" · "), leading = { IconBadge(if (it2.container) Icons.Filled.Folder else fileIconMime(it2.mime), size = 34.dp) }) {
                    if (it2.container) open(s, it2.id, it2.title)
                    else it2.url?.let { u -> val r = renderer; if (r != null) t.run { Dlna.cast(r, u, it2.title, it2.mime) } else playing = u }
                }
            }
        }
    }
}

fun fileIconMime(m: String?) = when { m == null -> Icons.AutoMirrored.Filled.InsertDriveFile; m.startsWith("video") -> Icons.Filled.Movie; m.startsWith("audio") -> Icons.Filled.MusicNote; m.startsWith("image") -> Icons.Filled.Image; else -> Icons.AutoMirrored.Filled.InsertDriveFile }

// ---------------------------------------------------------------- Wi-Fi Direct

@SuppressLint("MissingPermission")
@Composable
fun WifiDirectScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val mgr = remember { ctx.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager? }
    val ch = remember { mgr?.initialize(ctx, Looper.getMainLooper(), null) }
    var peers by remember { mutableStateOf<List<WifiP2pDevice>>(emptyList()) }
    var info by remember { mutableStateOf<WifiP2pInfo?>(null) }
    var log by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf<Float?>(null) }
    val t = rememberTask()
    fun l(s: String) { log += s + "\n" }
    DisposableEffect(Unit) {
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> runCatching { mgr?.requestPeers(ch) { list -> peers = list.deviceList.toList() } }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> runCatching { mgr?.requestConnectionInfo(ch) { inf ->
                        info = inf
                        if (inf.groupFormed) {
                            P2pTransfer.startReceiver(ctx) { l(it) }
                            l(if (inf.isGroupOwner) "Connected as group owner (${inf.groupOwnerAddress?.hostAddress})" else "Connected to group owner ${inf.groupOwnerAddress?.hostAddress}")
                            if (!inf.isGroupOwner) inf.groupOwnerAddress?.hostAddress?.let { go -> Thread { runCatching { Thread.sleep(800); P2pTransfer.hello(go) } }.start() }
                        }
                    } }
                }
            }
        }
        val f = IntentFilter().apply { addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION); addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION); addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) }
        ContextCompat.registerReceiver(ctx, rcv, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { runCatching { ctx.unregisterReceiver(rcv) } }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val inf = info ?: return@rememberLauncherForActivityResult
        val target = if (inf.isGroupOwner) P2pTransfer.peerIp else inf.groupOwnerAddress?.hostAddress
        if (uri != null) {
            if (target == null) { l(ctx.getString(R.string.p2p_wait_peer)); return@rememberLauncherForActivityResult }
            t.run { l("Sending ${uriName(ctx, uri).first} → $target"); P2pTransfer.send(ctx, target, uri) { progress = it }; progress = null; l("Sent ✔") }
        }
    }
    val listener = { msg: String -> object : WifiP2pManager.ActionListener { override fun onSuccess() { l("$msg: OK") }; override fun onFailure(r: Int) { l("$msg failed (${listOf("error", "unsupported", "busy", "no service requests").getOrElse(r) { r.toString() }})") } } }
    ToolScaffold(stringResource(R.string.t_p2p), nav::back) {
        PermissionGate(wifiPermissions(), stringResource(R.string.perm_p2p)) {}
        if (mgr == null || ch == null) { ErrorText(stringResource(R.string.p2p_unsupported)); return@ToolScaffold }
        Note(stringResource(R.string.p2p_note))
        ButtonRow {
            MetalButton(stringResource(R.string.discover), { runCatching { mgr.discoverPeers(ch, listener("Discovery")) }.onFailure { l(it.message ?: "") } }, icon = Icons.Filled.Search)
            MetalOutlinedButton(stringResource(R.string.disconnect), { runCatching { mgr.removeGroup(ch, listener("Disconnect")) }; P2pTransfer.stop(); info = null })
            MetalButton(stringResource(R.string.send_file), { picker.launch(arrayOf("*/*")) }, icon = Icons.Filled.Send, enabled = info?.groupFormed == true)
        }
        progress?.let { Progress(it) }
        ErrorText(t.error)
        info?.takeIf { it.groupFormed }?.let { Text(stringResource(R.string.p2p_connected, if (it.isGroupOwner) "owner" else "client"), color = Mtf.Ok) }
        SectionTitle(stringResource(R.string.peers, peers.size))
        peers.forEach { p ->
            ListRow(p.deviceName.ifBlank { p.deviceAddress }, "${p.deviceAddress} · " + when (p.status) { WifiP2pDevice.CONNECTED -> "connected"; WifiP2pDevice.INVITED -> "invited"; WifiP2pDevice.AVAILABLE -> "available"; WifiP2pDevice.FAILED -> "failed"; else -> "unavailable" },
                leading = { IconBadge(Icons.Filled.Smartphone, size = 34.dp) }) {
                runCatching { mgr.connect(ch, WifiP2pConfig().apply { deviceAddress = p.deviceAddress }, listener("Connect to ${p.deviceName}")) }
            }
        }
        OutputBox(log, minHeight = 60)
    }
}

// ---------------------------------------------------------------- built-in HTTP / FTP server

object Servers {
    var http: ShareHttpServer? = null
    var httpPort = 8080
    var ftp: MiniFtpServer? = null
    var ftpPort = 2121
    val log = androidx.compose.runtime.mutableStateOf("")
    fun l(s: String) { log.value = (log.value + s + "\n").takeLast(6000) }
}

@Composable
fun ShareServerScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val ip = remember { NetInfo.snapshot(ctx).ip ?: localIpFor() ?: "?" }
    var httpOn by remember { mutableStateOf(Servers.http != null) }
    var ftpOn by remember { mutableStateOf(Servers.ftp != null) }
    var upload by remember { mutableStateOf(true) }
    var ftpUser by remember { mutableStateOf("") }
    var ftpPass by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    val log by Servers.log
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach { Shares.add(ctx, it) }; refresh++ }
    ToolScaffold(stringResource(R.string.t_share), nav::back) {
        SectionTitle(stringResource(R.string.shared_files, Shares.files.size + refresh * 0))
        ButtonRow { MetalButton(stringResource(R.string.add_files), { picker.launch(arrayOf("*/*")) }, icon = Icons.Filled.Add); if (Shares.files.isNotEmpty()) MetalOutlinedButton(stringResource(R.string.clear), { Shares.files.clear(); refresh++ }) }
        Shares.files.forEach { f -> ListRow(f.name, "${if (f.size >= 0) fmtBytes(f.size) else ""} · ${f.mime}", leading = { IconBadge(fileIcon(f.name), size = 34.dp) },
            trailing = { IconButton({ Shares.files.remove(f); refresh++ }) { Icon(Icons.Filled.Close, null, tint = Mtf.Highlight) } }) }
        SectionTitle("HTTP")
        MetalCard(Modifier.fillMaxWidth()) {
            SwitchRow(stringResource(R.string.http_server), httpOn, { on ->
                if (on) runCatching { ShareHttpServer(ctx, Servers.httpPort, upload) { Servers.l(it) }.also { it.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false); Servers.http = it } }
                    .onSuccess { httpOn = true; Servers.l("HTTP server on http://$ip:${Servers.httpPort}/") }.onFailure { Servers.l("HTTP error: ${it.message}") }
                else { Servers.http?.stop(); Servers.http = null; httpOn = false }
            }, "http://$ip:${Servers.httpPort}/")
            SwitchRow(stringResource(R.string.allow_upload), upload, { upload = it }, stringResource(R.string.allow_upload_sub))
            if (httpOn) MetalOutlinedButton(stringResource(R.string.copy_link), { copy(ctx, "http://$ip:${Servers.httpPort}/") }, icon = Icons.Filled.ContentCopy)
        }
        SectionTitle("FTP")
        MetalCard(Modifier.fillMaxWidth()) {
            if (!ftpOn) { Field(ftpUser, { ftpUser = it }, stringResource(R.string.username), placeholder = stringResource(R.string.blank_anonymous)); Field(ftpPass, { ftpPass = it }, stringResource(R.string.password), password = true) }
            SwitchRow(stringResource(R.string.ftp_server), ftpOn, { on ->
                if (on) runCatching { MiniFtpServer(ctx, Servers.ftpPort, ftpUser, ftpPass) { Servers.l(it) }.also { it.start(); Servers.ftp = it } }
                    .onSuccess { ftpOn = true; Servers.l("FTP server on ftp://$ip:${Servers.ftpPort}/ (passive)") }.onFailure { Servers.l("FTP error: ${it.message}") }
                else { Servers.ftp?.stop(); Servers.ftp = null; ftpOn = false }
            }, "ftp://$ip:${Servers.ftpPort}/")
        }
        Note(stringResource(R.string.share_note))
        OutputBox(log, minHeight = 60)
    }
}
