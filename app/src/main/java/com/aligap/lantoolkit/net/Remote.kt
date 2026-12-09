package com.aligap.lantoolkit.net

import android.graphics.Bitmap
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import org.apache.commons.net.telnet.EchoOptionHandler
import org.apache.commons.net.telnet.SuppressGAOptionHandler
import org.apache.commons.net.telnet.TelnetClient
import org.apache.commons.net.telnet.TerminalTypeOptionHandler
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** A byte-stream remote shell shown in the terminal screen. */
interface TerminalBackend {
    val input: InputStream
    val output: OutputStream
    val info: String
    fun resize(cols: Int, rows: Int) {}
    fun close()
}

class SshBackend(host: String, port: Int, user: String, password: String?, privateKey: String?, passphrase: String?) : TerminalBackend {
    private val session: Session
    private val channel: ChannelShell
    override val input: InputStream
    override val output: OutputStream
    override val info: String

    init {
        val jsch = JSch()
        if (!privateKey.isNullOrBlank()) jsch.addIdentity("key", privateKey.toByteArray(), null, passphrase?.takeIf { it.isNotEmpty() }?.toByteArray())
        session = jsch.getSession(user, host, port)
        if (!password.isNullOrEmpty()) session.setPassword(password)
        session.setConfig("StrictHostKeyChecking", "no")
        session.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password")
        session.setServerAliveInterval(30_000)
        session.connect(12_000)
        val hk = session.hostKey
        info = "Connected to $host:$port  (${session.serverVersion})\nHost key ${hk.type} fingerprint ${hk.getFingerPrint(jsch)}"
        channel = session.openChannel("shell") as ChannelShell
        channel.setPtyType("xterm", 80, 24, 0, 0)
        input = channel.inputStream
        output = channel.outputStream
        channel.connect(8_000)
    }
    override fun resize(cols: Int, rows: Int) { runCatching { channel.setPtySize(cols, rows, 0, 0) } }
    override fun close() { runCatching { channel.disconnect() }; runCatching { session.disconnect() } }
}

class TelnetBackend(host: String, port: Int) : TerminalBackend {
    private val tc = TelnetClient().apply {
        runCatching { addOptionHandler(TerminalTypeOptionHandler("VT100", false, false, true, false)) }
        runCatching { addOptionHandler(EchoOptionHandler(false, false, true, false)) }
        runCatching { addOptionHandler(SuppressGAOptionHandler(true, true, true, true)) }
        connectTimeout = 10_000
        connect(host, port)
    }
    override val input: InputStream = tc.inputStream
    override val output: OutputStream = tc.outputStream
    override val info = "Connected to $host:$port (Telnet, unencrypted)"
    override fun close() { runCatching { tc.disconnect() } }
}

/** Raw TCP "netcat" mode, handy for HTTP/SMTP/Redis banners. */
class RawTcpBackend(host: String, port: Int) : TerminalBackend {
    private val s = Socket().apply { connect(InetSocketAddress(host, port), 8000) }
    override val input: InputStream = s.getInputStream()
    override val output: OutputStream = s.getOutputStream()
    override val info = "Raw TCP connection to $host:$port"
    override fun close() { runCatching { s.close() } }
}

/** Minimal terminal emulator: handles CR/LF/BS/tab, strips ANSI CSI/OSC sequences, keeps a scrollback buffer. */
class TermBuffer(private val maxLines: Int = 3000) {
    private val lines = ArrayList<StringBuilder>().apply { add(StringBuilder()) }
    private var col = 0
    private var state = 0 // 0 normal, 1 ESC, 2 CSI, 3 OSC
    private val csi = StringBuilder()

    @Synchronized fun feed(text: String) {
        for (ch in text) {
            when (state) {
                1 -> state = when (ch) { '[' -> { csi.clear(); 2 }; ']' -> 3; else -> 0 }
                2 -> { if (ch in '@'..'~') { applyCsi(csi.toString(), ch); state = 0 } else csi.append(ch) }
                3 -> if (ch == '\u0007') state = 0 else if (ch == '\u001b') state = 1
                else -> when (ch) {
                    '\u001b' -> state = 1
                    '\r' -> col = 0
                    '\n' -> { lines += StringBuilder(); col = 0; if (lines.size > maxLines) lines.removeAt(0) }
                    '\b' -> if (col > 0) col--
                    '\t' -> repeat(8 - col % 8) { put(' ') }
                    '\u0007' -> {}
                    else -> if (ch >= ' ') put(ch)
                }
            }
        }
    }
    private fun put(c: Char) {
        val l = lines.last()
        while (l.length < col) l.append(' ')
        if (col < l.length) l.setCharAt(col, c) else l.append(c)
        col++
    }
    private fun applyCsi(p: String, f: Char) {
        val l = lines.last()
        when (f) {
            'K' -> if (p.isEmpty() || p == "0") { if (col < l.length) l.setLength(col) } else if (p == "2") l.setLength(0)
            'J' -> if (p == "2" || p == "3") { lines.clear(); lines += StringBuilder(); col = 0 }
            'D' -> col = (col - (p.toIntOrNull() ?: 1)).coerceAtLeast(0)
            'C' -> col += (p.toIntOrNull() ?: 1)
            'G' -> col = ((p.toIntOrNull() ?: 1) - 1).coerceAtLeast(0)
            'P' -> { val n = p.toIntOrNull() ?: 1; if (col < l.length) l.delete(col, (col + n).coerceAtMost(l.length)) }
            'H', 'f' -> if (p.isEmpty() || p == "1;1") col = 0
            else -> {}
        }
    }
    @Synchronized fun text(): String = lines.joinToString("\n")
}

// ---------------------------------------------------------------- VNC (RFB 3.3/3.7/3.8)

class VncClient(private val host: String, private val port: Int, private val password: String?) {
    private lateinit var sock: Socket
    private lateinit var din: DataInputStream
    private lateinit var dout: DataOutputStream
    var width = 0; private set
    var height = 0; private set
    var name = ""; private set
    @Volatile var pixels = IntArray(0); private set
    @Volatile var closed = false
    private val lock = Any()

    fun connect() {
        sock = Socket(); sock.connect(InetSocketAddress(host, port), 8000); sock.tcpNoDelay = true
        din = DataInputStream(sock.getInputStream().buffered(256 * 1024)); dout = DataOutputStream(sock.getOutputStream())
        val ver = ByteArray(12).also { din.readFully(it) }.decodeToString()
        val minor = ver.substring(8, 11).toIntOrNull() ?: 3
        val use = if (minor >= 8) 8 else if (minor >= 7) 7 else 3
        dout.write("RFB 003.00$use\n".toByteArray())
        val secType: Int
        if (use >= 7) {
            val n = din.readUnsignedByte()
            if (n == 0) error("Server refused: " + readReason())
            val types = ByteArray(n).also { din.readFully(it) }.map { it.toInt() and 0xFF }
            secType = when { 1 in types -> 1; 2 in types -> 2; else -> error("Unsupported security types $types (only None / VNC password supported)") }
            dout.writeByte(secType)
        } else secType = din.readInt().also { if (it == 0) error("Server refused: " + readReason()) }
        if (secType == 2) {
            val challenge = ByteArray(16).also { din.readFully(it) }
            dout.write(desResponse(password ?: "", challenge))
        }
        if (secType == 2 || use >= 8) {
            val r = din.readInt(); if (r != 0) error(if (use >= 8) "Authentication failed: " + readReason() else "Authentication failed")
        }
        dout.writeByte(1) // shared
        width = din.readUnsignedShort(); height = din.readUnsignedShort()
        din.skipBytes(16)
        name = ByteArray(din.readInt()).also { din.readFully(it) }.decodeToString()
        pixels = IntArray(width * height)
        // 32bpp, depth 24, little endian, true colour, R<<16 G<<8 B
        dout.write(byteArrayOf(0, 0, 0, 0, 32, 24, 0, 1, 0, 255.toByte(), 0, 255.toByte(), 0, 255.toByte(), 16, 8, 0, 0, 0, 0))
        val enc = intArrayOf(1, 0, -223) // CopyRect, Raw, DesktopSize
        dout.writeByte(2); dout.writeByte(0); dout.writeShort(enc.size); enc.forEach { dout.writeInt(it) }
        requestUpdate(false)
    }

    private fun readReason() = runCatching { ByteArray(din.readInt()).also { din.readFully(it) }.decodeToString() }.getOrDefault("")

    private fun desResponse(pw: String, challenge: ByteArray): ByteArray {
        val key = ByteArray(8)
        pw.toByteArray().take(8).forEachIndexed { i, b -> key[i] = Integer.reverse(b.toInt() and 0xFF).ushr(24).toByte() }
        val c = Cipher.getInstance("DES/ECB/NoPadding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
        return c.doFinal(challenge)
    }

    fun requestUpdate(incremental: Boolean) = synchronized(lock) {
        dout.writeByte(3); dout.writeByte(if (incremental) 1 else 0); dout.writeShort(0); dout.writeShort(0); dout.writeShort(width); dout.writeShort(height); dout.flush()
    }

    fun pointer(x: Int, y: Int, buttons: Int) = runCatching {
        synchronized(lock) { dout.writeByte(5); dout.writeByte(buttons); dout.writeShort(x.coerceIn(0, width - 1)); dout.writeShort(y.coerceIn(0, height - 1)); dout.flush() }
    }

    fun key(keysym: Int, down: Boolean) = runCatching {
        synchronized(lock) { dout.writeByte(4); dout.writeByte(if (down) 1 else 0); dout.writeShort(0); dout.writeInt(keysym); dout.flush() }
    }
    fun tapKey(keysym: Int) { key(keysym, true); key(keysym, false) }
    fun typeText(t: String) = t.forEach { ch -> tapKey(if (ch == '\n') 0xFF0D else if (ch.code < 256) ch.code else 0x01000000 or ch.code) }

    /** Blocking loop: reads server messages until closed; calls [onFrame] after each framebuffer update. */
    fun loop(onFrame: (Bitmap) -> Unit) {
        val buf = ByteArray(0)
        try {
            while (!closed) {
                when (din.readUnsignedByte()) {
                    0 -> {
                        din.readUnsignedByte(); val n = din.readUnsignedShort()
                        repeat(n) {
                            val x = din.readUnsignedShort(); val y = din.readUnsignedShort(); val w = din.readUnsignedShort(); val h = din.readUnsignedShort()
                            when (din.readInt()) {
                                0 -> { val row = ByteArray(w * 4); for (j in 0 until h) { din.readFully(row); val off = (y + j) * width + x
                                    for (i in 0 until w) { val k = i * 4; if (off + i < pixels.size) pixels[off + i] = (0xFF shl 24) or ((row[k + 2].toInt() and 0xFF) shl 16) or ((row[k + 1].toInt() and 0xFF) shl 8) or (row[k].toInt() and 0xFF) } } }
                                1 -> { val sx = din.readUnsignedShort(); val sy = din.readUnsignedShort(); val tmp = IntArray(w * h)
                                    for (j in 0 until h) System.arraycopy(pixels, (sy + j) * width + sx, tmp, j * w, w)
                                    for (j in 0 until h) System.arraycopy(tmp, j * w, pixels, (y + j) * width + x, w) }
                                -223 -> { width = w; height = h; pixels = IntArray(w * h) }
                                else -> error("Unsupported encoding")
                            }
                        }
                        val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
                        onFrame(bmp)
                        requestUpdate(true)
                    }
                    1 -> { din.readUnsignedByte(); din.readUnsignedShort(); val n = din.readUnsignedShort(); din.skipBytes(n * 6) }
                    2 -> {}
                    3 -> { din.skipBytes(3); din.skipBytes(din.readInt()) }
                    else -> error("Unknown server message")
                }
            }
        } finally { close() }
        buf.size
    }

    fun close() { closed = true; runCatching { sock.close() } }

    companion object {
        const val K_BACKSPACE = 0xFF08; const val K_TAB = 0xFF09; const val K_ENTER = 0xFF0D; const val K_ESC = 0xFF1B
        const val K_LEFT = 0xFF51; const val K_UP = 0xFF52; const val K_RIGHT = 0xFF53; const val K_DOWN = 0xFF54
        const val K_CTRL = 0xFFE3; const val K_ALT = 0xFFE9; const val K_SUPER = 0xFFEB; const val K_DELETE = 0xFFFF
    }
}
