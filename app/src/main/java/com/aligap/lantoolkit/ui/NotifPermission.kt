package com.aligap.lantoolkit.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.data.Prefs

object NotifPermission {
    fun granted(ctx: Context) = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    fun openSettings(ctx: Context) {
        val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }.onFailure {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
}

/** Short in-app rationale (app theme) shown before the system prompt. */
@Composable
fun NotificationRationaleDialog(onAllow: () -> Unit, onLater: () -> Unit) {
    AlertDialog(onLater, containerColor = Color(0xFF0B0C0F), shape = RoundedCornerShape(22.dp),
        icon = { IconBadge(Icons.Filled.NotificationsActive, size = 48.dp) },
        title = { Text(stringResource(R.string.notif_perm_title)) },
        text = { Text(stringResource(R.string.notif_perm_text)) },
        confirmButton = { TextButton(onAllow) { Text(stringResource(R.string.notif_perm_allow), color = Mtf.Accent) } },
        dismissButton = { TextButton(onLater) { Text(stringResource(R.string.notif_perm_later)) } })
}

/** First launch (Android 13+): rationale card, then the system prompt. Asked only once; afterwards Settings has an "Enable notifications" entry. */
@Composable
fun FirstLaunchNotificationPrompt() {
    val ctx = LocalContext.current
    var show by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 && !NotifPermission.granted(ctx) && !Prefs.bool(ctx, "notif_prompt_asked", false)) show = true
    }
    if (show) NotificationRationaleDialog(
        onAllow = { show = false; Prefs.putBool(ctx, "notif_prompt_asked", true); launcher.launch(Manifest.permission.POST_NOTIFICATIONS) },
        onLater = { show = false; Prefs.putBool(ctx, "notif_prompt_asked", true) })
}

/**
 * Runs [action] after checking the notification permission. If it is missing, shows the rationale once more and asks
 * (or opens the notification settings when the system won't show the prompt), then runs [action] anyway: the feature still
 * works, only its notification may be hidden.
 */
@Composable
fun rememberNotificationGate(): (() -> Unit) -> Unit {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var ask by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pending?.invoke(); pending = null }
    if (ask) NotificationRationaleDialog(
        onAllow = { ask = false; launcher.launch(Manifest.permission.POST_NOTIFICATIONS) },
        onLater = { ask = false; pending?.invoke(); pending = null })
    return { action ->
        if (Build.VERSION.SDK_INT < 33 || NotifPermission.granted(ctx)) action()
        else { pending = action; ask = true }
    }
}
