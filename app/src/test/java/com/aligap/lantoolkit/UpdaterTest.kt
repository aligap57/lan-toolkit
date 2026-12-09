package com.aligap.lantoolkit

import com.aligap.lantoolkit.data.Updater
import org.junit.Assert.*
import org.junit.Test

class UpdaterTest {
    @Test fun versionCompare() {
        assertTrue(Updater.isNewer("v1.3.0", "1.2.3"))
        assertTrue(Updater.isNewer("1.2.10", "1.2.9"))
        assertTrue(Updater.isNewer("v2.0", "1.9.9"))
        assertFalse(Updater.isNewer("v1.3.0", "1.3.0"))
        assertFalse(Updater.isNewer("1.2.3", "1.3.0"))
        assertFalse(Updater.isNewer("garbage", "1.0.0"))
        assertEquals(listOf(1, 2, 3), Updater.parseVersion("v1.2.3-beta"))
    }

    private val body = """
        ## Features
        - Network scanner

        ## Fixes
        - Player controls position fixed

        ---

        <div dir="rtl">

        ## امکانات
        - اسکن شبکه

        ## اصلاحات
        - رفع جایگاه دکمه‌های پلیر

        </div>
    """.trimIndent()

    @Test fun notesSections() {
        val en = Updater.notesFor(body, false)
        assertTrue(en.contains("Player controls position fixed")); assertFalse(en.contains("اسکن")); assertFalse(en.contains("div"))
        val fa = Updater.notesFor(body, true)
        assertTrue(fa.contains("رفع جایگاه")); assertFalse(fa.contains("Network scanner")); assertFalse(fa.contains("div"))
        assertEquals("only english", Updater.notesFor("only english", true))
    }

    @Test fun parseRelease() {
        val json = """{"tag_name":"v1.3.0","body":"x","assets":[{"name":"notes.txt","browser_download_url":"https://e/n","size":1},{"name":"LAN-Toolkit-1.3.0.apk","browser_download_url":"https://e/a.apk","size":123}]}"""
        val r = Updater.parseRelease(json)!!
        assertEquals("v1.3.0", r.tag); assertEquals("https://e/a.apk", r.apkUrl); assertEquals(123L, r.apkSize)
        assertNull(Updater.parseRelease("{}")); assertNull(Updater.parseRelease("not json"))
    }
    @Test fun realLatestReleaseNotes() {
        val json = javaClass.classLoader!!.getResource("latest_release_1.3.1.json")!!.readText()
        val r = Updater.parseRelease(json)!!
        assertEquals("v1.3.1", r.tag)
        assertTrue(r.body.isNotBlank())
        for (fa in listOf(false, true)) {
            val n = Updater.notesFor(r.body, fa)
            assertTrue("notes empty fa=$fa", n.isNotBlank())
            val bullets = n.lines().count { it.trimStart().startsWith("- ") }
            assertTrue("bullets fa=$fa: $bullets", bullets >= 10)
            assertFalse(n.contains("<div")); assertFalse(n.contains("---"))
        }
        assertTrue(Updater.notesFor(r.body, false).contains("## Fixes"))
        assertTrue(Updater.notesFor(r.body, true).contains("## اصلاحات"))
    }
}
