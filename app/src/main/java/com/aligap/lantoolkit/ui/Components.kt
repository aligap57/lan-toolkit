package com.aligap.lantoolkit.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aligap.lantoolkit.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolScaffold(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}, scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(containerColor = Color.Black, topBar = {
        MetalHeaderBox {
            TopAppBar(title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                actions = actions, colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent))
        }
    }) { pad ->
        val m = Modifier.fillMaxSize().padding(pad).padding(horizontal = 14.dp)
        Column(if (scroll) m.verticalScroll(rememberScrollState()) else m) {
            VGap(10.dp); content(); VGap(24.dp)
        }
    }
}

@Composable
fun Field(value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier, number: Boolean = false, password: Boolean = false,
          singleLine: Boolean = true, minLines: Int = 1, placeholder: String? = null) {
    OutlinedTextField(value, onChange, modifier.fillMaxWidth().padding(vertical = 3.dp), label = { Text(label) }, singleLine = singleLine, minLines = minLines,
        placeholder = placeholder?.let { { Text(it, color = Color(0xFF6E7078)) } },
        keyboardOptions = KeyboardOptions(keyboardType = when { number -> KeyboardType.Number; password -> KeyboardType.Password; else -> KeyboardType.Uri }),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Color(0xFF5E646C), focusedBorderColor = Mtf.Accent, focusedContainerColor = Color(0xFF07080A), unfocusedContainerColor = Color(0xFF07080A)))
}

@Composable
fun <T> Dropdown(label: String, options: List<T>, selected: T, onSelect: (T) -> Unit, text: (T) -> String = { it.toString() }, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier.padding(vertical = 3.dp)) {
        MetalOutlinedButton("$label: ${text(selected)}", { open = true }, Modifier.fillMaxWidth(), Icons.Filled.ArrowDropDown)
        DropdownMenu(open, { open = false }, Modifier.background(Color(0xFF101114))) {
            options.forEach { o -> DropdownMenuItem(text = { Text(text(o)) }, onClick = { onSelect(o); open = false }) }
        }
    }
}

@Composable
fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit, sub: String? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(text, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange, colors = SwitchDefaults.colors(checkedTrackColor = Mtf.GradTop, checkedThumbColor = Color.White, checkedBorderColor = Mtf.Accent))
    }
}

/** Monospace selectable console output with copy action. */
@Composable
fun OutputBox(text: String, modifier: Modifier = Modifier, minHeight: Int = 120) {
    val ctx = LocalContext.current
    MetalCard(modifier.fillMaxWidth().padding(vertical = 6.dp), padding = 10.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.output), color = Mtf.Accent, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = { copy(ctx, text) }) { Icon(Icons.Filled.ContentCopy, stringResource(R.string.copy), tint = Mtf.Highlight) }
        }
        SelectionContainer {
            Text(text.ifEmpty { "…" }, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp, color = Color(0xFFE2E6EC),
                modifier = Modifier.heightIn(min = minHeight.dp).horizontalScroll(rememberScrollState()))
        }
    }
}

@Composable
fun Progress(fraction: Float?) {
    if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp), color = Mtf.Accent, trackColor = Color(0xFF1A1C20))
    else LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth().padding(vertical = 6.dp), color = Mtf.Accent, trackColor = Color(0xFF1A1C20))
}

@Composable
fun ButtonRow(content: @Composable RowScope.() -> Unit) =
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content)

@Composable
fun ErrorText(msg: String?) { if (msg != null) Text(msg, color = Mtf.Danger, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 4.dp)) }

@Composable
fun Note(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
}

fun copy(ctx: Context, text: String) {
    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("LAN Toolkit", text))
    Toast.makeText(ctx, R.string.copied, Toast.LENGTH_SHORT).show()
}

fun toast(ctx: Context, text: String) = Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()

/** A cancellable background task bound to the screen, with running / error state. */
class Task(private val scope: CoroutineScope) {
    var running by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null)
    private var job: Job? = null
    fun run(block: suspend CoroutineScope.() -> Unit) {
        job?.cancel(); error = null; running = true
        job = scope.launch {
            try { withContext(Dispatchers.IO) { block() } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Throwable) { error = (e.message ?: e.javaClass.simpleName).take(400) }
            finally { running = false }
        }
    }
    fun cancel() { job?.cancel(); running = false }
}

@Composable
fun rememberTask(): Task {
    val scope = rememberCoroutineScope()
    val t = remember { Task(scope) }
    DisposableEffect(Unit) { onDispose { t.cancel() } }
    return t
}

/** Runtime permissions needed for Wi-Fi scanning / SSID / Wi-Fi Direct. */
fun wifiPermissions(): Array<String> = buildList {
    add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
}.toTypedArray()

fun hasPerms(ctx: Context, perms: Array<String>) = perms.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }

/** Shows a card asking for permissions until granted; [content] renders afterwards (also shown, with the card, if denied). */
@Composable
fun PermissionGate(perms: Array<String>, rationale: String, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(hasPerms(ctx, perms)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted = hasPerms(ctx, perms) || it.values.any { v -> v } }
    if (!granted) MetalCard(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(stringResource(R.string.perm_title), style = MaterialTheme.typography.titleMedium)
        Text(rationale, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 6.dp))
        MetalButton(stringResource(R.string.grant), { launcher.launch(perms) })
    }
    content()
}

@Composable
fun ListRow(title: String, sub: String?, modifier: Modifier = Modifier, leading: @Composable (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null, onClick: (() -> Unit)? = null) {
    MetalCard(modifier.fillMaxWidth().padding(vertical = 4.dp), onClick = onClick, padding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (leading != null) { leading(); Gap(12.dp) }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!sub.isNullOrBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (trailing != null) trailing()
        }
    }
}

val Pad0 = PaddingValues(0.dp)
@Suppress("unused") private val unusedH = Modifier.height(0.dp).statusBarsPadding()
