package com.aligap.lantoolkit

import com.aligap.lantoolkit.net.Coap
import com.aligap.lantoolkit.net.Ip
import com.aligap.lantoolkit.net.NetBios
import com.aligap.lantoolkit.net.Ports
import com.aligap.lantoolkit.net.Snmp
import com.aligap.lantoolkit.net.TermBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

class NetCodecTest {
    @Test fun ipHelpers() {
        assertEquals("192.168.1.255", Ip.broadcast("192.168.1.20", 24))
        assertEquals(254, Ip.hosts("192.168.1.20", 24).size)
        assertEquals("192.168.1.1", Ip.hosts("192.168.1.20", 24).first())
        assertEquals(254, Ip.hosts("10.0.0.5", 8).size) // wide nets clamp to /24
        assertEquals(listOf("10.0.0.1", "10.0.0.2", "10.0.0.3"), Ip.parseRange("10.0.0.1-3"))
        assertEquals("255.255.255.0", Ip.prefixToMask(24))
    }

    @Test fun portSpec() = assertEquals(listOf(22, 80, 81, 82), Ports.parsePorts("22, 80-82"))

    @Test fun snmpDecode() {
        val req = Snmp.encodeRequest(1, "public", 0xA0, 42, listOf("1.3.6.1.2.1.1.1.0"))
        assertEquals(0x30, req[0].toInt() and 0xFF)
        val oid = byteArrayOf(0x06, 0x08, 0x2B, 6, 1, 2, 1, 1, 1, 0)
        val value = byteArrayOf(0x04, 6) + "Huawei".toByteArray()
        val vb = byteArrayOf(0x30, (oid.size + value.size).toByte()) + oid + value
        val vbl = byteArrayOf(0x30, vb.size.toByte()) + vb
        val pduBody = byteArrayOf(0x02, 1, 42, 0x02, 1, 0, 0x02, 1, 0) + vbl
        val pdu = byteArrayOf(0xA2.toByte(), pduBody.size.toByte()) + pduBody
        val body = byteArrayOf(0x02, 1, 1, 0x04, 6) + "public".toByteArray() + pdu
        val msg = byteArrayOf(0x30, body.size.toByte()) + body
        val (err, vbs) = Snmp.decodeResponse(msg)
        assertEquals(0, err)
        assertEquals("1.3.6.1.2.1.1.1.0", vbs[0].oid)
        assertEquals("Huawei", vbs[0].value)
        // the request must contain the same OID encoding
        assertEquals(true, req.toList().windowed(oid.size).any { it == oid.toList() })
    }

    @Test fun coapRoundTrip() {
        val pkt = Coap.encode(Coap.Request("GET", "/.well-known/core?rt=x", null, true), 0x1234, byteArrayOf(1, 2))
        assertEquals(0x42, pkt[0].toInt() and 0xFF)
        assertEquals(1, pkt[1].toInt())
        val resp = byteArrayOf(0x62, 0x45, 0x12, 0x34, 1, 2, 0xC1.toByte(), 40, 0xFF.toByte()) + "</sensor>".toByteArray()
        val r = Coap.decode(resp, resp.size, "x")
        assertEquals("2.05", r.code)
        assertEquals(40, r.contentFormat)
        assertEquals("</sensor>", String(r.payload))
    }

    @Test fun netbiosParse() {
        val d = ByteArray(12) + byteArrayOf(32) + ByteArray(32) { 'A'.code.toByte() } + byteArrayOf(0, 0, 0x21, 0, 1, 0, 0, 0, 0, 0, 0x41) +
            byteArrayOf(1) + "DESKTOP-PC     ".toByteArray() + byteArrayOf(0, 0x04, 0) + byteArrayOf(0x3C, 0x5A, 0xB4.toByte(), 1, 2, 3)
        val r = NetBios.parse("192.168.1.5", d, d.size)!!
        assertEquals("DESKTOP-PC", r.computer)
        assertEquals("3C:5A:B4:01:02:03", r.mac)
    }

    @Test fun terminalStripsAnsi() {
        val t = TermBuffer()
        t.feed("\u001b[1;32muser@host\u001b[0m:~$ ls\r\nabc\u001b[K\r\n")
        assertEquals("user@host:~\$ ls\nabc\n", t.text())
    }
}
