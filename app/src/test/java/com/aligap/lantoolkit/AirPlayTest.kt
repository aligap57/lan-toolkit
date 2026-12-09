package com.aligap.lantoolkit

import com.aligap.lantoolkit.net.AirPlayTxt
import com.aligap.lantoolkit.net.Plist
import org.junit.Assert.*
import org.junit.Test

class AirPlayTest {
    @Test fun featuresTwoWords() {
        val f = AirPlayTxt.parseFeatures("0x5A7FFFF7,0x1E")
        assertEquals(0x5A7FFFF7L or (0x1EL shl 32), f)
        assertTrue(AirPlayTxt.bit(f, 0)) // video
        assertTrue(AirPlayTxt.bit(f, 1)) // photo
        assertFalse(AirPlayTxt.bit(f, 3))
    }

    @Test fun featuresSingleAndBad() {
        assertEquals(0x77L, AirPlayTxt.parseFeatures("0x77"))
        assertEquals(119L, AirPlayTxt.parseFeatures("119"))
        assertEquals(0L, AirPlayTxt.parseFeatures("zz"))
        assertEquals(0L, AirPlayTxt.parseFeatures(null))
    }

    @Test fun deviceFromTxt() {
        // TXT typical of UxPlay-based receivers
        val txt = AirPlayTxt.map(listOf("deviceid=AA:BB:CC:DD:EE:FF", "features=0x5A7FFEE6", "flags=0x4", "model=AppleTV3,2", "srcvers=220.68", "pk=abcd", "vv=2", "junk"))
        val d = AirPlayTxt.device("Mirror", "192.168.1.5", 7000, txt)
        assertEquals("AppleTV3,2", d.model); assertEquals("AA:BB:CC:DD:EE:FF", d.deviceId)
        assertFalse(d.video) // bit0 clear in 0x...E6
        assertTrue(d.photo); assertTrue(d.screen)
        assertFalse(d.pinRequired); assertTrue(d.hasPk)
        val pin = AirPlayTxt.device("x", "1.1.1.1", 7000, AirPlayTxt.map(listOf("flags=0x8")))
        assertTrue(pin.pinRequired)
    }

    @Test fun binaryPlistRoundTrip() {
        val b = Plist.binary(linkedMapOf("Content-Location" to "http://192.168.1.2:8080/m/abc/f%C3%A9.mp4", "Start-Position" to 0.25, "rate" to 1, "on" to true, "name" to "فیلم"))
        assertEquals("bplist00", String(b, 0, 8, Charsets.US_ASCII))
        val m = Plist.parse(b)
        assertEquals("http://192.168.1.2:8080/m/abc/f%C3%A9.mp4", m["Content-Location"])
        assertEquals(0.25, m["Start-Position"] as Double, 1e-9)
        assertEquals(1L, m["rate"]); assertEquals(true, m["on"]); assertEquals("فیلم", m["name"])
    }

    @Test fun longStringPlist() {
        val url = "http://h/" + "a".repeat(300)
        assertEquals(url, Plist.parse(Plist.binary(mapOf("Content-Location" to url)))["Content-Location"])
    }

    @Test fun xmlPlaybackInfo() {
        val xml = """<?xml version="1.0"?><plist version="1.0"><dict><key>duration</key><real>120.5</real><key>loadedTimeRanges</key><array><dict><key>duration</key><real>9</real></dict></array>
            <key>position</key><real>33.25</real><key>rate</key><real>1</real><key>readyToPlay</key><true/></dict></plist>"""
        val m = Plist.parse(xml.toByteArray())
        assertEquals(120.5, m["duration"] as Double, 1e-9); assertEquals(33.25, m["position"] as Double, 1e-9)
        assertEquals(true, m["readyToPlay"])
    }

    @Test fun textScrubInfo() {
        val m = Plist.parse("duration: 83.124794\nposition: 14.467000".toByteArray())
        assertEquals(83.124794, m["duration"] as Double, 1e-6)
    }
}
