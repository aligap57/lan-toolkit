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
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aligap.lantoolkit.MainActivity
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.MiniFtpServer
import com.aligap.lantoolkit.net.NetInfo
import com.aligap.lantoolkit.net.ShareHttpServer
import com.aligap.lantoolkit.screens.Servers

/** Foreground service that owns the HTTP / FTP share servers, so a running server is always visible (notification with Stop). */
class ShareService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_START_HTTP -> startHttp(intent.getBooleanExtra("upload", true))
            A_STOP_HTTP -> { Servers.http?.stop(); Servers.http = null; Servers.changed.value++ }
            A_START_FTP -> startFtp(intent.getStringExtra("user") ?: "", intent.getStringExtra("pass") ?: "")
            A_STOP_FTP -> { Servers.ftp?.stop(); Servers.ftp = null; Servers.changed.value++ }
            A_STOP_ALL -> { Servers.http?.stop(); Servers.http = null; Servers.ftp?.stop(); Servers.ftp = null; Servers.changed.value++ }
        }
        if (Servers.http == null && Servers.ftp == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(NID, n)
        return START_NOT_STICKY
    }

    private fun startHttp(upload: Boolean) {
        if (Servers.http != null) return
        runCatching { ShareHttpServer(this, Servers.httpPort, upload) { Servers.l(it) }.also { it.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false); Servers.http = it } }
            .onSuccess { Servers.l("HTTP server on http://$ip:${Servers.httpPort}/") }.onFailure { Servers.l("HTTP error: ${it.message}") }
        Servers.changed.value++
    }
    private fun startFtp(user: String, pass: String) {
        if (Servers.ftp != null) return
        runCatching { MiniFtpServer(this, Servers.ftpPort, user, pass) { Servers.l(it) }.also { it.start(); Servers.ftp = it } }
            .onSuccess { Servers.l("FTP server on ftp://$ip:${Servers.ftpPort}/ (passive)") }.onFailure { Servers.l("FTP error: ${it.message}") }
        Servers.changed.value++
    }
    private val ip: String get() = NetInfo.snapshot(this).ip ?: "?"

    override fun onTaskRemoved(rootIntent: Intent?) {
        // app swiped away: keep serving only while the process lives; nothing extra is held (no wake locks)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Servers.http?.stop(); Servers.http = null; Servers.ftp?.stop(); Servers.ftp = null
        Servers.changed.value++
        super.onDestroy()
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH, getString(R.string.share_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 31, Intent(this, MainActivity::class.java).putExtra("route", "tool/share"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 32, Intent(this, ShareService::class.java).setAction(A_STOP_ALL), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val lines = listOfNotNull(
            if (Servers.http != null) "HTTP: http://$ip:${Servers.httpPort}/" else null,
            if (Servers.ftp != null) "FTP: ftp://$ip:${Servers.ftpPort}/" else null,
        )
        return NotificationCompat.Builder(this, CH).setSmallIcon(R.drawable.ic_stat_lan).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .setContentTitle(getString(R.string.share_notif_title)).setContentText(lines.joinToString("  ·  "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .addAction(0, getString(R.string.stop), stop).build()
    }

    companion object {
        const val CH = "share_server"; const val NID = 4300
        const val A_START_HTTP = "share.http.start"; const val A_STOP_HTTP = "share.http.stop"
        const val A_START_FTP = "share.ftp.start"; const val A_STOP_FTP = "share.ftp.stop"; const val A_STOP_ALL = "share.stop"

        private fun send(ctx: Context, action: String, fill: Intent.() -> Unit = {}) {
            val i = Intent(ctx, ShareService::class.java).setAction(action).apply(fill)
            val starting = action == A_START_HTTP || action == A_START_FTP
            if (starting) runCatching { ContextCompat.startForegroundService(ctx, i) }.onFailure {
                // foreground start not allowed: run in-process (no notification)
                if (action == A_START_HTTP) runCatching { ShareHttpServer(ctx, Servers.httpPort, i.getBooleanExtra("upload", true)) { s -> Servers.l(s) }.also { s -> s.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false); Servers.http = s } }
                else runCatching { MiniFtpServer(ctx, Servers.ftpPort, i.getStringExtra("user") ?: "", i.getStringExtra("pass") ?: "") { s -> Servers.l(s) }.also { s -> s.start(); Servers.ftp = s } }
                Servers.changed.value++
            } else ctx.startService(i)
        }
        fun startHttp(ctx: Context, upload: Boolean) = send(ctx, A_START_HTTP) { putExtra("upload", upload) }
        fun stopHttp(ctx: Context) { if (Servers.ftp == null) stopAll(ctx) else send(ctx, A_STOP_HTTP) }
        fun startFtp(ctx: Context, user: String, pass: String) = send(ctx, A_START_FTP) { putExtra("user", user); putExtra("pass", pass) }
        fun stopFtp(ctx: Context) { if (Servers.http == null) stopAll(ctx) else send(ctx, A_STOP_FTP) }
        fun stopAll(ctx: Context) {
            Servers.http?.stop(); Servers.http = null; Servers.ftp?.stop(); Servers.ftp = null
            Servers.changed.value++
            ctx.stopService(Intent(ctx, ShareService::class.java))
        }
    }
}
