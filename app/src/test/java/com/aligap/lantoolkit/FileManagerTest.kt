package com.aligap.lantoolkit

import com.aligap.lantoolkit.data.Archive
import com.aligap.lantoolkit.data.Conflict
import com.aligap.lantoolkit.data.TState
import com.aligap.lantoolkit.data.TransferJob
import com.aligap.lantoolkit.data.Transfers
import com.aligap.lantoolkit.net.ConnSpec
import com.aligap.lantoolkit.net.FsOps
import com.aligap.lantoolkit.net.LocalFs
import com.aligap.lantoolkit.screens.globToRegex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class FileManagerTest {
    private fun tmp() = Files.createTempDirectory("fm").toFile()
    private fun spec(root: File) = ConnSpec("LOCAL", root.absolutePath)
    private fun rfile(fs: LocalFs, f: File) = fs.list(f.parent).first { it.name == f.name }

    @Test fun uniqueNames() {
        assertEquals("a.txt", FsOps.uniqueName("a.txt", setOf("b.txt")))
        assertEquals("a (1).txt", FsOps.uniqueName("a.txt", setOf("a.txt")))
        assertEquals("a (2).txt", FsOps.uniqueName("a.txt", setOf("a.txt", "a (1).txt")))
        assertEquals("folder (1)", FsOps.uniqueName("folder", setOf("folder")))
    }

    @Test fun glob() {
        assertTrue(globToRegex("IMG_*.jpg").matches("img_001.JPG"))
        assertFalse(globToRegex("*.jpg").matches("a.jpeg"))
        assertTrue(globToRegex("a?c.txt").matches("abc.txt"))
        assertFalse(globToRegex("a.c").matches("abc"))
    }

    @Test fun copyFolderWithConflicts() {
        val root = tmp(); val src = File(root, "src").apply { mkdirs() }; val dst = File(root, "dst").apply { mkdirs() }
        File(src, "d/sub").mkdirs(); File(src, "d/sub/x.bin").writeBytes(ByteArray(300_000) { it.toByte() }); File(src, "d/y.txt").writeText("hello")
        File(src, "f.txt").writeText("new"); File(dst, "f.txt").writeText("old")
        val fs = LocalFs(root.absolutePath)
        val items = listOf(rfile(fs, File(src, "d")), rfile(fs, File(src, "f.txt")))
        fun run(policy: Conflict, move: Boolean = false): TransferJob {
            val j = TransferJob(1, move, spec(root), items, spec(root), dst.absolutePath, policy)
            Transfers.runWith(j) { LocalFs(it.host) }; return j
        }
        val j1 = run(Conflict.RENAME)
        assertEquals(TState.DONE, j1.progress.value.state)
        assertEquals(300_005L, j1.progress.value.total - 3)  // 300000 + "hello" + "new"
        assertEquals("old", File(dst, "f.txt").readText()); assertEquals("new", File(dst, "f (1).txt").readText())
        assertEquals(300_000L, File(dst, "d/sub/x.bin").length())
        val j2 = run(Conflict.SKIP); assertEquals(0, j2.progress.value.files)
        run(Conflict.OVERWRITE); assertEquals("new", File(dst, "f.txt").readText())
    }

    @Test fun moveSameFsRenames() {
        val root = tmp(); val a = File(root, "a").apply { mkdirs() }; val b = File(root, "b").apply { mkdirs() }
        File(a, "m.txt").writeText("m")
        val fs = LocalFs(root.absolutePath)
        val j = TransferJob(2, true, spec(root), listOf(rfile(fs, File(a, "m.txt"))), spec(root), b.absolutePath, Conflict.RENAME)
        Transfers.runWith(j) { LocalFs(it.host) }
        assertEquals(TState.DONE, j.progress.value.state)
        assertFalse(File(a, "m.txt").exists()); assertEquals("m", File(b, "m.txt").readText())
    }

    @Test fun cancelStopsTransfer() {
        val root = tmp(); File(root, "big.bin").writeBytes(ByteArray(2_000_000)); val out = File(root, "out").apply { mkdirs() }
        val fs = LocalFs(root.absolutePath)
        val j = TransferJob(3, false, spec(root), listOf(rfile(fs, File(root, "big.bin"))), spec(root), out.absolutePath, Conflict.RENAME)
        j.cancelled = true
        Transfers.runWith(j) { LocalFs(it.host) }
        assertEquals(TState.CANCELLED, j.progress.value.state)
    }

    @Test fun zipRoundTrip() {
        val root = tmp(); val d = File(root, "docs/inner").apply { mkdirs() }
        File(d, "a.txt").writeText("alpha"); File(root, "docs/b.txt").writeText("beta")
        val zip = File(root, "docs.zip"); Archive.zip(listOf(File(root, "docs")), zip)
        val out = File(root, "x"); assertEquals(2, Archive.extract(zip, out))
        assertEquals("alpha", File(out, "docs/inner/a.txt").readText()); assertEquals("beta", File(out, "docs/b.txt").readText())
    }

    private fun tarEntry(o: ByteArrayOutputStream, name: String, data: ByteArray) {
        val h = ByteArray(512)
        fun put(off: Int, s: String) = s.toByteArray().copyInto(h, off)
        put(0, name); put(100, "0000644\u0000"); put(108, "0000000\u0000"); put(116, "0000000\u0000")
        put(124, "%011o\u0000".format(data.size)); put(136, "00000000000\u0000"); h[156] = '0'.code.toByte(); put(257, "ustar\u000000")
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        put(148, "%06o\u0000 ".format(h.sumOf { it.toInt() and 0xff }))
        o.write(h); o.write(data); o.write(ByteArray(((data.size + 511) / 512 * 512) - data.size))
    }

    @Test fun tarGzExtract() {
        val root = tmp(); val raw = ByteArrayOutputStream()
        tarEntry(raw, "t/one.txt", "one".toByteArray()); tarEntry(raw, "t/two.txt", ByteArray(1000) { 7 }); raw.write(ByteArray(1024))
        val tgz = File(root, "t.tar.gz"); GZIPOutputStream(tgz.outputStream()).use { it.write(raw.toByteArray()) }
        val out = File(root, "o"); assertEquals(2, Archive.extract(tgz, out))
        assertEquals("one", File(out, "t/one.txt").readText()); assertEquals(1000L, File(out, "t/two.txt").length())
    }

    @Test fun zipSlipBlocked() {
        val root = tmp(); val zip = File(root, "evil.zip")
        java.util.zip.ZipOutputStream(zip.outputStream()).use { it.putNextEntry(java.util.zip.ZipEntry("../evil.txt")); it.write(1); it.closeEntry() }
        assertTrue(runCatching { Archive.extract(zip, File(root, "o")) }.isFailure)
        assertFalse(File(root, "evil.txt").exists())
    }
}
