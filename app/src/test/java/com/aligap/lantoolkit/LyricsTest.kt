package com.aligap.lantoolkit

import com.aligap.lantoolkit.net.Lrc
import org.junit.Assert.*
import org.junit.Test

class LyricsTest {
    @Test fun parsesLrc() {
        val d = Lrc.parse("[ti:Song]\n[ar:Artist]\n[offset:+500]\n[00:12.34][01:02.5]سلام دنیا\n[00:05.123]First\nnot a line\n[1:00:01]Hour")
        assertTrue(d.synced); assertEquals("Song", d.meta["ti"]); assertEquals(4, d.lines.size)
        assertEquals(4623L, d.lines[0].timeMs); assertEquals("First", d.lines[0].text)
        assertEquals(11840L, d.lines[1].timeMs); assertEquals("سلام دنیا", d.lines[1].text)
        assertEquals(62000L, d.lines[2].timeMs)
        assertEquals(3601000L - 500, d.lines[3].timeMs)
        assertEquals(1, d.indexAt(12000)); assertEquals(-1, d.indexAt(1000))
    }
    @Test fun enhancedAndPlain() {
        val d = Lrc.parse("[00:10.00]<00:10.00>Hello <00:10.50>big <00:11.00>world")
        assertEquals("Hello big world", d.lines[0].text); assertEquals(3, d.lines[0].words.size); assertEquals(10500L, d.lines[0].words[1].timeMs)
        val p = Lrc.parse("\nline one\nline two\n")
        assertFalse(p.synced); assertEquals(listOf("line one", "line two"), p.lines.map { it.text })
        assertFalse(Lrc.hasTimestamps("no [00:01.00] at start"))
    }
    @Test fun decodesAndSylt() {
        assertEquals("سلام", Lrc.decode("سلام".toByteArray(charset("windows-1256"))))
        assertEquals("héllo", Lrc.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "héllo".toByteArray()))
        // UTF-8 SYLT: "Hi\0" + 1000 ms, "Yo\0" + 2500 ms
        val b = "Hi".toByteArray() + byteArrayOf(0, 0, 0, 0x03, 0xE8.toByte()) + "Yo".toByteArray() + byteArrayOf(0, 0, 0, 0x09, 0xC4.toByte())
        assertEquals(listOf(1000L to "Hi", 2500L to "Yo"), Lrc.parseSylt(b, 3))
    }
}
