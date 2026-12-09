package com.aligap.lantoolkit.net

import android.content.Context
import com.aligap.lantoolkit.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

// ---------------------------------------------------------------- probes

enum class ProbeType { ICMP, HTTPS, TCP, HTTP }

object Probe {
    /** One ICMP echo via the system ping binary; returns ms or null on timeout. */
    fun icmp(host: String, timeoutSec: Int = 2): Double? = runCatching {
        val bin = if (host.contains(":")) "/system/bin/ping6" else "/system/bin/ping"
        val p = ProcessBuilder(bin, "-c", "1", "-W", timeoutSec.toString(), host).redirectErrorStream(true).start()
        try {
            val out = p.inputStream.bufferedReader().readText()
            Regex("time[=<]([0-9.]+)").find(out)?.groupValues?.get(1)?.toDoubleOrNull()
        } finally { p.destroy() }
    }.getOrNull()

    /** TCP connect time (DNS resolved first and not counted). */
    fun tcp(host: String, port: Int, timeoutMs: Int = 3000): Double? = runCatching {
        val addr = InetAddress.getByName(host)
        Socket().use { s -> val t0 = System.nanoTime(); s.connect(InetSocketAddress(addr, port), timeoutMs); (System.nanoTime() - t0) / 1e6 }
    }.getOrNull()

    /** HTTPS latency = TCP connect + TLS handshake to port 443 (DNS excluded). */
    fun https(host: String, port: Int = 443, timeoutMs: Int = 4000): Double? = runCatching {
        val h = host.removePrefix("https://").removePrefix("http://").substringBefore('/')
        val addr = InetAddress.getByName(h)
        Socket().use { raw ->
            val t0 = System.nanoTime()
            raw.connect(InetSocketAddress(addr, port), timeoutMs); raw.soTimeout = timeoutMs
            (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, h, port, true).use { s -> (s as SSLSocket).startHandshake() }
            (System.nanoTime() - t0) / 1e6
        }
    }.getOrNull()

    /** HTTP(S) HEAD; returns ms if the server answered with any status < 500. */
    fun http(url: String, timeoutMs: Int = 5000): Double? = runCatching {
        val u = if (url.contains("://")) url else "https://$url"
        val t0 = System.nanoTime()
        val c = URL(u).openConnection() as HttpURLConnection
        c.requestMethod = "HEAD"; c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs; c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", "LANToolkit")
        try { if (c.responseCode in 1..499) (System.nanoTime() - t0) / 1e6 else null } finally { c.disconnect() }
    }.getOrNull()

    fun run(type: ProbeType, host: String, port: Int): Double? = when (type) {
        ProbeType.ICMP -> icmp(host)
        ProbeType.HTTPS -> https(host, if (port > 0) port else 443)
        ProbeType.TCP -> tcp(host, if (port > 0) port else 80)
        ProbeType.HTTP -> http(host)
    }
}

/** Latency colour bucket: 0 good, 1 fair, 2 poor, 3 timeout. */
fun latencyLevel(ms: Double?): Int = when { ms == null -> 3; ms < 80 -> 0; ms < 200 -> 1; else -> 2 }

// ---------------------------------------------------------------- latency targets

data class LatTarget(val id: String, val name: String, val host: String, val type: ProbeType, val port: Int = 0, val badge: String = "") {
    val abbr: String get() = badge.ifBlank { name.filter { it.isLetterOrDigit() }.take(2).uppercase().ifBlank { "??" } }
    val tag: String get() = if (type == ProbeType.TCP) "TCP:${if (port > 0) port else 80}" else type.name
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("host", host).put("type", type.name).put("port", port).put("badge", badge)
    companion object {
        fun fromJson(o: JSONObject) = LatTarget(o.getString("id"), o.getString("name"), o.getString("host"),
            runCatching { ProbeType.valueOf(o.getString("type")) }.getOrDefault(ProbeType.ICMP), o.optInt("port"), o.optString("badge"))
    }
}

object LatTargets {
    val DEFAULTS = listOf(
        LatTarget("cf", "Cloudflare DNS", "1.1.1.1", ProbeType.ICMP, badge = "CF"),
        LatTarget("go", "Google DNS", "8.8.8.8", ProbeType.ICMP, badge = "GO"),
        LatTarget("gh", "GitHub", "github.com", ProbeType.HTTPS, badge = "GH"),
        LatTarget("dh", "Docker Hub", "hub.docker.com", ProbeType.HTTPS, badge = "DH"),
        LatTarget("np", "NPM Registry", "registry.npmjs.org", ProbeType.HTTPS, badge = "NP"),
        LatTarget("az", "Microsoft Azure", "azure.microsoft.com", ProbeType.HTTPS, badge = "AZ"),
        LatTarget("aw", "AWS", "aws.amazon.com", ProbeType.HTTPS, badge = "AW"),
        LatTarget("gp", "ChatGPT", "chatgpt.com", ProbeType.HTTPS, badge = "GP"),
        LatTarget("cl", "Claude", "claude.ai", ProbeType.HTTPS, badge = "CL"),
        LatTarget("yt", "YouTube", "www.youtube.com", ProbeType.HTTPS, badge = "YT"),
        LatTarget("dc", "Discord", "discord.com", ProbeType.HTTPS, badge = "DC"),
        LatTarget("tg", "Telegram", "telegram.org", ProbeType.HTTPS, badge = "TG"),
        LatTarget("ig", "Instagram", "www.instagram.com", ProbeType.HTTPS, badge = "IG"),
    )
    fun load(ctx: Context): List<LatTarget> {
        val s = Prefs.get(ctx, "lat_targets", "")
        if (s.isBlank()) return DEFAULTS
        return runCatching { JSONArray(s).let { a -> (0 until a.length()).map { LatTarget.fromJson(a.getJSONObject(it)) } } }.getOrDefault(DEFAULTS)
    }
    fun save(ctx: Context, l: List<LatTarget>) = Prefs.put(ctx, "lat_targets", JSONArray(l.map { it.toJson() }).toString())
}

/** Live latency for all targets, refreshed every N seconds while at least one screen is watching. */
object LatencyMonitor {
    data class Sample(val ms: Double?, val at: Long)
    val targets = MutableStateFlow<List<LatTarget>>(emptyList())
    val latest = MutableStateFlow<Map<String, Sample>>(emptyMap())
    val history = MutableStateFlow<Map<String, List<Sample>>>(emptyMap())
    val intervalSec = MutableStateFlow(2)
    val paused = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var users = 0
    private var loaded = false

    fun init(ctx: Context) {
        if (loaded) return; loaded = true
        targets.value = LatTargets.load(ctx); intervalSec.value = Prefs.int(ctx, "lat_interval", 2)
    }
    fun setTargets(ctx: Context, l: List<LatTarget>) { targets.value = l; LatTargets.save(ctx, l) }
    fun setInterval(ctx: Context, s: Int) { intervalSec.value = s; Prefs.putInt(ctx, "lat_interval", s) }

    @Synchronized fun acquire(ctx: Context) {
        init(ctx); users++
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                if (!paused.value) refreshOnce()
                delay(intervalSec.value * 1000L)
            }
        }
    }
    @Synchronized fun release() { users--; if (users <= 0) { users = 0; job?.cancel(); job = null } }

    suspend fun refreshOnce() = withContext(Dispatchers.IO) {
        val list = targets.value
        val res = list.map { t -> async { t.id to Sample(Probe.run(t.type, t.host, t.port), System.currentTimeMillis()) } }.awaitAll().toMap()
        latest.value = res
        history.value = list.associate { t -> t.id to ((history.value[t.id] ?: emptyList()) + listOfNotNull(res[t.id])).takeLast(60) }
    }
}

// ---------------------------------------------------------------- GeoPing (Globalping by jsDelivr, no key)

object GeoPing {
    data class Result(val country: String, val city: String, val network: String, val asn: Int, val status: String,
                      val min: Double?, val avg: Double?, val max: Double?, val loss: Double?, val ip: String?)

    private fun http(method: String, url: String, body: String? = null): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 10000; c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "LANToolkit (github.com/aligap57)"); c.setRequestProperty("Accept", "application/json")
        if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
        val code = c.responseCode
        val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() } ?: ""
        c.disconnect(); return code to text
    }

    /** [countries] empty = spread over the world. */
    fun buildRequest(target: String, countries: List<String>, perLocation: Int, packets: Int): JSONObject {
        val locs = JSONArray()
        if (countries.isEmpty()) locs.put(JSONObject().put("magic", "world").put("limit", perLocation.coerceIn(1, 50)))
        else countries.forEach { locs.put(JSONObject().put("country", it).put("limit", perLocation.coerceIn(1, 5))) }
        return JSONObject().put("type", "ping").put("target", target).put("locations", locs)
            .put("measurementOptions", JSONObject().put("packets", packets.coerceIn(1, 16)))
    }

    fun parse(json: String): Pair<String, List<Result>> {
        val o = JSONObject(json)
        val arr = o.optJSONArray("results") ?: JSONArray()
        val out = (0 until arr.length()).map { i ->
            val r = arr.getJSONObject(i); val p = r.getJSONObject("probe"); val res = r.getJSONObject("result"); val st = res.optJSONObject("stats")
            fun d(k: String) = st?.takeIf { it.has(k) && !it.isNull(k) }?.optDouble(k)
            Result(p.optString("country"), p.optString("city"), p.optString("network"), p.optInt("asn"), res.optString("status"),
                d("min"), d("avg"), d("max"), d("loss"), res.optString("resolvedAddress").ifBlank { null })
        }
        return o.optString("status") to out
    }

    suspend fun run(target: String, countries: List<String>, perLocation: Int, packets: Int, onUpdate: (List<Result>) -> Unit): List<Result> = withContext(Dispatchers.IO) {
        val (code, text) = http("POST", "https://api.globalping.io/v1/measurements", buildRequest(target, countries, perLocation, packets).toString())
        if (code !in 200..299) error(runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault("HTTP $code"))
        val id = JSONObject(text).getString("id")
        var last: List<Result> = emptyList()
        repeat(60) {
            delay(800)
            val (c2, t2) = http("GET", "https://api.globalping.io/v1/measurements/$id")
            if (c2 in 200..299) {
                val (status, res) = parse(t2); last = res; onUpdate(res)
                if (status != "in-progress") return@withContext res
            }
        }
        last
    }
}

// ---------------------------------------------------------------- IP calculator

object IpCalc {
    data class Row(val key: String, val value: String)
    data class Result(val v6: Boolean, val prefix: Int, val rows: List<Row>, val binary: List<Row>)

    fun calc(input: String): Result {
        val s = input.trim()
        val (addr, pfxStr) = if (s.contains('/')) s.substringBefore('/') to s.substringAfter('/') else s to null
        return if (addr.contains(':')) v6(addr, pfxStr?.toInt() ?: 64) else v4(addr, pfxStr)
    }

    private fun parse4(a: String): Long {
        val p = a.trim().split('.'); require(p.size == 4) { "Invalid IPv4 address" }
        return p.fold(0L) { acc, x -> val n = x.toInt(); require(n in 0..255) { "Invalid IPv4 address" }; (acc shl 8) or n.toLong() }
    }
    fun fmt4(v: Long) = "${(v shr 24) and 255}.${(v shr 16) and 255}.${(v shr 8) and 255}.${v and 255}"
    private fun bin4(v: Long) = (0..3).joinToString(".") { i -> ((v shr (24 - 8 * i)) and 255).toString(2).padStart(8, '0') }

    private fun v4(addr: String, pfx: String?): Result {
        val ip = parse4(addr)
        val prefix = when {
            pfx == null -> 24
            pfx.contains('.') -> { val m = parse4(pfx); val n = java.lang.Long.bitCount(m); require(m == maskOf(n)) { "Invalid netmask" }; n }
            else -> pfx.toInt().also { require(it in 0..32) { "Prefix must be 0–32" } }
        }
        val mask = maskOf(prefix); val wildcard = mask.inv() and 0xFFFFFFFFL
        val network = ip and mask; val broadcast = network or wildcard
        val total = 1L shl (32 - prefix)
        val (first, last, hosts) = when (prefix) { 32 -> Triple(ip, ip, 1L); 31 -> Triple(network, broadcast, 2L); else -> Triple(network + 1, broadcast - 1, total - 2) }
        val cls = when ((ip shr 24).toInt()) { in 0..127 -> "A"; in 128..191 -> "B"; in 192..223 -> "C"; in 224..239 -> "D (multicast)"; else -> "E" }
        val o1 = (ip shr 24).toInt(); val o2 = ((ip shr 16) and 255).toInt()
        val kind = when {
            o1 == 10 || (o1 == 172 && o2 in 16..31) || (o1 == 192 && o2 == 168) -> "Private (RFC 1918)"
            o1 == 127 -> "Loopback"; o1 == 169 && o2 == 254 -> "Link-local"; o1 == 100 && o2 in 64..127 -> "Carrier-grade NAT"
            o1 in 224..239 -> "Multicast"; else -> "Public"
        }
        val rows = listOf(
            Row("Address", fmt4(ip)), Row("CIDR", "${fmt4(network)}/$prefix"), Row("Netmask", fmt4(mask)), Row("Wildcard", fmt4(wildcard)),
            Row("Network", fmt4(network)), Row("Broadcast", if (prefix >= 31) "—" else fmt4(broadcast)),
            Row("First host", fmt4(first)), Row("Last host", fmt4(last)), Row("Usable hosts", "%,d".format(hosts)), Row("Total addresses", "%,d".format(total)),
            Row("Class", cls), Row("Type", kind), Row("Hex", "0x%08X".format(ip)), Row("Reverse DNS", "${ip and 255}.${(ip shr 8) and 255}.${(ip shr 16) and 255}.${ip shr 24}.in-addr.arpa"),
        )
        val binary = listOf(Row("Address", bin4(ip)), Row("Netmask", bin4(mask)), Row("Network", bin4(network)), Row("Broadcast", bin4(broadcast)))
        return Result(false, prefix, rows, binary)
    }
    fun maskOf(prefix: Int): Long = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL

    private val ALL128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)
    private fun parse6(a: String): BigInteger {
        val addr = InetAddress.getByName(a.trim().substringBefore('%'))
        require(addr is java.net.Inet6Address) { "Invalid IPv6 address" }
        return BigInteger(1, addr.address)
    }
    fun fmt6(v: BigInteger): String {
        val b = v.toByteArray().let { if (it.size > 16) it.copyOfRange(it.size - 16, it.size) else ByteArray(16 - it.size) + it }
        val groups = (0 until 8).map { ((b[it * 2].toInt() and 255) shl 8) or (b[it * 2 + 1].toInt() and 255) }
        // compress the longest zero run (RFC 5952)
        var bestS = -1; var bestL = 0; var i = 0
        while (i < 8) { if (groups[i] == 0) { var j = i; while (j < 8 && groups[j] == 0) j++; if (j - i > bestL && j - i > 1) { bestS = i; bestL = j - i }; i = j } else i++ }
        val hex = groups.map { Integer.toHexString(it) }
        return if (bestS < 0) hex.joinToString(":") else hex.subList(0, bestS).joinToString(":") + "::" + hex.subList(bestS + bestL, 8).joinToString(":")
    }
    private fun full6(v: BigInteger) = v.toString(16).padStart(32, '0').chunked(4).joinToString(":")

    private fun v6(addr: String, prefix: Int): Result {
        require(prefix in 0..128) { "Prefix must be 0–128" }
        val ip = parse6(addr)
        val mask = if (prefix == 0) BigInteger.ZERO else ALL128.shiftRight(128 - prefix).shiftLeft(128 - prefix)
        val network = ip.and(mask); val last = network.or(ALL128.xor(mask))
        val total = BigInteger.ONE.shiftLeft(128 - prefix)
        val first = ip.shiftRight(120).toInt()
        val kind = when {
            ip == BigInteger.ONE -> "Loopback"; first == 0xFE && (ip.shiftRight(118).toInt() and 3) == 2 -> "Link-local"
            first and 0xFE == 0xFC -> "Unique local"; first == 0xFF -> "Multicast"; (ip.shiftRight(125).toInt()) == 1 -> "Global unicast"; else -> "Other"
        }
        val rows = listOf(
            Row("Address", fmt6(ip)), Row("Expanded", full6(ip)), Row("CIDR", "${fmt6(network)}/$prefix"), Row("Prefix mask", fmt6(mask)),
            Row("Network", fmt6(network)), Row("First address", fmt6(network)), Row("Last address", fmt6(last)),
            Row("Total addresses", if (128 - prefix <= 32) "%,d".format(total) else "2^${128 - prefix}"), Row("Type", kind),
        )
        val bin = ip.toString(2).padStart(128, '0').chunked(16).joinToString(":")
        return Result(true, prefix, rows, listOf(Row("Address", bin), Row("Prefix mask", mask.toString(2).padStart(128, '0').chunked(16).joinToString(":"))))
    }
}
