package com.aligap.lantoolkit.net

import android.content.Context
import android.os.Environment
import android.util.Xml
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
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
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Properties
import java.util.concurrent.TimeUnit

data class RFile(val name: String, val path: String, val dir: Boolean, val size: Long, val modified: Long, val perms: String = "") {
    val hidden get() = name.startsWith(".") || name.endsWith("$")
    val ext get() = if (dir) "" else name.substringAfterLast('.', "").lowercase()
}

/** One file system: the phone's storage or a network share. Every protocol implements the same operations. */
interface RemoteFs {
    val root: String
    val title: String
    val isLocal: Boolean get() = false
    fun list(path: String): List<RFile>
    fun open(file: RFile): InputStream
    /** Opens [file] positioned at byte [offset] (used for HTTP Range when casting). */
    fun openAt(file: RFile, offset: Long): InputStream = open(file).also { ins -> var left = offset; while (left > 0) { val n = ins.skip(left); if (n <= 0) { if (ins.read() < 0) break else left-- } else left -= n } }
    fun upload(dir: String, name: String, input: InputStream, size: Long)
    fun delete(file: RFile)
    fun mkdir(dir: String, name: String)
    fun rename(file: RFile, newPath: String)
    /** Path of [name] inside [dir]. */
    fun child(dir: String, name: String, isDir: Boolean): String
    fun parent(path: String): String?
    fun streamUrl(file: RFile): String? = null
    fun close()
}

private fun ftpPerms(f: org.apache.commons.net.ftp.FTPFile, dir: Boolean) = (if (dir) "d" else "-") +
    (if (f.hasPermission(org.apache.commons.net.ftp.FTPFile.USER_ACCESS, org.apache.commons.net.ftp.FTPFile.READ_PERMISSION)) "r" else "-") +
    if (f.hasPermission(org.apache.commons.net.ftp.FTPFile.USER_ACCESS, org.apache.commons.net.ftp.FTPFile.WRITE_PERMISSION)) "w" else "-"

private fun sortFiles(l: List<RFile>) = l.sortedWith(compareBy<RFile>({ !it.dir }, { it.name.lowercase() }))

class LocalFs(override val root: String) : RemoteFs {
    override val title = "Phone"
    override val isLocal = true
    // One stat() per entry (readAttributes) instead of 5 separate syscalls; on the FUSE-backed /storage this is the main cost of opening big folders.
    // Permissions are filled in lazily per visible row (see localPerms).
    override fun list(path: String): List<RFile> {
        val names = File(path).list() ?: error("Cannot read $path (permission?)")
        val out = ArrayList<RFile>(names.size)
        val base = if (path.endsWith("/")) path else "$path/"
        for (n in names) {
            val p = base + n
            val a = runCatching { java.nio.file.Files.readAttributes(java.nio.file.Paths.get(p), java.nio.file.attribute.BasicFileAttributes::class.java) }.getOrNull()
            if (a != null) out += RFile(n, p, a.isDirectory, if (a.isDirectory) 0 else a.size(), a.lastModifiedTime().toMillis())
            else { val f = File(p); out += RFile(n, p, f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified()) }
        }
        return sortFiles(out)
    }
    override fun open(file: RFile): InputStream = File(file.path).inputStream()
    override fun openAt(file: RFile, offset: Long): InputStream = java.io.FileInputStream(file.path).also { it.channel.position(offset) }
    override fun upload(dir: String, name: String, input: InputStream, size: Long) { File(dir, name).outputStream().use { input.copyTo(it, 256 * 1024) } }
    override fun delete(file: RFile) { val f = File(file.path); if (!(if (f.isDirectory) f.deleteRecursively() else f.delete())) error("Cannot delete ${file.name}") }
    override fun mkdir(dir: String, name: String) { val f = File(dir, name); if (!f.exists() && !f.mkdirs()) error("Cannot create $name") }
    override fun rename(file: RFile, newPath: String) {
        val src = File(file.path); val dst = File(newPath)
        if (!src.renameTo(dst)) { if (src.isFile) { src.copyTo(dst, true); src.delete() } else error("Cannot move ${file.name}") }
    }
    override fun child(dir: String, name: String, isDir: Boolean) = File(dir, name).absolutePath
    override fun parent(path: String): String? = if (File(path).absolutePath == File(root).absolutePath) null else File(path).parent
    override fun streamUrl(file: RFile) = File(file.path).toURI().toString()
    override fun close() {}
    companion object { fun defaultRoot(ctx: Context): String = if (StorageAccess.granted(ctx)) Environment.getExternalStorageDirectory().absolutePath else (ctx.getExternalFilesDir(null) ?: ctx.filesDir).absolutePath }
}

class SmbFs(host: String, share: String, user: String, pass: String, domain: String) : RemoteFs {
    private val cifs = BaseContext(PropertyConfiguration(Properties().apply {
        setProperty("jcifs.smb.client.minVersion", "SMB1"); setProperty("jcifs.smb.client.maxVersion", "SMB311")
        setProperty("jcifs.smb.client.responseTimeout", "15000"); setProperty("jcifs.smb.client.soTimeout", "30000")
        setProperty("jcifs.resolveOrder", "DNS,BCAST"); setProperty("jcifs.smb.client.ipcSigningEnforced", "false")
    })).let { if (user.isBlank()) it.withCredentials(NtlmPasswordAuthenticator()) else it.withCredentials(NtlmPasswordAuthenticator(domain.ifBlank { null }, user, pass)) }
    override val root = "smb://$host/" + share.trim('/').let { if (it.isEmpty()) "" else "$it/" }
    override val title = "SMB $host"
    override fun list(path: String) = sortFiles(SmbFile(path, cifs).listFiles().map {
        val dir = it.name.endsWith("/")
        RFile(it.name.trimEnd('/'), it.url.toString(), dir, if (dir) 0 else runCatching { it.length() }.getOrDefault(0), runCatching { it.lastModified() }.getOrDefault(0), (if (dir) "d" else "-") + (if (runCatching { it.canRead() }.getOrDefault(true)) "r" else "-") + if (runCatching { it.canWrite() }.getOrDefault(true)) "w" else "-")
    })
    override fun open(file: RFile): InputStream = SmbFile(file.path, cifs).inputStream
    override fun openAt(file: RFile, offset: Long): InputStream {
        if (offset == 0L) return open(file)
        val raf = jcifs.smb.SmbRandomAccessFile(SmbFile(file.path, cifs), "r"); raf.seek(offset)
        return object : InputStream() {
            override fun read(): Int = raf.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = raf.read(b, off, len)
            override fun close() = raf.close()
        }
    }
    override fun upload(dir: String, name: String, input: InputStream, size: Long) { SmbFile(child(dir, name, false), cifs).outputStream.use { input.copyTo(it, 256 * 1024) } }
    override fun delete(file: RFile) { SmbFile(if (file.dir) file.path.trimEnd('/') + "/" else file.path, cifs).delete() }
    override fun mkdir(dir: String, name: String) { val f = SmbFile(child(dir, name, true), cifs); if (!f.exists()) f.mkdir() }
    override fun rename(file: RFile, newPath: String) { SmbFile(if (file.dir) file.path.trimEnd('/') + "/" else file.path, cifs).renameTo(SmbFile(newPath, cifs)) }
    override fun child(dir: String, name: String, isDir: Boolean) = dir.trimEnd('/') + "/" + name + if (isDir) "/" else ""
    override fun parent(path: String): String? { val p = path.trimEnd('/'); return if (p.count { it == '/' } <= 2) null else p.substring(0, p.lastIndexOf('/') + 1) }
    override fun close() { runCatching { cifs.close() } }
}

class FtpFs(host: String, port: Int, user: String, pass: String, tls: Boolean) : RemoteFs {
    private val ftp: FTPClient = (if (tls) FTPSClient(false) else FTPClient()).apply {
        controlEncoding = "UTF-8"; connectTimeout = 10000; setDataTimeout(java.time.Duration.ofSeconds(60))
        connect(host, port)
        if (this is FTPSClient) { execPBSZ(0); execPROT("P") }
        if (!login(user.ifBlank { "anonymous" }, if (user.isBlank()) "lantoolkit@" else pass)) error("Login failed: $replyString")
        enterLocalPassiveMode(); setFileType(FTP.BINARY_FILE_TYPE); bufferSize = 256 * 1024
    }
    override val root: String = runCatching { ftp.printWorkingDirectory() }.getOrNull() ?: "/"
    override val title = "FTP $host"
    override fun child(dir: String, name: String, isDir: Boolean) = if (dir.endsWith("/")) dir + name else "$dir/$name"
    override fun list(path: String) = sortFiles(ftp.listFiles(path).filter { it.name != "." && it.name != ".." }.map {
        RFile(it.name, child(path, it.name, it.isDirectory), it.isDirectory, it.size, it.timestamp?.timeInMillis ?: 0, ftpPerms(it, it.isDirectory))
    })
    override fun open(file: RFile): InputStream {
        val s = ftp.retrieveFileStream(file.path) ?: error("RETR failed: ${ftp.replyString}")
        return object : FilterInputStream(s) { override fun close() { super.close(); ftp.completePendingCommand() } }
    }
    override fun openAt(file: RFile, offset: Long): InputStream { ftp.restartOffset = offset; return open(file) }
    override fun upload(dir: String, name: String, input: InputStream, size: Long) { if (!ftp.storeFile(child(dir, name, false), input)) error("STOR failed: ${ftp.replyString}") }
    override fun delete(file: RFile) { val ok = if (file.dir) ftp.removeDirectory(file.path) else ftp.deleteFile(file.path); if (!ok) error(ftp.replyString.trim()) }
    override fun mkdir(dir: String, name: String) { ftp.makeDirectory(child(dir, name, true)) }
    override fun rename(file: RFile, newPath: String) { if (!ftp.rename(file.path, newPath)) error(ftp.replyString.trim()) }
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
    override fun child(dir: String, name: String, isDir: Boolean) = if (dir.endsWith("/")) dir + name else "$dir/$name"
    override fun list(path: String) = sortFiles(ch.ls(path).map { it as ChannelSftp.LsEntry }.filter { it.filename != "." && it.filename != ".." }.map {
        RFile(it.filename, child(path, it.filename, it.attrs.isDir), it.attrs.isDir, it.attrs.size, it.attrs.mTime * 1000L, runCatching { it.attrs.permissionsString }.getOrDefault("").take(4).replaceFirst(Regex("^."), if (it.attrs.isDir) "d" else "-"))
    })
    override fun open(file: RFile): InputStream = ch.get(file.path)
    override fun openAt(file: RFile, offset: Long): InputStream = ch.get(file.path, null, offset)
    override fun upload(dir: String, name: String, input: InputStream, size: Long) = ch.put(input, child(dir, name, false))
    override fun delete(file: RFile) = if (file.dir) ch.rmdir(file.path) else ch.rm(file.path)
    override fun mkdir(dir: String, name: String) { runCatching { ch.mkdir(child(dir, name, true)) } }
    override fun rename(file: RFile, newPath: String) = ch.rename(file.path, newPath)
    override fun parent(path: String): String? = if (path == "/") null else path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }
    override fun close() { runCatching { ch.disconnect() }; runCatching { session.disconnect() } }
}

class WebDavFs(baseUrl: String, private val user: String, private val pass: String) : RemoteFs {
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build()
    override val root: String = baseUrl.trimEnd('/') + "/"
    override val title = "WebDAV " + (runCatching { URI(baseUrl).host }.getOrNull() ?: baseUrl)
    private val origin = URI(root).let { "${it.scheme}://${it.authority}" }
    private fun req(url: String) = Request.Builder().url(url).apply { if (user.isNotEmpty()) header("Authorization", Credentials.basic(user, pass)) }
    private fun enc(n: String) = URLEncoder.encode(n, "UTF-8").replace("+", "%20")
    override fun child(dir: String, name: String, isDir: Boolean) = dir.trimEnd('/') + "/" + enc(name) + if (isDir) "/" else ""

    override fun list(path: String): List<RFile> {
        val body = "<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"
        http.newCall(req(path).header("Depth", "1").method("PROPFIND", body.toRequestBody("application/xml".toMediaType())).build()).execute().use { r ->
            if (r.code != 207 && !r.isSuccessful) error("PROPFIND HTTP ${r.code}")
            val p = Xml.newPullParser(); p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); p.setInput((r.body?.string() ?: "").reader())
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
                        if (abs.trimEnd('/') != path.trimEnd('/')) out += RFile(URLDecoder.decode(abs.trimEnd('/').substringAfterLast('/'), "UTF-8"), if (dir) abs.trimEnd('/') + "/" else abs, dir, size, mod)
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
    override fun openAt(file: RFile, offset: Long): InputStream {
        if (offset == 0L) return open(file)
        val r = http.newCall(req(file.path).header("Range", "bytes=$offset-").get().build()).execute()
        if (!r.isSuccessful) { r.close(); error("GET HTTP ${r.code}") }
        val ins = r.body!!.byteStream()
        if (r.code != 206) { var left = offset; while (left > 0) { val n = ins.skip(left); if (n <= 0) break; left -= n } }
        return ins
    }
    override fun upload(dir: String, name: String, input: InputStream, size: Long) {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) { input.source().use { sink.writeAll(it) } }
        }
        http.newCall(req(child(dir, name, false)).put(body).build()).execute().use { if (!it.isSuccessful) error("PUT HTTP ${it.code}") }
    }
    override fun delete(file: RFile) { http.newCall(req(file.path).delete().build()).execute().use { if (!it.isSuccessful) error("DELETE HTTP ${it.code}") } }
    override fun mkdir(dir: String, name: String) { http.newCall(req(child(dir, name, true)).method("MKCOL", null).build()).execute().use { if (!it.isSuccessful && it.code != 405) error("MKCOL HTTP ${it.code}") } }
    override fun rename(file: RFile, newPath: String) {
        http.newCall(req(file.path).header("Destination", newPath).header("Overwrite", "T").method("MOVE", null).build()).execute().use { if (!it.isSuccessful) error("MOVE HTTP ${it.code}") }
    }
    override fun parent(path: String): String? = if (path.trimEnd('/') == root.trimEnd('/')) null else path.trimEnd('/').substringBeforeLast('/') + "/"
    override fun streamUrl(file: RFile): String? = if (user.isEmpty()) file.path else file.path.replaceFirst("://", "://${URLEncoder.encode(user, "UTF-8")}:${URLEncoder.encode(pass, "UTF-8")}@")
    override fun close() {}
}

/** How to (re)connect to a file system. Transfers open their own connection from this so browsing and copying never share a socket. */
data class ConnSpec(val proto: String, val host: String = "", val port: Int = 0, val share: String = "", val user: String = "",
                    val pass: String = "", val domain: String = "", val tls: Boolean = false, val name: String = "") {
    val isLocal get() = proto == "LOCAL"
    val label get() = name.ifBlank { if (isLocal) "Phone" else "$proto $host" + if (share.isNotBlank()) "/$share" else "" }
    fun connect(ctx: Context): RemoteFs = when (proto) {
        "LOCAL" -> LocalFs(host.ifBlank { LocalFs.defaultRoot(ctx) })
        "SMB" -> SmbFs(host.removePrefix("smb://").trim('/'), share, user, pass, domain)
        "FTP" -> FtpFs(host, if (port > 0) port else 21, user, pass, tls)
        "SFTP" -> SftpFs(host, if (port > 0) port else 22, user, pass, null)
        else -> WebDavFs(if (host.contains("://")) host else "http://$host", user, pass)
    }
    fun toJson(): JSONObject = JSONObject().put("proto", proto).put("host", host).put("port", port).put("share", share).put("user", user)
        .put("pass", pass).put("domain", domain).put("tls", tls).put("name", name)
    companion object {
        fun fromJson(o: JSONObject) = ConnSpec(o.optString("proto"), o.optString("host"), o.optInt("port"), o.optString("share"), o.optString("user"),
            o.optString("pass"), o.optString("domain"), o.optBoolean("tls"), o.optString("name"))
        fun local(ctx: Context) = ConnSpec("LOCAL", LocalFs.defaultRoot(ctx))
    }
}

/** Recursive helpers that work on any file system. */
object FsOps {
    fun walk(fs: RemoteFs, f: RFile, isCancelled: () -> Boolean = { false }, visit: (RFile) -> Unit) {
        visit(f)
        if (f.dir && !isCancelled()) for (c in runCatching { fs.list(f.path) }.getOrDefault(emptyList())) { if (isCancelled()) return; walk(fs, c, isCancelled, visit) }
    }
    fun sizeOf(fs: RemoteFs, f: RFile, isCancelled: () -> Boolean = { false }): Pair<Long, Int> {
        var total = 0L; var count = 0
        walk(fs, f, isCancelled) { if (!it.dir) { total += it.size; count++ } }
        return total to count
    }
    fun deleteRecursive(fs: RemoteFs, f: RFile) {
        if (f.dir && !fs.isLocal && fs !is SmbFs) fs.list(f.path).forEach { deleteRecursive(fs, it) }
        fs.delete(f)
    }
    fun search(fs: RemoteFs, dir: String, query: String, isCancelled: () -> Boolean, onFound: (RFile) -> Unit) {
        val q = query.lowercase()
        for (c in runCatching { fs.list(dir) }.getOrDefault(emptyList())) {
            if (isCancelled()) return
            if (c.name.lowercase().contains(q)) onFound(c)
            if (c.dir) search(fs, c.path, query, isCancelled, onFound)
        }
    }
    fun checksum(fs: RemoteFs, f: RFile, algo: String, isCancelled: () -> Boolean = { false }): String {
        val md = MessageDigest.getInstance(algo)
        fs.open(f).use { ins -> val b = ByteArray(256 * 1024); while (true) { if (isCancelled()) error("cancelled"); val n = ins.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    /** "name (1).ext" style unique name. */
    fun uniqueName(name: String, existing: Set<String>): String {
        if (name !in existing) return name
        val base = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        var i = 1; while ("$base ($i)$ext" in existing) i++
        return "$base ($i)$ext"
    }
}

object StorageAccess {
    fun granted(ctx: Context): Boolean = if (android.os.Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
}
