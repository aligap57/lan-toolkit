package com.aligap.lantoolkit.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.aligap.lantoolkit.MainActivity
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.Arp
import com.aligap.lantoolkit.net.Device
import com.aligap.lantoolkit.net.Ip
import com.aligap.lantoolkit.net.LanScanner
import com.aligap.lantoolkit.net.NetInfo
import com.aligap.lantoolkit.net.NetBios
import com.aligap.lantoolkit.net.Oui
import com.aligap.lantoolkit.net.Ssdp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object Prefs {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun get(ctx: Context, k: String, d: String) = sp(ctx).getString(k, d) ?: d
    fun put(ctx: Context, k: String, v: String) = sp(ctx).edit().putString(k, v).apply()
    fun bool(ctx: Context, k: String, d: Boolean) = sp(ctx).getBoolean(k, d)
    fun putBool(ctx: Context, k: String, v: Boolean) = sp(ctx).edit().putBoolean(k, v).apply()
    fun int(ctx: Context, k: String, d: Int) = sp(ctx).getInt(k, d)
    fun putInt(ctx: Context, k: String, v: Int) = sp(ctx).edit().putInt(k, v).apply()
}

/** Saved Wake-on-LAN targets. */
data class WolTarget(val name: String, val mac: String, val broadcast: String, val port: Int, val ip: String?)

object WolStore {
    fun load(ctx: Context): List<WolTarget> = runCatching {
        val a = JSONArray(Prefs.get(ctx, "wol", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> WolTarget(o.getString("n"), o.getString("m"), o.optString("b", "255.255.255.255"), o.optInt("p", 9), o.optString("i").ifBlank { null }) } }
    }.getOrDefault(emptyList())
    fun save(ctx: Context, l: List<WolTarget>) = Prefs.put(ctx, "wol", JSONArray(l.map { JSONObject().put("n", it.name).put("m", it.mac).put("b", it.broadcast).put("p", it.port).put("i", it.ip ?: "") }).toString())
}

/** Persistent device inventory (keyed by MAC when known, else IP). */
data class KnownDevice(
    val key: String, var ip: String, var mac: String?, var name: String, var vendor: String?, var kind: String,
    var firstSeen: Long, var lastSeen: Long, var trusted: Boolean, var label: String?, var ports: String,
)

object Inventory {
    private val _devices = MutableStateFlow<List<KnownDevice>>(emptyList())
    val devices: StateFlow<List<KnownDevice>> = _devices
    private val _alerts = MutableStateFlow<List<String>>(emptyList())
    val alerts: StateFlow<List<String>> = _alerts
    private var loaded = false

    private fun file(ctx: Context) = File(ctx.filesDir, "inventory.json")
    private fun alertFile(ctx: Context) = File(ctx.filesDir, "alerts.json")

    @Synchronized fun load(ctx: Context) {
        if (loaded) return
        runCatching {
            val a = JSONArray(file(ctx).readText())
            _devices.value = (0 until a.length()).map { a.getJSONObject(it).let { o ->
                KnownDevice(o.getString("key"), o.getString("ip"), o.optString("mac").ifBlank { null }, o.optString("name"), o.optString("vendor").ifBlank { null },
                    o.optString("kind", "device"), o.optLong("first"), o.optLong("last"), o.optBoolean("trusted"), o.optString("label").ifBlank { null }, o.optString("ports")) } }
        }
        runCatching { val a = JSONArray(alertFile(ctx).readText()); _alerts.value = (0 until a.length()).map { a.getString(it) } }
        loaded = true
    }

    @Synchronized private fun save(ctx: Context) {
        file(ctx).writeText(JSONArray(_devices.value.map { d -> JSONObject().put("key", d.key).put("ip", d.ip).put("mac", d.mac ?: "").put("name", d.name).put("vendor", d.vendor ?: "")
            .put("kind", d.kind).put("first", d.firstSeen).put("last", d.lastSeen).put("trusted", d.trusted).put("label", d.label ?: "").put("ports", d.ports) }).toString())
        alertFile(ctx).writeText(JSONArray(_alerts.value.takeLast(200)).toString())
    }

    fun keyOf(d: Device) = d.mac?.takeIf { !Oui.isRandomized(it) }?.uppercase() ?: "ip:${d.ip}"

    /** Merges a scan; returns devices never seen before. First scan ever marks everything trusted (baseline). */
    @Synchronized fun merge(ctx: Context, scan: List<Device>): List<KnownDevice> {
        load(ctx)
        val now = System.currentTimeMillis()
        val baseline = _devices.value.isEmpty()
        val map = _devices.value.associateBy { it.key }.toMutableMap()
        val fresh = ArrayList<KnownDevice>()
        for (d in scan) {
            val k = keyOf(d)
            val existing = map[k] ?: map.values.firstOrNull { it.mac == null && d.mac == null && it.ip == d.ip && it.name == d.displayName }
            if (existing != null) {
                existing.ip = d.ip; existing.lastSeen = now; d.mac?.let { existing.mac = it }; existing.name = d.displayName
                d.vendor?.let { existing.vendor = it }; existing.kind = d.kind
                if (d.openPorts.isNotEmpty()) existing.ports = d.openPorts.joinToString(",")
            } else {
                val n = KnownDevice(k, d.ip, d.mac, d.displayName, d.vendor, d.kind, now, now, baseline || d.isSelf || d.isGateway, null, d.openPorts.joinToString(","))
                map[k] = n; if (!n.trusted) fresh += n
            }
        }
        _devices.value = map.values.sortedBy { Ip.sortKey(it.ip) }
        if (fresh.isNotEmpty()) addAlert(ctx, "New device: " + fresh.joinToString { "${it.name} (${it.ip})" }, false)
        save(ctx)
        return fresh
    }

    fun setTrusted(ctx: Context, key: String, v: Boolean) { _devices.value = _devices.value.map { if (it.key == key) it.copy(trusted = v) else it }; save(ctx) }
    fun setLabel(ctx: Context, key: String, label: String) { _devices.value = _devices.value.map { if (it.key == key) it.copy(label = label.ifBlank { null }) else it }; save(ctx) }
    fun remove(ctx: Context, key: String) { _devices.value = _devices.value.filter { it.key != key }; save(ctx) }
    fun trustAll(ctx: Context) { _devices.value = _devices.value.map { it.copy(trusted = true) }; save(ctx) }
    fun clear(ctx: Context) { _devices.value = emptyList(); save(ctx) }

    fun addAlert(ctx: Context, text: String, persist: Boolean = true) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        _alerts.value = (_alerts.value + "$ts  $text").takeLast(200)
        if (persist) save(ctx)
    }
    fun clearAlerts(ctx: Context) { _alerts.value = emptyList(); save(ctx) }

    fun exportFile(ctx: Context, csv: Boolean): File {
        load(ctx)
        val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        return if (csv) File(dir, "lan-devices.csv").apply {
            writeText("ip,mac,name,label,vendor,type,trusted,first_seen,last_seen,open_ports\n" + _devices.value.joinToString("\n") { d ->
                listOf(d.ip, d.mac ?: "", d.name, d.label ?: "", d.vendor ?: "", d.kind, d.trusted.toString(), df.format(Date(d.firstSeen)), df.format(Date(d.lastSeen)), d.ports)
                    .joinToString(",") { "\"" + it.replace("\"", "\"\"") + "\"" } })
        } else File(dir, "lan-devices.json").apply { writeText(file(ctx).takeIf { it.exists() }?.readText() ?: "[]") }
    }

    fun shareIntent(ctx: Context, f: File, mime: String): Intent {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        return Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), f.name)
    }
}

object Notify {
    const val CH = "devices"
    fun ensure(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH, ctx.getString(R.string.notif_channel), NotificationManager.IMPORTANCE_DEFAULT))
    }
    fun show(ctx: Context, id: Int, title: String, text: String, route: String = "security") {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        ensure(ctx)
        val pi = PendingIntent.getActivity(ctx, route.hashCode(), Intent(ctx, MainActivity::class.java).putExtra("route", route), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, CH).setSmallIcon(R.drawable.ic_stat_lan).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(pi).setAutoCancel(true).build()
        runCatching { NotificationManagerCompat.from(ctx).notify(id, n) }
    }
}

/** Periodic background scan: alerts about unknown devices joining the LAN. */
class MonitorWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val net = NetInfo.snapshot(ctx)
        if (net.transport != "Wi-Fi" && net.transport != "Ethernet") return Result.success()
        val ip = net.ip ?: return Result.success()
        // Battery: most background runs use the light scan (no multicast discovery / reverse lookups). Every 4th run, and the first run
        // on a different Wi-Fi network, does the full scan so names/vendors stay up to date.
        val netId = net.bssid ?: net.ssid ?: ip
        val runs = Prefs.int(ctx, "monitor_runs", 0)
        val light = runs % 4 != 3 && Prefs.get(ctx, "monitor_net", "") == netId
        Prefs.putInt(ctx, "monitor_runs", runs + 1); Prefs.put(ctx, "monitor_net", netId)
        val list = runCatching { LanScanner.scan(ctx, Ip.hosts(ip, net.prefix), 600, light = light) { _, _ -> } }.getOrElse { return Result.retry() }
        val fresh = Inventory.merge(ctx, list)
        if (fresh.isNotEmpty()) Notify.show(ctx, 1001, ctx.getString(R.string.notif_new_device_title, fresh.size),
            fresh.joinToString("\n") { "${it.name} · ${it.ip}${it.vendor?.let { v -> " · $v" } ?: ""}" })
        val spoof = runCatching { Security.arpCheck(ctx) }.getOrNull()
        if (spoof != null && spoof.danger) Notify.show(ctx, 1002, ctx.getString(R.string.notif_arp_title), spoof.summary)
        return Result.success()
    }

    companion object {
        const val NAME = "lan-monitor"
        fun schedule(ctx: Context, minutes: Int) {
            val req = PeriodicWorkRequestBuilder<MonitorWorker>(minutes.coerceAtLeast(15).toLong(), TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
        }
        fun cancel(ctx: Context) = WorkManager.getInstance(ctx).cancelUniqueWork(NAME)
    }
}

object Security {
    data class Check(val danger: Boolean, val summary: String, val details: List<String>)

    /**
     * ARP spoofing / gateway integrity check.
     * - If the neighbour table is readable (Android ≤ 10): duplicate MACs, gateway MAC shared with another IP, gateway MAC change.
     * - Always: gateway fingerprint (HTTP Server header + TLS certificate + UPnP UUID + NetBIOS MAC) compared with the saved baseline,
     *   DHCP server vs gateway mismatch (rogue DHCP sign).
     */
    fun arpCheck(ctx: Context): Check {
        val net = NetInfo.snapshot(ctx)
        val gw = net.gateway ?: return Check(false, "No gateway (not on a LAN)", emptyList())
        val d = ArrayList<String>(); var danger = false
        val arp = Arp.table()
        if (arp.isNotEmpty()) {
            d += "Neighbour table readable (${arp.size} entries)"
            val dup = arp.entries.groupBy { it.value }.filter { it.value.size > 1 }
            for ((mac, e) in dup) { d += "⚠ MAC $mac is used by ${e.joinToString { it.key }}"; if (e.any { it.key == gw }) danger = true }
            arp[gw]?.let { mac ->
                val saved = Prefs.get(ctx, "gw_mac_$gw", "")
                if (saved.isEmpty()) Prefs.put(ctx, "gw_mac_$gw", mac) else if (saved != mac) { danger = true; d += "⚠ Gateway MAC changed: was $saved, now $mac" }
                d += "Gateway $gw MAC $mac (${Oui.vendor(ctx, mac) ?: "unknown vendor"})"
            }
        } else d += "Android blocks the ARP table for apps (Android 10+); using gateway fingerprinting instead."
        val fp = gatewayFingerprint(ctx, gw)
        d += "Gateway fingerprint: ${fp.ifBlank { "no web/UPnP/NetBIOS response" }}"
        if (fp.isNotBlank()) {
            val key = "gw_fp_${net.bssid ?: net.ssid ?: gw}"
            val saved = Prefs.get(ctx, key, "")
            if (saved.isEmpty()) { Prefs.put(ctx, key, fp); d += "Baseline saved for this network." }
            else if (saved != fp) {
                val a = saved.split(" | ").toSet(); val b = fp.split(" | ").toSet(); val changed = (a - b) + (b - a)
                if (changed.any { it.startsWith("tls=") || it.startsWith("mac=") || it.startsWith("uuid=") }) { danger = true; d += "⚠ Gateway identity changed: ${changed.joinToString()}" }
                else d += "Gateway details changed slightly (firmware/web UI?): ${changed.joinToString()}"
            } else d += "✔ Gateway matches the saved baseline."
        }
        if (net.dhcpServer != null && net.dhcpServer != gw && net.dhcpServer != "0.0.0.0") d += "Note: DHCP server ${net.dhcpServer} differs from gateway $gw (normal on some networks, otherwise a rogue DHCP sign)."
        return Check(danger, if (danger) "Possible ARP spoofing / gateway impersonation detected" else "No spoofing signs found", d)
    }

    fun resetBaseline(ctx: Context) {
        val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        sp.edit().apply { sp.all.keys.filter { it.startsWith("gw_fp_") || it.startsWith("gw_mac_") }.forEach { remove(it) } }.apply()
    }

    private fun gatewayFingerprint(ctx: Context, gw: String): String {
        val parts = ArrayList<String>()
        runCatching {
            val c = URL("http://$gw/").openConnection() as HttpURLConnection
            c.connectTimeout = 2500; c.readTimeout = 2500; c.instanceFollowRedirects = false
            c.responseCode; c.getHeaderField("Server")?.let { parts += "server=$it" }; c.disconnect()
        }
        runCatching {
            val tm = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val sc = SSLContext.getInstance("TLS"); sc.init(null, tm, null)
            val c = URL("https://$gw/").openConnection() as HttpsURLConnection
            c.sslSocketFactory = sc.socketFactory; c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            c.connectTimeout = 2500; c.readTimeout = 2500; c.connect()
            (c.serverCertificates.firstOrNull() as? X509Certificate)?.let { cert ->
                parts += "tls=" + MessageDigest.getInstance("SHA-256").digest(cert.encoded).take(8).joinToString("") { "%02x".format(it) }
            }
            c.disconnect()
        }
        runCatching { Ssdp.search(ctx, "upnp:rootdevice", 2000).firstOrNull { it.ip == gw }?.usn?.substringBefore("::")?.let { parts += "uuid=$it" } }
        runCatching { NetBios.scan(listOf(gw), 1200).firstOrNull()?.mac?.let { parts += "mac=$it" } }
        return parts.joinToString(" | ")
    }
}
