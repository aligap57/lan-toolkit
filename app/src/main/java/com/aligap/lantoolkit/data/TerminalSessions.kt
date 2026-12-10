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
        if (connected().isEmpty() && KeptSessions.others.value.isEmpty()) TerminalService.stop(app)
    }

    @Synchronized fun forget(s: TerminalSession) { sessions.value = sessions.value - s }
}

/** Any live connection kept alive by [TerminalService] (terminal sessions, VNC, MQTT). */
interface KeptSession {
    val id: Int
    val label: String
    val toolId: String
    fun disconnect(app: Context)
}

/** Registry of non-terminal kept connections (VNC, MQTT) plus the terminal sessions. */
object KeptSessions {
    val others = MutableStateFlow<List<KeptSession>>(emptyList())
    val ids = AtomicInteger(1000)
    @Synchronized fun add(app: Context, s: KeptSession) { others.value = others.value.filter { it.toolId != s.toolId } + s; TerminalService.start(app) }
    @Synchronized fun remove(app: Context, s: KeptSession) { others.value = others.value - s; if (live(app).isEmpty()) TerminalService.stop(app) }
    fun live(app: Context? = null): List<KeptSession> = TerminalSessions.connected().map { KeptTerminal(it) } + others.value
    /** Emits whenever any registry changes. */
    fun changes() = kotlinx.coroutines.flow.combine(TerminalSessions.sessions, others) { _, _ -> }
}

class KeptTerminal(val s: TerminalSession) : KeptSession {
    override val id get() = s.id
    override val label get() = s.label
    override val toolId get() = s.toolId
    override fun disconnect(app: Context) = s.close(app)
}

/** A VNC connection that outlives its screen. */
class VncSession(val host: String, val port: Int, val client: com.aligap.lantoolkit.net.VncClient) : KeptSession {
    override val id = KeptSessions.ids.getAndIncrement()
    override val label = "VNC $host:$port"
    override val toolId = "vnc"
    val frame = MutableStateFlow<android.graphics.Bitmap?>(null)
    val connected = MutableStateFlow(true)
    fun start(app: Context) {
        Thread({
            runCatching { client.loop { frame.value = it } }
            if (connected.value) { connected.value = false; KeptSessions.remove(app, this) }
        }, "vnc-$id").apply { isDaemon = true; start() }
    }
    override fun disconnect(app: Context) { connected.value = false; Thread { client.close() }.apply { isDaemon = true; start() }; KeptSessions.remove(app, this) }
}

/** An MQTT connection with its message log, outliving its screen. */
class MqttSession(val host: String, val port: Int) : KeptSession {
    override val id = KeptSessions.ids.getAndIncrement()
    override val label = "MQTT $host:$port"
    override val toolId = "mqtt"
    val log = MutableStateFlow<List<String>>(emptyList())
    val connected = MutableStateFlow(true)
    lateinit var mqtt: com.aligap.lantoolkit.net.Mqtt
    fun event(s: String) { log.value = (listOf(s) + log.value).take(300) }
    override fun disconnect(app: Context) { connected.value = false; Thread { runCatching { mqtt.close() } }.apply { isDaemon = true; start() }; KeptSessions.remove(app, this) }
}
