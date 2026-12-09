package com.aligap.lantoolkit.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aligap.lantoolkit.MainActivity
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.CastDevice
import com.aligap.lantoolkit.net.CastItem
import com.aligap.lantoolkit.net.CastSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Keeps the cast media server alive while the app is in the background; stops when playback ends or the user taps Stop. */
class CastService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wifiLock: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_PLAY -> CastSession.playPause()
            A_NEXT -> CastSession.next()
            A_PREV -> CastSession.prev()
            A_STOP -> { CastSession.stop(); return START_NOT_STICKY }
        }
        if (!CastSession.active.value) { shutdown(); return START_NOT_STICKY }
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(NID, n)
        if (!started) {
            started = true
            @Suppress("DEPRECATION")
            wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                .createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lantoolkit:cast").apply { setReferenceCounted(false); acquire() }
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lantoolkit:cast").apply { setReferenceCounted(false); acquire(6 * 3600_000L) }
            CastSession.onEnded = { scope.launch { shutdown() } }
            CastSession.begin(this)
            scope.launch {
                combine(CastSession.index, CastSession.transport, CastSession.device) { _, _, _ -> }.collect {
                    if (CastSession.active.value) getSystemService(NotificationManager::class.java).notify(NID, notification())
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun shutdown() {
        runCatching { wifiLock?.release() }; runCatching { wake?.release() }; wifiLock = null; wake = null
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    /** App swiped away from recents: stop casting and release the locks. */
    override fun onTaskRemoved(rootIntent: Intent?) { if (CastSession.active.value) CastSession.stop(); shutdown(); super.onTaskRemoved(rootIntent) }

    override fun onDestroy() {
        CastSession.onEnded = {}
        if (CastSession.active.value) CastSession.end()   // also stops the 1 s SOAP poller and the media server
        CastSession.startPendingIfAny()
        scope.cancel(); runCatching { wifiLock?.release() }; runCatching { wake?.release() }; wifiLock = null; wake = null
        super.onDestroy()
    }

    private fun pi(action: String, code: Int) = PendingIntent.getService(this, code, Intent(this, CastService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CH, getString(R.string.cast_channel), NotificationManager.IMPORTANCE_LOW))
        val item = CastSession.current; val q = CastSession.queue.value
        val open = PendingIntent.getActivity(this, 77, Intent(this, MainActivity::class.java).putExtra("route", "tool/playon").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val playing = CastSession.transport.value == "PLAYING"
        val b = NotificationCompat.Builder(this, CH).setSmallIcon(R.drawable.ic_stat_lan).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .setContentTitle(item?.name ?: getString(R.string.cast_title))
            .setContentText(getString(R.string.cast_on, CastSession.device.value?.name ?: "") + if (q.size > 1) "  ·  ${CastSession.index.value + 1}/${q.size}" else "")
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
        if (q.size > 1) b.addAction(android.R.drawable.ic_media_previous, getString(R.string.cast_prev), pi(A_PREV, 1))
        b.addAction(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play, getString(if (playing) R.string.cast_pause else R.string.cast_play), pi(A_PLAY, 2))
        if (q.size > 1) b.addAction(android.R.drawable.ic_media_next, getString(R.string.cast_next), pi(A_NEXT, 3))
        b.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.stop), pi(A_STOP, 4))
        return b.build()
    }

    companion object {
        const val CH = "cast"; const val NID = 4242
        const val A_PLAY = "cast.play"; const val A_NEXT = "cast.next"; const val A_PREV = "cast.prev"; const val A_STOP = "cast.stop"
        fun start(ctx: Context, d: CastDevice, items: List<CastItem>, startIndex: Int) {
            CastSession.prepare(ctx, d, items, startIndex)   // a running session is ended first and the new one waits for onDestroy
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, CastService::class.java)) }
        }
    }
}
