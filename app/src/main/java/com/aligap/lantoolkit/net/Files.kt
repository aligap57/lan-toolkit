package com.aligap.lantoolkit.net

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import fi.iki.elonen.NanoHTTPD
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPSClient
import org.xmlpull.v1.XmlPullParser
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// ---------------------------------------------------------------- DLNA / UPnP AV

object Dlna {
    data class Server(val name: String, val ip: String, val controlUrl: String, val serviceType: String)
    data class Renderer(val name: String, val ip: String, val avtUrl: String, val avtType: String, val rcUrl: String?, val rcType: String?)
    data class Item(val id: String, val title: String, val container: Boolean, val url: String?, val mime: String?, val upnpClass: String, val extra: String?)

    fun discover(ctx: Context): Pair<List<Server>, List<Renderer>> {
        val resp = Ssdp.search(ctx, "ssdp:all", 3500)
        val servers = LinkedHashMap<String, Server>(); val renderers = LinkedHashMap<String, Renderer>()
        resp.mapNotNull { it.location }.distinct().forEach { loc ->
            val d = Ssdp.describe(loc) ?: return@forEach
            val ip = runCatching { URI(loc).host }.getOrDefault("")
            d.services.firstOrNull { it.type.contains("ContentDirectory") }?.let { servers[loc] = Server(d.friendlyName ?: ip, ip, it.controlUrl, it.type) }
            d.services.firstOrNull { it.type.contains("AVTransport") }?.let { avt ->
                val rc = d.services.firstOrNull { it.type.contains("RenderingControl") }
                renderers[loc] = Renderer(d.friendlyName ?: ip, ip, avt.controlUrl, avt.type, rc?.controlUrl, rc?.type)
            }
        }
        return servers.values.toList() to renderers.values.toList()
    }

    fun browse(s: Server, objectId: String): List<Item> {
        val resp = Ssdp.soap(s.controlUrl, s.serviceType, "Browse", listOf("ObjectID" to objectId, "BrowseFlag" to "BrowseDirectChildren", "Filter" to "*",
            "StartingIndex" to "0", "RequestedCount" to "500", "SortCriteria" to ""))
        val didl = Regex("<Result>(.*?)</Result>", RegexOption.DOT_MATCHES_ALL).find(resp)?.groupValues?.get(1)?.let { xmlUnescape(it) } ?: return emptyList()
        return parseDidl(didl)
    }

    fun parseDidl(didl: String): List<Item> {
        val p = Xml.newPullParser(); p.setInput(didl.reader())
        val out = ArrayList<Item>()
        var id = ""; var title = ""; var container = false; var url: String? = null; var mime: String? = null; var cls = ""; var artist: String? = null; var tag = ""
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = p.name
                    if (tag == "container" || tag == "item") { id = p.getAttributeValue(null, "id") ?: ""; container = tag == "container"; title = ""; url = null; mime = null; cls = ""; artist = null }
                    if (tag == "res" && url == null) mime = p.getAttributeValue(null, "protocolInfo")?.split(":")?.getOrNull(2)
                }
                XmlPullParser.TEXT -> { val t = p.text.trim(); if (t.isNotEmpty()) when (tag) {
                    "dc:title", "title" -> title += t; "res" -> if (url == null) url = t; "upnp:class", "class" -> cls = t
                    "upnp:artist", "dc:creator", "artist", "creator" -> if (artist == null) artist = t } }
                XmlPullParser.END_TAG -> { if (p.name == "container" || p.name == "item") out += Item(id, title, container, url, mime, cls, artist); tag = "" }
            }
        }
        return out
    }

    fun cast(r: Renderer, url: String, title: String, mime: String?) {
        val cls = when { mime?.startsWith("video") == true -> "object.item.videoItem"; mime?.startsWith("image") == true -> "object.item.imageItem"; else -> "object.item.audioItem.musicTrack" }
        val meta = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>${xmlEscape(title)}</dc:title><upnp:class>$cls</upnp:class><res protocolInfo=\"http-get:*:${mime ?: "*"}:*\">${xmlEscape(url)}</res></item></DIDL-Lite>"
        runCatching { Ssdp.soap(r.avtUrl, r.avtType, "Stop", listOf("InstanceID" to "0")) }
        Ssdp.soap(r.avtUrl, r.avtType, "SetAVTransportURI", listOf("InstanceID" to "0", "CurrentURI" to url, "CurrentURIMetaData" to meta))
        Ssdp.soap(r.avtUrl, r.avtType, "Play", listOf("InstanceID" to "0", "Speed" to "1"))
    }
    data class Position(val relSec: Long?, val durSec: Long?, val title: String?, val state: String?)

    /** Position/duration/title/transport state of whatever the renderer is playing; null fields when the renderer doesn't report them. */
    fun position(r: Renderer): Position {
        val pi = runCatching { Ssdp.soap(r.avtUrl, r.avtType, "GetPositionInfo", listOf("InstanceID" to "0")) }.getOrNull()
        val st = runCatching { Ssdp.soap(r.avtUrl, r.avtType, "GetTransportInfo", listOf("InstanceID" to "0")) }.getOrNull()
        fun tag(xml: String?, t: String) = xml?.let { Regex("<(?:\\w+:)?$t>(.*?)</(?:\\w+:)?$t>", RegexOption.DOT_MATCHES_ALL).find(it)?.groupValues?.get(1) }
        val meta = xmlUnescape(tag(pi, "TrackMetaData") ?: "")
        val title = Regex("<dc:title>(.*?)</dc:title>", RegexOption.DOT_MATCHES_ALL).find(meta)?.groupValues?.get(1)?.let { xmlUnescape(it) }?.trim()?.ifBlank { null }
        return Position(CastMedia.parseHms(tag(pi, "RelTime")), CastMedia.parseHms(tag(pi, "TrackDuration"))?.takeIf { it > 0 }, title, tag(st, "CurrentTransportState")?.trim())
    }

    fun seek(r: Renderer, sec: Long) = Ssdp.soap(r.avtUrl, r.avtType, "Seek", listOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to CastMedia.hms(sec.coerceAtLeast(0))))

    fun control(r: Renderer, action: String) = Ssdp.soap(r.avtUrl, r.avtType, action, listOf("InstanceID" to "0") + if (action == "Play") listOf("Speed" to "1") else emptyList())
    fun volume(r: Renderer, v: Int) { if (r.rcUrl != null && r.rcType != null) Ssdp.soap(r.rcUrl, r.rcType, "SetVolume", listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to v.toString())) }
}

// ---------------------------------------------------------------- sharing files from the phone

data class SharedFile(val uri: Uri, val name: String, val size: Long, val mime: String)

object Shares {
    val files = java.util.concurrent.CopyOnWriteArrayList<SharedFile>()
    fun add(ctx: Context, uri: Uri) {
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        var name = uri.lastPathSegment ?: "file"; var size = -1L
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
            }
        }
        val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
        if (files.none { it.uri == uri }) files += SharedFile(uri, name, size, mime)
    }
}

class ShareHttpServer(private val ctx: Context, port: Int, private val allowUpload: Boolean, private val log: (String) -> Unit) : NanoHTTPD(port) {
    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        log("${session.remoteIpAddress} ${session.method} $uri")
        return runCatching {
            when {
                uri == "/" -> newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", index())
                uri.startsWith("/f/") -> {
                    val f = Shares.files.getOrNull(uri.removePrefix("/f/").substringBefore('/').toInt()) ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
                    val ins = ctx.contentResolver.openInputStream(f.uri)
                    (if (f.size >= 0) newFixedLengthResponse(Response.Status.OK, f.mime, ins, f.size) else newChunkedResponse(Response.Status.OK, f.mime, ins)).apply {
                        addHeader("Content-Disposition", "inline; filename*=UTF-8''" + URLEncoder.encode(f.name, "UTF-8").replace("+", "%20"))
                    }
                }
                uri == "/speedtest" -> {
                    val n = (session.parameters["bytes"]?.firstOrNull()?.toLongOrNull() ?: 100_000_000L).coerceAtMost(2_000_000_000L)
                    newFixedLengthResponse(Response.Status.OK, "application/octet-stream", ZeroStream(n), n)
                }
                uri == "/upload" && session.method == Method.POST && allowUpload -> {
                    val files = HashMap<String, String>(); session.parseBody(files)
                    var saved = 0
                    for ((field, tmp) in files) {
                        val name = session.parameters[field]?.firstOrNull() ?: "upload.bin"
                        val t = Downloads.open(ctx, name); t.stream.use { o -> java.io.File(tmp).inputStream().use { it.copyTo(o) } }
                        log("Saved upload to ${t.where}"); saved++
                    }
                    newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", "<meta http-equiv=refresh content='1;url=/'>Uploaded $saved file(s).")
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
            }
        }.getOrElse { newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "Error: ${it.message}") }
    }

    private fun index() = buildString {
        append("<!doctype html><html><head><meta name=viewport content='width=device-width,initial-scale=1'><title>LAN Toolkit share</title><style>body{background:#000;color:#eee;font-family:sans-serif;margin:24px}a{color:#6BA4F5}li{margin:8px 0}.b{background:linear-gradient(#34629B,#183150,#102A49);border:1px solid #9AA1AA;color:#fff;padding:8px 14px;border-radius:18px}</style></head><body>")
        append("<h2>${android.os.Build.MODEL} &middot; LAN Toolkit</h2><ul>")
        Shares.files.forEachIndexed { i, f -> append("<li><a href='/f/$i/${URLEncoder.encode(f.name, "UTF-8").replace("+", "%20")}'>${xmlEscape(f.name)}</a> <small>${if (f.size >= 0) fmtBytes(f.size) else ""}</small></li>") }
        if (Shares.files.isEmpty()) append("<li>No files shared yet.</li>")
        append("</ul>")
        if (allowUpload) append("<h3>Send a file to this phone</h3><form method=post action=/upload enctype=multipart/form-data><input type=file name=file multiple> <button class=b>Upload</button></form>")
        append("<p><small>LAN speed test: <a href='/speedtest?bytes=200000000'>download 200 MB</a></small></p></body></html>")
    }
}

private class ZeroStream(private var left: Long) : InputStream() {
    override fun read(): Int = if (left-- > 0) 0 else -1
    override fun read(b: ByteArray, off: Int, len: Int): Int { if (left <= 0) return -1; val n = minOf(len.toLong(), left).toInt(); java.util.Arrays.fill(b, off, off + n, 0); left -= n; return n }
}

/** Tiny read-mostly FTP server exposing the shared files (passive mode only); uploads go to Downloads/LAN Toolkit. */
class MiniFtpServer(private val ctx: Context, private val port: Int, private val user: String, private val pass: String, private val log: (String) -> Unit) {
    private var server: ServerSocket? = null
    fun start() {
        val ss = ServerSocket(); ss.reuseAddress = true; ss.bind(InetSocketAddress(port)); server = ss
        thread(isDaemon = true, name = "ftp-server") { while (!ss.isClosed) { val s = runCatching { ss.accept() }.getOrNull() ?: break; thread(isDaemon = true) { session(s) } } }
    }
    fun stop() { runCatching { server?.close() } }

    private fun session(s: Socket) = runCatching {
        s.use {
            val r = s.getInputStream().bufferedReader(Charsets.UTF_8); val w = s.getOutputStream().bufferedWriter(Charsets.UTF_8)
            fun send(t: String) { w.write(t + "\r\n"); w.flush() }
            send("220 LAN Toolkit FTP ready")
            var authed = false; var u = ""; var pasv: ServerSocket? = null
            val peer = s.inetAddress.hostAddress
            fun data(): Socket = (pasv ?: error("no PASV")).let { p -> p.soTimeout = 15000; p.accept().also { p.close(); pasv = null } }
            while (true) {
                val line = r.readLine() ?: break
                val cmd = line.substringBefore(' ').uppercase(); val arg = line.substringAfter(' ', "")
                if (cmd != "PASS") log("$peer > $line")
                if (!authed && cmd !in setOf("USER", "PASS", "QUIT", "FEAT", "SYST", "OPTS", "AUTH")) { send("530 Please login"); continue }
                when (cmd) {
                    "USER" -> { u = arg; send("331 Password required") }
                    "PASS" -> if ((user.isBlank() && (u.equals("anonymous", true) || u.isBlank() || true)) || (u == user && arg == pass)) { authed = true; send("230 Logged in") } else send("530 Login incorrect")
                    "SYST" -> send("215 UNIX Type: L8")
                    "FEAT" -> { send("211-Features:"); send(" UTF8"); send(" SIZE"); send(" EPSV"); send("211 End") }
                    "OPTS" -> send("200 OK")
                    "AUTH" -> send("502 TLS not supported")
                    "PWD", "XPWD" -> send("257 \"/\"")
                    "CWD" -> if (arg == "/" || arg.isEmpty()) send("250 OK") else send("550 Only root directory")
                    "CDUP" -> send("250 OK")
                    "TYPE", "MODE", "STRU" -> send("200 OK")
                    "NOOP" -> send("200 OK")
                    "PASV", "EPSV" -> {
                        pasv?.close(); val p = ServerSocket(0, 1, s.localAddress); pasv = p
                        if (cmd == "EPSV") send("229 Entering Extended Passive Mode (|||${p.localPort}|)")
                        else { val ip = s.localAddress.hostAddress!!.replace('.', ','); send("227 Entering Passive Mode ($ip,${p.localPort shr 8},${p.localPort and 255})") }
                    }
                    "LIST", "NLST", "MLSD" -> {
                        send("150 Listing"); data().use { d ->
                            val dw = d.getOutputStream().bufferedWriter(Charsets.UTF_8)
                            val fmt = SimpleDateFormat("MMM dd HH:mm", Locale.US).format(Date())
                            for (f in Shares.files) dw.write(when (cmd) { "NLST" -> f.name; "MLSD" -> "type=file;size=${f.size.coerceAtLeast(0)}; ${f.name}"; else -> "-r--r--r-- 1 phone phone ${f.size.coerceAtLeast(0)} $fmt ${f.name}" } + "\r\n")
                            dw.flush()
                        }; send("226 Done")
                    }
                    "SIZE" -> Shares.files.firstOrNull { it.name == arg.trimStart('/') }?.let { send("213 ${it.size}") } ?: send("550 Not found")
                    "RETR" -> {
                        val f = Shares.files.firstOrNull { it.name == arg.trimStart('/') }
                        if (f == null) send("550 Not found") else { send("150 Sending"); data().use { d -> ctx.contentResolver.openInputStream(f.uri)?.use { it.copyTo(d.getOutputStream(), 256 * 1024) } }; send("226 Transfer complete"); log("$peer downloaded ${f.name}") }
                    }
                    "STOR" -> { send("150 Ready"); val t = Downloads.open(ctx, arg.trimStart('/').substringAfterLast('/')); data().use { d -> t.stream.use { d.getInputStream().copyTo(it, 256 * 1024) } }; send("226 Stored"); log("$peer uploaded to ${t.where}") }
                    "QUIT" -> { send("221 Bye"); break }
                    else -> send("502 Not implemented")
                }
            }
            pasv?.close()
        }
    }
}

// ---------------------------------------------------------------- Wi-Fi Direct file transfer sockets

object P2pTransfer {
    const val PORT = 8988
    @Volatile var peerIp: String? = null
    private var server: ServerSocket? = null

    fun startReceiver(ctx: Context, log: (String) -> Unit) {
        if (server?.isClosed == false) return
        val ss = ServerSocket(); ss.reuseAddress = true; ss.bind(InetSocketAddress(PORT)); server = ss
        thread(isDaemon = true, name = "p2p-recv") {
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        s.use {
                            peerIp = s.inetAddress.hostAddress
                            val din = DataInputStream(s.getInputStream().buffered())
                            val name = din.readUTF(); val size = din.readLong()
                            if (name == "__hello__") { log("Peer ${s.inetAddress.hostAddress} is ready"); return@use }
                            log("Receiving $name (${fmtBytes(size)})…")
                            val t = Downloads.open(ctx, name)
                            t.stream.use { o -> val b = ByteArray(256 * 1024); var left = size; while (left > 0) { val n = din.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (n < 0) break; o.write(b, 0, n); left -= n } }
                            log("Saved to ${t.where}")
                        }
                    }.onFailure { log("Receive failed: ${it.message}") }
                }
            }
        }
    }
    fun stop() { runCatching { server?.close() }; server = null }

    fun hello(host: String) = Socket().use { s -> s.connect(InetSocketAddress(host, PORT), 5000); DataOutputStream(s.getOutputStream()).apply { writeUTF("__hello__"); writeLong(0); flush() } }

    fun send(ctx: Context, host: String, uri: Uri, onProgress: (Float) -> Unit) {
        var name = "file"; var size = 0L
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c -> if (c.moveToFirst()) {
            c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
            c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) } } }
        Socket().use { s ->
            s.connect(InetSocketAddress(host, PORT), 8000)
            val out = DataOutputStream(s.getOutputStream().buffered(256 * 1024))
            out.writeUTF(name); out.writeLong(size)
            ctx.contentResolver.openInputStream(uri)!!.use { ins -> val b = ByteArray(256 * 1024); var sent = 0L
                while (true) { val n = ins.read(b); if (n < 0) break; out.write(b, 0, n); sent += n; if (size > 0) onProgress(sent.toFloat() / size) } }
            out.flush()
        }
    }
}

fun localIpFor(@Suppress("UNUSED_PARAMETER") peer: String? = null): String? = runCatching {
    java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }?.hostAddress
}.getOrNull()

@Suppress("unused") private val unusedInet = InetAddress::class
