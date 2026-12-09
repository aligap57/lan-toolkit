package com.aligap.lantoolkit.net

import android.content.Context
import com.aligap.lantoolkit.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

// ---------------------------------------------------------------- media types / DLNA metadata

enum class MediaKind { VIDEO, AUDIO, IMAGE }

object CastMedia {
    private val TYPES = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mkv" to "video/x-matroska", "webm" to "video/webm", "avi" to "video/x-msvideo", "mov" to "video/quicktime",
        "ts" to "video/mp2t", "m2ts" to "video/mp2t", "mts" to "video/mp2t", "mpg" to "video/mpeg", "mpeg" to "video/mpeg", "3gp" to "video/3gpp", "wmv" to "video/x-ms-wmv", "flv" to "video/x-flv",
        "mp3" to "audio/mpeg", "flac" to "audio/flac", "m4a" to "audio/mp4", "aac" to "audio/aac", "wav" to "audio/wav", "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/ogg",
        "wma" to "audio/x-ms-wma", "amr" to "audio/amr", "aiff" to "audio/aiff", "alac" to "audio/mp4",
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp", "bmp" to "image/bmp", "heic" to "image/heic", "heif" to "image/heif",
    )
    fun mime(name: String): String? = TYPES[name.substringAfterLast('.', "").lowercase(Locale.ROOT)]
    fun kind(name: String): MediaKind? = mime(name)?.let { when { it.startsWith("video") -> MediaKind.VIDEO; it.startsWith("audio") -> MediaKind.AUDIO; else -> MediaKind.IMAGE } }
    fun isMedia(name: String) = mime(name) != null

    fun upnpClass(k: MediaKind) = when (k) { MediaKind.VIDEO -> "object.item.videoItem"; MediaKind.AUDIO -> "object.item.audioItem.musicTrack"; MediaKind.IMAGE -> "object.item.imageItem.photo" }
    fun dlnaPn(mime: String) = when (mime) { "image/jpeg" -> "DLNA.ORG_PN=JPEG_LRG;"; "image/png" -> "DLNA.ORG_PN=PNG_LRG;"; "audio/mpeg" -> "DLNA.ORG_PN=MP3;"; else -> "" }
    /** contentFeatures.dlna.org value: byte seek allowed (OP=01), streaming / interactive + background transfer flags. */
    fun features(mime: String, k: MediaKind) = dlnaPn(mime) + "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=" +
        if (k == MediaKind.IMAGE) "00D00000000000000000000000000000" else "01700000000000000000000000000000"
    fun protocolInfo(mime: String, k: MediaKind) = "http-get:*:$mime:${features(mime, k)}"

    fun didl(title: String, url: String, mime: String, k: MediaKind, size: Long): String {
        val res = "<res protocolInfo=\"${esc(protocolInfo(mime, k))}\"" + (if (size > 0) " size=\"$size\"" else "") + ">${esc(url)}</res>"
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">" +
            "<item id=\"lt-${url.hashCode().toUInt()}\" parentID=\"0\" restricted=\"1\"><dc:title>${esc(title)}</dc:title><upnp:class>${upnpClass(k)}</upnp:class>$res</item></DIDL-Lite>"
    }
    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

    /** Parses an HTTP Range header against [size]; returns inclusive (start, end) or null for a full response; throws on unsatisfiable. */
    fun parseRange(h: String?, size: Long): Pair<Long, Long>? {
        if (h == null || !h.trim().startsWith("bytes=") || size <= 0) return null
        val spec = h.trim().removePrefix("bytes=").split(',').first().trim()
        val a = spec.substringBefore('-').trim(); val b = spec.substringAfter('-', "").trim()
        val (s, e) = when {
            a.isEmpty() && b.isNotEmpty() -> { val n = b.toLong(); (size - n).coerceAtLeast(0) to size - 1 }
            a.isNotEmpty() -> a.toLong() to (if (b.isEmpty()) size - 1 else b.toLong().coerceAtMost(size - 1))
            else -> return null
        }
        if (s >= size || s > e) throw IllegalArgumentException("unsatisfiable")
        return s to e
    }
    fun hms(sec: Long): String = "%d:%02d:%02d".format(sec / 3600, (sec / 60) % 60, sec % 60)
    fun parseHms(s: String?): Long? {
        if (s.isNullOrBlank() || s.startsWith("NOT_IMPL")) return null
        val p = s.substringBefore('.').split(':').mapNotNull { it.toLongOrNull() }
        return if (p.isEmpty()) null else p.fold(0L) { acc, x -> acc * 60 + x }
    }
}

/** One file to cast: a phone file, or a file on a remote share proxied through the phone. */
class CastItem(val name: String, val size: Long, val localPath: String? = null, val spec: ConnSpec? = null, val remote: RFile? = null, val contentUri: android.net.Uri? = null) {
    val token: String = UUID.randomUUID().toString().replace("-", "").take(16)
    val mime: String = CastMedia.mime(name) ?: "application/octet-stream"
    val kind: MediaKind = CastMedia.kind(name) ?: MediaKind.VIDEO
    fun open(ctx: Context, offset: Long): InputStream {
        if (localPath != null) return java.io.FileInputStream(localPath).also { it.channel.position(offset) }
        if (contentUri != null) {
            val pfd = ctx.contentResolver.openFileDescriptor(contentUri, "r") ?: throw java.io.IOException("cannot open")
            val fis = java.io.FileInputStream(pfd.fileDescriptor)
            runCatching { fis.channel.position(offset) }
            return object : java.io.FilterInputStream(fis) { override fun close() { runCatching { super.close() }; runCatching { pfd.close() } } }
        }
        val fs = spec!!.connect(ctx)
        val ins = try { fs.openAt(remote!!, offset) } catch (e: Throwable) { runCatching { fs.close() }; throw e }
        return object : java.io.FilterInputStream(ins) { override fun close() { runCatching { super.close() }; runCatching { fs.close() } } }
    }
}

// ---------------------------------------------------------------- internal HTTP media server (Range + DLNA headers)

object MediaServer {
    private var server: ServerSocket? = null
    private val items = ConcurrentHashMap<String, CastItem>()
    @Volatile var log: (String) -> Unit = {}
    val port: Int get() = server?.localPort ?: 0
    val running: Boolean get() = server?.isClosed == false

    @Synchronized fun start(ctx: Context): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val ss = ServerSocket().apply { reuseAddress = true }
        runCatching { ss.bind(InetSocketAddress(Prefs.int(ctx, "cast_port", 8899))) }.onFailure { ss.bind(InetSocketAddress(0)) }
        server = ss
        val app = ctx.applicationContext
        thread(name = "cast-http", isDaemon = true) {
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { handle(app, s) }; runCatching { s.close() } }
            }
        }
        return ss.localPort
    }
    @Synchronized fun stop() { runCatching { server?.close() }; server = null; items.clear() }
    fun register(l: List<CastItem>) = l.forEach { items[it.token] = it }
    fun url(ip: String, it: CastItem) = "http://$ip:$port/m/${it.token}/" + URLEncoder.encode(it.name, "UTF-8").replace("+", "%20")

    private fun handle(ctx: Context, s: Socket) {
        s.soTimeout = 30000; s.tcpNoDelay = true
        val ins = BufferedInputStream(s.getInputStream()); val out = s.getOutputStream().buffered(64 * 1024)
        val line = readLine(ins) ?: return
        val parts = line.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase(Locale.ROOT); val path = parts[1]
        val headers = HashMap<String, String>()
        while (true) { val h = readLine(ins) ?: break; if (h.isEmpty()) break; val i = h.indexOf(':'); if (i > 0) headers[h.substring(0, i).trim().lowercase(Locale.ROOT)] = h.substring(i + 1).trim() }
        val token = path.removePrefix("/m/").substringBefore('/').substringBefore('?')
        val item = items[token]
        if (!path.startsWith("/m/") || item == null) { status(out, 404, "Not Found", "text/plain", 0, emptyMap()); out.flush(); return }
        if (method != "GET" && method != "HEAD") { status(out, 405, "Method Not Allowed", "text/plain", 0, emptyMap()); out.flush(); return }
        val size = item.size
        val extra = linkedMapOf("Accept-Ranges" to "bytes", "transferMode.dlna.org" to if (item.kind == MediaKind.IMAGE) "Interactive" else "Streaming",
            "contentFeatures.dlna.org" to CastMedia.features(item.mime, item.kind), "Cache-Control" to "no-cache")
        val range = try { CastMedia.parseRange(headers["range"], size) } catch (e: IllegalArgumentException) {
            status(out, 416, "Range Not Satisfiable", item.mime, 0, extra + ("Content-Range" to "bytes */$size")); out.flush(); return
        }
        val (start, end) = range ?: (0L to size - 1)
        val len = if (size > 0) end - start + 1 else -1
        if (range != null) extra["Content-Range"] = "bytes $start-$end/$size"
        status(out, if (range != null) 206 else 200, if (range != null) "Partial Content" else "OK", item.mime, len, extra)
        log("$method ${item.name} ${headers["range"] ?: ""} from ${s.inetAddress.hostAddress}")
        if (method == "HEAD") { out.flush(); return }
        item.open(ctx, start).use { src ->
            val buf = ByteArray(128 * 1024); var left = if (len >= 0) len else Long.MAX_VALUE
            while (left > 0) { val n = src.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) break; out.write(buf, 0, n); left -= n }
        }
        out.flush()
    }
    private fun status(out: OutputStream, code: Int, msg: String, type: String, len: Long, extra: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $code $msg\r\nContent-Type: $type\r\n")
        if (len >= 0) sb.append("Content-Length: $len\r\n")
        extra.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("Server: Android UPnP/1.0 DLNADOC/1.50 LANToolkit/1.2\r\nConnection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }
    private fun readLine(ins: InputStream): String? {
        val sb = StringBuilder(); while (true) { val c = ins.read(); if (c < 0) return if (sb.isEmpty()) null else sb.toString(); if (c == '\n'.code) return sb.toString().trimEnd('\r'); sb.append(c.toChar()); if (sb.length > 8192) return null }
    }
}

// ---------------------------------------------------------------- renderers

data class CastDevice(val name: String, val ip: String, val location: String, val manufacturer: String?, val model: String?, val deviceType: String?,
                      val avtUrl: String, val avtType: String, val rcUrl: String?, val rcType: String?) {
    val isTv: Boolean get() = listOf(name, manufacturer, model, deviceType).joinToString(" ").lowercase(Locale.ROOT).let { s ->
        listOf("tv", "samsung", "lg ", "lge", "webos", "sony", "bravia", "philips", "hisense", "tcl", "panasonic", "viera", "sharp", "toshiba", "vizio", "xiaomi", "mi box", "android tv", "tizen", "fire").any { it in "$s " }
    }
    val isSpeaker: Boolean get() = !isTv && listOf(name, manufacturer, model).joinToString(" ").lowercase(Locale.ROOT).let { s -> listOf("sonos", "speaker", "audio", "denon", "yamaha", "marantz", "bose", "receiver", "amp", "heos", "kodi").any { it in s } }
    val sub: String get() = listOfNotNull(manufacturer, model?.takeIf { m -> manufacturer == null || !m.contains(manufacturer, true) }).joinToString(" ").ifBlank { ip }
    fun toJson(): JSONObject = JSONObject().put("name", name).put("ip", ip).put("location", location).put("manufacturer", manufacturer).put("model", model)
        .put("deviceType", deviceType).put("avtUrl", avtUrl).put("avtType", avtType).put("rcUrl", rcUrl).put("rcType", rcType)
    companion object {
        fun fromJson(o: JSONObject) = CastDevice(o.getString("name"), o.getString("ip"), o.getString("location"), o.optString("manufacturer").ifBlank { null },
            o.optString("model").ifBlank { null }, o.optString("deviceType").ifBlank { null }, o.getString("avtUrl"), o.getString("avtType"), o.optString("rcUrl").ifBlank { null }, o.optString("rcType").ifBlank { null })
        fun last(ctx: Context): CastDevice? = runCatching { fromJson(JSONObject(Prefs.get(ctx, "cast_last", ""))) }.getOrNull()
        fun remember(ctx: Context, d: CastDevice) = Prefs.put(ctx, "cast_last", d.toJson().toString())
    }
}

object Renderers {
    /** SSDP search for MediaRenderers / AVTransport services; [onFound] fires as each device is described. */
    fun discover(ctx: Context, onFound: (CastDevice) -> Unit) {
        val seen = ConcurrentHashMap.newKeySet<String>()
        fun consider(loc: String?) {
            if (loc == null || !seen.add(loc)) return
            thread(isDaemon = true) {
                val d = Ssdp.describe(loc) ?: return@thread
                val avt = d.services.firstOrNull { it.type.contains("AVTransport") } ?: return@thread
                val rc = d.services.firstOrNull { it.type.contains("RenderingControl") }
                val ip = runCatching { URI(loc).host }.getOrDefault("")
                onFound(CastDevice(d.friendlyName?.ifBlank { null } ?: d.model ?: ip, ip, loc, d.manufacturer, d.model, d.deviceType, avt.controlUrl, avt.type, rc?.controlUrl, rc?.type))
            }
        }
        val t = thread(isDaemon = true) { runCatching { Ssdp.search(ctx, "urn:schemas-upnp-org:service:AVTransport:1", 3500) { consider(it.location) } } }
        runCatching { Ssdp.search(ctx, "urn:schemas-upnp-org:device:MediaRenderer:1", 3500) { consider(it.location) } }
        t.join(4500)
    }
}

// ---------------------------------------------------------------- playback session

object CastSession {
    val device = MutableStateFlow<CastDevice?>(null)
    val queue = MutableStateFlow<List<CastItem>>(emptyList())
    val index = MutableStateFlow(0)
    val transport = MutableStateFlow("")
    val position = MutableStateFlow(0L)
    val duration = MutableStateFlow(0L)
    val volume = MutableStateFlow<Int?>(null)
    val muted = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val active = MutableStateFlow(false)
    val busy = MutableStateFlow(false)
    val slideshowSec = MutableStateFlow(5)
    /** Called when the session ends (service stops itself). */
    @Volatile var onEnded: () -> Unit = {}
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var poller: Job? = null
    private var sawPlaying = false
    private var stoppedPolls = 0
    private var loadedAt = 0L
    private var appCtx: Context? = null

    val current: CastItem? get() = queue.value.getOrNull(index.value)
    val playing: Boolean get() = transport.value == "PLAYING" || transport.value == "TRANSITIONING"

    private fun avt(action: String, args: List<Pair<String, String>> = emptyList()): String {
        val d = device.value ?: error("No device"); return Ssdp.soap(d.avtUrl, d.avtType, action, listOf("InstanceID" to "0") + args)
    }
    private fun rc(action: String, args: List<Pair<String, String>> = emptyList()): String? {
        val d = device.value ?: return null; if (d.rcUrl == null || d.rcType == null) return null
        return Ssdp.soap(d.rcUrl, d.rcType, action, listOf("InstanceID" to "0") + args)
    }
    private fun tag(xml: String, t: String) = Regex("<(?:\\w+:)?$t>(.*?)</(?:\\w+:)?$t>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)

    /** Prepares the session; the caller then starts CastService, which calls [begin] once it is in the foreground. */
    private class Pending(val d: CastDevice, val items: List<CastItem>, val start: Int)
    @Volatile private var pending: Pending? = null
    /** True when a new session waits for the previous service instance to be destroyed. */
    fun hasPending() = pending != null

    fun prepare(ctx: Context, d: CastDevice, items: List<CastItem>, start: Int) {
        appCtx = ctx.applicationContext
        if (active.value) {
            // switching device/queue: end the running session; its service stops itself and onDestroy starts the queued one
            pending = Pending(d, items, start)
            val old = device.value
            scope.launch { old?.let { runCatching { Ssdp.soap(it.avtUrl, it.avtType, "Stop", listOf("InstanceID" to "0")) } } }
            end()
            return
        }
        activate(d, items, start)
    }
    private fun activate(d: CastDevice, items: List<CastItem>, start: Int) {
        val ctx = appCtx ?: return
        CastDevice.remember(ctx, d)
        device.value = d; queue.value = items; index.value = start.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        error.value = null; transport.value = "TRANSITIONING"; position.value = 0; duration.value = 0; active.value = true
    }
    /** Called by the old service in onDestroy: if a session was queued, start its foreground service now. */
    fun startPendingIfAny() {
        val p = pending ?: return
        pending = null
        activate(p.d, p.items, p.start)
        appCtx?.let { ctx -> runCatching { androidx.core.content.ContextCompat.startForegroundService(ctx, android.content.Intent(ctx, com.aligap.lantoolkit.data.CastService::class.java)) } }
    }

    fun begin(ctx: Context) {
        MediaServer.start(ctx); MediaServer.register(queue.value)
        launch { load(index.value) }
        poller?.cancel(); poller = scope.launch { poll() }
    }

    private fun launch(block: suspend () -> Unit) = scope.launch {
        busy.value = true
        try { block() } catch (e: Throwable) { error.value = (e.message ?: e.javaClass.simpleName).take(300) } finally { busy.value = false }
    }

    private suspend fun load(i: Int) = withContext(Dispatchers.IO) {
        val ctx = appCtx ?: return@withContext
        val item = queue.value.getOrNull(i) ?: return@withContext
        val ip = NetInfo.snapshot(ctx).ip ?: error("Connect the phone to Wi-Fi first")
        MediaServer.start(ctx); MediaServer.register(listOf(item))
        val url = MediaServer.url(ip, item)
        index.value = i; position.value = 0; duration.value = 0; sawPlaying = false; stoppedPolls = 0; loadedAt = System.currentTimeMillis()
        transport.value = "TRANSITIONING"; error.value = null
        if (transportNow() == "PLAYING" || transportNow() == "PAUSED_PLAYBACK") runCatching { avt("Stop") }
        avt("SetAVTransportURI", listOf("CurrentURI" to url, "CurrentURIMetaData" to CastMedia.didl(item.name, url, item.mime, item.kind, item.size)))
        runCatching { avt("Play", listOf("Speed" to "1")) }.onFailure { delay(700); avt("Play", listOf("Speed" to "1")) }
    }
    private fun transportNow(): String? = runCatching { tag(avt("GetTransportInfo"), "CurrentTransportState") }.getOrNull()

    /** Ends the session if the renderer stays idle (not playing, e.g. paused / stopped / unreachable) this long. */
    private const val IDLE_TIMEOUT_MS = 10 * 60_000L
    private var lastActiveAt = 0L

    private suspend fun poll() {
        var tick = 0
        lastActiveAt = System.currentTimeMillis()
        while (scope.isActive && active.value) {
            runCatching {
                val st = transportNow()
                if (st != null) transport.value = st
                val pi = avt("GetPositionInfo")
                CastMedia.parseHms(tag(pi, "RelTime"))?.let { position.value = it }
                CastMedia.parseHms(tag(pi, "TrackDuration"))?.let { if (it > 0) duration.value = it }
                if (tick % 3 == 0) {
                    rc("GetVolume", listOf("Channel" to "Master"))?.let { tag(it, "CurrentVolume")?.toIntOrNull()?.let { v -> volume.value = v } }
                    rc("GetMute", listOf("Channel" to "Master"))?.let { tag(it, "CurrentMute")?.let { m -> muted.value = m == "1" || m.equals("true", true) } }
                }
                if (st == "PLAYING") { sawPlaying = true; stoppedPolls = 0 }
                val now = System.currentTimeMillis()
                // images are shown "stopped" by many renderers, so a slideshow counts as active
                val slideshow = current?.kind == MediaKind.IMAGE && queue.value.size > 1 && slideshowSec.value > 0 && userPlaying
                if (st == "PLAYING" || st == "TRANSITIONING" || slideshow || busy.value) lastActiveAt = now
                else if (now - lastActiveAt > IDLE_TIMEOUT_MS) { end(); return }
                val item = current
                if (!busy.value && item != null && item.kind != MediaKind.IMAGE && sawPlaying && (st == "STOPPED" || st == "NO_MEDIA_PRESENT")) {
                    if (++stoppedPolls >= 2) { if (index.value < queue.value.lastIndex) launch { load(index.value + 1) } else end() }
                }
                // image slideshow
                val ss = slideshowSec.value
                if (!busy.value && item?.kind == MediaKind.IMAGE && queue.value.size > 1 && ss > 0 && st != "PAUSED_PLAYBACK" && userPlaying &&
                    System.currentTimeMillis() - loadedAt > ss * 1000L && index.value < queue.value.lastIndex) launch { load(index.value + 1) }
            }.onFailure { if (tick % 5 == 0) error.value = it.message?.take(200) }
            tick++
            delay(1000)
        }
    }
    @Volatile private var userPlaying = true

    fun playPause() = launch {
        if (transport.value == "PLAYING") { avt("Pause"); userPlaying = false; transport.value = "PAUSED_PLAYBACK" }
        else if (transport.value == "STOPPED" || transport.value == "NO_MEDIA_PRESENT") { userPlaying = true; load(index.value) }
        else { avt("Play", listOf("Speed" to "1")); userPlaying = true; transport.value = "PLAYING" }
    }
    fun next() { if (index.value < queue.value.lastIndex) { userPlaying = true; launch { load(index.value + 1) } } }
    fun prev() { if (position.value > 5 && current?.kind != MediaKind.IMAGE) seek(0) else if (index.value > 0) { userPlaying = true; launch { load(index.value - 1) } } }
    fun playAt(i: Int) { userPlaying = true; launch { load(i) } }
    fun seek(sec: Long) = launch { avt("Seek", listOf("Unit" to "REL_TIME", "Target" to CastMedia.hms(sec.coerceAtLeast(0)))); position.value = sec }
    fun setVolume(v: Int) = launch { rc("SetVolume", listOf("Channel" to "Master", "DesiredVolume" to v.coerceIn(0, 100).toString())); volume.value = v }
    fun toggleMute() = launch { val m = !muted.value; rc("SetMute", listOf("Channel" to "Master", "DesiredMute" to if (m) "1" else "0")); muted.value = m }

    /** User tapped Stop: stop the renderer, the server and the service. */
    fun stop() { scope.launch { runCatching { avt("Stop") } }; end() }
    /** Ends the session (renderer stopped by the user, idle timeout, or the service destroyed). */
    fun end() {
        active.value = false; poller?.cancel(); poller = null; transport.value = "STOPPED"
        MediaServer.stop(); onEnded()
    }
}
