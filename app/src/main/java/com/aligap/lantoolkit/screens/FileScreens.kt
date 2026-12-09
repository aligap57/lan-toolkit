package com.aligap.lantoolkit.screens
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    // phone file -> served by the local media server (same as "Play on device") and cast to the selected renderer
    val phonePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) t.run {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val (name, size0) = uriName(ctx, uri)
            val size = if (size0 > 0) size0 else runCatching { ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }.getOrDefault(-1L)
            val item = CastItem(name, size, contentUri = uri)
            MediaServer.register(listOf(item)); MediaServer.start(ctx)
            val ip = NetInfo.snapshot(ctx).ip ?: throw IllegalStateException(ctx.getString(R.string.cast_need_wifi))
            renderer?.let { Dlna.cast(it, MediaServer.url(ip, item), name, item.mime) }
        }
    }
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
                DlnaSeekBar(r)
                if (r.rcUrl != null) Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.VolumeUp, null); Slider(volume, { volume = it }, valueRange = 0f..100f, onValueChangeFinished = { t.run { Dlna.volume(r, volume.toInt()) } }) }
                Field(castUrl, { castUrl = it }, stringResource(R.string.dlna_cast_url))
                MetalButton(stringResource(R.string.cast), { t.run { Dlna.cast(r, castUrl.trim(), castUrl.substringAfterLast('/'), mimeOf(castUrl)) } }, enabled = castUrl.isNotBlank())
                MetalOutlinedButton(stringResource(R.string.dlna_choose_phone), { phonePicker.launch(arrayOf("video/*", "audio/*", "image/*")) }, icon = Icons.Filled.PhoneAndroid)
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
    /** Bumped when a server starts/stops outside the screen (notification Stop). */
    val changed = androidx.compose.runtime.mutableStateOf(0)
    fun l(s: String) { log.value = (log.value + s + "\n").takeLast(6000) }
}

@Composable
fun ShareServerScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val ip = remember { NetInfo.snapshot(ctx).ip ?: localIpFor() ?: "?" }
    val serverTick by Servers.changed
    val httpOn = serverTick.let { Servers.http != null }
    val ftpOn = Servers.ftp != null
    var upload by remember { mutableStateOf(true) }
    var ftpUser by remember { mutableStateOf("") }
    var ftpPass by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    val log by Servers.log
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach { Shares.add(ctx, it) }; refresh++ }
    val notifGate = com.aligap.lantoolkit.ui.rememberNotificationGate()
    ToolScaffold(stringResource(R.string.t_share), nav::back) {
        SectionTitle(stringResource(R.string.shared_files, Shares.files.size + refresh * 0))
        ButtonRow { MetalButton(stringResource(R.string.add_files), { picker.launch(arrayOf("*/*")) }, icon = Icons.Filled.Add); if (Shares.files.isNotEmpty()) MetalOutlinedButton(stringResource(R.string.clear), { Shares.files.clear(); refresh++ }) }
        Shares.files.forEach { f -> ListRow(f.name, "${if (f.size >= 0) fmtBytes(f.size) else ""} · ${f.mime}", leading = { IconBadge(fileIcon(f.name), size = 34.dp) },
            trailing = { IconButton({ Shares.files.remove(f); refresh++ }) { Icon(Icons.Filled.Close, null, tint = Mtf.Highlight) } }) }
        SectionTitle("HTTP")
        MetalCard(Modifier.fillMaxWidth()) {
            SwitchRow(stringResource(R.string.http_server), httpOn, { on ->
                if (on) notifGate { com.aligap.lantoolkit.data.ShareService.startHttp(ctx, upload) } else com.aligap.lantoolkit.data.ShareService.stopHttp(ctx)
            }, "http://$ip:${Servers.httpPort}/")
            SwitchRow(stringResource(R.string.allow_upload), upload, { upload = it }, stringResource(R.string.allow_upload_sub))
            if (httpOn) MetalOutlinedButton(stringResource(R.string.copy_link), { copy(ctx, "http://$ip:${Servers.httpPort}/") }, icon = Icons.Filled.ContentCopy)
        }
        SectionTitle("FTP")
        MetalCard(Modifier.fillMaxWidth()) {
            if (!ftpOn) { Field(ftpUser, { ftpUser = it }, stringResource(R.string.username), placeholder = stringResource(R.string.blank_anonymous)); Field(ftpPass, { ftpPass = it }, stringResource(R.string.password), password = true) }
            SwitchRow(stringResource(R.string.ftp_server), ftpOn, { on ->
                if (on) notifGate { com.aligap.lantoolkit.data.ShareService.startFtp(ctx, ftpUser, ftpPass) } else com.aligap.lantoolkit.data.ShareService.stopFtp(ctx)
            }, "ftp://$ip:${Servers.ftpPort}/")
        }
        Note(stringResource(R.string.share_note))
        OutputBox(log, minHeight = 60)
    }
}

private fun clock(sec: Long): String {
    val s = sec.coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/**
 * Seek bar + elapsed / total time for the selected DLNA renderer. Polls AVTransport GetPositionInfo about every second while the
 * screen is visible; dragging seeks (REL_TIME) on release. Hidden when the renderer doesn't report a position.
 */
@Composable
private fun DlnaSeekBar(r: Dlna.Renderer) {
    val scope = rememberCoroutineScope()
    var visible by remember { mutableStateOf(false) }
    WhileVisible({ visible = true }, { visible = false })
    var rel by remember(r) { mutableStateOf<Long?>(null) }
    var dur by remember(r) { mutableStateOf<Long?>(null) }
    var title by remember(r) { mutableStateOf<String?>(null) }
    var state by remember(r) { mutableStateOf<String?>(null) }
    var unsupported by remember(r) { mutableStateOf(false) }
    var fails by remember(r) { mutableIntStateOf(0) }
    var drag by remember(r) { mutableStateOf<Float?>(null) }
    var holdUntil by remember(r) { mutableLongStateOf(0L) }

    suspend fun refresh() {
        val p = withContext(Dispatchers.IO) { runCatching { Dlna.position(r) }.getOrNull() }
        if (p == null) return
        if (p.relSec == null && p.durSec == null) { if (++fails >= 3) unsupported = true } else { fails = 0; unsupported = false }
        if (System.currentTimeMillis() >= holdUntil) rel = p.relSec ?: rel
        dur = p.durSec ?: dur
        title = p.title ?: title
        state = p.state ?: state
    }
    LaunchedEffect(r, visible) {
        if (!visible) return@LaunchedEffect
        while (true) { refresh(); delay(1000) }
    }
    if (unsupported) return
    val d = dur
    val shown = drag?.toLong() ?: rel
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        if (!title.isNullOrBlank() || !state.isNullOrBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title ?: "", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content))
            state?.let { Text(it.lowercase().replaceFirstChar { c -> c.uppercase() }, style = MaterialTheme.typography.labelSmall, color = Mtf.Highlight) }
        }
        if (d != null && d > 0) {
            Slider((shown ?: 0L).toFloat().coerceIn(0f, d.toFloat()), { drag = it }, valueRange = 0f..d.toFloat(),
                onValueChangeFinished = {
                    val target = drag?.toLong()
                    drag = null
                    if (target != null) { rel = target; holdUntil = System.currentTimeMillis() + 2500; scope.launch { withContext(Dispatchers.IO) { runCatching { Dlna.seek(r, target) } } } }
                },
                colors = SliderDefaults.colors(thumbColor = Mtf.Accent, activeTrackColor = Mtf.Accent, inactiveTrackColor = Color(0xFF2A2E35)))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(shown?.let { clock(it) } ?: "--:--", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            IconButton({
                val t = ((rel ?: 0L) - 10).coerceAtLeast(0); rel = t; holdUntil = System.currentTimeMillis() + 2500
                scope.launch { withContext(Dispatchers.IO) { runCatching { Dlna.seek(r, t) } } }
            }, enabled = d != null && d > 0) { Icon(Icons.Filled.Replay10, "-10s", tint = Color.White) }
            IconButton({
                val t = ((rel ?: 0L) + 10).let { if (d != null && d > 0) it.coerceAtMost(d) else it }; rel = t; holdUntil = System.currentTimeMillis() + 2500
                scope.launch { withContext(Dispatchers.IO) { runCatching { Dlna.seek(r, t) } } }
            }, enabled = d != null && d > 0) { Icon(Icons.Filled.Forward10, "+10s", tint = Color.White) }
            Text(d?.let { clock(it) } ?: "--:--", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
        }
    }
}
