package com.aligap.lantoolkit.data

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aligap.lantoolkit.MainActivity
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.AirPlayDevice
import com.aligap.lantoolkit.net.AirPlayMirrorSender
import com.aligap.lantoolkit.net.AirPlaySession
import kotlinx.coroutines.flow.MutableStateFlow

/** AirPlay screen mirroring: MediaProjection -> VirtualDisplay -> H.264 MediaCodec -> [AirPlayMirrorSender]. */
class MirrorService : Service() {
    companion object {
        const val CH = "airplay_mirror"; const val NID = 4343
        const val A_STOP = "mirror.stop"
        /** Name of the receiver being mirrored to, or null when not mirroring. */
        val active = MutableStateFlow<String?>(null)
        @Volatile private var pending: Triple<Int, Intent, AirPlayDevice>? = null

        fun start(ctx: Context, resultCode: Int, data: Intent, d: AirPlayDevice) {
            pending = Triple(resultCode, data, d)
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, MirrorService::class.java)) }
                .onFailure { AirPlaySession.addLog("mirror: cannot start service: ${it.message}") }
        }
        fun stop(ctx: Context) { runCatching { ctx.startService(Intent(ctx, MirrorService::class.java).setAction(A_STOP)) } }
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var sender: AirPlayMirrorSender? = null
    private var worker: HandlerThread? = null
    private var handler: Handler? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var stopping = false
    private var size = 0 to 0
    private var device: AirPlayDevice? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == A_STOP) { shutdown(); return START_NOT_STICKY }
        val p = pending; pending = null
        if (p == null) { if (active.value == null) stopSelf(); return START_NOT_STICKY }
        if (active.value != null) cleanup() // switching receivers
        val (code, data, d) = p
        device = d
        val n = notification(d.name)
        // must be in the foreground (type mediaProjection) before getMediaProjection() on Android 10+/14
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(NID, n)
        stopping = false
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = runCatching { mpm.getMediaProjection(code, data) }.getOrNull()
        if (mp == null || code != Activity.RESULT_OK) { AirPlaySession.addLog("mirror: screen capture permission denied"); shutdown(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() { override fun onStop() { AirPlaySession.addLog("mirror: capture stopped by system"); Handler(Looper.getMainLooper()).post { shutdown() } } }, Handler(Looper.getMainLooper()))
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lantoolkit:mirror").apply { setReferenceCounted(false); acquire() }
        active.value = d.name
        val t = HandlerThread("ap-mirror").also { it.start() }; worker = t
        handler = Handler(t.looper).also { h -> h.post { begin(d) } }
        return START_NOT_STICKY
    }

    private fun begin(d: AirPlayDevice) {
        try {
            AirPlaySession.addLog("mirror: connecting to ${d.name} ${d.ip}:${d.port}")
            val s = AirPlayMirrorSender(d.ip, d.port) { AirPlaySession.addLog("mirror: $it") }
            s.onFailure = { e -> AirPlaySession.addLog("mirror: connection lost: ${e.message}"); Handler(Looper.getMainLooper()).post { shutdown() } }
            s.start()
            sender = s
            startEncoder(true)
            registerComponentCallbacks(rotation)
            AirPlaySession.addLog("mirror: streaming ${size.first}x${size.second}")
        } catch (e: Throwable) {
            AirPlaySession.addLog("mirror: failed: ${e.message ?: e.javaClass.simpleName}")
            AirPlaySession.error.value = getString(R.string.ap_mirror_failed, e.message ?: e.javaClass.simpleName)
            Handler(Looper.getMainLooper()).post { shutdown() }
        }
    }

    /** Encoded size: the screen in its current orientation, long side at most 1920, even dimensions. */
    private fun targetSize(): Triple<Int, Int, Int> {
        val m = resources.displayMetrics
        val wm = getSystemService(android.view.WindowManager::class.java)
        var w: Int; var h: Int
        if (Build.VERSION.SDK_INT >= 30) { val b = wm.maximumWindowMetrics.bounds; w = b.width(); h = b.height() } else { w = m.widthPixels; h = m.heightPixels }
        val scale = minOf(1f, 1920f / maxOf(w, h))
        w = ((w * scale).toInt() / 16) * 16; h = ((h * scale).toInt() / 16) * 16
        return Triple(w, h, m.densityDpi)
    }

    private fun startEncoder(first: Boolean) {
        val (w, h, dpi) = targetSize()
        size = w to h
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (w * h > 1280 * 720) 8_000_000 else 5_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L) // keep frames flowing on a still screen
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0 && !stopping) {
                        val bytes = ByteArray(info.size); buf.position(info.offset); buf.get(bytes)
                        onEncoded(bytes, info.flags)
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (e: Throwable) {
                    if (!stopping) { AirPlaySession.addLog("mirror: send failed: ${e.message}"); Handler(Looper.getMainLooper()).post { shutdown() } }
                }
            }
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) { AirPlaySession.addLog("mirror: encoder error: ${e.diagnosticInfo}"); Handler(Looper.getMainLooper()).post { shutdown() } }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        }, handler)
        try {
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) { // some encoders reject the baseline/level/low-latency hints
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh); if (Build.VERSION.SDK_INT >= 29) f.removeKey(MediaFormat.KEY_LEVEL)
            if (Build.VERSION.SDK_INT >= 30) f.removeKey(MediaFormat.KEY_LOW_LATENCY)
            c.reset(); c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = c.createInputSurface()
        c.start()
        val old = codec; val oldSurface = inputSurface
        codec = c; inputSurface = surface
        if (first || display == null) {
            display = projection!!.createVirtualDisplay("LAN Toolkit AirPlay", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, handler)
        } else {
            display?.resize(w, h, dpi); display?.surface = surface
        }
        if (old != null) { runCatching { old.stop() }; runCatching { old.release() }; runCatching { oldSurface?.release() } }
    }

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    private fun onEncoded(bytes: ByteArray, flags: Int) {
        val s = sender ?: return
        val nals = AirPlayMirrorSender.splitAnnexB(bytes)
        var newConfig = false
        val frame = ArrayList<ByteArray>()
        for (n in nals) when (n[0].toInt() and 0x1f) {
            7 -> { if (!n.contentEquals(sps)) newConfig = true; sps = n; newConfig = newConfig || (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) }
            8 -> { if (!n.contentEquals(pps)) newConfig = true; pps = n }
            9 -> {} // access unit delimiter
            else -> frame += n
        }
        val sp = sps; val pp = pps
        if (newConfig && sp != null && pp != null) s.sendCodec(sp, pp, size.first, size.second)
        if (frame.isNotEmpty()) s.sendFrame(frame, flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
    }

    private val rotation = object : ComponentCallbacks {
        var last = 0
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (newConfig.orientation == last) return
            last = newConfig.orientation
            handler?.post { if (!stopping && sender != null) runCatching { val old = size; startEncoder(false); if (size != old) AirPlaySession.addLog("mirror: rotated to ${size.first}x${size.second}") }.onFailure { AirPlaySession.addLog("mirror: rotate failed: ${it.message}") } }
        }
        @Deprecated("Deprecated in Java") override fun onLowMemory() {}
    }.also { it.last = 0 }

    private fun cleanup() {
        stopping = true
        runCatching { unregisterComponentCallbacks(rotation) }
        val s = sender; sender = null
        val c = codec; codec = null
        val dsp = display; display = null
        val pj = projection; projection = null
        val surf = inputSurface; inputSurface = null
        val t = worker; worker = null; handler = null
        sps = null; pps = null
        Thread {
            runCatching { c?.stop() }; runCatching { c?.release() }; runCatching { surf?.release() }
            runCatching { dsp?.release() }; runCatching { pj?.stop() }
            runCatching { s?.stop() }
            t?.quitSafely()
        }.start()
        runCatching { wifiLock?.release() }; wifiLock = null
        active.value = null
    }

    private fun shutdown() {
        if (active.value != null || projection != null) cleanup()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) { shutdown(); super.onTaskRemoved(rootIntent) }
    override fun onDestroy() { if (active.value != null) cleanup(); super.onDestroy() }

    private fun notification(name: String): Notification {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CH, getString(R.string.ap_mirror_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 78, Intent(this, MainActivity::class.java).putExtra("route", "tool/airplay").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 79, Intent(this, MirrorService::class.java).setAction(A_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CH).setSmallIcon(R.drawable.ic_stat_lan).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .setContentTitle(getString(R.string.ap_mirror_title)).setContentText(getString(R.string.ap_mirror_on, name))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.stop), stop).build()
    }
}
