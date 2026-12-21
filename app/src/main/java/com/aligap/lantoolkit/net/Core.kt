package com.aligap.lantoolkit.net

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.zip.GZIPInputStream

/** Small IPv4 helpers. */
object Ip {
    fun toInt(ip: String): Int {
        val p = ip.trim().split(".")
        require(p.size == 4) { "Bad IPv4: $ip" }
        return p.fold(0) { acc, s -> (acc shl 8) or (s.toInt() and 0xFF) }
    }
    fun fromInt(v: Int) = "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"
    fun isV4(s: String) = s.split(".").let { p -> p.size == 4 && p.all { it.toIntOrNull()?.let { n -> n in 0..255 } == true } }
    fun maskOf(prefix: Int): Int = if (prefix <= 0) 0 else (-1 shl (32 - prefix))
    fun prefixToMask(prefix: Int) = fromInt(maskOf(prefix))

    /** Hosts of ip/prefix; prefixes wider than /22 are clamped to the /24 around [ip] to keep scans sane. */
    fun hosts(ip: String, prefix: Int): List<String> {
        val pf = if (prefix < 22) 24 else prefix.coerceAtMost(30)
        val base = toInt(ip) and maskOf(pf)
        val count = (1L shl (32 - pf)).toInt()
        return (1 until count - 1).map { fromInt(base + it) }
    }
    fun broadcast(ip: String, prefix: Int): String = fromInt((toInt(ip) and maskOf(prefix)) or maskOf(prefix).inv())

    /** "192.168.1.10-50" / "192.168.1.0/24" / single ip. */
    fun parseRange(text: String): List<String> {
        val t = text.trim()
        if (t.contains("/")) { val (a, b) = t.split("/"); return hosts(a, b.toInt()) }
        if (t.contains("-")) {
            val (a, b) = t.split("-")
            val start = toInt(a.trim())
            val end = if (b.contains(".")) toInt(b.trim()) else (start and 0xFFFFFF00.toInt()) or b.trim().toInt()
            return (start..end).take(4096).map { fromInt(it) }
        }
        return listOf(t)
    }
    fun sortKey(ip: String): Long = runCatching { toInt(ip).toLong() and 0xFFFFFFFFL }.getOrDefault(Long.MAX_VALUE)
}

data class NetSnapshot(
    val connected: Boolean = false,
    val transport: String = "None",
    val ssid: String? = null,
    val bssid: String? = null,
    val ip: String? = null,
    val prefix: Int = 24,
    val gateway: String? = null,
    val dns: List<String> = emptyList(),
    val iface: String? = null,
    val ipv6: List<String> = emptyList(),
    val rssi: Int? = null,
    val linkSpeed: Int? = null,
    val txSpeed: Int? = null,
    val rxSpeed: Int? = null,
    val frequency: Int? = null,
    val wifiStandard: String? = null,
    val dhcpServer: String? = null,
    val domain: String? = null,
    val privateDns: String? = null,
    val mtu: Int? = null,
)

object NetInfo {
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun snapshot(ctx: Context): NetSnapshot {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val nets = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
        // Prefer the Wi-Fi / Ethernet network (the LAN) over cellular.
        val lan = nets.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } == true
        } ?: cm.activeNetwork
        val caps = lan?.let { cm.getNetworkCapabilities(it) }
        val lp: LinkProperties? = lan?.let { cm.getLinkProperties(it) }
        val transport = when {
            caps == null -> "None"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "Other"
        }
        val v4 = lp?.linkAddresses?.firstOrNull { it.address is Inet4Address }
        val gw = lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        val info = runCatching { wm.connectionInfo }.getOrNull()
        val wifi = transport == "Wi-Fi"
        var ssid = info?.ssid?.trim('"')?.takeIf { wifi && it != "<unknown ssid>" && it.isNotBlank() }
        val dhcp = runCatching { wm.dhcpInfo }.getOrNull()
        fun le(i: Int) = if (i == 0) null else "${i and 255}.${(i shr 8) and 255}.${(i shr 16) and 255}.${(i shr 24) and 255}"
        if (ssid == null && wifi && Build.VERSION.SDK_INT >= 31) {
            ssid = (caps?.transportInfo as? android.net.wifi.WifiInfo)?.ssid?.trim('"')?.takeIf { it != "<unknown ssid>" }
        }
        val std = if (wifi && Build.VERSION.SDK_INT >= 30) when (info?.wifiStandard) {
            1 -> "Legacy (802.11a/b/g)"; 4 -> "Wi-Fi 4 (802.11n)"; 5 -> "Wi-Fi 5 (802.11ac)"; 6 -> "Wi-Fi 6 (802.11ax)"
            7 -> "802.11ad"; 8 -> "Wi-Fi 7 (802.11be)"; else -> null
        } else null
        return NetSnapshot(
            connected = lan != null,
            transport = transport,
            ssid = ssid,
            bssid = info?.bssid?.takeIf { wifi && it != "02:00:00:00:00:00" },
            ip = v4?.address?.hostAddress ?: le(dhcp?.ipAddress ?: 0),
            prefix = v4?.prefixLength ?: 24,
            gateway = gw ?: le(dhcp?.gateway ?: 0),
            dns = lp?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList(),
            iface = lp?.interfaceName,
            ipv6 = lp?.linkAddresses?.filter { it.address is Inet6Address }?.map { it.toString() } ?: emptyList(),
            rssi = info?.rssi?.takeIf { wifi && it > -127 },
            linkSpeed = info?.linkSpeed?.takeIf { wifi && it > 0 },
            txSpeed = if (wifi && Build.VERSION.SDK_INT >= 29) info?.txLinkSpeedMbps?.takeIf { it > 0 } else null,
            rxSpeed = if (wifi && Build.VERSION.SDK_INT >= 29) info?.rxLinkSpeedMbps?.takeIf { it > 0 } else null,
            frequency = info?.frequency?.takeIf { wifi && it > 0 },
            wifiStandard = std,
            dhcpServer = le(dhcp?.serverAddress ?: 0),
            domain = lp?.domains,
            privateDns = if (Build.VERSION.SDK_INT >= 28) lp?.let { if (it.isPrivateDnsActive) (it.privateDnsServerName ?: "Automatic") else "Off" } else null,
            mtu = if (Build.VERSION.SDK_INT >= 29) lp?.mtu?.takeIf { it > 0 } else null,
        )
    }

    data class Iface(val name: String, val up: Boolean, val mac: String?, val mtu: Int, val addrs: List<String>)

    fun interfaces(): List<Iface> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().map { ni ->
            Iface(ni.displayName, runCatching { ni.isUp }.getOrDefault(false),
                runCatching { ni.hardwareAddress?.joinToString(":") { "%02X".format(it) } }.getOrNull(),
                runCatching { ni.mtu }.getOrDefault(0),
                ni.interfaceAddresses.map { "${it.address.hostAddress}/${it.networkPrefixLength}" })
        }.sortedBy { !it.up }
    }.getOrDefault(emptyList())

    suspend fun publicIp(): Map<String, String> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, String>()
        runCatching {
            val j = org.json.JSONObject(httpGet("http://ip-api.com/json/?fields=status,query,country,regionName,city,isp,org,as,timezone"))
            if (j.optString("status") == "success") {
                out["Public IP"] = j.optString("query"); out["ISP"] = j.optString("isp"); out["Org"] = j.optString("org")
                out["AS"] = j.optString("as"); out["Location"] = listOf(j.optString("city"), j.optString("regionName"), j.optString("country")).filter { it.isNotBlank() }.joinToString(", ")
                out["Timezone"] = j.optString("timezone")
                cityCountry(j.optString("city"), j.optString("country"))?.let { out["City"] = it }
            }
        }
        if (out.isEmpty()) runCatching { out["Public IP"] = httpGet("https://api.ipify.org").trim() }
        if (out.isEmpty()) runCatching { out["Public IP"] = httpGet("https://icanhazip.com").trim() }
        if (out.isEmpty()) out["Public IP"] = "unavailable"
        out
    }

    /** "City, Country", just one of them, or null when neither is known. */
    fun cityCountry(city: String?, country: String?): String? =
        listOfNotNull(city?.trim()?.takeIf { it.isNotEmpty() }, country?.trim()?.takeIf { it.isNotEmpty() }).joinToString(", ").ifEmpty { null }

    fun httpGet(url: String, timeout: Int = 6000): String {
        val c = URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout
        c.setRequestProperty("User-Agent", "LANToolkit/1.0")
        return c.inputStream.use { it.readBytes().decodeToString() }
    }
}

/** Freq (MHz) -> channel number. */
object WifiChannels {
    fun channel(freq: Int): Int = when {
        freq == 2484 -> 14
        freq in 2412..2472 -> (freq - 2407) / 5
        freq in 5000..5899 -> (freq - 5000) / 5
        freq in 5925..7125 -> (freq - 5950) / 5
        else -> 0
    }
    fun band(freq: Int): String = when { freq < 3000 -> "2.4 GHz"; freq < 5900 -> "5 GHz"; else -> "6 GHz" }
}

/** IEEE OUI vendor database bundled in assets (40k+ MA-L entries). */
object Oui {
    @Volatile private var map: HashMap<String, String>? = null
    fun load(ctx: Context): HashMap<String, String> {
        map?.let { return it }
        synchronized(this) {
            map?.let { return it }
            val m = HashMap<String, String>(48000)
            runCatching {
                GZIPInputStream(ctx.assets.open("oui.txt.gz")).bufferedReader().forEachLine { l ->
                    val t = l.indexOf('\t'); if (t == 6) m[l.substring(0, 6)] = l.substring(7)
                }
            }
            map = m
            return m
        }
    }
    fun normalize(mac: String): String = mac.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
    fun isRandomized(mac: String): Boolean = normalize(mac).takeIf { it.length >= 2 }?.substring(0, 2)?.toInt(16)?.let { it and 2 != 0 } == true
    fun vendor(ctx: Context, mac: String?): String? {
        if (mac.isNullOrBlank()) return null
        val n = normalize(mac); if (n.length < 6) return null
        load(ctx)[n.substring(0, 6)]?.let { return it }
        return if (isRandomized(mac)) "Private (randomized) MAC" else null
    }
}

/** Keeps multicast packets flowing to the app while discovery runs. */
class MulticastHold(ctx: Context) : AutoCloseable {
    private val lock = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        .createMulticastLock("lantoolkit").apply { setReferenceCounted(true); runCatching { acquire() } }
    override fun close() { runCatching { if (lock.isHeld) lock.release() } }
}

inline fun <T> withMulticast(ctx: Context, block: () -> T): T = MulticastHold(ctx).use { block() }

/** Saves into the public Downloads/LAN Toolkit folder (MediaStore on Android 10+, app folder otherwise). */
object Downloads {
    data class Target(val stream: OutputStream, val where: String)
    fun open(ctx: Context, name: String, mime: String = "application/octet-stream"): Target {
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file" }
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safe)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LAN Toolkit")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("Cannot create download")
            return Target(ctx.contentResolver.openOutputStream(uri) ?: error("Cannot open download"), "Download/LAN Toolkit/$safe")
        }
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "").apply { mkdirs() }
        val f = File(dir, safe)
        return Target(FileOutputStream(f), f.absolutePath)
    }
}

/** True when a TCP connect succeeds or is actively refused (host alive). */
fun tcpAlive(ip: String, port: Int, timeout: Int): Pair<Boolean, Boolean> {
    return try {
        Socket().use { it.connect(InetSocketAddress(ip, port), timeout) }
        true to true
    } catch (e: java.net.ConnectException) {
        val msg = e.message ?: ""
        (msg.contains("ECONNREFUSED") || msg.contains("refused", true)) to false
    } catch (e: Exception) { false to false }
}

fun resolveHost(host: String): InetAddress = InetAddress.getByName(host.trim())

fun fmtBytes(b: Long): String = when {
    b < 1024 -> "$b B"; b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
    b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0); else -> "%.2f GB".format(b / 1073741824.0)
}
