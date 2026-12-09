package com.aligap.lantoolkit.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aligap.lantoolkit.MainActivity
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.ConnSpec
import com.aligap.lantoolkit.net.FsOps
import com.aligap.lantoolkit.net.RFile
import com.aligap.lantoolkit.net.RemoteFs
import com.aligap.lantoolkit.net.fmtBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class Conflict { OVERWRITE, SKIP, RENAME }
enum class TState { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

data class TProgress(val state: TState = TState.QUEUED, val done: Long = 0, val total: Long = 0, val files: Int = 0, val totalFiles: Int = 0,
                     val current: String = "", val speed: Double = 0.0, val error: String? = null,
                     val curDone: Long = 0, val curTotal: Long = 0, val curDir: String = "", val paused: Boolean = false) {
    val curFraction get() = if (curTotal > 0) (curDone.toFloat() / curTotal).coerceIn(0f, 1f) else 0f
    val fraction get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else if (state == TState.DONE) 1f else 0f
    val etaSec get() = if (speed > 1 && total > done) ((total - done) / speed).toLong() else null
}

class TransferJob(val id: Int, val move: Boolean, val src: ConnSpec, val items: List<RFile>, val dst: ConnSpec, val dstDir: String, val policy: Conflict) {
    val progress = MutableStateFlow(TProgress())
    @Volatile var cancelled = false
    @Volatile var paused = false
    val title get() = (if (move) "Move " else "Copy ") + (if (items.size == 1) items[0].name else "${items.size} items") + "  →  " + dst.label
}

object Transfers {
    private val ids = AtomicInteger(1)
    private val _jobs = MutableStateFlow<List<TransferJob>>(emptyList())
    val jobs: StateFlow<List<TransferJob>> = _jobs
    /** Bumped when a transfer finishes so file panes can refresh. */
    val finished = MutableStateFlow(0)

    fun enqueue(ctx: Context, move: Boolean, src: ConnSpec, items: List<RFile>, dst: ConnSpec, dstDir: String, policy: Conflict): TransferJob {
        val j = TransferJob(ids.getAndIncrement(), move, src, items, dst, dstDir, policy)
        _jobs.value = _jobs.value + j
        val i = Intent(ctx, TransferService::class.java)
        runCatching { ContextCompat.startForegroundService(ctx, i) }.onFailure { TransferService.runInline(ctx.applicationContext) }
        return j
    }
    fun setPaused(j: TransferJob, p: Boolean) { j.paused = p; j.progress.value = j.progress.value.copy(paused = p, speed = if (p) 0.0 else j.progress.value.speed) }
    fun cancel(j: TransferJob) { j.cancelled = true; j.paused = false; if (j.progress.value.state == TState.QUEUED) j.progress.value = j.progress.value.copy(state = TState.CANCELLED) }
    fun cancelAll() = _jobs.value.forEach { cancel(it) }
    fun clearFinished() { _jobs.value = _jobs.value.filter { it.progress.value.state == TState.QUEUED || it.progress.value.state == TState.RUNNING } }
    fun next(): TransferJob? = _jobs.value.firstOrNull { it.progress.value.state == TState.QUEUED && !it.cancelled }
    val active get() = _jobs.value.count { it.progress.value.state == TState.QUEUED || it.progress.value.state == TState.RUNNING }

    private class Counting(ins: InputStream, val job: TransferJob, val counter: AtomicLong, val fileCounter: AtomicLong) : FilterInputStream(ins) {
        private fun gate() { while (job.paused && !job.cancelled) Thread.sleep(120); if (job.cancelled) throw IOException("Cancelled") }
        override fun read(): Int { gate(); val r = super.read(); if (r >= 0) { counter.incrementAndGet(); fileCounter.incrementAndGet() }; return r }
        override fun read(b: ByteArray, off: Int, len: Int): Int { gate(); val n = super.read(b, off, minOf(len, 64 * 1024)); if (n > 0) { counter.addAndGet(n.toLong()); fileCounter.addAndGet(n.toLong()) }; return n }
    }

    /** Runs one job with its own connections. */
    fun run(ctx: Context, job: TransferJob) = runWith(job) { it.connect(ctx) }

    internal fun runWith(job: TransferJob, connect: (ConnSpec) -> RemoteFs) {
        val counter = AtomicLong(); val files = AtomicInteger(); val fileCounter = AtomicLong()
        val curTotalA = AtomicLong(); val curDirA = java.util.concurrent.atomic.AtomicReference("")
        var srcFs: RemoteFs? = null; var dstFs: RemoteFs? = null
        val start = System.nanoTime()
        var current = ""
        var total = 0L; var totalFiles = 0
        val scope = CoroutineScope(Dispatchers.Default)
        // ~4 updates per second with an exponentially smoothed speed (EMA over the last couple of seconds)
        scope.launch {
            var lastBytes = 0L; var lastT = System.nanoTime(); var ema = -1.0
            while (isActive) {
                delay(250)
                val now = System.nanoTime(); val b = counter.get(); val dt = (now - lastT) / 1e9
                if (dt > 0) { val inst = (b - lastBytes) / dt; ema = if (job.paused) 0.0 else if (ema < 0) inst else ema * 0.75 + inst * 0.25 }
                lastBytes = b; lastT = now
                job.progress.value = job.progress.value.copy(done = b, files = files.get(), current = current, speed = ema.coerceAtLeast(0.0),
                    curDone = fileCounter.get(), curTotal = curTotalA.get(), curDir = curDirA.get(), paused = job.paused)
            }
        }
        try {
            job.progress.value = TProgress(TState.RUNNING, current = "Connecting…")
            srcFs = connect(job.src)
            if (job.move && job.src == job.dst) {
                val existing = runCatching { srcFs.list(job.dstDir).map { it.name }.toSet() }.getOrDefault(emptySet())
                for (it in job.items) {
                    if (job.cancelled) throw IOException("Cancelled")
                    current = it.name
                    if (srcFs.parent(it.path)?.trimEnd('/') == job.dstDir.trimEnd('/')) continue
                    val name = if (it.name in existing) when (job.policy) { Conflict.SKIP -> continue; Conflict.RENAME -> FsOps.uniqueName(it.name, existing); Conflict.OVERWRITE -> it.name.also { n ->
                        runCatching { srcFs.list(job.dstDir).firstOrNull { f -> f.name == n }?.let { f -> FsOps.deleteRecursive(srcFs, f) } } } } else it.name
                    srcFs.rename(it, srcFs.child(job.dstDir, name, it.dir)); files.incrementAndGet()
                }
            } else {
                dstFs = connect(job.dst)
                job.progress.value = job.progress.value.copy(current = "Counting…")
                for (it in job.items) { val (s, c) = FsOps.sizeOf(srcFs, it) { job.cancelled }; total += s; totalFiles += c }
                job.progress.value = job.progress.value.copy(total = total, totalFiles = totalFiles)
                val existing = runCatching { dstFs.list(job.dstDir).map { it.name }.toSet() }.getOrDefault(emptySet())
                fun copy(f: RFile, dir: String, name: String) {
                    if (job.cancelled) throw IOException("Cancelled")
                    if (f.dir) {
                        dstFs.mkdir(dir, name)
                        val nd = dstFs.child(dir, name, true)
                        for (c in srcFs.list(f.path)) copy(c, nd, c.name)
                    } else {
                        current = name; curDirA.set(dir); curTotalA.set(f.size); fileCounter.set(0)
                        srcFs.open(f).use { ins -> dstFs.upload(dir, name, Counting(ins.buffered(256 * 1024), job, counter, fileCounter), f.size) }
                        files.incrementAndGet()
                    }
                }
                for (it in job.items) {
                    if (job.src == job.dst && srcFs.parent(it.path)?.trimEnd('/') == job.dstDir.trimEnd('/') && job.policy != Conflict.RENAME) continue
                    val name = if (it.name in existing) when (job.policy) { Conflict.SKIP -> continue; Conflict.RENAME -> FsOps.uniqueName(it.name, existing); Conflict.OVERWRITE -> it.name } else it.name
                    copy(it, job.dstDir, name)
                    if (job.move) FsOps.deleteRecursive(srcFs, it)
                }
            }
            val el = (System.nanoTime() - start) / 1e9
            job.progress.value = job.progress.value.copy(state = TState.DONE, done = counter.get(), files = files.get(), current = "", speed = if (el > 0) counter.get() / el else 0.0)
        } catch (e: Throwable) {
            job.progress.value = job.progress.value.copy(state = if (job.cancelled) TState.CANCELLED else TState.FAILED, error = if (job.cancelled) null else (e.message ?: e.javaClass.simpleName))
        } finally {
            scope.cancel()
            val s = srcFs; val d = dstFs
            runCatching { s?.close() }; runCatching { d?.close() }
            finished.value++
        }
    }
}

/** Foreground service so copies keep running when you leave the screen. */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) Transfers.cancelAll()
        val n = notification(getString(R.string.fm_transfers), "", 0, true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(NID, n)
        if (worker == null) startWorker()
        return START_NOT_STICKY
    }

    /** Runs queued jobs one by one; the "queue empty → stop" decision happens on the main thread, like onStartCommand, so a job added at that moment is never lost. */
    private fun startWorker() {
        worker = scope.launch {
            val ui = launch { while (isActive) { update(); delay(1000) } }
            while (true) {
                val j = Transfers.next()
                if (j == null) {
                    val more = withContext(Dispatchers.Main) {
                        if (Transfers.next() != null) true else { worker = null; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); false }
                    }
                    if (more) continue else break
                }
                Transfers.run(applicationContext, j)
            }
            ui.cancel()
        }
    }

    private fun update() {
        val j = Transfers.jobs.value.firstOrNull { it.progress.value.state == TState.RUNNING } ?: return
        val p = j.progress.value
        val text = "${fmtBytes(p.done)} / ${fmtBytes(p.total)} · ${fmtBytes(p.speed.toLong())}/s" + (p.etaSec?.let { " · ${it / 60}:%02d".format(it % 60) } ?: "")
        getSystemService(NotificationManager::class.java).notify(NID, notification(j.title, text, (p.fraction * 100).toInt(), p.total == 0L))
    }

    private fun notification(title: String, text: String, pct: Int, indeterminate: Boolean): Notification {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CH, getString(R.string.fm_transfers), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java).putExtra("route", "tool/transfers?host=&extra="), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancel = PendingIntent.getService(this, 2, Intent(this, TransferService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH).setSmallIcon(R.drawable.ic_stat_lan).setContentTitle(title).setContentText(text)
            .setProgress(100, pct, indeterminate).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(0, getString(R.string.cancel), cancel).build()
    }

    /** App swiped away from recents: cancel running copies. */
    override fun onTaskRemoved(rootIntent: Intent?) { Transfers.cancelAll(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); super.onTaskRemoved(rootIntent) }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        const val CH = "transfers"; const val NID = 2001; const val ACTION_CANCEL = "cancel"
        private val inline = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        /** Fallback when a foreground service can't be started (runs while the process lives). */
        fun runInline(ctx: Context) = inline.launch { while (true) { val j = Transfers.next() ?: break; Transfers.run(ctx, j) } }
    }
}

data class Bookmark(val name: String, val spec: ConnSpec, val path: String)

object FmStore {
    private fun load(ctx: Context, key: String) = runCatching { JSONArray(Prefs.get(ctx, key, "[]")) }.getOrDefault(JSONArray())
    fun servers(ctx: Context): List<ConnSpec> = loadEnc(ctx, "fm_servers").let { a -> (0 until a.length()).map { ConnSpec.fromJson(a.getJSONObject(it)) } }
    private fun putServers(ctx: Context, l: List<ConnSpec>) = SecureStore.write(ctx, "fm_servers", JSONArray(l.map { it.toJson() }).toString())
    /** After a successful connection: upsert (deduplicated by protocol + host + port + user), keeping a custom display name. */
    fun saveServer(ctx: Context, s: ConnSpec) {
        val all = servers(ctx); val k = ServerKeys.key(s)
        val old = all.firstOrNull { ServerKeys.key(it) == k }
        val merged = if (old != null && s.name.isBlank()) s.copy(name = old.name) else s
        putServers(ctx, listOf(merged) + all.filter { ServerKeys.key(it) != k })
    }
    fun removeServer(ctx: Context, s: ConnSpec) { val k = ServerKeys.key(s); putServers(ctx, servers(ctx).filter { ServerKeys.key(it) != k }) }
    fun restoreServer(ctx: Context, s: ConnSpec, index: Int) { val l = servers(ctx).toMutableList(); l.add(index.coerceIn(0, l.size), s); putServers(ctx, l) }
    fun updateServer(ctx: Context, old: ConnSpec, edited: ConnSpec) {
        val k = ServerKeys.key(old); val nk = ServerKeys.key(edited)
        putServers(ctx, servers(ctx).filter { ServerKeys.key(it) != nk || ServerKeys.key(it) == k }.map { if (ServerKeys.key(it) == k) edited else it })
    }
    fun bookmarks(ctx: Context): List<Bookmark> = loadEnc(ctx, "fm_bookmarks").let { a -> (0 until a.length()).map { a.getJSONObject(it).let { o -> Bookmark(o.getString("name"), ConnSpec.fromJson(o.getJSONObject("spec")), o.getString("path")) } } }
    fun addBookmark(ctx: Context, b: Bookmark) = SecureStore.write(ctx, "fm_bookmarks", JSONArray((bookmarks(ctx).filter { it.path != b.path || it.spec != b.spec } + b).map { JSONObject().put("name", it.name).put("spec", it.spec.toJson()).put("path", it.path) }).toString())
    fun removeBookmark(ctx: Context, b: Bookmark) = SecureStore.write(ctx, "fm_bookmarks", JSONArray(bookmarks(ctx).filter { it != b }.map { JSONObject().put("name", it.name).put("spec", it.spec.toJson()).put("path", it.path) }).toString())
}

/** zip create/extract and tar / tar.gz / gz extract (phone storage). */
object Archive {
    fun isArchive(name: String) = name.lowercase().let { it.endsWith(".zip") || it.endsWith(".tar") || it.endsWith(".tar.gz") || it.endsWith(".tgz") || it.endsWith(".gz") || it.endsWith(".apks") || it.endsWith(".jar") }

    fun zip(sources: List<File>, out: File, isCancelled: () -> Boolean = { false }) {
        ZipOutputStream(out.outputStream().buffered(256 * 1024)).use { z ->
            fun add(f: File, prefix: String) {
                if (isCancelled()) throw IOException("Cancelled")
                if (f.isDirectory) { z.putNextEntry(ZipEntry("$prefix${f.name}/")); z.closeEntry(); f.listFiles()?.forEach { add(it, "$prefix${f.name}/") } }
                else { z.putNextEntry(ZipEntry(prefix + f.name).apply { time = f.lastModified() }); f.inputStream().use { it.copyTo(z, 256 * 1024) }; z.closeEntry() }
            }
            sources.forEach { add(it, "") }
        }
    }

    private fun safe(dest: File, name: String): File {
        val f = File(dest, name); if (!f.canonicalPath.startsWith(dest.canonicalPath + File.separator) && f.canonicalPath != dest.canonicalPath) throw IOException("Unsafe path $name")
        return f
    }

    /** Extracts into [dest]; returns number of files. */
    fun extract(file: File, dest: File, isCancelled: () -> Boolean = { false }): Int {
        dest.mkdirs(); val n = file.name.lowercase(); var count = 0
        when {
            n.endsWith(".zip") || n.endsWith(".apks") || n.endsWith(".jar") -> ZipInputStream(file.inputStream().buffered()).use { z ->
                while (true) { val e = z.nextEntry ?: break; if (isCancelled()) throw IOException("Cancelled")
                    val out = safe(dest, e.name); if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { z.copyTo(it) }; count++ } } }
            n.endsWith(".tar.gz") || n.endsWith(".tgz") -> count = untar(GZIPInputStream(file.inputStream().buffered()), dest, isCancelled)
            n.endsWith(".tar") -> count = untar(file.inputStream().buffered(), dest, isCancelled)
            n.endsWith(".gz") -> { GZIPInputStream(file.inputStream().buffered()).use { g -> File(dest, file.name.dropLast(3)).outputStream().use { g.copyTo(it) } }; count = 1 }
            else -> throw IOException("Unsupported archive")
        }
        return count
    }

    private fun untar(ins: InputStream, dest: File, isCancelled: () -> Boolean): Int = ins.use { s ->
        val h = ByteArray(512); var count = 0; var longName: String? = null
        fun readFully(b: ByteArray, len: Int): Boolean { var off = 0; while (off < len) { val r = s.read(b, off, len - off); if (r < 0) return false; off += r }; return true }
        while (readFully(h, 512)) {
            if (isCancelled()) throw IOException("Cancelled")
            if (h.all { it.toInt() == 0 }) break
            fun str(o: Int, l: Int) = String(h, o, l, Charsets.UTF_8).substringBefore('\u0000')
            var name = str(0, 100); val prefix = str(345, 155); if (prefix.isNotEmpty()) name = "$prefix/$name"
            val size = str(124, 12).trim().ifEmpty { "0" }.toLong(8); val type = h[156].toInt().toChar()
            longName?.let { name = it; longName = null }
            val padded = (size + 511) / 512 * 512
            when (type) {
                'L' -> { val b = ByteArray(padded.toInt()); readFully(b, b.size); longName = String(b, 0, size.toInt()).trimEnd('\u0000') }
                '5' -> safe(dest, name).mkdirs()
                '0', '\u0000' -> { val out = safe(dest, name); out.parentFile?.mkdirs(); out.outputStream().use { o ->
                    var left = size; val b = ByteArray(64 * 1024); while (left > 0) { val r = s.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (r < 0) break; o.write(b, 0, r); left -= r } }
                    s.skip(padded - size); count++ }
                else -> s.skip(padded)
            }
        }
        count
    }
}

private fun loadEnc(ctx: Context, key: String) = runCatching { JSONArray(SecureStore.read(ctx, key) ?: "[]") }.getOrDefault(JSONArray())

/** Encrypted saved remote devices (protocol + host + port + user dedup) and helpers on top of [FmStore]. */
/** Dedup key for saved devices: protocol + host + port + user. */
fun serverKeyOf(s: ConnSpec) = ServerKeys.key(s)
private object ServerKeys {
    fun key(s: ConnSpec) = "${s.proto.uppercase()}|${s.host.trim().trimEnd('/').lowercase()}|${if (s.port > 0) s.port else when (s.proto) { "FTP" -> 21; "SFTP" -> 22; else -> 0 }}|${s.user}"
}

/** AES-256-GCM with a key held in the Android Keystore. Used for saved servers/bookmarks, which contain passwords. */
object SecureStore {
    private const val ALIAS = "lantoolkit_store"
    private fun key(): javax.crypto.SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? javax.crypto.SecretKey)?.let { return it }
        val kg = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(android.security.keystore.KeyGenParameterSpec.Builder(ALIAS, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        return kg.generateKey()
    }
    fun encrypt(plain: String): String {
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding"); c.init(javax.crypto.Cipher.ENCRYPT_MODE, key())
        return "v1:" + android.util.Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), android.util.Base64.NO_WRAP)
    }
    fun decrypt(blob: String): String {
        val b = android.util.Base64.decode(blob.removePrefix("v1:"), android.util.Base64.NO_WRAP)
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(128, b, 0, 12))
        return String(c.doFinal(b, 12, b.size - 12), Charsets.UTF_8)
    }
    /** Reads the encrypted value; migrates a legacy plain-text value from the normal prefs (and deletes it). */
    fun read(ctx: Context, key: String): String? {
        val enc = Prefs.get(ctx, key + "_enc", "")
        if (enc.isNotEmpty()) return runCatching { decrypt(enc) }.getOrNull()
        val legacy = Prefs.get(ctx, key, "")
        if (legacy.isNotEmpty()) { write(ctx, key, legacy); return legacy }
        return null
    }
    fun write(ctx: Context, key: String, value: String) {
        val enc = runCatching { encrypt(value) }.getOrNull()
        if (enc != null) { Prefs.put(ctx, key + "_enc", enc); ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().remove(key).apply() }
        else Prefs.put(ctx, key, value)   // keystore unavailable: keep working (plain)
    }
}
