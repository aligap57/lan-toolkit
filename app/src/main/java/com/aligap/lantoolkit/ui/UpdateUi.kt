package com.aligap.lantoolkit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.*

import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.aligap.lantoolkit.BuildConfig
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.data.CheckResult
import com.aligap.lantoolkit.data.Prefs
import com.aligap.lantoolkit.data.ReleaseInfo
import com.aligap.lantoolkit.data.Updater
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/** The release currently offered to the user (set by the automatic or the manual check); shown by [UpdateHost]. */
object UpdateState { var offered by mutableStateOf<ReleaseInfo?>(null) }

/** Runs the automatic once-a-day check when the app opens and shows the update dialog. */
@Composable
fun UpdateHost() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { Updater.autoCheck(ctx)?.let { UpdateState.offered = it } }
    UpdateState.offered?.let { UpdateDialog(it) { UpdateState.offered = null } }
}

/** Very small markdown renderer for release notes: `## headings`, `- bullets`, `**bold**`. */
fun renderNotes(md: String): AnnotatedString = buildAnnotatedString {
    md.lines().forEach { raw ->
        val l = raw.trimEnd().replace(Regex("</?[a-zA-Z][^>]*>"), "")
        when {
            l.isBlank() -> append("\n")
            l.startsWith("#") -> withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = Mtf.Accent)) { append(l.trimStart('#', ' ')) }.also { append("\n") }
            l.trimStart().startsWith("- ") || l.trimStart().startsWith("* ") -> { append("• "); bold(l.trimStart().drop(2)); append("\n") }
            else -> { bold(l); append("\n") }
        }
    }
}

private fun AnnotatedString.Builder.bold(s: String) {
    val parts = s.split("**")
    parts.forEachIndexed { i, p -> if (i % 2 == 1) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(p) } else append(p) }
}

private sealed interface Phase {
    object Idle : Phase
    data class Downloading(val frac: Float?) : Phase
    object NeedPermission : Phase
    data class Error(val res: Int) : Phase
}

@Composable
fun UpdateDialog(rel: ReleaseInfo, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val persian = ctx.resources.configuration.locales[0].language == "fa"
    val notes = remember(rel, persian) { renderNotes(Updater.notesFor(rel.body, persian)) }
    var phase by remember { mutableStateOf<Phase>(Phase.Idle) }
    var apk by remember { mutableStateOf<File?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    // back from the "install unknown apps" settings page: continue with the installation
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && phase is Phase.NeedPermission && Updater.canInstall(ctx)) apk?.let { Updater.install(ctx, it); phase = Phase.Idle }
        }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }

    fun start() {
        if (rel.apkUrl == null) { phase = Phase.Error(R.string.upd_no_apk); return }
        phase = Phase.Downloading(0f)
        job = scope.launch {
            try {
                val f = Updater.download(ctx, rel) { phase = Phase.Downloading(it) }
                if (!Updater.verifyApk(ctx, f)) { f.delete(); phase = Phase.Error(R.string.upd_mismatch); return@launch }
                apk = f
                if (Updater.canInstall(ctx)) { Updater.install(ctx, f); phase = Phase.Idle }
                else { phase = Phase.NeedPermission; Updater.openInstallPermissionSettings(ctx) }
            } catch (e: kotlinx.coroutines.CancellationException) { phase = Phase.Idle; throw e }
            catch (e: Exception) { phase = Phase.Error(R.string.upd_download_failed) }
        }
    }

    val busy = phase is Phase.Downloading
    AlertDialog({ if (!busy) onDismiss() }, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp),
        title = { Column { Text(stringResource(R.string.upd_title)); Text(stringResource(R.string.upd_version_line, BuildConfig.VERSION_NAME, rel.tag.trimStart('v', 'V')), style = MaterialTheme.typography.bodySmall, color = Mtf.Highlight) } },
        text = {
            Column(Modifier.fillMaxWidth()) {
                NotesBox(notes)
                if (notes.text.isBlank()) Text(stringResource(R.string.upd_no_notes), style = MaterialTheme.typography.bodySmall, color = Color(0xFF9A9CA4))
                when (val p = phase) {
                    is Phase.Downloading -> {
                        Column(Modifier.padding(top = 12.dp)) {
                            if (p.frac != null) LinearProgressIndicator({ p.frac }, Modifier.fillMaxWidth(), color = Mtf.Accent) else LinearProgressIndicator(Modifier.fillMaxWidth(), color = Mtf.Accent)
                            Text(if (p.frac != null) stringResource(R.string.upd_downloading, (p.frac * 100).toInt()) else stringResource(R.string.upd_downloading_unknown), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                    Phase.NeedPermission -> Text(stringResource(R.string.upd_perm_text), color = Mtf.Highlight, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 12.dp))
                    is Phase.Error -> Text(stringResource(p.res), color = Mtf.Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 12.dp))
                    Phase.Idle -> {}
                }
            }
        },
        confirmButton = {
            when (phase) {
                is Phase.Downloading -> TextButton({ job?.cancel() }) { Text(stringResource(R.string.upd_cancel), color = Mtf.Danger) }
                Phase.NeedPermission -> TextButton({ Updater.openInstallPermissionSettings(ctx) }) { Text(stringResource(R.string.upd_open_settings), color = Mtf.Accent) }
                else -> TextButton({ start() }) { Text(stringResource(R.string.upd_update), color = Mtf.Accent) }
            }
        },
        dismissButton = {
            if (!busy) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ onDismiss() }) { Text(stringResource(R.string.upd_later)) }
                TextButton({ Updater.skip(ctx, rel.tag); onDismiss() }) { Text(stringResource(R.string.upd_skip), color = Color(0xFF9A9CA4)) }
            }
        })
}

/** Scrollable release-notes block (fixed max height, always bounded) with a visible scrollbar on the side. */
@Composable
fun NotesBox(notes: AnnotatedString, maxHeight: androidx.compose.ui.unit.Dp = 280.dp) {
    val scroll = rememberScrollState()
    if (notes.text.isBlank()) return
    Box(Modifier.fillMaxWidth().heightIn(max = maxHeight)) {
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = 10.dp)) {
            Text(notes, style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content), color = Color(0xFFF4F4F6))
        }
        if (scroll.maxValue > 0 && scroll.maxValue != Int.MAX_VALUE) {
            androidx.compose.foundation.Canvas(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(4.dp).padding(vertical = 2.dp)) {
                val total = size.height
                val content = total + scroll.maxValue
                val thumb = (total * total / content).coerceAtLeast(24.dp.toPx()).coerceAtMost(total)
                val y = (total - thumb) * (scroll.value.toFloat() / scroll.maxValue)
                drawRoundRect(Color(0xFF3A3F47), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.width / 2))
                drawRoundRect(Mtf.Accent, topLeft = Offset(0f, y), size = Size(size.width, thumb), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.width / 2))
            }
        }
    }
}

/** Settings: "Check for updates" row (current version + last result) and the automatic-check switch. */
@Composable
fun UpdateSettings() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var auto by remember { mutableStateOf(Updater.autoEnabled(ctx)) }
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<CheckResult?>(null) }
    SectionTitle(stringResource(R.string.upd_section))
    MetalCard(Modifier.fillMaxWidth(), onClick = {
        if (!checking) { checking = true; scope.launch {
            val r = Updater.check(); result = r; checking = false
            if (r is CheckResult.Available) UpdateState.offered = r.release
        } }
    }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(Icons.Filled.SystemUpdate, size = 38.dp); Gap(12.dp)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.upd_check), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.upd_current, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val msg = when {
                    checking -> stringResource(R.string.upd_checking)
                    result is CheckResult.Available -> stringResource(R.string.upd_available, (result as CheckResult.Available).release.tag.trimStart('v', 'V'))
                    result is CheckResult.UpToDate -> stringResource(R.string.upd_uptodate)
                    result is CheckResult.Offline -> stringResource(R.string.upd_offline)
                    result is CheckResult.RateLimited -> stringResource(R.string.upd_ratelimit)
                    result is CheckResult.Failed -> stringResource(R.string.upd_failed)
                    else -> null
                }
                if (msg != null) Text(msg, style = MaterialTheme.typography.bodySmall, color = if (result is CheckResult.Available) Mtf.Accent else if (result is CheckResult.UpToDate || checking) Mtf.Highlight else Mtf.Danger)
            }
            Icon(Icons.Filled.ChevronRight, null, tint = Mtf.Highlight)
        }
    }
    MetalCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        SwitchRow(stringResource(R.string.upd_auto), auto, { auto = it; Prefs.putBool(ctx, "update_auto", it) }, stringResource(R.string.upd_auto_sub))
    }
}

/** Settings › Updates: "What's new" in the installed version, fetched by tag. */
@Composable
fun WhatsNewSettings() {
    val ctx = LocalContext.current
    val persian = ctx.resources.configuration.locales[0].language == "fa"
    var open by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var rel by remember { mutableStateOf<ReleaseInfo?>(null) }
    var tried by remember { mutableStateOf(false) }
    LaunchedEffect(open) {
        if (open && !tried) { loading = true; rel = Updater.installedNotes(); loading = false; tried = true }
    }
    MetalCard(Modifier.fillMaxWidth().padding(top = 8.dp), onClick = { open = !open }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.upd_whats_new, BuildConfig.VERSION_NAME), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, tint = Mtf.Highlight)
        }
        if (open) {
            VGap(6.dp)
            val r = rel
            when {
                loading -> Text(stringResource(R.string.upd_checking), style = MaterialTheme.typography.bodySmall, color = Mtf.Highlight)
                r == null -> Text(stringResource(R.string.upd_notes_unavailable), style = MaterialTheme.typography.bodySmall, color = Color(0xFF9A9CA4))
                else -> {
                    val notes = remember(r, persian) { renderNotes(Updater.notesFor(r.body, persian)) }
                    if (notes.text.isBlank()) Text(stringResource(R.string.upd_no_notes), style = MaterialTheme.typography.bodySmall, color = Color(0xFF9A9CA4)) else NotesBox(notes, 320.dp)
                }
            }
        }
    }
}
