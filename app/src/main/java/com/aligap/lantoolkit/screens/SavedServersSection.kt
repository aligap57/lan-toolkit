package com.aligap.lantoolkit.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.data.FmStore
import com.aligap.lantoolkit.data.serverKeyOf
import com.aligap.lantoolkit.net.ConnSpec
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/** "Saved" section at the top of the Devices tab: every saved remote (SMB/FTP/SFTP/WebDAV), even when not on that network. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SavedServersSection() {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    var devices by remember { mutableStateOf<List<ConnSpec>>(emptyList()) }
    LaunchedEffect(Unit) { devices = withContext(Dispatchers.IO) { runCatching { FmStore.servers(ctx) }.getOrDefault(emptyList()) } }
    // status: null = checking, true = port reachable, false = offline
    val status = remember { mutableStateMapOf<String, Boolean?>() }
    var visible by remember { mutableStateOf(false) }
    WhileVisible({ visible = true }, { visible = false })
    LaunchedEffect(devices, visible) {
        if (!visible) return@LaunchedEffect
        while (true) {
            devices.forEach { d ->
                val k = serverKeyOf(d)
                withContext(Dispatchers.IO) {
                    val port = serverPort(d)
                    val ok = runCatching {
                        val host = serverHost(d)
                        if (host.isBlank()) false else Socket().use { it.connect(InetSocketAddress(host, port), 1500); true }
                    }.getOrDefault(false)
                    withContext(Dispatchers.Main) { status[k] = ok }
                }
            }
            delay(20_000)
        }
    }
    var menu by remember { mutableStateOf<ConnSpec?>(null) }
    var edit by remember { mutableStateOf<ConnSpec?>(null) }
    var confirm by remember { mutableStateOf<ConnSpec?>(null) }
    if (devices.isEmpty()) return
    SectionTitle(stringResource(R.string.dev_saved))
    devices.forEach { d ->
        key(serverKeyOf(d)) {
            val st = status[serverKeyOf(d)]
            val shape = RoundedCornerShape(18.dp)
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(shape).background(CardBrush).border(1.dp, Brush.verticalGradient(listOf(Color(0xFF5E646C), Color(0xFF1C1E22))), shape)
                .combinedClickable(onClick = { nav.tool("filemanager", extra = "saved:" + serverKeyOf(d)) }, onLongClick = { menu = d }).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box {
                    IconBadge(when (d.proto) { "SMB" -> Icons.Filled.Computer; "SFTP" -> Icons.Filled.Terminal; "WebDAV" -> Icons.Filled.Cloud; else -> Icons.Filled.Dns }, size = 38.dp)
                    Box(Modifier.align(Alignment.BottomEnd).size(12.dp).clip(CircleShape).background(Color.Black).padding(2.dp).clip(CircleShape)
                        .background(when (st) { true -> Mtf.Ok; false -> Mtf.Danger; null -> Color(0xFF5E646C) }))
                }
                Gap(12.dp)
                Column(Modifier.weight(1f)) {
                    Text(d.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(deviceSub(d), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text(stringResource(when (st) { true -> R.string.dev_online; false -> R.string.dev_offline; null -> R.string.dev_checking }),
                    style = MaterialTheme.typography.labelSmall, color = when (st) { true -> Mtf.Ok; false -> Color(0xFF9AA0A8); null -> Color(0xFF5E646C) })
                Box {
                    IconButton({ menu = d }) { Icon(Icons.Filled.MoreVert, null, tint = Mtf.Highlight) }
                    DropdownMenu(menu == d, { menu = null }, containerColor = Color(0xFF111215)) {
                        DropdownMenuItem({ Text(stringResource(R.string.connect)) }, { menu = null; nav.tool("filemanager", extra = "saved:" + serverKeyOf(d)) }, leadingIcon = { Icon(Icons.Filled.Link, null) })
                        DropdownMenuItem({ Text(stringResource(R.string.fm_edit)) }, { menu = null; edit = d }, leadingIcon = { Icon(Icons.Filled.Edit, null) })
                        DropdownMenuItem({ Text(stringResource(R.string.delete), color = Mtf.Danger) }, { menu = null; confirm = d }, leadingIcon = { Icon(Icons.Filled.Delete, null, tint = Mtf.Danger) })
                    }
                }
            }
        }
    }
    SectionTitle(stringResource(R.string.dev_found))
    edit?.let { d -> EditDeviceDialog(d) { edited -> edit = null; if (edited != null) { FmStore.updateServer(ctx, d, edited); devices = FmStore.servers(ctx) } } }
    confirm?.let { d ->
        AlertDialog({ confirm = null }, containerColor = Color(0xFF0E0F12), title = { Text(stringResource(R.string.delete)) },
            text = { Text(stringResource(R.string.fm_device_delete_q, d.label)) },
            confirmButton = { TextButton({ confirm = null; FmStore.removeServer(ctx, d); devices = FmStore.servers(ctx) }) { Text(stringResource(R.string.delete), color = Mtf.Danger) } },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

fun serverHost(d: ConnSpec): String {
    val h = d.host.trim()
    if (h.contains("://")) return runCatching { URI(h).host }.getOrNull() ?: ""
    return h.substringBefore('/').substringBefore(':')
}
fun serverPort(d: ConnSpec): Int {
    if (d.port > 0) return d.port
    if (d.proto == "WebDAV" || d.host.contains("://")) {
        val uriPort = runCatching { URI(if (d.host.contains("://")) d.host else "http://${d.host}").port }.getOrDefault(-1)
        if (uriPort > 0) return uriPort
        return if (d.host.startsWith("https", true) || d.tls) 443 else 80
    }
    return when (d.proto) { "SMB" -> 445; "FTP" -> 21; "SFTP" -> 22; else -> 80 }
}
