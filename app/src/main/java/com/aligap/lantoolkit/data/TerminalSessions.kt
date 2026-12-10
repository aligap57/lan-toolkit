package com.aligap.lantoolkit.data

import android.content.Context
import com.aligap.lantoolkit.net.TermBuffer
import com.aligap.lantoolkit.net.TerminalBackend
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicInteger

/** An interactive terminal connection (SSH / Telnet / raw TCP) that lives independently of any screen. */
class TerminalSession(val id: Int, val mode: String, val host: String, val port: Int, val backend: TerminalBackend) {
    val buffer = TermBuffer()
    val text = MutableStateFlow("")
    val connected = MutableStateFlow(true)
    val toolId get() = if (mode == "ssh") "ssh" else "telnet"
    val label get() = "${mode.uppercase().let { if (it == "RAW") "Raw TCP" else it }} $host:$port"

    @Volatile private var lastEmit = 0L
    private fun emit(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (force || now - lastEmit >= 60) { lastEmit = now; text.value = buffer.text() }
    }

    fun start(app: Context) {
        buffer.feed(backend.info + "\n\n"); emit(true)
        Thread({
            val buf = ByteArray(8192)
            try { while (true) { val n = backend.input.read(buf); if (n < 0) break; buffer.feed(String(buf, 0, n, Charsets.UTF_8)); emit() } } catch (_: Exception) {}
            if (connected.value) { buffer.feed("\n[connection closed]\n"); emit(true) }
            TerminalSessions.ended(app, this)
        }, "term-reader-$id").apply { isDaemon = true; start() }
    }

    fun send(bytes: ByteArray) = Thread { runCatching { backend.output.write(bytes); backend.output.flush() } }.apply { isDaemon = true; start() }

    fun close(app: Context) {
        if (!connected.value) return
        buffer.feed("\n[disconnected]\n")
        TerminalSessions.ended(app, this)
        Thread { backend.close() }.apply { isDaemon = true; start() }
    }
}

/** All live terminal sessions; kept alive in the background by [TerminalService]. */
object TerminalSessions {
    val sessions = MutableStateFlow<List<TerminalSession>>(emptyList())
    private val ids = AtomicInteger(1)

    fun connected(): List<TerminalSession> = sessions.value.filter { it.connected.value }

    /** The session a terminal screen of [toolId] ("ssh" / "telnet") should show: a live one first, else the last ended one (for its scrollback). */
    fun forTool(toolId: String): TerminalSession? {
        val l = sessions.value.filter { it.toolId == toolId }
        return l.lastOrNull { it.connected.value } ?: l.lastOrNull()
    }

    @Synchronized fun open(app: Context, mode: String, host: String, port: Int, backend: TerminalBackend): TerminalSession {
        val s = TerminalSession(ids.getAndIncrement(), mode, host, port, backend)
        // drop ended sessions of the same tool (their scrollback is replaced by the new connection)
        val toolId = s.toolId
        sessions.value = sessions.value.filter { it.toolId != toolId || it.connected.value } + s
        s.start(app)
        TerminalService.start(app)
        return s
    }

    /** Marks [s] ended; stops the service when nothing is connected any more. The ended session stays listed so its scrollback can be read. */
    @Synchronized fun ended(app: Context, s: TerminalSession) {
        s.connected.value = false
        sessions.value = sessions.value.toList() // notify observers
        if (connected().isEmpty()) TerminalService.stop(app)
    }

    @Synchronized fun forget(s: TerminalSession) { sessions.value = sessions.value - s }
}
