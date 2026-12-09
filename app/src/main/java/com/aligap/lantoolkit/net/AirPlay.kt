package com.aligap.lantoolkit.net

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID

// ---------------------------------------------------------------- AirPlay receiver info (mDNS TXT)

/** An AirPlay receiver found via mDNS (`_airplay._tcp`, merged with `_raop._tcp`). */
data class AirPlayDevice(
    val name: String, val ip: String, val port: Int, val model: String?, val features: Long, val deviceId: String?,
    val srcvers: String?, val flags: Long, val pw: Boolean, val hasPk: Boolean,
) {
    val video get() = AirPlayTxt.bit(features, 0)
    val photo get() = AirPlayTxt.bit(features, 1)
    val audio get() = AirPlayTxt.bit(features, 9)
    val screen get() = AirPlayTxt.bit(features, 7)
    /** AirPlay 2: buffered audio / unified media control / HomeKit-style pairing bits. */
    val airplay2 get() = AirPlayTxt.bit(features, 38) || AirPlayTxt.bit(features, 40) || AirPlayTxt.bit(features, 48)
    /** The receiver asks for an on-screen PIN (flags bit 3) or a password (pw=1). */
    val pinRequired get() = (flags and 0x8L) != 0L
    val key get() = deviceId ?: "$ip:$port"
    /** UxPlay-based receivers (e.g. "AirPlay Server"/Mirror on Android) report srcvers 220.68: they play URLs via /play but have no /photo or /volume handler. */
    val uxplay get() = srcvers?.startsWith("220.68") == true
    val photoOk get() = photo && !uxplay
    val volumeOk get() = !uxplay
}

object AirPlayTxt {
    fun bit(features: Long, n: Int) = (features ushr n) and 1L == 1L

    /** `features=0x5A7FFFF7,0x1E` -> low | high<<32 (also plain hex or decimal). */
    fun parseFeatures(s: String?): Long {
        if (s.isNullOrBlank()) return 0L
        val parts = s.split(',').map { it.trim() }
        fun num(p: String): Long = runCatching { if (p.startsWith("0x", true)) java.lang.Long.parseUnsignedLong(p.substring(2), 16) else p.toLong() }.getOrDefault(0L)
        val lo = num(parts[0]) and 0xFFFFFFFFL
        val hi = parts.getOrNull(1)?.let { num(it) and 0xFFFFFFFFL } ?: 0L
        return lo or (hi shl 32)
    }

    fun map(txt: List<String>): Map<String, String> = txt.mapNotNull { e -> val i = e.indexOf('='); if (i <= 0) null else e.substring(0, i).lowercase() to e.substring(i + 1) }.toMap()

    fun device(name: String, ip: String, port: Int, txt: Map<String, String>) = AirPlayDevice(
        name = name, ip = ip, port = port, model = txt["model"] ?: txt["am"], features = parseFeatures(txt["features"] ?: txt["ft"]),
        deviceId = txt["deviceid"], srcvers = txt["srcvers"] ?: txt["vs"],
        flags = (txt["flags"] ?: txt["sf"])?.let { f -> runCatching { if (f.startsWith("0x", true)) java.lang.Long.parseLong(f.substring(2), 16) else f.toLong() }.getOrNull() } ?: 0L,
        pw = txt["pw"].let { it == "1" || it.equals("true", true) }, hasPk = !txt["pk"].isNullOrBlank(),
    )
}

object AirPlayDiscovery {
    /** Browses `_airplay._tcp` and `_raop._tcp` via mDNS; returns AirPlay (video/photo-capable) receivers. */
    fun discover(ctx: Context, waitMs: Int = 2500): List<AirPlayDevice> {
        val all = Mdns.browseTypes(ctx, listOf("_airplay._tcp.local", "_raop._tcp.local"), waitMs)
        val out = LinkedHashMap<String, AirPlayDevice>()
        for (s in all.filter { it.type.startsWith("_airplay") }) {
            val ip = s.ips.firstOrNull { it.contains('.') } ?: continue
            val name = s.instance.substringBefore("._airplay")
            val d = AirPlayTxt.device(name, ip, s.port ?: 7000, AirPlayTxt.map(s.txt))
            out[d.key] = d
        }
        return out.values.sortedBy { it.name.lowercase() }
    }
}

// ---------------------------------------------------------------- binary / XML plist (just what AirPlay needs)

object Plist {
    /** Binary plist (bplist00): String, Double/Float, Int/Long, Boolean, ByteArray (data), Map (dict) and List (array), nested. */
    fun binary(root: Any): ByteArray {
        val objs = ArrayList<ByteArray>()
        fun marker(type: Int, len: Int): ByteArray = if (len < 15) byteArrayOf((type or len).toByte()) else byteArrayOf((type or 0xF).toByte()) + intObj(len.toLong())
        fun strObj(s: String): ByteArray = if (s.all { it.code < 128 }) marker(0x50, s.length) + s.toByteArray(Charsets.US_ASCII)
            else marker(0x60, s.length) + s.toByteArray(Charsets.UTF_16BE)
        // first pass: flatten; containers hold refs that are patched after all indices are known
        val refsOf = HashMap<Int, List<Int>>()
        val kindOf = HashMap<Int, Pair<Int, Int>>() // index -> (marker type, count)
        fun add(v: Any): Int {
            val i = objs.size; objs += ByteArray(0)
            when (v) {
                is Map<*, *> -> { val ks = v.keys.map { add(it.toString()) }; val vs = v.values.map { add(it ?: "") }; refsOf[i] = ks + vs; kindOf[i] = 0xD0 to v.size }
                is List<*> -> { refsOf[i] = v.map { add(it ?: "") }; kindOf[i] = 0xA0 to v.size }
                is String -> objs[i] = strObj(v)
                is Boolean -> objs[i] = byteArrayOf(if (v) 0x09 else 0x08)
                is Double -> objs[i] = byteArrayOf(0x23) + java.nio.ByteBuffer.allocate(8).putDouble(v).array()
                is Float -> objs[i] = byteArrayOf(0x23) + java.nio.ByteBuffer.allocate(8).putDouble(v.toDouble()).array()
                is Int -> objs[i] = intObj(v.toLong())
                is Long -> objs[i] = intObj(v)
                is ByteArray -> objs[i] = marker(0x40, v.size) + v
                else -> objs[i] = strObj(v.toString())
            }
            return i
        }
        add(root)
        val refSize = if (objs.size < 256) 1 else 2
        fun ref(i: Int) = if (refSize == 1) byteArrayOf(i.toByte()) else byteArrayOf((i shr 8).toByte(), i.toByte())
        for ((i, refs) in refsOf) { val (t, n) = kindOf[i]!!; objs[i] = marker(t, n) + refs.fold(ByteArray(0)) { a, r -> a + ref(r) } }
        val out = ByteArrayOutputStream()
        out.write("bplist00".toByteArray())
        val offsets = ArrayList<Int>()
        for (o in objs) { offsets += out.size(); out.write(o) }
        val tableOffset = out.size()
        val offSize = if (tableOffset < 256) 1 else if (tableOffset < 65536) 2 else 4
        for (o in offsets) for (i in offSize - 1 downTo 0) out.write((o shr (8 * i)) and 0xFF)
        val trailer = java.nio.ByteBuffer.allocate(32)
        trailer.put(ByteArray(6)); trailer.put(offSize.toByte()); trailer.put(refSize.toByte())
        trailer.putLong(objs.size.toLong()); trailer.putLong(0L); trailer.putLong(tableOffset.toLong())
        out.write(trailer.array())
        return out.toByteArray()
    }
    private fun intObj(v: Long): ByteArray = when {
        v in 0..0xFF -> byteArrayOf(0x10, v.toByte())
        v in 0..0xFFFF -> byteArrayOf(0x11, (v shr 8).toByte(), v.toByte())
        v in 0..0xFFFFFFFFL -> byteArrayOf(0x12) + java.nio.ByteBuffer.allocate(4).putInt(v.toInt()).array()
        else -> byteArrayOf(0x13) + java.nio.ByteBuffer.allocate(8).putLong(v).array()
    }

    /** Reads a (binary or XML) plist top-level dictionary into a map of simple values (nested containers are skipped). */
    fun parse(data: ByteArray): Map<String, Any?> =
        if (data.size >= 8 && String(data, 0, 8, Charsets.US_ASCII) == "bplist00") runCatching { parseBinary(data) }.getOrDefault(emptyMap())
        else parseXml(String(data, Charsets.UTF_8))

    fun parseXml(xml: String): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val re = Regex("<key>(.*?)</key>\\s*(<(real|integer|string|true|false)\\s*/?>(?:(.*?)</\\3>)?)", RegexOption.DOT_MATCHES_ALL)
        for (m in re.findAll(xml)) {
            val k = m.groupValues[1]; val t = m.groupValues[3]; val v = m.groupValues[4]
            if (k in out) continue
            out[k] = when (t) { "real" -> v.trim().toDoubleOrNull(); "integer" -> v.trim().toLongOrNull(); "true" -> true; "false" -> false; else -> v }
        }
        // text/parameters fallback ("duration: 12.3\nposition: 4.5")
        if (out.isEmpty()) xml.lines().forEach { l -> val i = l.indexOf(':'); if (i > 0) out[l.substring(0, i).trim()] = l.substring(i + 1).trim().toDoubleOrNull() ?: l.substring(i + 1).trim() }
        return out
    }

    private fun parseBinary(b: ByteArray): Map<String, Any?> {
        val t = b.size - 32
        val offSize = b[t + 6].toInt() and 0xFF; val refSize = b[t + 7].toInt() and 0xFF
        fun be(pos: Int, len: Int): Long { var v = 0L; for (i in 0 until len) v = (v shl 8) or (b[pos + i].toLong() and 0xFF); return v }
        val numObjs = be(t + 8, 8).toInt(); val top = be(t + 16, 8).toInt(); val table = be(t + 24, 8).toInt()
        fun off(i: Int) = be(table + i * offSize, offSize).toInt()
        fun lenAt(pos: Int): Pair<Int, Int> { // (length, start of payload)
            val low = b[pos].toInt() and 0x0F
            if (low != 0x0F) return low to pos + 1
            val sz = 1 shl (b[pos + 1].toInt() and 0x0F)
            return be(pos + 2, sz).toInt() to pos + 2 + sz
        }
        fun obj(i: Int, depth: Int): Any? {
            if (i !in 0 until numObjs) return null
            val p = off(i); val m = b[p].toInt() and 0xFF
            return when (m shr 4) {
                0x0 -> when (m) { 0x08 -> false; 0x09 -> true; else -> null }
                0x1 -> { val n = 1 shl (m and 0xF); be(p + 1, n) }
                0x2 -> { val n = 1 shl (m and 0xF); if (n == 8) java.lang.Double.longBitsToDouble(be(p + 1, 8)) else java.lang.Float.intBitsToFloat(be(p + 1, 4).toInt()).toDouble() }
                0x5 -> { val (l, s) = lenAt(p); String(b, s, l, Charsets.US_ASCII) }
                0x6 -> { val (l, s) = lenAt(p); String(b, s, l * 2, Charsets.UTF_16BE) }
                0x4 -> { val (l, s) = lenAt(p); b.copyOfRange(s, s + l) }
                0xA -> if (depth > 6) null else { val (l, s) = lenAt(p); (0 until l).map { k -> obj(be(s + k * refSize, refSize).toInt(), depth + 1) } }
                0xD -> if (depth > 6) null else { val (l, s) = lenAt(p); (0 until l).associate { k -> (obj(be(s + k * refSize, refSize).toInt(), depth + 1) as? String ?: "") to obj(be(s + (l + k) * refSize, refSize).toInt(), depth + 1) } }
                else -> null
            }
        }
        @Suppress("UNCHECKED_CAST")
        return (obj(top, 0) as? Map<String, Any?>) ?: emptyMap()
    }
}

// ---------------------------------------------------------------- HTTP client (one persistent connection, as AirPlay expects)

class AirPlayException(val kind: Kind, msg: String) : IOException(msg) {
    enum class Kind { PAIRING_REQUIRED, PASSWORD_REQUIRED, NOT_SUPPORTED, NO_RESPONSE, NO_PHOTO, FAILED }
}

class AirPlayClient(val device: AirPlayDevice, var password: String? = null, private val log: (String) -> Unit = {}) {
    data class Resp(val code: Int, val headers: Map<String, String>, val body: ByteArray)

    private var sock: Socket? = null
    private var ins: InputStream? = null
    private var out: OutputStream? = null
    val sessionId: String = UUID.randomUUID().toString().uppercase()
    private val deviceIdHeader = "0x" + (1..6).joinToString("") { "%02x".format((0..255).random()) }
    private var digest: Triple<String, String, String>? = null // realm, nonce, (unused)

    @Synchronized private fun connect() {
        if (sock?.isConnected == true && sock?.isClosed == false) return
        val s = Socket(); s.connect(InetSocketAddress(device.ip, device.port), 4000); s.soTimeout = 8000; s.tcpNoDelay = true; s.keepAlive = true
        sock = s; ins = BufferedInputStream(s.getInputStream()); out = s.getOutputStream()
    }

    @Synchronized fun close() { runCatching { sock?.close() }; sock = null; ins = null; out = null }

    @Synchronized fun request(method: String, path: String, body: ByteArray? = null, contentType: String? = null, extra: Map<String, String> = emptyMap()): Resp {
        var attempt = 0
        while (true) {
            try {
                connect()
                val r = send(method, path, body, contentType, extra)
                if (r.code == 401 && attempt == 0) {
                    val auth = r.headers["www-authenticate"].orEmpty()
                    val pw = password ?: throw AirPlayException(AirPlayException.Kind.PASSWORD_REQUIRED, "Password required")
                    val realm = Regex("realm=\"([^\"]*)\"").find(auth)?.groupValues?.get(1) ?: "AirPlay"
                    val nonce = Regex("nonce=\"([^\"]*)\"").find(auth)?.groupValues?.get(1) ?: ""
                    digest = Triple(realm, nonce, pw); attempt++
                    continue
                }
                return r
            } catch (e: AirPlayException) { throw e }
            catch (e: java.net.SocketTimeoutException) {
                // UxPlay silently drops video requests when its video/HLS support is off: no reply at all
                close(); log("$method $path → no response"); throw AirPlayException(AirPlayException.Kind.NO_RESPONSE, "$method $path: no response")
            }
            catch (e: IOException) {
                close()
                if (attempt++ >= 1) throw e
            }
        }
    }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun send(method: String, path: String, body: ByteArray?, contentType: String?, extra: Map<String, String>): Resp {
        val sb = StringBuilder("$method $path HTTP/1.1\r\n")
        sb.append("Host: ${device.ip}:${device.port}\r\n")
        sb.append("User-Agent: AirPlay/320.20\r\n")
        sb.append("X-Apple-Session-ID: $sessionId\r\n")
        sb.append("X-Apple-Device-ID: $deviceIdHeader\r\n")
        sb.append("Connection: keep-alive\r\n")
        digest?.let { (realm, nonce, pw) ->
            val ha1 = md5("AirPlay:$realm:$pw"); val ha2 = md5("$method:$path")
            sb.append("Authorization: Digest username=\"AirPlay\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$path\", response=\"${md5("$ha1:$nonce:$ha2")}\"\r\n")
        }
        extra.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        if (contentType != null) sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body?.size ?: 0}\r\n\r\n")
        val o = out!!; o.write(sb.toString().toByteArray(Charsets.ISO_8859_1)); body?.let { o.write(it) }; o.flush()
        val i = ins!!
        var status = readLine(i) ?: throw IOException("connection closed")
        // skip any interim/unsolicited lines until a status line
        while (!status.startsWith("HTTP/") && !status.startsWith("RTSP/")) status = readLine(i) ?: throw IOException("connection closed")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        val headers = HashMap<String, String>()
        while (true) { val h = readLine(i) ?: break; if (h.isEmpty()) break; val c = h.indexOf(':'); if (c > 0) headers[h.substring(0, c).trim().lowercase()] = h.substring(c + 1).trim() }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val data = ByteArray(len); var n = 0
        while (n < len) { val r = i.read(data, n, len - n); if (r < 0) break; n += r }
        log("$method $path → $code")
        return Resp(code, headers, data)
    }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) { val c = i.read(); if (c < 0) return if (sb.isEmpty()) null else sb.toString(); if (c == '\n'.code) return sb.toString().trimEnd('\r'); sb.append(c.toChar()); if (sb.length > 8192) return null }
    }

    private fun check(r: Resp, what: String) {
        when {
            r.code in 200..299 -> {}
            r.code == 470 || r.code == 403 -> throw AirPlayException(AirPlayException.Kind.PAIRING_REQUIRED, "$what: HTTP ${r.code}")
            r.code == 401 -> throw AirPlayException(AirPlayException.Kind.PASSWORD_REQUIRED, "$what: HTTP 401")
            r.code == 404 || r.code == 501 || r.code == 405 -> throw AirPlayException(AirPlayException.Kind.NOT_SUPPORTED, "$what: HTTP ${r.code}")
            else -> throw AirPlayException(AirPlayException.Kind.FAILED, "$what: HTTP ${r.code}")
        }
    }

    /** Starts URL playback: binary-plist /play first (AirPlay 2 style, e.g. UxPlay-based receivers), then the legacy text/parameters body. */
    fun play(url: String, startPos: Double = 0.0) {
        val plist = Plist.binary(linkedMapOf("Content-Location" to url, "Start-Position" to startPos, "Start-Position-Seconds" to startPos,
            "uuid" to UUID.randomUUID().toString().uppercase(), "streamType" to 1, "mediaType" to "file", "volume" to 1.0, "rate" to 1.0,
            "clientProcName" to "LAN Toolkit", "playbackRestrictions" to 0))
        val r1 = request("POST", "/play", plist, "application/x-apple-binary-plist")
        if (r1.code in 200..299) return
        if (r1.code == 470 || r1.code == 403 || r1.code == 401) check(r1, "play")
        val text = "Content-Location: $url\nStart-Position: $startPos\n".toByteArray()
        val r2 = request("POST", "/play", text, "text/parameters")
        check(r2, "play")
    }

    data class Info(val position: Double?, val duration: Double?, val rate: Double?, val ready: Boolean?)

    fun playbackInfo(): Info {
        val r = request("GET", "/playback-info")
        if (r.code !in 200..299) {
            // legacy: GET /scrub -> "duration: x\nposition: y"
            val s = request("GET", "/scrub"); check(s, "playback-info")
            val m = Plist.parse(s.body)
            return Info((m["position"] as? Number)?.toDouble(), (m["duration"] as? Number)?.toDouble(), null, null)
        }
        val m = Plist.parse(r.body)
        return Info((m["position"] as? Number)?.toDouble(), (m["duration"] as? Number)?.toDouble(), (m["rate"] as? Number)?.toDouble(),
            (m["readyToPlay"] as? Boolean) ?: (m["readyToPlay"] as? Number)?.toLong()?.let { it != 0L })
    }

    fun scrub(pos: Double) = check(request("POST", "/scrub?position=%.6f".format(java.util.Locale.ROOT, pos.coerceAtLeast(0.0))), "scrub")
    fun rate(v: Double) = check(request("POST", "/rate?value=%.6f".format(java.util.Locale.ROOT, v)), "rate")
    fun stop() = check(request("POST", "/stop"), "stop")
    fun volume(v: Double) = check(request("POST", "/volume?volume=%.6f".format(java.util.Locale.ROOT, v.coerceIn(0.0, 1.0))), "volume")
    fun photo(jpeg: ByteArray) = check(request("PUT", "/photo", jpeg, "image/jpeg",
        mapOf("X-Apple-AssetKey" to UUID.randomUUID().toString(), "X-Apple-Transition" to "Dissolve")), "photo")
}

// ---------------------------------------------------------------- session (one active receiver)

object AirPlaySession {
    val device = MutableStateFlow<AirPlayDevice?>(null)
    val title = MutableStateFlow<String?>(null)
    val position = MutableStateFlow<Double?>(null)
    val duration = MutableStateFlow<Double?>(null)
    val playing = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)
    val log = MutableStateFlow<List<String>>(emptyList())
    val needPassword = MutableStateFlow(false)
    @Volatile private var client: AirPlayClient? = null

    fun addLog(s: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        log.value = (log.value + "$t  $s").takeLast(60)
    }

    fun select(ctx: Context, d: AirPlayDevice) {
        if (device.value?.key == d.key && client != null) return
        client?.close()
        val pw = runCatching { com.aligap.lantoolkit.data.SecureStore.read(ctx, "airplay_pw_" + d.key) }.getOrNull()
        client = AirPlayClient(d, pw) { addLog(it) }
        device.value = d; error.value = null; position.value = null; duration.value = null; playing.value = false; needPassword.value = false
        addLog("${d.name} ${d.ip}:${d.port} features=0x${java.lang.Long.toHexString(d.features)} model=${d.model ?: "?"} srcvers=${d.srcvers ?: "?"}")
    }

    fun setPassword(ctx: Context, pw: String) {
        val d = device.value ?: return
        runCatching { com.aligap.lantoolkit.data.SecureStore.write(ctx, "airplay_pw_" + d.key, pw) }
        client?.password = pw; needPassword.value = false
    }

    private fun describe(ctx: Context, e: Throwable): String = when ((e as? AirPlayException)?.kind) {
        AirPlayException.Kind.PAIRING_REQUIRED -> ctx.getString(com.aligap.lantoolkit.R.string.ap_err_pairing)
        AirPlayException.Kind.PASSWORD_REQUIRED -> { needPassword.value = true; ctx.getString(com.aligap.lantoolkit.R.string.ap_err_password) }
        AirPlayException.Kind.NOT_SUPPORTED -> ctx.getString(com.aligap.lantoolkit.R.string.ap_err_unsupported)
        AirPlayException.Kind.NO_RESPONSE -> ctx.getString(com.aligap.lantoolkit.R.string.ap_err_no_response)
        AirPlayException.Kind.NO_PHOTO -> ctx.getString(com.aligap.lantoolkit.R.string.ap_err_no_photo)
        else -> ctx.getString(com.aligap.lantoolkit.R.string.ap_err_failed, e.message ?: e.javaClass.simpleName)
    }

    /** Runs [block] on the current client, recording errors. Call from a background thread. */
    fun <T> run(ctx: Context, block: (AirPlayClient) -> T): T? {
        val c = client ?: return null
        busy.value = true
        return try { block(c).also { error.value = null } } catch (e: Throwable) { error.value = describe(ctx, e); addLog("error: ${e.message}"); null } finally { busy.value = false }
    }

    /** Casts a [CastItem] (phone file or remote file) through the local media server: photos via PUT /photo, the rest via /play. */
    fun castItem(ctx: Context, item: CastItem) {
        val ip = NetInfo.snapshot(ctx).ip ?: run { error.value = ctx.getString(com.aligap.lantoolkit.R.string.cast_need_wifi); return }
        title.value = item.name
        if (item.kind == MediaKind.IMAGE) {
            if (device.value?.photoOk != true) { run<Unit>(ctx) { throw AirPlayException(AirPlayException.Kind.NO_PHOTO, "no /photo") }; return }
            val jpeg = runCatching { toJpeg(item.open(ctx, 0).use { it.readBytes() }) }.getOrNull() ?: return
            run(ctx) { it.photo(jpeg) }
            return
        }
        MediaServer.start(ctx); MediaServer.register(listOf(item))
        val url = MediaServer.url(ip, item)
        addLog("url $url")
        run(ctx) { it.play(url); playing.value = true }
    }

    fun castUrl(ctx: Context, url: String) {
        title.value = url.substringAfterLast('/').substringBefore('?').ifBlank { url }
        run(ctx) { it.play(url); playing.value = true }
    }

    /** Polls position/duration (call about every second while the screen is visible). */
    fun poll(ctx: Context) {
        val c = client ?: return
        if (title.value == null) return
        try {
            val i = c.playbackInfo()
            i.position?.let { position.value = it }
            i.duration?.let { if (it > 0) duration.value = it }
            i.rate?.let { playing.value = it > 0 }
        } catch (e: Throwable) { /* not every receiver reports it; keep the last values */ }
    }

    fun stop(ctx: Context) { run(ctx) { it.stop() }; playing.value = false; position.value = null; duration.value = null; title.value = null }

    private fun toJpeg(bytes: ByteArray): ByteArray? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var s = 1; while (o.outWidth / s > 1920 || o.outHeight / s > 1920) s *= 2
        if (s == 1 && o.outMimeType == "image/jpeg") return bytes
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        return ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it); bmp.recycle() }.toByteArray()
    }
}

