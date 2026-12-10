package com.aligap.lantoolkit.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aligap.lantoolkit.MainActivity
import com.aligap.lantoolkit.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Foreground service that keeps terminal sessions (SSH / Telnet / raw TCP) alive while the app is in the background.
 *  Runs only while at least one session is connected. */
class TerminalService : Service() {
    companion object {
        const val CH = "terminal_sessions"; const val NID = 4444
        const val A_DISCONNECT = "terminal.disconnect"; const val EXTRA_ID = "id"
        fun start(ctx: Context) { runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, TerminalService::class.java)) } }
        fun stop(ctx: Context) { runCatching { ctx.stopService(Intent(ctx, TerminalService::class.java)) } }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            TerminalSessions.sessions.collect { l ->
                val live = l.filter { it.connected.value }
                if (foreground) {
                    if (live.isEmpty()) stopSelf() else getSystemService(NotificationManager::class.java).notify(NID, notification(live))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == A_DISCONNECT) {
            val id = intent.getIntExtra(EXTRA_ID, -1)
            TerminalSessions.sessions.value.firstOrNull { it.id == id }?.close(applicationContext)
        }
        val live = TerminalSessions.connected()
        val n = notification(live)
        if (!foreground) {
            val ok = runCatching {
                ServiceCompat.startForeground(this, NID, n, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
            }.isSuccess
            foreground = ok
        } else runCatching { getSystemService(NotificationManager::class.java).notify(NID, n) }
        if (live.isEmpty()) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun openIntent(s: TerminalSession?, code: Int) = PendingIntent.getActivity(this, code,
        Intent(this, MainActivity::class.java).putExtra("route", "tool/${s?.toolId ?: "telnet"}").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(live: List<TerminalSession>): Notification {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH, getString(R.string.term_channel), NotificationManager.IMPORTANCE_LOW))
        val first = live.firstOrNull()
        val b = NotificationCompat.Builder(this, CH).setSmallIcon(R.drawable.ic_stat_lan).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(openIntent(first, 4400)).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentTitle(if (live.size <= 1) getString(R.string.term_connected, first?.label ?: "") else getString(R.string.term_connected_n, live.size))
            .setContentText(getString(R.string.term_tap))
        live.forEachIndexed { i, s ->
            val label = if (live.size > 1) getString(R.string.term_disconnect_x, s.label) else getString(R.string.disconnect)
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel, label,
                PendingIntent.getService(this, 4410 + s.id, Intent(this, TerminalService::class.java).setAction(A_DISCONNECT).putExtra(EXTRA_ID, s.id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        return b.build()
    }
}
