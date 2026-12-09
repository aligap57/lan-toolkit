package com.aligap.lantoolkit.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * iPerf-like LAN throughput test between two phones running LAN Toolkit (TCP port 5201 by default).
 * Protocol: client sends 'U' (client->server) or 'D' (server->client) + int seconds + int streams index.
 */
object LanSpeed {
    const val PORT = 5201
    @Volatile private var server: ServerSocket? = null
    val running get() = server?.isClosed == false

    fun startServer(port: Int = PORT, log: (String) -> Unit) {
        stopServer()
        val ss = ServerSocket(); ss.reuseAddress = true; ss.bind(InetSocketAddress(port)); server = ss
        thread(name = "speed-server", isDaemon = true) {
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        s.use {
                            s.tcpNoDelay = true
                            val din = DataInputStream(s.getInputStream()); val dout = DataOutputStream(s.getOutputStream())
                            val mode = din.readByte().toInt().toChar(); val secs = din.readInt()
                            log("Client ${s.inetAddress.hostAddress} connected (${if (mode == 'U') "receiving" else "sending"} for ${secs}s)")
                            val buf = ByteArray(128 * 1024)
                            if (mode == 'U') { var n = 0L; while (true) { val r = din.read(buf); if (r < 0) break; n += r }; log("Received ${fmtBytes(n)} from ${s.inetAddress.hostAddress}") }
                            else { val end = System.currentTimeMillis() + secs * 1000L; while (System.currentTimeMillis() < end) dout.write(buf); dout.flush() }
                        }
                    }
                }
            }
        }
        log("Speed server listening on TCP $port")
    }

    fun stopServer() { runCatching { server?.close() }; server = null }

    /** Returns Mbps; [onTick] gets live Mbps each ~250ms. */
    suspend fun runClient(host: String, port: Int, upload: Boolean, seconds: Int, streams: Int, onTick: (Double) -> Unit): Double = coroutineScope {
        val total = AtomicLong()
        val start = System.nanoTime()
        val ticker = async(Dispatchers.Default) {
            var last = 0L; var lastT = System.nanoTime()
            while (isActive && System.nanoTime() - start < seconds * 1_000_000_000L + 500_000_000L) {
                kotlinx.coroutines.delay(250)
                val now = System.nanoTime(); val cur = total.get()
                onTick((cur - last) * 8 / ((now - lastT) / 1e9) / 1e6); last = cur; lastT = now
            }
        }
        (0 until streams).map {
            async(Dispatchers.IO) {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 4000); s.tcpNoDelay = true
                    val dout = DataOutputStream(s.getOutputStream())
                    dout.writeByte(if (upload) 'U'.code else 'D'.code); dout.writeInt(seconds); dout.flush()
                    val buf = ByteArray(128 * 1024)
                    if (upload) {
                        val end = System.nanoTime() + seconds * 1_000_000_000L
                        while (System.nanoTime() < end && isActive) { dout.write(buf); total.addAndGet(buf.size.toLong()) }
                        dout.flush(); s.shutdownOutput()
                    } else {
                        val ins = s.getInputStream(); s.soTimeout = (seconds + 5) * 1000
                        while (isActive) { val r = ins.read(buf); if (r < 0) break; total.addAndGet(r.toLong()) }
                    }
                }
            }
        }.awaitAll()
        ticker.cancel()
        total.get() * 8 / ((System.nanoTime() - start) / 1e9) / 1e6
    }
}

/** Internet speed test against Cloudflare's public speed endpoints (or any server with the same /__down and /__up API). */
object NetSpeed {
    private val conns = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<HttpURLConnection, Boolean>())
    @Volatile private var stopFlag = false

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).also {
        it.useCaches = false; it.connectTimeout = 6000; it.readTimeout = 8000; conns += it
        if (stopFlag) { it.disconnect(); throw java.io.IOException("Stopped") }
    }
    private fun done(c: HttpURLConnection) { conns -= c; runCatching { c.disconnect() } }

    /** Aborts every open request immediately (blocking reads/writes throw). */
    fun abort() { stopFlag = true; conns.toList().forEach { runCatching { it.disconnect() } }; conns.clear() }
    fun reset() { stopFlag = false }

    suspend fun latency(base: String, onSample: (Double) -> Unit = {}): Pair<Double, Double> = withContext(Dispatchers.IO) {
        val samples = ArrayList<Double>()
        repeat(9) { i ->
            if (stopFlag || !isActive) return@repeat
            runCatching {
                val t0 = System.nanoTime(); val c = open("$base/__down?bytes=0")
                try { c.inputStream.use { it.readBytes() } } finally { done(c) }
                (System.nanoTime() - t0) / 1e6
            }.getOrNull()?.let { if (i > 0) { samples += it; onSample(it) } }
        }
        if (samples.isEmpty()) error("Server unreachable")
        samples.average() to samples.zipWithNext { a, b -> kotlin.math.abs(a - b) }.average().let { if (it.isNaN()) 0.0 else it }
    }

    suspend fun download(base: String, seconds: Int, streams: Int, onTick: (Double) -> Unit): Double = measure(seconds, streams, onTick) { total, ok ->
        while (ok()) {
            val c = open("$base/__down?bytes=25000000")
            try { c.inputStream.use { ins -> val b = ByteArray(64 * 1024); while (ok()) { val r = ins.read(b); if (r < 0) break; total.addAndGet(r.toLong()) } } }
            finally { done(c) }
        }
    }

    suspend fun upload(base: String, seconds: Int, streams: Int, onTick: (Double) -> Unit): Double = measure(seconds, streams, onTick) { total, ok ->
        val chunk = ByteArray(64 * 1024) { (it * 31).toByte() }
        val size = 2 * 1024 * 1024
        while (ok()) {
            val c = open("$base/__up")
            try {
                c.requestMethod = "POST"; c.doOutput = true; c.setFixedLengthStreamingMode(size)
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.outputStream.use { o -> var sent = 0; while (sent < size) { o.write(chunk); sent += chunk.size; total.addAndGet(chunk.size.toLong()) } }
                c.responseCode
            } finally { done(c) }
        }
    }

    /** Runs [streams] workers until the deadline; returns Mbps. Throws only if no bytes moved at all. */
    private suspend fun measure(seconds: Int, streams: Int, onTick: (Double) -> Unit, work: (AtomicLong, () -> Boolean) -> Unit): Double = coroutineScope {
        val total = AtomicLong(); val start = System.nanoTime(); val deadline = start + seconds * 1_000_000_000L
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        fun mbps() = total.get() * 8 / ((System.nanoTime() - start) / 1e9).coerceAtLeast(0.001) / 1e6
        val ticker = launch(Dispatchers.Default) { while (isActive) { kotlinx.coroutines.delay(250); onTick(mbps()) } }
        val workers = (0 until streams.coerceIn(1, 16)).map { async(Dispatchers.IO) {
            val ok = { isActive && !stopFlag && System.nanoTime() < deadline }
            // a broken stream is retried until the deadline so one hiccup doesn't end the phase
            while (ok()) { try { work(total, ok) } catch (e: Throwable) { errors += e; if (ok()) Thread.sleep(200) } }
        } }
        try { workers.awaitAll() } finally { ticker.cancel() }
        if (total.get() == 0L && !stopFlag) throw errors.firstOrNull() ?: java.io.IOException("No data transferred")
        mbps()
    }
}

/** Speed test state that outlives the screen. One run at a time; Stop ends everything at once. */
object SpeedRunner {
    val running = kotlinx.coroutines.flow.MutableStateFlow(false)
    val phase = kotlinx.coroutines.flow.MutableStateFlow("")
    val live = kotlinx.coroutines.flow.MutableStateFlow(0.0)
    val ping = kotlinx.coroutines.flow.MutableStateFlow<Pair<Double, Double>?>(null)
    val down = kotlinx.coroutines.flow.MutableStateFlow<Double?>(null)
    val up = kotlinx.coroutines.flow.MutableStateFlow<Double?>(null)
    val error = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private var job: kotlinx.coroutines.Job? = null
    private val runId = java.util.concurrent.atomic.AtomicInteger()

    fun start(base: String, streams: Int, seconds: Int = 10) {
        stop()
        val id = runId.incrementAndGet()
        NetSpeed.reset()
        ping.value = null; down.value = null; up.value = null; error.value = null; live.value = 0.0
        running.value = true
        val b = base.trim().trimEnd('/')
        job = scope.launch {
            val errs = ArrayList<String>()
            fun cur() = runId.get() == id
            try {
                phase.value = "Ping"
                runCatching { NetSpeed.latency(b) }.onSuccess { if (cur()) ping.value = it }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; errs += "Ping: ${it.message}" }
                if (!cur()) return@launch
                phase.value = "Download"; live.value = 0.0
                runCatching { NetSpeed.download(b, seconds, streams) { if (cur()) { live.value = it; down.value = it } } }
                    .onSuccess { if (cur()) { down.value = it; live.value = it } }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; errs += "Download: ${it.message}" }
                if (!cur()) return@launch
                phase.value = "Upload"; live.value = 0.0
                runCatching { NetSpeed.upload(b, seconds, streams) { if (cur()) { live.value = it; up.value = it } } }
                    .onSuccess { if (cur()) { up.value = it; live.value = it } }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; errs += "Upload: ${it.message}" }
            } finally {
                if (cur()) { phase.value = ""; running.value = false; if (errs.isNotEmpty()) error.value = errs.joinToString("\n") }
            }
        }
    }

    fun stop() {
        runId.incrementAndGet()
        NetSpeed.abort()
        job?.cancel(); job = null
        phase.value = ""; running.value = false
    }
}
