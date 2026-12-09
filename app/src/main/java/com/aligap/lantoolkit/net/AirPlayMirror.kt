package com.aligap.lantoolkit.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AirPlay screen-mirroring sender for UxPlay-based receivers (e.g. "AirPlay Server"/Mirror on Android),
 * using the legacy (AirPlay 1 style) mirroring protocol without pairing:
 *
 *  1. POST /fp-setup (16 bytes, FairPlay v3) and POST /fp-setup (164 bytes). UxPlay answers from static tables and
 *     just stores the 164-byte message; the AES key is later recovered from it with playfair_decrypt(keymsg, ekey).
 *  2. SETUP #1 (binary plist) with ekey/eiv and the NTP timing port. Because both keymsg and ekey are fixed here, the
 *     key the receiver ends up with is a constant ([AES_KEY], computed once with UxPlay's own playfair code). Without
 *     pair-verify there is no ECDH secret, so UxPlay does not hash the key any further.
 *  3. SETUP #2 with a type-110 (mirroring) stream and a streamConnectionID; the reply gives the TCP data port.
 *  4. On the data port: 128-byte headers + payloads. Type 1 = avcC (SPS/PPS, clear), type 0 = AES-128-CTR encrypted
 *     length-prefixed H.264 NAL units (one continuous key stream), type 2 = heartbeat. POST /feedback every 2 s.
 *  5. A small NTP responder answers UxPlay's timing requests so video timestamps line up.
 */
class AirPlayMirrorSender(private val host: String, private val port: Int, private val log: (String) -> Unit = {}) {

    companion object {
        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val FP_SETUP1: ByteArray = hex("46504c590301010000000004020000bb")
        val KEY_MSG: ByteArray = hex("46504c590301030000000098005e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff060d141b222930373e454c535a61686f767d848b9299a0a7aeb5bcc3cad1d8dfe6edf4fb020910171e252c333a41484f565d646b727980878e959ca3aab1b8bfc6cdd4dbe2e9f0f7fe050c131a21282f363d444b525960676e757c838a91989fa6adb4bbc2c9d0d7dee5ecf3fa01080f161d242b323940474e555c636a7178")
        val EKEY: ByteArray = hex("46504c59010201000000003ca1aebbc8d5e2effc091623303d4a5764717e8b98a5b2bfccd9e6f3000d1a2734414e5b6875828f9ca9b6c3d0ddeaf704111e2b3845525f6c798693a0")
        /** playfair_decrypt(KEY_MSG, EKEY), computed with UxPlay's lib/playfair. */
        val AES_KEY: ByteArray = hex("923cc2c93ab40eda78617cea2e99c303")
        const val NTP_EPOCH = 2208988800L

        /** Video stream key/IV: first 16 bytes of SHA-512("AirPlayStreamKey<id>" + aeskey) / SHA-512("AirPlayStreamIV<id>" + aeskey). */
        fun streamKeys(aesKey: ByteArray, streamId: Long): Pair<ByteArray, ByteArray> {
            fun h(prefix: String): ByteArray { val md = MessageDigest.getInstance("SHA-512"); md.update((prefix + java.lang.Long.toUnsignedString(streamId)).toByteArray()); md.update(aesKey); return md.digest().copyOf(16) }
            return h("AirPlayStreamKey") to h("AirPlayStreamIV")
        }

        /** Splits an Annex-B byte stream (00 00 01 / 00 00 00 01 start codes) into NAL units. */
        fun splitAnnexB(b: ByteArray, off: Int = 0, len: Int = b.size): List<ByteArray> {
            val out = ArrayList<ByteArray>(); val end = off + len
            fun startAt(i: Int): Int = if (i + 3 <= end && b[i] == 0.toByte() && b[i + 1] == 0.toByte() && b[i + 2] == 1.toByte()) 3
                else if (i + 4 <= end && b[i] == 0.toByte() && b[i + 1] == 0.toByte() && b[i + 2] == 0.toByte() && b[i + 3] == 1.toByte()) 4 else 0
            var i = off; var nalStart = -1
            while (i < end) {
                val sc = startAt(i)
                if (sc > 0) { if (nalStart >= 0) out += b.copyOfRange(nalStart, i); i += sc; nalStart = i } else i++
            }
            if (nalStart in 0 until end) out += b.copyOfRange(nalStart, end)
            if (nalStart < 0 && len > 0) out += b.copyOfRange(off, end) // already a bare NAL
            return out.map { n -> var e = n.size; while (e > 0 && n[e - 1] == 0.toByte()) e--; if (e == n.size) n else n.copyOf(e) }.filter { it.isNotEmpty() }
        }

        /** avcC record (AVCDecoderConfigurationRecord) with one SPS and one PPS. */
        fun avcC(sps: ByteArray, pps: ByteArray): ByteArray {
            val o = ByteArrayOutputStream()
            o.write(1); o.write(sps[1].toInt() and 0xFF); o.write(sps[2].toInt() and 0xFF); o.write(sps[3].toInt() and 0xFF)
            o.write(0xFF); o.write(0xE1)
            o.write((sps.size shr 8) and 0xFF); o.write(sps.size and 0xFF); o.write(sps)
            o.write(1); o.write((pps.size shr 8) and 0xFF); o.write(pps.size and 0xFF); o.write(pps)
            return o.toByteArray()
        }

        /** Length-prefixed (4-byte big-endian) NAL units. */
        fun lengthPrefixed(nals: List<ByteArray>): ByteArray {
            val o = ByteArrayOutputStream()
            for (n in nals) { o.write(ByteBuffer.allocate(4).putInt(n.size).array()); o.write(n) }
            return o.toByteArray()
        }

        fun header(type: Int, sub: Int, opt0: Int, opt1: Int, payloadSize: Int, ts: Long, w: Int = 0, h: Int = 0): ByteArray {
            val bb = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, payloadSize); bb.put(4, type.toByte()); bb.put(5, sub.toByte()); bb.put(6, opt0.toByte()); bb.put(7, opt1.toByte())
            bb.putLong(8, ts)
            if (w > 0) for (o in intArrayOf(16, 40, 56)) { bb.putFloat(o, w.toFloat()); bb.putFloat(o + 4, h.toFloat()) }
            return bb.array()
        }

        /** Now as a 32.32 fixed-point NTP-style value of Unix time (the remote clock UxPlay syncs to). */
        fun ntpNow(): Long { val ms = System.currentTimeMillis(); val nanos = System.nanoTime() % 1_000_000; val sec = ms / 1000; val frac = ((ms % 1000) * 1_000_000 + nanos) ; return (sec shl 32) or ((frac shl 32) / 1_000_000_000L) }
    }

    private var rtsp: Socket? = null
    private var rin: InputStream? = null
    private var rout: OutputStream? = null
    private var data: Socket? = null
    private var dout: OutputStream? = null
    private var ntp: DatagramSocket? = null
    private var cseq = 0
    private var cipher: Cipher? = null
    @Volatile var running = false; private set
    private val sessionId = (System.nanoTime() and 0x7fffffff).toString()
    private val deviceId = (1..6).joinToString(":") { "%02X".format((0..255).random()) }
    private val sessionUuid = UUID.randomUUID().toString().uppercase()
    private val streamId = java.security.SecureRandom().nextLong() and Long.MAX_VALUE
    private val lock = Object()
    private var timers = ArrayList<Thread>()
    private var lastSend = 0L

    data class Resp(val code: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun request(method: String, uri: String, body: ByteArray? = null, type: String? = null): Resp = synchronized(this) {
        val o = rout ?: throw IOException("not connected")
        val sb = StringBuilder("$method $uri RTSP/1.0\r\n")
        sb.append("CSeq: ${++cseq}\r\n")
        sb.append("User-Agent: AirPlay/550.10\r\n")
        sb.append("X-Apple-ProtocolVersion: 1\r\n")
        sb.append("X-Apple-Device-ID: 0x${deviceId.replace(":", "").lowercase()}\r\n")
        sb.append("DACP-ID: ${sessionId.padStart(16, '0')}\r\nActive-Remote: $sessionId\r\n")
        if (type != null) sb.append("Content-Type: $type\r\n")
        sb.append("Content-Length: ${body?.size ?: 0}\r\n\r\n")
        o.write(sb.toString().toByteArray(Charsets.ISO_8859_1)); body?.let { o.write(it) }; o.flush()
        val i = rin!!
        var status = readLine(i) ?: throw IOException("connection closed")
        while (!status.startsWith("RTSP/") && !status.startsWith("HTTP/")) status = readLine(i) ?: throw IOException("connection closed")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        val h = HashMap<String, String>()
        while (true) { val l = readLine(i) ?: break; if (l.isEmpty()) break; val c = l.indexOf(':'); if (c > 0) h[l.substring(0, c).trim().lowercase()] = l.substring(c + 1).trim() }
        val len = h["content-length"]?.toIntOrNull() ?: 0
        val buf = ByteArray(len); var n = 0
        while (n < len) { val r = i.read(buf, n, len - n); if (r < 0) break; n += r }
        log("$method $uri → $code")
        return Resp(code, h, buf)
    }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) { val c = i.read(); if (c < 0) return if (sb.isEmpty()) null else sb.toString(); if (c == '\n'.code) return sb.toString().trimEnd('\r'); sb.append(c.toChar()); if (sb.length > 8192) return null }
    }

    private fun expect(r: Resp, what: String) {
        if (r.code in 200..299) return
        val kind = when (r.code) { 470, 403 -> AirPlayException.Kind.PAIRING_REQUIRED; 401 -> AirPlayException.Kind.PASSWORD_REQUIRED; 404, 501 -> AirPlayException.Kind.NOT_SUPPORTED; else -> AirPlayException.Kind.FAILED }
        throw AirPlayException(kind, "$what: RTSP ${r.code}")
    }

    /** Connects and sets up the mirroring stream. Blocking; call off the main thread. */
    fun start() {
        val s = Socket(); s.connect(InetSocketAddress(host, port), 5000); s.soTimeout = 10000; s.tcpNoDelay = true; s.keepAlive = true
        rtsp = s; rin = BufferedInputStream(s.getInputStream()); rout = s.getOutputStream()
        val localIp = s.localAddress.hostAddress ?: "0.0.0.0"
        val ntpSock = DatagramSocket(0).also { it.soTimeout = 1000 }; ntp = ntpSock
        running = true
        startNtpResponder(ntpSock)

        expect(request("POST", "/fp-setup", FP_SETUP1, "application/octet-stream"), "fp-setup 1")
        val r2 = request("POST", "/fp-setup", KEY_MSG, "application/octet-stream"); expect(r2, "fp-setup 2")

        val uri = "rtsp://$localIp/$sessionId"
        val setup1 = linkedMapOf<String, Any>(
            "deviceID" to deviceId, "macAddress" to deviceId, "sessionUUID" to sessionUuid, "sourceVersion" to "550.10",
            "isScreenMirroringSession" to true, "timingProtocol" to "NTP", "timingPort" to ntpSock.localPort,
            "model" to "Android", "name" to "LAN Toolkit", "osName" to "Android", "ekey" to EKEY, "eiv" to ByteArray(16), "et" to 32,
        )
        val sr1 = request("SETUP", uri, Plist.binary(setup1), "application/x-apple-binary-plist"); expect(sr1, "SETUP")
        val setup2 = mapOf("streams" to listOf(linkedMapOf<String, Any>("type" to 110, "streamConnectionID" to streamId, "latencyMs" to 90, "timestampInfo" to emptyList<Any>())))
        val sr2 = request("SETUP", uri, Plist.binary(setup2), "application/x-apple-binary-plist"); expect(sr2, "SETUP stream")
        @Suppress("UNCHECKED_CAST")
        val streams = Plist.parse(sr2.body)["streams"] as? List<Map<String, Any?>>
        val dataPort = (streams?.firstOrNull { (it["type"] as? Number)?.toInt() == 110 }?.get("dataPort") as? Number)?.toInt()
            ?: throw AirPlayException(AirPlayException.Kind.FAILED, "no mirroring data port in SETUP reply")
        log("mirror data port $dataPort")
        runCatching { request("RECORD", uri) }

        val (key, iv) = streamKeys(AES_KEY, streamId)
        cipher = Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }
        val d = Socket(); d.connect(InetSocketAddress(host, dataPort), 5000); d.tcpNoDelay = true; d.soTimeout = 0
        data = d; dout = java.io.BufferedOutputStream(d.getOutputStream(), 256 * 1024)

        timers += Thread({
            while (running) { try { Thread.sleep(2000); if (running) request("POST", "/feedback") } catch (_: InterruptedException) { break } catch (e: Exception) { if (running) { log("feedback failed: ${e.message}"); fail(e) }; break } }
        }, "ap-feedback").apply { isDaemon = true; start() }
        timers += Thread({
            while (running) { try { Thread.sleep(1000); if (running && System.currentTimeMillis() - lastSend > 900) sendRaw(header(2, 0, 0x1e, 0, 0, 0), null) } catch (_: InterruptedException) { break } catch (e: Exception) { if (running) fail(e); break } }
        }, "ap-heartbeat").apply { isDaemon = true; start() }
    }

    @Volatile var onFailure: ((Throwable) -> Unit)? = null
    private fun fail(e: Throwable) { val cb = onFailure; stop(); cb?.invoke(e) }

    private fun startNtpResponder(sock: DatagramSocket) {
        timers += Thread({
            val buf = ByteArray(64)
            while (running) {
                try {
                    val p = DatagramPacket(buf, buf.size); sock.receive(p)
                    if (p.length < 32) continue
                    val recv = ntpWire(System.currentTimeMillis())
                    val req = buf.copyOf(32)
                    val res = ByteArray(32)
                    res[0] = 0x80.toByte(); res[1] = 0xd3.toByte(); res[2] = req[2]; res[3] = req[3]
                    System.arraycopy(req, 24, res, 8, 8)           // originate = their transmit time
                    System.arraycopy(recv, 0, res, 16, 8)           // receive time
                    System.arraycopy(ntpWire(System.currentTimeMillis()), 0, res, 24, 8) // transmit time
                    sock.send(DatagramPacket(res, res.size, p.socketAddress))
                } catch (_: java.net.SocketTimeoutException) {
                } catch (e: Exception) { if (running) log("ntp: ${e.message}"); if (sock.isClosed) break }
            }
        }, "ap-ntp").apply { isDaemon = true; start() }
    }

    private fun ntpWire(ms: Long): ByteArray {
        val bb = ByteBuffer.allocate(8)
        bb.putInt(((ms / 1000) + NTP_EPOCH).toInt()); bb.putInt((((ms % 1000) shl 32) / 1000).toInt())
        return bb.array()
    }

    private fun sendRaw(h: ByteArray, payload: ByteArray?) {
        synchronized(lock) {
            val o = dout ?: throw IOException("no data connection")
            o.write(h); payload?.let { o.write(it) }; o.flush(); lastSend = System.currentTimeMillis()
        }
    }

    /** Sends SPS/PPS (clear) for a new stream / format. */
    fun sendCodec(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
        val p = avcC(sps, pps)
        val ts = ntpNow(); codecTs = ts
        sendRaw(header(1, 0, 0x16, 0x01, p.size, ts, width, height), p)
    }
    /** UxPlay prepends SPS/PPS to the next frame only if both carry the same timestamp. */
    @Volatile private var codecTs = 0L

    /** Sends one encoded access unit (Annex-B NALs without SPS/PPS), encrypted. */
    fun sendFrame(nals: List<ByteArray>, keyframe: Boolean, ts0: Long = ntpNow()) {
        if (nals.isEmpty()) return
        val ts = if (codecTs != 0L) codecTs.also { codecTs = 0L } else ts0
        val plain = lengthPrefixed(nals)
        val enc = synchronized(lock) { cipher!!.update(plain) }
        sendRaw(header(0, if (keyframe) 0x10 else 0x00, 0, 0, enc.size, ts), enc)
    }

    fun stop() {
        if (!running) return
        running = false
        timers.forEach { it.interrupt() }; timers.clear()
        runCatching { synchronized(this) { rout?.let { request("TEARDOWN", "rtsp://${rtsp?.localAddress?.hostAddress}/$sessionId") } } }
        runCatching { data?.close() }; runCatching { rtsp?.close() }; runCatching { ntp?.close() }
        data = null; dout = null; rtsp = null; rin = null; rout = null; ntp = null
        log("mirroring stopped")
    }
}
