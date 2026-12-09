package com.aligap.lantoolkit

import com.aligap.lantoolkit.net.AirPlayMirrorSender
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class AirPlayMirrorTest {
    @Test fun annexBSplit() {
        val b = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 9, 9, 0)
        val n = AirPlayMirrorSender.splitAnnexB(b)
        assertEquals(3, n.size); assertEquals(0x67, n[0][0].toInt()); assertEquals(0x68, n[1][0].toInt()); assertArrayEquals(byteArrayOf(0x65, 9, 9), n[2])
    }

    @Test fun avcCLayout() {
        val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F, 1, 2); val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C)
        val a = AirPlayMirrorSender.avcC(sps, pps)
        // UxPlay reads sps_size at offset 6 and pps_size at sps_size + 9
        assertEquals(sps.size, ((a[6].toInt() and 0xFF) shl 8) or (a[7].toInt() and 0xFF))
        assertEquals(pps.size, ((a[sps.size + 9].toInt() and 0xFF) shl 8) or (a[sps.size + 10].toInt() and 0xFF))
        assertEquals(0x42, a[1].toInt())
    }

    @Test fun headerLayout() {
        val h = AirPlayMirrorSender.header(0, 0x10, 0, 0, 1234, 0x0102030405060708L)
        assertEquals(128, h.size); assertEquals(1234, (h[0].toInt() and 0xFF) or ((h[1].toInt() and 0xFF) shl 8))
        assertEquals(0x10, h[5].toInt()); assertEquals(0x08, h[8].toInt())
    }

    @Test fun ctrIsContinuousAcrossFrames() {
        val (k, iv) = AirPlayMirrorSender.streamKeys(AirPlayMirrorSender.AES_KEY, 42L)
        assertEquals(16, k.size); assertEquals(16, iv.size)
        val data = ByteArray(1000) { it.toByte() }
        val one = Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv)) }.doFinal(data)
        val c = Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv)) }
        val split = c.update(data, 0, 333) + c.update(data, 333, 667)
        assertArrayEquals(one, split)
    }

    /** Live end-to-end test against a real UxPlay receiver: AIRPLAY_TEST_HOST=127.0.0.1 AIRPLAY_TEST_H264=/tmp/test.h264 */
    @Test fun liveMirrorToUxPlay() {
        val host = System.getenv("AIRPLAY_TEST_HOST"); val file = System.getenv("AIRPLAY_TEST_H264")
        Assume.assumeTrue(host != null && file != null)
        val log = ArrayList<String>()
        val s = AirPlayMirrorSender(host!!, (System.getenv("AIRPLAY_TEST_PORT") ?: "7000").toInt()) { println("LOG $it"); log += it }
        s.start()
        val nals = AirPlayMirrorSender.splitAnnexB(File(file!!).readBytes())
        val sps = nals.first { (it[0].toInt() and 0x1f) == 7 }; val pps = nals.first { (it[0].toInt() and 0x1f) == 8 }
        s.sendCodec(sps, pps, 1280, 720)
        var frames = 0
        for (n in nals) {
            val t = n[0].toInt() and 0x1f
            if (t == 1 || t == 5) { s.sendFrame(listOf(n), t == 5); frames++; Thread.sleep(33) }
        }
        Thread.sleep(2500)
        s.stop()
        println("sent $frames frames")
        assertTrue(frames > 0)
        assertTrue(log.any { it.startsWith("SETUP") && it.endsWith("200") })
    }
}
