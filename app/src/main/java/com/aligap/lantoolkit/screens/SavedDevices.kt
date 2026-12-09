@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package com.aligap.lantoolkit.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import com.aligap.lantoolkit.net.ConnSpec
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.launch

private fun deviceIcon(proto: String) = when (proto) {
    "SMB" -> Icons.Filled.Computer; "SFTP" -> Icons.Filled.Terminal; "WebDAV" -> Icons.Filled.Cloud; else -> Icons.Filled.Dns
}

fun deviceSub(s: ConnSpec): String {
    val addr = if (s.proto == "WebDAV") s.host else s.host + (if (s.port > 0) ":${s.port}" else "") + (if (s.share.isNotBlank()) "/${s.share.trim('/')}" else "")
    return listOf(s.proto + if (s.tls) "S" else "", addr, s.user.ifBlank { "guest" }).joinToString("  ·  ")
}

/** Saved remote devices: tap to reconnect, swipe or long-press for Delete/Edit, with undo. */
@Composable
fun SavedDevicesList(devices: List<ConnSpec>, onChanged: () -> Unit, onConnect: (ConnSpec) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var confirm by remember { mutableStateOf<ConnSpec?>(null) }
    var edit by remember { mutableStateOf<ConnSpec?>(null) }
    var menu by remember { mutableStateOf<ConnSpec?>(null) }

    fun remove(d: ConnSpec, askUndo: Boolean) {
        val idx = devices.indexOfFirst { com.aligap.lantoolkit.data.serverKeyOf(it) == com.aligap.lantoolkit.data.serverKeyOf(d) }.coerceAtLeast(0)
        FmStore.removeServer(ctx, d); onChanged()
        if (askUndo) scope.launch {
            snack.currentSnackbarData?.dismiss()
            val r = snack.showSnackbar(ctx.getString(R.string.fm_device_removed, d.label), actionLabel = ctx.getString(R.string.fm_undo), duration = SnackbarDuration.Short)
            if (r == SnackbarResult.ActionPerformed) { FmStore.restoreServer(ctx, d, idx); onChanged() }
        }
    }

    Box {
        Column {
            devices.forEach { d ->
                key(com.aligap.lantoolkit.data.serverKeyOf(d)) {
                    val state = rememberSwipeToDismissBoxState(confirmValueChange = { v -> if (v == SwipeToDismissBoxValue.EndToStart) { remove(d, true) }; false })
                    SwipeToDismissBox(state, enableDismissFromStartToEnd = false, backgroundContent = {
                        Box(Modifier.fillMaxSize().padding(vertical = 4.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFF4A1515)).padding(horizontal = 20.dp), contentAlignment = Alignment.CenterEnd) {
                            Icon(Icons.Filled.Delete, stringResource(R.string.delete), tint = Mtf.Danger)
                        }
                    }) {
                        val shape = RoundedCornerShape(18.dp)
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(shape).background(CardBrush).border(1.dp, Brush.verticalGradient(listOf(Color(0xFF5E646C), Color(0xFF1C1E22))), shape)
                            .combinedClickable(onClick = { onConnect(d) }, onLongClick = { menu = d }).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconBadge(deviceIcon(d.proto), size = 38.dp); Gap(12.dp)
                            Column(Modifier.weight(1f)) {
                                Text(d.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(deviceSub(d), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Box {
                                IconButton({ menu = d }) { Icon(Icons.Filled.MoreVert, null, tint = Mtf.Highlight) }
                                DropdownMenu(menu == d, { menu = null }, containerColor = Color(0xFF111215)) {
                                    DropdownMenuItem({ Text(stringResource(R.string.connect)) }, { menu = null; onConnect(d) }, leadingIcon = { Icon(Icons.Filled.Link, null) })
                                    DropdownMenuItem({ Text(stringResource(R.string.fm_edit)) }, { menu = null; edit = d }, leadingIcon = { Icon(Icons.Filled.Edit, null) })
                                    DropdownMenuItem({ Text(stringResource(R.string.delete), color = Mtf.Danger) }, { menu = null; confirm = d }, leadingIcon = { Icon(Icons.Filled.Delete, null, tint = Mtf.Danger) })
                                }
                            }
                        }
                    }
                }
            }
            Note(stringResource(R.string.fm_saved_devices_hint))
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter)) { data ->
            Snackbar(snackbarData = data, containerColor = Color(0xFF1A1D22), contentColor = Color.White, actionColor = Mtf.Accent)
        }
    }

    confirm?.let { d ->
        AlertDialog({ confirm = null }, containerColor = Color(0xFF0E0F12), title = { Text(stringResource(R.string.delete)) },
            text = { Text(stringResource(R.string.fm_device_delete_q, d.label)) },
            confirmButton = { TextButton({ confirm = null; remove(d, true) }) { Text(stringResource(R.string.delete), color = Mtf.Danger) } },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) } })
    }
    edit?.let { d -> EditDeviceDialog(d) { edited -> edit = null; if (edited != null) { FmStore.updateServer(ctx, d, edited); onChanged() } } }
}

@Composable
private fun EditDeviceDialog(d: ConnSpec, done: (ConnSpec?) -> Unit) {
    var name by remember { mutableStateOf(d.name) }
    var host by remember { mutableStateOf(d.host) }
    var port by remember { mutableStateOf(if (d.port > 0) "${d.port}" else "") }
    var share by remember { mutableStateOf(d.share) }
    var user by remember { mutableStateOf(d.user) }
    var pass by remember { mutableStateOf(d.pass) }
    var domain by remember { mutableStateOf(d.domain) }
    AlertDialog({ done(null) }, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp), title = { Text(stringResource(R.string.fm_edit_device)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Field(name, { name = it }, stringResource(R.string.fm_display_name), placeholder = d.copy(name = "").label)
                Field(host, { host = it }, if (d.proto == "WebDAV") "URL" else stringResource(R.string.host))
                if (d.proto == "FTP" || d.proto == "SFTP") Field(port, { port = it }, stringResource(R.string.port), number = true)
                if (d.proto == "SMB") Field(share, { share = it }, stringResource(R.string.smb_share))
                Field(user, { user = it }, stringResource(R.string.username))
                Field(pass, { pass = it }, stringResource(R.string.password), password = true)
                if (d.proto == "SMB") Field(domain, { domain = it }, stringResource(R.string.smb_domain))
            }
        },
        confirmButton = { TextButton({ done(d.copy(name = name.trim(), host = host.trim(), port = port.toIntOrNull() ?: 0, share = share.trim(), user = user, pass = pass, domain = domain)) }, enabled = host.isNotBlank()) { Text(stringResource(R.string.fm_save), color = Mtf.Accent) } },
        dismissButton = { TextButton({ done(null) }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
fun SavedDevicesDialog(c: FmController, close: () -> Unit) {
    val ctx = LocalContext.current
    var devices by remember { mutableStateOf(FmStore.servers(ctx)) }
    AlertDialog(close, containerColor = Color(0xFF0A0B0D), shape = RoundedCornerShape(22.dp),
        title = { Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Dns, null, tint = Mtf.Accent); Gap(8.dp); Text(stringResource(R.string.fm_saved_devices)) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (devices.isEmpty()) Note(stringResource(R.string.fm_no_saved_devices))
                else SavedDevicesList(devices, onChanged = { devices = FmStore.servers(ctx) }) { d ->
                    close(); c.remote.connect(d); c.goto = 1
                }
            }
        }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close), color = Mtf.Accent) } })
}
