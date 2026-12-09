package com.aligap.lantoolkit.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun apClock(sec: Double?): String {
    val s = (sec ?: return "--:--").toLong().coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Short capability line for a receiver: model · Video/Photo/Audio · AirPlay 1/2 · PIN. */
@Composable
fun airPlayCaps(d: AirPlayDevice): String = listOfNotNull(
    d.model,
    listOfNotNull(if (d.video) "Video" else null, if (d.photoOk) "Photo" else null, if (d.audio) "Audio" else null, if (d.screen) "Mirroring" else null).joinToString("/").ifBlank { null },
    if (d.airplay2) "AirPlay 2" else "AirPlay 1",
    if (d.pinRequired || d.pw) stringResource(R.string.ap_pin) else null,
    if (d.uxplay) "UxPlay" else null,
).joinToString(" · ")

@Composable
fun AirPlayScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var receivers by remember { mutableStateOf<List<AirPlayDevice>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(0) }
    val device by AirPlaySession.device.collectAsState()
    val title by AirPlaySession.title.collectAsState()
    val pos by AirPlaySession.position.collectAsState()
    val dur by AirPlaySession.duration.collectAsState()
    val playing by AirPlaySession.playing.collectAsState()
    val err by AirPlaySession.error.collectAsState()
    val busy by AirPlaySession.busy.collectAsState()
    val log by AirPlaySession.log.collectAsState()
    val needPw by AirPlaySession.needPassword.collectAsState()
    var url by remember { mutableStateOf("") }
    var drag by remember { mutableStateOf<Float?>(null) }
    var volume by remember { mutableFloatStateOf(1f) }
    var details by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    WhileVisible({ visible = true }, { visible = false })

    LaunchedEffect(round) {
        searching = true
        receivers = withContext(Dispatchers.IO) { runCatching { AirPlayDiscovery.discover(ctx) }.getOrDefault(emptyList()) }
        AirPlaySession.addLog("discovery: ${receivers.size} receiver(s)")
        searching = false
    }
    LaunchedEffect(visible, device, title) {
        if (!visible || device == null || title == null) return@LaunchedEffect
        while (true) { withContext(Dispatchers.IO) { AirPlaySession.poll(ctx) }; delay(1000) }
    }
    fun bg(block: () -> Unit) { scope.launch { withContext(Dispatchers.IO) { block() } } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) bg {
            val (name, size0) = uriName(ctx, uri)
            val size = if (size0 > 0) size0 else runCatching { ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }.getOrDefault(-1L)
            AirPlaySession.castItem(ctx, CastItem(name, size, contentUri = uri))
        }
    }

    val mirroring by com.aligap.lantoolkit.data.MirrorService.active.collectAsState()
    val notifGate = rememberNotificationGate()
    val projectionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = device; val data = r.data
        if (r.resultCode == android.app.Activity.RESULT_OK && d != null && data != null) com.aligap.lantoolkit.data.MirrorService.start(ctx, r.resultCode, data, d)
        else AirPlaySession.addLog("mirror: screen capture not allowed")
    }
    fun startMirror() {
        val mpm = ctx.getSystemService(android.media.projection.MediaProjectionManager::class.java)
        notifGate { projectionLauncher.launch(mpm.createScreenCaptureIntent()) }
    }
    ToolScaffold(stringResource(R.string.t_airplay), nav::back, actions = {
        if (searching) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Mtf.Accent)
        else IconButton({ round++ }) { Icon(Icons.Filled.Refresh, stringResource(R.string.cast_search_again)) }
    }) {
        SectionTitle(stringResource(R.string.ap_receivers, receivers.size))
        if (receivers.isEmpty() && !searching) Note(stringResource(R.string.ap_none))
        receivers.forEach { d ->
            val sel = device?.key == d.key
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(14.dp)).background(if (sel) Mtf.ChipFill else Color(0xFF0B0C0F))
                .border(1.dp, MetallicSilverBrush, RoundedCornerShape(14.dp)).clickable { AirPlaySession.select(ctx, d) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                IconBadge(Icons.Filled.Airplay, size = 38.dp); Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(airPlayCaps(d) + " · ${d.ip}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8), maxLines = 2)
                }
                if (sel) Icon(Icons.Filled.CheckCircle, null, tint = Mtf.Accent)
            }
        }
        device?.let { d ->
            Spacer(Modifier.height(8.dp))
            MetalCard(Modifier.fillMaxWidth()) {
                Text(d.name, style = MaterialTheme.typography.titleMedium)
                if (title != null) Text(title ?: "", style = MaterialTheme.typography.bodyMedium.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content), color = Mtf.Highlight, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp), color = Mtf.Accent)
                val dd = dur
                if (dd != null && dd > 0) {
                    Slider(drag ?: (pos ?: 0.0).toFloat().coerceIn(0f, dd.toFloat()), { drag = it }, valueRange = 0f..dd.toFloat(),
                        onValueChangeFinished = { val t = drag?.toDouble(); drag = null; if (t != null) { AirPlaySession.position.value = t; bg { AirPlaySession.run(ctx) { it.scrub(t) } } } },
                        colors = SliderDefaults.colors(thumbColor = Mtf.Accent, activeTrackColor = Mtf.Accent, inactiveTrackColor = Color(0xFF2A2E35)))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(apClock(drag?.toDouble() ?: pos), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    IconButton({ val t = ((pos ?: 0.0) - 10).coerceAtLeast(0.0); AirPlaySession.position.value = t; bg { AirPlaySession.run(ctx) { it.scrub(t) } } }, enabled = title != null) { Icon(Icons.Filled.Replay10, "-10s") }
                    IconButton({ bg { AirPlaySession.run(ctx) { it.rate(if (playing) 0.0 else 1.0); AirPlaySession.playing.value = !playing } } }, enabled = title != null) {
                        Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, stringResource(R.string.mp_play_pause), Modifier.size(34.dp), tint = Mtf.Accent)
                    }
                    IconButton({ bg { AirPlaySession.stop(ctx) } }, enabled = title != null) { Icon(Icons.Filled.Stop, stringResource(R.string.stop)) }
                    IconButton({ val t = (pos ?: 0.0) + 10; AirPlaySession.position.value = t; bg { AirPlaySession.run(ctx) { it.scrub(t) } } }, enabled = title != null) { Icon(Icons.Filled.Forward10, "+10s") }
                    Text(apClock(dur), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
                }
                if (d.volumeOk) Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.VolumeUp, null)
                    Slider(volume, { volume = it }, valueRange = 0f..1f, onValueChangeFinished = { bg { AirPlaySession.run(ctx) { it.volume(volume.toDouble()) } } })
                }
                if (mirroring != null) MetalButton(stringResource(R.string.ap_mirror_stop), { com.aligap.lantoolkit.data.MirrorService.stop(ctx) }, Modifier.fillMaxWidth(), icon = Icons.Filled.StopScreenShare, danger = true)
                else if (d.screen || d.uxplay) MetalButton(stringResource(R.string.ap_mirror), { startMirror() }, Modifier.fillMaxWidth(), icon = Icons.Filled.ScreenShare)
                if (mirroring != null) Text(stringResource(R.string.ap_mirror_on, mirroring ?: ""), color = Mtf.Ok, style = MaterialTheme.typography.bodySmall)
                err?.let { ErrorText(it) }
                Field(url, { url = it }, stringResource(R.string.ap_media_url))
                ButtonRow {
                    MetalButton(stringResource(R.string.cast), { val u = url.trim(); bg { AirPlaySession.castUrl(ctx, u) } }, enabled = url.isNotBlank(), icon = Icons.Filled.Airplay)
                    MetalOutlinedButton(stringResource(R.string.dlna_choose_phone), { picker.launch(if (d.photoOk) arrayOf("video/*", "audio/*", "image/*") else arrayOf("video/*", "audio/*")) }, icon = Icons.Filled.PhoneAndroid)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        MetalCard(Modifier.fillMaxWidth(), onClick = { details = !details }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ap_details), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Icon(if (details) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, tint = Mtf.Highlight)
            }
            if (details) {
                Spacer(Modifier.height(6.dp))
                Text(log.joinToString("\n").ifBlank { "—" }, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Color(0xFFC9C8CF))
            }
        }
        Note(stringResource(R.string.ap_mirror_note))
        Note(stringResource(R.string.ap_note))
    }
    if (needPw) {
        var pw by remember { mutableStateOf("") }
        AlertDialog({ AirPlaySession.needPassword.value = false }, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp),
            title = { Text(stringResource(R.string.ap_password_title)) },
            text = { Field(pw, { pw = it }, stringResource(R.string.ap_password), password = true) },
            confirmButton = { TextButton({ AirPlaySession.setPassword(ctx, pw) }) { Text(stringResource(R.string.save), color = Mtf.Accent) } },
            dismissButton = { TextButton({ AirPlaySession.needPassword.value = false }) { Text(stringResource(R.string.cancel)) } })
    }
}

