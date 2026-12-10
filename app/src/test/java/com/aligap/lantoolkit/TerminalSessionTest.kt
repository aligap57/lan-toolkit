package com.aligap.lantoolkit

import com.aligap.lantoolkit.net.TelnetBackend
import com.aligap.lantoolkit.net.TermBuffer
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

class TerminalSessionTest {
    @Test fun bufferKeepsScrollback() {
        val b = TermBuffer()
        b.feed("login: "); b.feed("admin\r\n\u001b[32mok\u001b[0m\r\n")
        assertEquals("login: admin\nok\n", b.text())
    }

    /** The backend socket is owned by the session holder, not a composable, so it stays open until explicitly closed. */
    @Test fun telnetStaysOpenUntilClosed() {
        val srv = ServerSocket(0)
        val got = StringBuilder()
        thread(isDaemon = true) {
            val c = srv.accept()
            c.getOutputStream().apply { write("Welcome\r\n".toByteArray()); flush() }
            val buf = ByteArray(64)
            while (true) { val n = c.getInputStream().read(buf); if (n < 0) break; got.append(String(buf, 0, n)) }
        }
        val b = TelnetBackend("127.0.0.1", srv.localPort)
        val out = ByteArray(64)
        val n = b.input.read(out)
        assertTrue(String(out, 0, n).contains("Welcome"))
        Thread.sleep(300) // nothing disposes it
        b.output.write("hi\r\n".toByteArray()); b.output.flush()
        Thread.sleep(300)
        assertTrue(got.toString().contains("hi"))
        b.close(); srv.close()
    }
}
