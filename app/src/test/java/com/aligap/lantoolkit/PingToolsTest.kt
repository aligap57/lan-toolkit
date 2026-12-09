package com.aligap.lantoolkit

import com.aligap.lantoolkit.data.WatchTarget
import com.aligap.lantoolkit.net.*
import org.junit.Assert.*
import org.junit.Test

class PingToolsTest {
    private fun row(r: IpCalc.Result, k: String) = r.rows.first { it.key == k }.value

    @Test fun ipv4Basic() {
        val r = IpCalc.calc("192.168.1.10/24")
        assertEquals("192.168.1.0/24", row(r, "CIDR")); assertEquals("255.255.255.0", row(r, "Netmask")); assertEquals("0.0.0.255", row(r, "Wildcard"))
        assertEquals("192.168.1.255", row(r, "Broadcast")); assertEquals("192.168.1.1", row(r, "First host")); assertEquals("192.168.1.254", row(r, "Last host"))
        assertEquals("254", row(r, "Usable hosts")); assertEquals("Private (RFC 1918)", row(r, "Type")); assertEquals(24, r.prefix)
        assertEquals("11000000.10101000.00000001.00001010", r.binary[0].value)
    }
    @Test fun ipv4NetmaskAndEdges() {
        assertEquals(8, IpCalc.calc("10.1.2.3/255.0.0.0").prefix)
        val r31 = IpCalc.calc("10.0.0.0/31"); assertEquals("2", row(r31, "Usable hosts"))
        val r32 = IpCalc.calc("8.8.8.8/32"); assertEquals("1", row(r32, "Usable hosts")); assertEquals("Public", row(r32, "Type"))
        val r0 = IpCalc.calc("1.2.3.4/0"); assertEquals("4,294,967,296", row(r0, "Total addresses"))
        assertThrows(Exception::class.java) { IpCalc.calc("300.1.1.1/24") }
        assertThrows(Exception::class.java) { IpCalc.calc("10.0.0.1/255.0.255.0") }
    }
    @Test fun ipv6() {
        val r = IpCalc.calc("2001:db8:0:0:1::5/64")
        assertTrue(r.v6); assertEquals("2001:db8::/64", row(r, "CIDR")); assertEquals("2001:db8::ffff:ffff:ffff:ffff", row(r, "Last address"))
        assertEquals("2001:db8::1:0:0:5", row(r, "Address")); assertEquals("2^64", row(r, "Total addresses")); assertEquals("Global unicast", row(r, "Type"))
        assertEquals("Link-local", row(IpCalc.calc("fe80::1/64"), "Type"))
        assertEquals("256", row(IpCalc.calc("2001:db8::/120"), "Total addresses"))
    }
    @Test fun latencyLevels() { assertEquals(0, latencyLevel(20.0)); assertEquals(1, latencyLevel(120.0)); assertEquals(2, latencyLevel(400.0)); assertEquals(3, latencyLevel(null)) }
    @Test fun latTargetRoundTrip() {
        val t = LatTarget("x", "My Server", "10.0.0.2", ProbeType.TCP, 8080)
        val b = LatTarget.fromJson(t.toJson()); assertEquals(t, b); assertEquals("MY", b.abbr); assertEquals("TCP:8080", b.tag)
        assertEquals(13, LatTargets.DEFAULTS.size); assertEquals("1.1.1.1", LatTargets.DEFAULTS[0].host)
    }
    @Test fun watcherFlipsAndUptime() {
        var t = WatchTarget("1", "Router", "192.168.1.1", ProbeType.ICMP)
        var r = WatchTarget.applyResult(t, 3.0, 1000); assertFalse(r.second); t = r.first
        r = WatchTarget.applyResult(t, null, 2000); assertTrue(r.second); t = r.first; assertEquals(false, t.up); assertEquals(2000, t.since)
        r = WatchTarget.applyResult(t, null, 3000); assertFalse(r.second); t = r.first
        r = WatchTarget.applyResult(t, 4.0, 4000); assertTrue(r.second); t = r.first
        assertEquals(50.0, t.uptime()!!, 0.01)
        val back = WatchTarget.fromJson(t.toJson()); assertEquals(t.history, back.history); assertEquals(true, back.up)
    }
    @Test fun geoPingParse() {
        val req = GeoPing.buildRequest("google.com", listOf("DE", "IR"), 2, 3)
        assertEquals(2, req.getJSONArray("locations").length()); assertEquals("DE", req.getJSONArray("locations").getJSONObject(0).getString("country"))
        val json = """{"id":"a","status":"finished","results":[{"probe":{"country":"DE","city":"Frankfurt","network":"Hetzner","asn":24940},
            "result":{"status":"finished","resolvedAddress":"142.250.1.1","stats":{"min":1.1,"avg":1.5,"max":2.0,"loss":0}}},
            {"probe":{"country":"IR","city":"Tehran","network":"X","asn":1},"result":{"status":"failed","stats":{"min":null,"avg":null,"max":null,"loss":100}}}]}"""
        val (st, res) = GeoPing.parse(json)
        assertEquals("finished", st); assertEquals(2, res.size); assertEquals(1.5, res[0].avg!!, 0.001); assertNull(res[1].avg); assertEquals(100.0, res[1].loss!!, 0.01)
    }
    @Test fun castRangeAndMeta() {
        assertNull(CastMedia.parseRange(null, 1000))
        assertEquals(0L to 999L, CastMedia.parseRange("bytes=0-", 1000))
        assertEquals(500L to 599L, CastMedia.parseRange("bytes=500-599", 1000))
        assertEquals(900L to 999L, CastMedia.parseRange("bytes=-100", 1000))
        assertEquals(990L to 999L, CastMedia.parseRange("bytes=990-5000", 1000))
        assertThrows(IllegalArgumentException::class.java) { CastMedia.parseRange("bytes=1000-", 1000) }
        assertEquals(MediaKind.VIDEO, CastMedia.kind("a.MKV")); assertEquals("audio/mpeg", CastMedia.mime("x.mp3")); assertEquals(MediaKind.IMAGE, CastMedia.kind("p.jpg")); assertNull(CastMedia.kind("a.txt"))
        val d = CastMedia.didl("A & B.mp4", "http://1.2.3.4:8899/m/x/A%20%26%20B.mp4", "video/mp4", MediaKind.VIDEO, 1234)
        assertTrue(d.contains("<upnp:class>object.item.videoItem</upnp:class>")); assertTrue(d.contains("A &amp; B.mp4")); assertTrue(d.contains("size=\"1234\""))
        assertTrue(d.contains("http-get:*:video/mp4:DLNA.ORG_OP=01"))
        assertEquals("1:02:03", CastMedia.hms(3723)); assertEquals(3723L, CastMedia.parseHms("01:02:03.000")); assertNull(CastMedia.parseHms("NOT_IMPLEMENTED"))
    }
}
