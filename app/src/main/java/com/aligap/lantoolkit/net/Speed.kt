package com.aligap.lantoolkit.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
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

/** Internet speed test against Cloudflare's public speed endpoints (or a custom file URL). */
object NetSpeed {
    data class Result(val pingMs: Double, val jitterMs: Double, val downMbps: Double, val upMbps: Double)

    suspend fun latency(base: String): Pair<Double, Double> = withContext(Dispatchers.IO) {
        val samples = (0 until 8).mapNotNull {
            runCatching {
                val t0 = System.nanoTime()
                val c = URL("$base/__down?bytes=0").openConnection() as HttpURLConnection
                c.connectTimeout = 5000; c.readTimeout = 5000; c.useCaches = false
                c.inputStream.use { it.readBytes() }; ((System.nanoTime() - t0) / 1e6)
            }.getOrNull()
        }.drop(1)
        if (samples.isEmpty()) error("Server unreachable")
        val avg = samples.average()
        avg to samples.zipWithNext { a, b -> kotlin.math.abs(a - b) }.average().let { if (it.isNaN()) 0.0 else it }
    }

    suspend fun download(url: String, seconds: Int, streams: Int, onTick: (Double) -> Unit): Double = measure(seconds, streams, onTick) { total, deadline ->
        while (System.nanoTime() < deadline) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 6000; c.readTimeout = 8000; c.useCaches = false
            c.inputStream.use { ins -> val b = ByteArray(64 * 1024); while (System.nanoTime() < deadline) { val r = ins.read(b); if (r < 0) break; total.addAndGet(r.toLong()) } }
            c.disconnect()
        }
    }

    suspend fun upload(url: String, seconds: Int, streams: Int, onTick: (Double) -> Unit): Double = measure(seconds, streams, onTick) { total, deadline ->
        val chunk = ByteArray(64 * 1024) { (it * 31).toByte() }
        while (System.nanoTime() < deadline) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 6000; c.readTimeout = 10000
            c.setFixedLengthStreamingMode(8 * 1024 * 1024)
            c.setRequestProperty("Content-Type", "application/octet-stream")
            runCatching {
                c.outputStream.use { o -> var sent = 0; while (sent < 8 * 1024 * 1024) { o.write(chunk); sent += chunk.size; total.addAndGet(chunk.size.toLong()); if (System.nanoTime() > deadline) break } }
                c.responseCode
            }
            c.disconnect()
        }
    }

    private suspend fun measure(seconds: Int, streams: Int, onTick: (Double) -> Unit, work: (AtomicLong, Long) -> Unit): Double = coroutineScope {
        val total = AtomicLong(); val start = System.nanoTime(); val deadline = start + seconds * 1_000_000_000L
        val ticker = async(Dispatchers.Default) {
            while (isActive && System.nanoTime() < deadline) { kotlinx.coroutines.delay(300); onTick(total.get() * 8 / ((System.nanoTime() - start) / 1e9) / 1e6) }
        }
        (0 until streams).map { async(Dispatchers.IO) { runCatching { work(total, deadline) } } }.awaitAll()
        ticker.cancel()
        total.get() * 8 / ((System.nanoTime() - start) / 1e9) / 1e6
    }
}
