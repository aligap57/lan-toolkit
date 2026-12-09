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

data class RFile(val name: String, val path: String, val dir: Boolean, val size: Long, val modified: Long)

/** Common interface so one file-browser screen drives SMB, FTP/FTPS, SFTP and WebDAV. */
interface RemoteFs {
    val root: String
    val title: String
    fun list(path: String): List<RFile>
    fun open(file: RFile): InputStream
    fun upload(dir: String, name: String, input: InputStream, size: Long)
    fun delete(file: RFile)
    fun mkdir(dir: String, name: String)
    fun parent(path: String): String?
    fun streamUrl(file: RFile): String? = null
    fun close()
}

private fun sortFiles(l: List<RFile>) = l.sortedWith(compareBy<RFile>({ !it.dir }, { it.name.lowercase() }))

class SmbFs(host: String, share: String, user: String, pass: String, domain: String) : RemoteFs {
    private val cifs = BaseContext(PropertyConfiguration(Properties().apply {
        setProperty("jcifs.smb.client.minVersion", "SMB1"); setProperty("jcifs.smb.client.maxVersion", "SMB311")
        setProperty("jcifs.smb.client.responseTimeout", "15000"); setProperty("jcifs.smb.client.soTimeout", "20000")
        setProperty("jcifs.resolveOrder", "DNS,BCAST"); setProperty("jcifs.smb.client.ipcSigningEnforced", "false")
    })).let { if (user.isBlank()) it.withCredentials(NtlmPasswordAuthenticator()) else it.withCredentials(NtlmPasswordAuthenticator(domain.ifBlank { null }, user, pass)) }
    override val root = "smb://$host/" + share.trim('/').let { if (it.isEmpty()) "" else "$it/" }
    override val title = "SMB $host"
    override fun list(path: String) = sortFiles(SmbFile(path, cifs).listFiles().filter { !it.name.endsWith("$/") || path.count { c -> c == '/' } > 3 || true }.map {
        val dir = it.name.endsWith("/")
        RFile(it.name.trimEnd('/'), it.url.toString(), dir, if (dir) 0 else runCatching { it.length() }.getOrDefault(0), runCatching { it.lastModified() }.getOrDefault(0))
    })
    override fun open(file: RFile): InputStream = SmbFile(file.path, cifs).inputStream
    override fun upload(dir: String, name: String, input: InputStream, size: Long) { SmbFile(dir + name, cifs).outputStream.use { input.copyTo(it, 256 * 1024) } }
    override fun delete(file: RFile) { SmbFile(file.path + if (file.dir) "/" else "", cifs).delete() }
    override fun mkdir(dir: String, name: String) { SmbFile("$dir$name/", cifs).mkdir() }
    override fun parent(path: String): String? { val p = path.trimEnd('/'); val i = p.lastIndexOf('/'); return if (i <= 5 || p.length <= 6 || p.count { it == '/' } <= 2) null else p.substring(0, i + 1) }
    override fun close() { runCatching { cifs.close() } }
}

class FtpFs(host: String, port: Int, user: String, pass: String, tls: Boolean) : RemoteFs {
    private val ftp: FTPClient = (if (tls) FTPSClient(false) else FTPClient()).apply {
        controlEncoding = "UTF-8"; connectTimeout = 10000; setDataTimeout(java.time.Duration.ofSeconds(30))
        connect(host, port)
        if (this is FTPSClient) { execPBSZ(0); execPROT("P") }
        if (!login(user.ifBlank { "anonymous" }, if (user.isBlank()) "lantoolkit@" else pass)) error("Login failed: $replyString")
        enterLocalPassiveMode(); setFileType(FTP.BINARY_FILE_TYPE)
    }
    override val root: String = runCatching { ftp.printWorkingDirectory() }.getOrNull() ?: "/"
    override val title = "FTP $host"
    private fun join(d: String, n: String) = if (d.endsWith("/")) d + n else "$d/$n"
    override fun list(path: String) = sortFiles(ftp.listFiles(path).filter { it.name != "." && it.name != ".." }.map {
        RFile(it.name, join(path, it.name), it.isDirectory, it.size, it.timestamp?.timeInMillis ?: 0)
    })
    override fun open(file: RFile): InputStream {
        val s = ftp.retrieveFileStream(file.path) ?: error("RETR failed: ${ftp.replyString}")
        return object : FilterInputStream(s) { override fun close() { super.close(); ftp.completePendingCommand() } }
    }
    override fun upload(dir: String, name: String, input: InputStream, size: Long) { if (!ftp.storeFile(join(dir, name), input)) error("STOR failed: ${ftp.replyString}") }
    override fun delete(file: RFile) { val ok = if (file.dir) ftp.removeDirectory(file.path) else ftp.deleteFile(file.path); if (!ok) error(ftp.replyString) }
    override fun mkdir(dir: String, name: String) { if (!ftp.makeDirectory(join(dir, name))) error(ftp.replyString) }
    override fun parent(path: String): String? = if (path == "/" || path.isEmpty()) null else path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }
    override fun close() { runCatching { ftp.logout() }; runCatching { ftp.disconnect() } }
}

class SftpFs(host: String, port: Int, user: String, pass: String, key: String?) : RemoteFs {
    private val session: Session = JSch().let { j ->
        if (!key.isNullOrBlank()) j.addIdentity("key", key.toByteArray(), null, null)
        j.getSession(user, host, port).apply { if (pass.isNotEmpty()) setPassword(pass); setConfig("StrictHostKeyChecking", "no"); connect(12000) }
    }
    private val ch = (session.openChannel("sftp") as ChannelSftp).apply { connect(8000) }
    override val root: String = runCatching { ch.home }.getOrDefault("/")
    override val title = "SFTP $host"
    private fun join(d: String, n: String) = if (d.endsWith("/")) d + n else "$d/$n"
    override fun list(path: String) = sortFiles(ch.ls(path).map { it as ChannelSftp.LsEntry }.filter { it.filename != "." && it.filename != ".." }.map {
        RFile(it.filename, join(path, it.filename), it.attrs.isDir, it.attrs.size, it.attrs.mTime * 1000L)
    })
    override fun open(file: RFile): InputStream = ch.get(file.path)
    override fun upload(dir: String, name: String, input: InputStream, size: Long) = ch.put(input, join(dir, name))
    override fun delete(file: RFile) = if (file.dir) ch.rmdir(file.path) else ch.rm(file.path)
    override fun mkdir(dir: String, name: String) = ch.mkdir(join(dir, name))
    override fun parent(path: String): String? = if (path == "/") null else path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }
    override fun close() { runCatching { ch.disconnect() }; runCatching { session.disconnect() } }
}

class WebDavFs(baseUrl: String, private val user: String, private val pass: String) : RemoteFs {
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    override val root: String = baseUrl.trimEnd('/') + "/"
    override val title = "WebDAV " + (runCatching { URI(baseUrl).host }.getOrNull() ?: baseUrl)
    private val origin = URI(root).let { "${it.scheme}://${it.authority}" }
    private fun req(url: String) = Request.Builder().url(url).apply { if (user.isNotEmpty()) header("Authorization", Credentials.basic(user, pass)) }

    override fun list(path: String): List<RFile> {
        val body = "<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/><d:displayname/></d:prop></d:propfind>"
        http.newCall(req(path).header("Depth", "1").method("PROPFIND", body.toRequestBody("application/xml".toMediaType())).build()).execute().use { r ->
            if (r.code != 207 && !r.isSuccessful) error("PROPFIND HTTP ${r.code}")
            val xml = r.body?.string() ?: ""
            val p = Xml.newPullParser(); p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); p.setInput(xml.reader())
            val out = ArrayList<RFile>()
            var href = ""; var dir = false; var size = 0L; var mod = 0L; var tag = ""
            val df = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> { tag = p.name; if (tag == "response") { href = ""; dir = false; size = 0; mod = 0 }; if (tag == "collection") dir = true }
                    XmlPullParser.TEXT -> when (tag) {
                        "href" -> href += p.text.trim()
                        "getcontentlength" -> size = p.text.trim().toLongOrNull() ?: 0
                        "getlastmodified" -> mod = runCatching { df.parse(p.text.trim())?.time ?: 0 }.getOrDefault(0)
                    }
                    XmlPullParser.END_TAG -> { if (p.name == "response" && href.isNotEmpty()) {
                        val abs = if (href.startsWith("http")) href else origin + href
                        if (abs.trimEnd('/') != path.trimEnd('/')) {
                            val name = URLDecoder.decode(abs.trimEnd('/').substringAfterLast('/'), "UTF-8")
                            out += RFile(name, if (dir) abs.trimEnd('/') + "/" else abs, dir, size, mod)
                        }
                    }; tag = "" }
                }
            }
            return sortFiles(out)
        }
    }
    override fun open(file: RFile): InputStream {
        val r = http.newCall(req(file.path).get().build()).execute()
        if (!r.isSuccessful) { r.close(); error("GET HTTP ${r.code}") }
        return r.body!!.byteStream()
    }
    override fun upload(dir: String, name: String, input: InputStream, size: Long) {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) { input.source().use { sink.writeAll(it) } }
        }
        http.newCall(req(dir + URLEncoder.encode(name, "UTF-8").replace("+", "%20")).put(body).build()).execute().use { if (!it.isSuccessful) error("PUT HTTP ${it.code}") }
    }
    override fun delete(file: RFile) { http.newCall(req(file.path).delete().build()).execute().use { if (!it.isSuccessful) error("DELETE HTTP ${it.code}") } }
    override fun mkdir(dir: String, name: String) {
        http.newCall(req(dir + URLEncoder.encode(name, "UTF-8").replace("+", "%20") + "/").method("MKCOL", null).build()).execute().use { if (!it.isSuccessful) error("MKCOL HTTP ${it.code}") }
    }
    override fun parent(path: String): String? = if (path.trimEnd('/') == root.trimEnd('/')) null else path.trimEnd('/').substringBeforeLast('/') + "/"
    override fun streamUrl(file: RFile): String? = if (user.isEmpty()) file.path else file.path.replaceFirst("://", "://${URLEncoder.encode(user, "UTF-8")}:${URLEncoder.encode(pass, "UTF-8")}@")
    override fun close() {}
}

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
