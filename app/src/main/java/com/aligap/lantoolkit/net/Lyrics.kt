package com.aligap.lantoolkit.net

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

// ---------------------------------------------------------------- LRC parsing

data class LrcWord(val timeMs: Long, val text: String)
data class LrcLine(val timeMs: Long, val text: String, val words: List<LrcWord> = emptyList())
data class LyricsDoc(val lines: List<LrcLine>, val synced: Boolean, val meta: Map<String, String> = emptyMap(), val source: String = "") {
    val isEmpty get() = lines.isEmpty()
    /** Index of the line playing at [posMs] (last line whose time <= pos), or -1 before the first line. */
    fun indexAt(posMs: Long): Int {
        if (!synced || lines.isEmpty()) return -1
        var lo = 0; var hi = lines.lastIndex; var ans = -1
        while (lo <= hi) { val m = (lo + hi) ushr 1; if (lines[m].timeMs <= posMs) { ans = m; lo = m + 1 } else hi = m - 1 }
        return ans
    }
}

object Lrc {
    // [mm:ss], [mm:ss.x], [mm:ss.xx], [mm:ss.xxx], [mm:ss:xx], [h:mm:ss.xx]
    private val TIME = Regex("""\[(\d{1,3}(?::\d{1,2})?):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val WORD = Regex("""<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private val META = Regex("""^\[([a-zA-Z#]+):(.*)]\s*$""")

    private fun ms(minPart: String, sec: String, frac: String?): Long {
        val mp = minPart.split(':').map { it.toLong() }
        val minutes = if (mp.size == 2) mp[0] * 60 + mp[1] else mp[0]
        val f = when (frac?.length) { null, 0 -> 0L; 1 -> frac.toLong() * 100; 2 -> frac.toLong() * 10; else -> frac.take(3).toLong() }
        return (minutes * 60 + sec.toLong()) * 1000 + f
    }

    /** True when the text has at least one line starting with an LRC timestamp. */
    fun hasTimestamps(text: String) = text.lineSequence().any { TIME.find(it.trimStart())?.range?.first == 0 }

    fun parse(text: String, source: String = ""): LyricsDoc {
        val clean = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        if (!hasTimestamps(clean)) {
            val plain = clean.lines().map { it.trimEnd() }.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
            return LyricsDoc(plain.map { LrcLine(-1, it) }, false, emptyMap(), source)
        }
        val meta = LinkedHashMap<String, String>()
        val out = ArrayList<LrcLine>()
        for (raw in clean.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val stamps = ArrayList<Long>(); var rest = line
            while (true) {
                val m = TIME.find(rest) ?: break
                if (m.range.first != 0) break
                stamps += ms(m.groupValues[1], m.groupValues[2], m.groupValues[3].ifEmpty { null })
                rest = rest.substring(m.range.last + 1).trimStart()
            }
            if (stamps.isEmpty()) { META.find(line)?.let { meta[it.groupValues[1].lowercase()] = it.groupValues[2].trim() }; continue }
            // enhanced LRC: <mm:ss.xx>word <mm:ss.xx>word
            val words = ArrayList<LrcWord>()
            val wm = WORD.findAll(rest).toList()
            val textOnly: String
            if (wm.isNotEmpty()) {
                for ((i, m) in wm.withIndex()) {
                    val end = if (i + 1 < wm.size) wm[i + 1].range.first else rest.length
                    val w = rest.substring(m.range.last + 1, end)
                    if (w.isNotEmpty()) words += LrcWord(ms(m.groupValues[1], m.groupValues[2], m.groupValues[3].ifEmpty { null }), w)
                }
                val lead = rest.substring(0, wm.first().range.first)
                textOnly = (lead + words.joinToString("") { it.text }).replace(Regex("\\s+"), " ").trim()
            } else textOnly = rest
            stamps.forEach { t -> out += LrcLine(t, textOnly, words.map { w -> w.copy(timeMs = w.timeMs - stamps[0] + t) }) }
        }
        // [offset:+/-ms] — positive offset shifts lyrics earlier (LRC convention)
        val offset = meta["offset"]?.trim()?.removePrefix("+")?.toLongOrNull() ?: 0L
        val lines = out.map { l -> if (offset == 0L) l else l.copy(timeMs = (l.timeMs - offset).coerceAtLeast(0), words = l.words.map { it.copy(timeMs = (it.timeMs - offset).coerceAtLeast(0)) }) }
            .sortedBy { it.timeMs }
        return LyricsDoc(lines, true, meta, source)
    }

    /** ID3 SYLT payload → (ms, text) pairs; same rules MusicTagFixer uses (encodings 0–3, optional BOMs, leftover description 00). */
    fun parseSylt(data: ByteArray, encoding: Int = 1): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>(); var i = 0
        if (data.isNotEmpty() && data[0] == 0.toByte() && encoding != 0 && encoding != 3 && data.size >= 2 &&
            (data[1] != 0.toByte() || (data.size >= 3 && (data[1] == 0xFF.toByte() || data[1] == 0xFE.toByte())))) i = 1
        fun ts(): Long? { if (i + 4 > data.size) return null
            val v = ((data[i].toLong() and 0xFF) shl 24) or ((data[i + 1].toLong() and 0xFF) shl 16) or ((data[i + 2].toLong() and 0xFF) shl 8) or (data[i + 3].toLong() and 0xFF)
            i += 4; return v }
        if (encoding == 1 || encoding == 2) {
            while (i < data.size) {
                var be = encoding == 2
                if (i + 1 < data.size) { if (data[i] == 0xFF.toByte() && data[i + 1] == 0xFE.toByte()) { be = false; i += 2 } else if (data[i] == 0xFE.toByte() && data[i + 1] == 0xFF.toByte()) { be = true; i += 2 } }
                val start = i
                while (i + 1 < data.size && !(data[i] == 0.toByte() && data[i + 1] == 0.toByte())) i += 2
                if (i + 1 >= data.size && i < data.size) break
                val text = String(data.copyOfRange(start, i), if (be) Charsets.UTF_16BE else Charsets.UTF_16LE).trim(); i += 2
                val t = ts() ?: break; out += t to text
            }
        } else {
            val cs = if (encoding == 3) Charsets.UTF_8 else Charsets.ISO_8859_1
            while (i < data.size) {
                val start = i; while (i < data.size && data[i] != 0.toByte()) i++
                val text = String(data.copyOfRange(start, i), cs).trim(); if (i < data.size) i++
                val t = ts() ?: break; out += t to text
            }
        }
        return out
    }

    /** Text decoding for sidecar .lrc files: BOMs, then strict UTF-8, then Windows-1256 (Persian/Arabic), then Latin-1. */
    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        // UTF-16 without BOM: many zero bytes
        val zeros = bytes.take(400).count { it == 0.toByte() }
        if (bytes.size > 8 && zeros > bytes.take(400).size / 4) return String(bytes, if (bytes[0] == 0.toByte()) Charsets.UTF_16BE else Charsets.UTF_16LE)
        try { return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString() }
        catch (_: CharacterCodingException) {}
        return runCatching { String(bytes, Charset.forName("windows-1256")) }.getOrElse { String(bytes, Charsets.ISO_8859_1) }
    }
}

// ---------------------------------------------------------------- tags (jaudiotagger, read the way MusicTagFixer writes them)

data class TrackTags(val title: String?, val artist: String?, val album: String?, val cover: ByteArray?, val lyrics: LyricsDoc?)

object MusicTags {
    init {
        runCatching { org.jaudiotagger.tag.TagOptionSingleton.getInstance().isAndroid = true }
        java.util.logging.Logger.getLogger("org.jaudiotagger").level = java.util.logging.Level.OFF
    }

    /**
     * Title/artist/album/cover and lyrics. Lyrics order: embedded lyrics field (ID3 USLT, Vorbis/FLAC LYRICS or
     * UNSYNCEDLYRICS, MP4 ©lyr) — treated as synced when it holds LRC timestamps; then ID3 SYLT; then the field as
     * plain text; then a sidecar .lrc / .txt next to the file.
     */
    fun read(file: File): TrackTags {
        var title: String? = null; var artist: String? = null; var album: String? = null; var cover: ByteArray? = null
        var field: String? = null; var sylt: List<Pair<Long, String>>? = null
        runCatching {
            val audio = org.jaudiotagger.audio.AudioFileIO.read(file)
            val tag = if (audio is org.jaudiotagger.audio.mp3.MP3File) (audio.iD3v2Tag ?: audio.tag) else audio.tag
            fun f(k: org.jaudiotagger.tag.FieldKey) = runCatching { tag?.getFirst(k) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            title = f(org.jaudiotagger.tag.FieldKey.TITLE); artist = f(org.jaudiotagger.tag.FieldKey.ARTIST); album = f(org.jaudiotagger.tag.FieldKey.ALBUM)
            cover = runCatching { tag?.firstArtwork?.binaryData }.getOrNull()
            field = f(org.jaudiotagger.tag.FieldKey.LYRICS)
            if (field == null) {
                val vc = when (tag) { is org.jaudiotagger.tag.flac.FlacTag -> tag.vorbisCommentTag; is org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag -> tag; else -> null }
                field = vc?.let { v -> listOf("UNSYNCEDLYRICS", "LYRICS", "UNSYNCED LYRICS").firstNotNullOfOrNull { k -> runCatching { v.getFirst(k) }.getOrNull()?.takeIf { it.isNotBlank() } } }
            }
            if (audio is org.jaudiotagger.audio.mp3.MP3File) {
                val id3 = audio.iD3v2Tag
                val frames = runCatching { id3?.getFrame("SYLT") }.getOrNull()
                val list = when (frames) { is List<*> -> frames; null -> emptyList<Any>(); else -> listOf(frames) }
                list.filterIsInstance<org.jaudiotagger.tag.id3.AbstractID3v2Frame>().firstNotNullOfOrNull { it.body as? org.jaudiotagger.tag.id3.framebody.FrameBodySYLT }?.let { b ->
                    val enc = runCatching { b.textEncoding.toInt() }.getOrDefault(1)
                    sylt = Lrc.parseSylt(b.lyrics, enc).filter { it.second.isNotEmpty() }.takeIf { it.isNotEmpty() }
                }
            }
        }
        val doc = when {
            field != null && Lrc.hasTimestamps(field!!) -> Lrc.parse(field!!, "embedded LRC")
            sylt != null -> LyricsDoc(sylt!!.sortedBy { it.first }.map { LrcLine(it.first, it.second) }, true, emptyMap(), "ID3 SYLT")
            else -> sidecar(file) ?: field?.let { Lrc.parse(it, "embedded") }
        }
        return TrackTags(title, artist, album, cover, doc?.takeIf { !it.isEmpty })
    }

    fun sidecar(file: File): LyricsDoc? {
        val base = file.path.substringBeforeLast('.')
        for (ext in listOf("lrc", "LRC", "txt")) {
            val f = File("$base.$ext")
            if (f.isFile && f.length() in 1..2_000_000) return runCatching { Lrc.parse(Lrc.decode(f.readBytes()), ".$ext file") }.getOrNull()
        }
        return null
    }
}
