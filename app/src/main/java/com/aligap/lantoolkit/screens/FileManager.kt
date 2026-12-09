@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package com.aligap.lantoolkit.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.data.*
import com.aligap.lantoolkit.net.*
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------------------------------------------------------------- model

enum class FmView(val icon: Boolean) { LARGE_ICON(true), MEDIUM_ICON(true), SMALL_ICON(true), LARGE_LIST(false), MEDIUM_LIST(false), SMALL_LIST(false), LARGE_DETAIL(false), MEDIUM_DETAIL(false), SMALL_DETAIL(false);
    val detail get() = name.endsWith("DETAIL") }
private fun parseView(s: String, d: FmView) = runCatching { FmView.valueOf(s) }.getOrDefault(d)

enum class FmSort(val label: Int) { NAME(R.string.fm_sort_name), SIZE(R.string.fm_sort_size), DATE(R.string.fm_sort_date), TYPE(R.string.fm_sort_type) }

data class Clip(val spec: ConnSpec, val items: List<RFile>, val move: Boolean, val from: String, val label: String)

/** Survives leaving the screen so you can copy, go elsewhere, come back and paste. */
object FmClipboard { var clip by mutableStateOf<Clip?>(null) }

private val TEXT_EXT = setOf("txt", "md", "log", "json", "xml", "kt", "kts", "java", "py", "sh", "bat", "ps1", "conf", "cfg", "ini", "csv", "tsv", "html", "htm", "css",
    "js", "ts", "yaml", "yml", "properties", "gradle", "c", "h", "cpp", "hpp", "cs", "go", "rs", "php", "rb", "sql", "toml", "srt", "vtt", "m3u", "m3u8", "nfo", "env", "gitignore")
fun isTextFile(name: String) = name.substringAfterLast('.', "").lowercase() in TEXT_EXT || mimeOf(name).startsWith("text/")
fun isImage(name: String) = mimeOf(name).startsWith("image/")
fun isMedia(name: String) = mimeOf(name).let { it.startsWith("video/") || it.startsWith("audio/") } || name.lowercase().endsWith(".mkv")

/** One global view mode + sort for both panes (Phone and Remote, every protocol). */
object FmViewPrefs {
    var view by mutableStateOf(FmView.MEDIUM_LIST)
    var sort by mutableStateOf(FmSort.NAME)
    var asc by mutableStateOf(true)
    private var loaded = false
    fun load(ctx: Context) {
        if (loaded) return; loaded = true
        // migrate 1.1.x per-pane settings: take the Phone pane's values
        val v = Prefs.get(ctx, "fm_view", Prefs.get(ctx, "fm_local_view", ""))
        view = parseView(v, if (Prefs.bool(ctx, "fm_grid", false)) FmView.MEDIUM_ICON else FmView.MEDIUM_LIST)
        sort = runCatching { FmSort.valueOf(Prefs.get(ctx, "fm_sort_g", Prefs.get(ctx, "fm_local_sort", Prefs.get(ctx, "fm_sort", "NAME")))) }.getOrDefault(FmSort.NAME)
        asc = Prefs.bool(ctx, "fm_asc_g", Prefs.bool(ctx, "fm_local_asc", Prefs.bool(ctx, "fm_asc", true)))
    }
    fun save(ctx: Context) { Prefs.put(ctx, "fm_view", view.name); Prefs.put(ctx, "fm_sort_g", sort.name); Prefs.putBool(ctx, "fm_asc_g", asc) }
}

class PaneState(private val ctx: Context, private val scope: CoroutineScope, val isLocal: Boolean) {
    var spec by mutableStateOf<ConnSpec?>(null)
    var fs by mutableStateOf<RemoteFs?>(null)
    var path by mutableStateOf("")
    var files by mutableStateOf<List<RFile>>(emptyList())
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var status by mutableStateOf<String?>(null)
    var selection by mutableStateOf<Set<String>>(emptySet())
    var sort: FmSort
        get() = FmViewPrefs.sort
        set(v) { FmViewPrefs.sort = v }
    var asc: Boolean
        get() = FmViewPrefs.asc
        set(v) { FmViewPrefs.asc = v }
    var view: FmView
        get() = FmViewPrefs.view
        set(v) { FmViewPrefs.view = v }
    val grid get() = view.icon
    var showHidden by mutableStateOf(Prefs.bool(ctx, "fm_hidden", false))
    var filter by mutableStateOf("")
    var filtering by mutableStateOf(false)
    var results by mutableStateOf<List<RFile>?>(null)
    var searching by mutableStateOf(false)
    private var searchJob: Job? = null
    val mutex = Mutex()
    // connect form (remote pane)
    var proto by mutableStateOf("SMB"); var host by mutableStateOf(""); var port by mutableStateOf(""); var share by mutableStateOf("")
    var user by mutableStateOf(""); var pass by mutableStateOf(""); var domain by mutableStateOf(""); var tls by mutableStateOf(false); var save by mutableStateOf(true)

    val label: String get() = if (isLocal) ctx.getString(R.string.fm_phone) else spec?.label ?: ctx.getString(R.string.fm_remote)
    val selectedFiles: List<RFile> get() = (results ?: files).filter { it.path in selection }

    fun savePrefs() { FmViewPrefs.save(ctx); Prefs.putBool(ctx, "fm_hidden", showHidden) }

    // detail view: item counts inside folders and (phone) permissions, loaded lazily per visible row,
    // cancellable (dropped when the folder changes), max 4 in parallel, cached per path.
    val childCounts = mutableStateMapOf<String, Int>()
    val localPerms = mutableStateMapOf<String, String>()
    private val infoGate = kotlinx.coroutines.sync.Semaphore(4)
    private val infoJobs = HashMap<String, Job>()
    fun countChildren(f: RFile) {
        val fs = fs ?: return
        val needCount = f.dir && !childCounts.containsKey(f.path)
        val needPerms = isLocal && f.perms.isEmpty() && !localPerms.containsKey(f.path)
        if (!needCount && !needPerms) return
        if (needCount) childCounts[f.path] = -1
        if (needPerms) localPerms[f.path] = ""
        infoJobs[f.path] = scope.launch {
            try {
                infoGate.withPermit {
                    if (isLocal) withContext(Dispatchers.IO) {
                        val jf = java.io.File(f.path)
                        if (needPerms) { val pm = (if (f.dir) "d" else "-") + (if (jf.canRead()) "r" else "-") + if (jf.canWrite()) "w" else "-"; withContext(Dispatchers.Main) { localPerms[f.path] = pm } }
                        if (needCount) { val n = jf.list()?.size ?: -2; withContext(Dispatchers.Main) { childCounts[f.path] = n } }
                    } else if (needCount) {
                        childCounts[f.path] = runCatching { mutex.withLock { withContext(Dispatchers.IO) { fs.list(f.path).size } } }.getOrDefault(-2)
                    }
                }
            } catch (e: CancellationException) { if (childCounts[f.path] == -1) childCounts.remove(f.path); if (localPerms[f.path] == "") localPerms.remove(f.path); throw e }
            finally { infoJobs.remove(f.path) }
        }
    }
    fun permsOf(f: RFile): String = f.perms.ifEmpty { localPerms[f.path] ?: "" }
    private fun cancelInfo() { infoJobs.values.toList().forEach { it.cancel() }; infoJobs.clear() }

    /** Filtered + sorted list for the UI; recomputed off the main thread (see PaneBody) whenever an input changes. */
    var shown by mutableStateOf<List<RFile>>(emptyList())
    private val rootPath by lazy { android.os.Environment.getExternalStorageDirectory().absolutePath.trimEnd('/') }

    fun visible(): List<RFile> = computeVisible(results ?: files, showHidden, filter, sort, asc, path, results != null)

    fun computeVisible(src: List<RFile>, hidden: Boolean, flt: String, sort: FmSort, asc: Boolean, path: String, isResults: Boolean): List<RFile> {
        var l = src
        if (!hidden) l = l.filter { !it.hidden }
        val q = flt.trim()
        if (q.isNotEmpty()) l = l.filter { it.name.contains(q, true) }
        // precomputed sort keys (one lowercase() per file instead of per comparison)
        class K(val f: RFile, val name: String, val ext: String)
        val keyed = l.map { K(it, it.name.lowercase(), it.ext) }
        val c: Comparator<K> = when (sort) {
            FmSort.NAME -> compareBy { it.name }
            FmSort.SIZE -> compareBy<K> { it.f.size }.thenBy { it.name }
            FmSort.DATE -> compareBy<K> { it.f.modified }.thenBy { it.name }
            FmSort.TYPE -> compareBy<K> { it.ext }.thenBy { it.name }
        }
        val sorted = keyed.sortedWith(compareBy<K> { !it.f.dir }.then(if (asc) c else c.reversed())).map { it.f }
        // internal storage root: DCIM, Download, Music pinned on top (ES File Explorer style), whatever the sort
        if (!isLocal || isResults || path.trimEnd('/') != rootPath) return sorted
        val pinned = PINNED_ROOT_FOLDERS.mapNotNull { n -> sorted.firstOrNull { it.dir && it.name == n } }
        return pinned + sorted.filter { f -> pinned.none { it.path == f.path } }
    }

    // previously visited folders, shown instantly while the fresh listing loads in the background
    private val listCache = object : LinkedHashMap<String, List<RFile>>(32, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, List<RFile>>?) = size > 40 }

    /** Runs [block] on IO with this pane's connection (serialised: FTP/SFTP clients aren't thread-safe). */
    fun io(msg: String? = null, block: suspend (RemoteFs) -> Unit) {
        val f = fs ?: return
        scope.launch {
            loading = true; error = null; if (msg != null) status = msg
            // the phone's file system is thread-safe: no need to queue behind other work (e.g. lazy folder counts)
            try { if (f.isLocal) withContext(Dispatchers.IO) { block(f) } else mutex.withLock { withContext(Dispatchers.IO) { block(f) } } }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) { error = (e.message ?: e.javaClass.simpleName).take(300) }
            finally { loading = false; if (msg != null && status == msg) status = null }
        }
    }

    fun connect(s: ConnSpec, startPath: String? = null) {
        scope.launch {
            loading = true; error = null
            try {
                val (f, list, p) = withContext(Dispatchers.IO) {
                    val f = s.connect(ctx)
                    try {
                        val sp = startPath?.takeIf { st -> runCatching { f.list(st) }.isSuccess }
                        val p = sp ?: f.root
                        Triple(f, f.list(p), p)
                    } catch (e: Throwable) { runCatching { f.close() }; throw e }
                }
                val old = fs; if (old != null) Thread { runCatching { old.close() } }.start()
                fs = f; spec = s; path = p; files = list; selection = emptySet(); results = null; filter = ""
                if (!isLocal) FmStore.saveServer(ctx, s)
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { error = (e.message ?: e.javaClass.simpleName).take(300) }
            finally { loading = false }
        }
    }

    private var openJob: Job? = null
    fun open(p: String) {
        val f = fs ?: return
        cancelInfo()
        val cached = synchronized(listCache) { listCache[p] }
        if (cached != null) { files = cached; path = p; selection = emptySet(); results = null; filter = ""; filtering = false }
        openJob?.cancel()
        openJob = scope.launch {
            loading = true; error = null
            try {
                val l = if (f.isLocal) withContext(Dispatchers.IO) { f.list(p) } else mutex.withLock { withContext(Dispatchers.IO) { f.list(p) } }
                synchronized(listCache) { listCache[p] = l }
                if (cached == null || cached != l || path != p) {
                    if (path != p) { selection = emptySet(); results = null; filter = ""; filtering = false }
                    files = l; path = p
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) { error = (e.message ?: e.javaClass.simpleName).take(300) }
            finally { loading = false }
        }
    }
    fun refresh() { if (fs != null && results == null) io { f -> val l = f.list(path); synchronized(listCache) { listCache[path] = l }; withContext(Dispatchers.Main) { files = l; selection = selection.filter { s -> l.any { it.path == s } }.toSet() } } }
    fun up(): Boolean { val p = fs?.parent(path) ?: return false; open(p); return true }
    fun disconnect() { val old = fs; fs = null; spec = null; files = emptyList(); selection = emptySet(); results = null; if (old != null) Thread { runCatching { old.close() } }.start() }
    fun close() { val old = fs; if (old != null) Thread { runCatching { old.close() } }.start() }

    fun search(q: String) {
        val s = spec ?: return; val root = path
        searchJob?.cancel(); results = emptyList(); searching = true
        searchJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val f2 = s.connect(ctx)
                    val found = ArrayList<RFile>(); var last = 0L
                    try { FsOps.search(f2, root, q, { !searching }) { found += it; if (System.currentTimeMillis() - last > 300) { last = System.currentTimeMillis(); results = found.toList() } } }
                    finally { if (!isLocal) runCatching { f2.close() } }
                    results = found.toList()
                }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { error = e.message } finally { searching = false }
        }
    }
    fun stopSearch() { searching = false; searchJob?.cancel(); results = null }

    fun crumbs(): List<Pair<String, String>> {
        val f = fs ?: return emptyList()
        val out = ArrayList<Pair<String, String>>(); var p: String? = path; var n = 0
        while (p != null && n++ < 40) {
            val parent = f.parent(p)
            val name = if (parent == null) (if (isLocal) ctx.getString(R.string.fm_internal) else f.title)
                else java.net.URLDecoder.decode(p.trimEnd('/').substringAfterLast('/').replace("+", "%2B"), "UTF-8")
            out += name to p; p = parent
        }
        return out.reversed()
    }
}

sealed interface FmDialog {
    data class Rename(val p: PaneState, val f: RFile) : FmDialog
    data class Delete(val p: PaneState, val files: List<RFile>) : FmDialog
    data class NewFolder(val p: PaneState) : FmDialog
    data class NewFile(val p: PaneState) : FmDialog
    data class Props(val p: PaneState, val f: RFile) : FmDialog
    data class Pattern(val p: PaneState) : FmDialog
    data class Conflicts(val p: PaneState, val clip: Clip, val count: Int) : FmDialog
    data class Zip(val p: PaneState, val files: List<RFile>) : FmDialog
    data class Extract(val p: PaneState, val f: RFile) : FmDialog
    data class Sort(val p: PaneState) : FmDialog
    data object Storage : FmDialog
    data object Recent : FmDialog
    data object Favorites : FmDialog
    data object SavedDevices : FmDialog
}

class FmController(val ctx: Context, val scope: CoroutineScope) {
    val local = PaneState(ctx.applicationContext, scope, true)
    val remote = PaneState(ctx.applicationContext, scope, false)
    var sheet by mutableStateOf<Pair<PaneState, RFile>?>(null)
    var dialog by mutableStateOf<FmDialog?>(null)
    var viewer by mutableStateOf<Viewer?>(null)
    var cast by mutableStateOf<Pair<List<com.aligap.lantoolkit.net.CastItem>, Int>?>(null)
    /** Set by the File Manager screen: asks for the notification permission (once) before a transfer starts. */
    var notifGate: (((() -> Unit)) -> Unit)? = null
    private fun castItem(p: PaneState, f: RFile) =
        if (p.isLocal) com.aligap.lantoolkit.net.CastItem(f.name, f.size, localPath = f.path) else com.aligap.lantoolkit.net.CastItem(f.name, f.size, spec = p.spec, remote = f)
    /** "Play on device": one file (audio/images queue the folder's same-kind files) or a multi-selection as a queue. */
    fun playOnDevice(p: PaneState, files: List<RFile>) {
        val media = files.filter { !it.dir && com.aligap.lantoolkit.net.CastMedia.isMedia(it.name) }
        if (media.isEmpty()) { toast(ctx, ctx.getString(R.string.cast_no_media)); return }
        if (!p.isLocal && p.spec == null) { toast(ctx, ctx.getString(R.string.cast_no_media)); return }
        if (media.size == 1) {
            val f = media[0]; val k = com.aligap.lantoolkit.net.CastMedia.kind(f.name)
            if (k != com.aligap.lantoolkit.net.MediaKind.VIDEO) {
                val sib = p.visible().filter { !it.dir && com.aligap.lantoolkit.net.CastMedia.kind(it.name) == k }
                val i = sib.indexOfFirst { it.path == f.path }
                if (i >= 0 && sib.size > 1) { cast = sib.map { castItem(p, it) } to i; return }
            }
        }
        cast = media.map { castItem(p, it) } to 0
    }
    var goto by mutableStateOf<Int?>(null)
    fun other(p: PaneState) = if (p === local) remote else local
    private fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)

    fun toClipboard(p: PaneState, files: List<RFile>, move: Boolean) {
        val sp = p.spec ?: return; if (files.isEmpty()) return
        FmClipboard.clip = Clip(sp, files, move, p.path, p.label); p.selection = emptySet()
        toast(ctx, s(if (move) R.string.fm_cut_n else R.string.fm_copied_n, files.size))
    }

    fun paste(target: PaneState, c: Clip? = FmClipboard.clip) {
        c ?: return
        val dst = target.spec ?: return toast(ctx, s(R.string.fm_connect_first))
        if (c.spec == dst && c.items.any { it.dir && (target.path.trimEnd('/') + "/").startsWith(it.path.trimEnd('/') + "/") })
            return toast(ctx, s(R.string.fm_into_itself))
        val names = target.files.map { it.name }.toSet()
        val n = c.items.count { it.name in names }
        if (n == 0) start(target, c, Conflict.RENAME) else dialog = FmDialog.Conflicts(target, c, n)
    }

    fun start(target: PaneState, c: Clip, policy: Conflict) {
        notifGate?.invoke { Transfers.enqueue(ctx, c.move, c.spec, c.items, target.spec!!, target.path, policy) }
            ?: Transfers.enqueue(ctx, c.move, c.spec, c.items, target.spec!!, target.path, policy)
        if (FmClipboard.clip == c) FmClipboard.clip = null   // paste clears the clip (copy and move): the bar goes away and the transfer panel takes over
        target.selection = emptySet()
        toast(ctx, s(R.string.fm_transfer_started))
    }

    fun sendToOther(p: PaneState, files: List<RFile>) {
        val o = other(p); val sp = p.spec ?: return
        if (o.fs == null) { goto = if (o === local) 0 else 1; return toast(ctx, s(R.string.fm_connect_first)) }
        p.selection = emptySet()
        paste(o, Clip(sp, files, false, p.path, p.label))
    }

    fun uriFor(file: File): Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)

    fun openWith(file: File) = runCatching {
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uriFor(file), mimeOf(file.name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), file.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { toast(ctx, it.message ?: "No app") }

    fun shareFiles(files: List<File>) = runCatching {
        val uris = ArrayList(files.map { uriFor(it) })
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).setType(mimeOf(files[0].name)).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        ctx.startActivity(Intent.createChooser(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { toast(ctx, it.message ?: "Share failed") }

    /** Downloads remote files into the cache, then calls [then] on the main thread. */
    fun fetch(p: PaneState, files: List<RFile>, then: (List<File>) -> Unit) = p.io(s(R.string.downloading, files.joinToString { it.name }.take(60))) { fs ->
        val dir = File(ctx.cacheDir, "open").apply { mkdirs() }
        val out = files.filter { !it.dir }.map { f -> File(dir, f.name).also { o -> o.outputStream().use { os -> fs.open(f).use { it.copyTo(os, 256 * 1024) } } } }
        withContext(Dispatchers.Main) { then(out) }
    }

    fun share(p: PaneState, files: List<RFile>) {
        val f = files.filter { !it.dir }; if (f.isEmpty()) return
        if (p.isLocal) shareFiles(f.map { File(it.path) }) else fetch(p, f) { shareFiles(it) }
    }

    fun openFile(p: PaneState, f: RFile, forceWith: Boolean = false) {
        if (f.dir) { p.results = null; p.open(f.path); return }
        val fs = p.fs ?: return
        if (p.isLocal) {
            val file = File(f.path)
            when {
                forceWith -> openWith(file)
                isImage(f.name) -> { val imgs = p.visible().filter { !it.dir && isImage(it.name) }; viewer = Viewer.Images(imgs.map { File(it.path) }, imgs.indexOfFirst { it.path == f.path }.coerceAtLeast(0), imgs.map { it.modified }) }
                mimeOf(f.name).startsWith("audio") -> { val songs = p.visible().filter { !it.dir && mimeOf(it.name).startsWith("audio") }
                    com.aligap.lantoolkit.data.Playback.open(songs.map { File(it.path) }, songs.indexOfFirst { it.path == f.path }.coerceAtLeast(0)) }
                isMedia(f.name) -> viewer = Viewer.Media(Uri.fromFile(file).toString(), f.name)
                isTextFile(f.name) -> viewer = Viewer.Text(file, f.name, null)
                Archive.isArchive(f.name) -> dialog = FmDialog.Extract(p, f)
                else -> openWith(file)
            }
        } else {
            val url = fs.streamUrl(f)
            if (!forceWith && isMedia(f.name) && url != null) { viewer = Viewer.Media(url, f.name); return }
            fetch(p, listOf(f)) { out -> val file = out.firstOrNull() ?: return@fetch
                when {
                    forceWith -> openWith(file)
                    isImage(f.name) -> viewer = Viewer.Images(listOf(file), 0)
                    isMedia(f.name) -> viewer = Viewer.Media(Uri.fromFile(file).toString(), f.name)
                    isTextFile(f.name) -> viewer = Viewer.Text(file, f.name) { saved -> val dir = p.path
                        p.io(s(R.string.uploading, f.name)) { it.upload(dir, f.name, saved.inputStream(), saved.length()); p.refresh() } }
                    else -> openWith(file)
                }
            }
        }
    }

    fun favorite(p: PaneState, path: String, name: String) {
        val sp = p.spec ?: return
        FmStore.addBookmark(ctx, Bookmark(name, sp, path)); toast(ctx, s(R.string.fm_added_fav))
    }

    fun openBookmark(b: Bookmark) {
        dialog = null
        if (b.spec.isLocal) { local.open(b.path); goto = 0 } else { remote.connect(b.spec, b.path); goto = 1 }
    }
}

// ---------------------------------------------------------------- screen

@Composable
fun FileManagerScreen(args: ToolArgs, proto: String? = null) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    FmViewPrefs.load(ctx)
    val c = remember { FmController(ctx, scope) }
    val notifGate = com.aligap.lantoolkit.ui.rememberNotificationGate()
    androidx.compose.runtime.SideEffect { c.notifGate = notifGate }
    val local = c.local; val remote = c.remote
    LaunchedEffect(Unit) {
        local.connect(ConnSpec.local(ctx))
        if (proto != null) { remote.proto = proto }
        args.host?.takeIf { it.isNotBlank() }?.let { remote.host = it }
        // opened from the Devices tab "Saved" section: connect straight to that saved server
        args.extra?.takeIf { it.startsWith("saved:") }?.removePrefix("saved:")?.let { k ->
            val saved = withContext(Dispatchers.IO) { runCatching { FmStore.servers(ctx) }.getOrDefault(emptyList()) }.firstOrNull { serverKeyOf(it) == k }
            if (saved != null) { c.remote.connect(saved); c.goto = 1 }
        }
    }
    DisposableEffect(Unit) { onDispose { local.close(); remote.close() } }
    val fin by Transfers.finished.collectAsState()
    LaunchedEffect(fin) { if (fin > 0) { local.refresh(); remote.refresh() } }

    val pager = rememberPagerState(if (proto != null) 1 else 0) { 2 }
    val wide = LocalConfiguration.current.screenWidthDp >= 700
    var activeWide by remember { mutableIntStateOf(if (proto != null) 1 else 0) }
    val activeIdx = if (wide) activeWide else pager.currentPage
    val active = if (activeIdx == 0) local else remote
    LaunchedEffect(c.goto) { c.goto?.let { if (wide) activeWide = it else pager.animateScrollToPage(it); c.goto = null } }

    BackHandler {
        when {
            active.selection.isNotEmpty() -> active.selection = emptySet()
            active.results != null || active.filtering -> { active.stopSearch(); active.filter = ""; active.filtering = false }
            active.up() -> {}
            !wide && pager.currentPage == 1 && remote.fs == null -> scope.launch { pager.animateScrollToPage(0) }
            else -> nav.back()
        }
    }

    LaunchedEffect(c.viewer) { c.viewer?.let { v -> ViewerOverlay.current = Triple(v, { c.viewer = null }, c) } }
    val jobs by Transfers.jobs.collectAsState()
    ToolScaffold(stringResource(R.string.t_filemanager), nav::back, scroll = false, actions = {
        IconButton({ c.dialog = FmDialog.SavedDevices }) { Icon(Icons.Filled.Dns, stringResource(R.string.fm_saved_devices)) }
        IconButton({ c.dialog = FmDialog.Favorites }) { Icon(Icons.Filled.Star, stringResource(R.string.fm_favorites)) }
        IconButton({ nav.tool("transfers") }) {
            BadgedBox(badge = { val n = jobs.count { it.progress.value.state == TState.RUNNING || it.progress.value.state == TState.QUEUED }; if (n > 0) Badge { Text("$n") } }) {
                Icon(Icons.Filled.SwapVert, stringResource(R.string.fm_transfers))
            }
        }
    }) {
        if (!wide) PaneTabs(pager.currentPage + pager.currentPageOffsetFraction, local.label, remote.label) { scope.launch { pager.animateScrollToPage(it) } }
        if (!wide) FixedPaneControls(c, active)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (wide) Row(Modifier.fillMaxSize()) {
                listOf(local, remote).forEachIndexed { i, p ->
                    Box(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 3.dp).clip(RoundedCornerShape(16.dp))
                        .border(1.dp, if (activeWide == i) Mtf.Accent.copy(alpha = 0.7f) else Color(0xFF222428), RoundedCornerShape(16.dp))
                        .pointerTap { activeWide = i }.padding(6.dp)) { Pane(c, p) }
                }
            } else HorizontalPager(pager, Modifier.fillMaxSize(), pageSpacing = 12.dp) { page ->
                // plain slide/push: pages sit side by side and move together; no overlap, scale or dimming
                Box(Modifier.fillMaxSize()) { Pane(c, if (page == 0) local else remote, showToolbar = false) }
            }
        }
        ClipboardBar(c, active)
        TransferStrip(jobs) { nav.tool("transfers") }
    }

    c.sheet?.let { (p, f) -> FileSheet(c, p, f) }
    c.dialog?.let { FmDialogs(c, it) }
    c.cast?.let { (items, start) -> CastPickerDialog(items, start) { c.cast = null } }
}


private fun Modifier.pointerTap(onTap: () -> Unit) = this.then(Modifier.clickable(interactionSource = null, indication = null, onClick = onTap))

/** Fixed controls above the sliding pages (narrow screens): the active pane's toolbar / selection bar and its search row. */
@Composable
private fun FixedPaneControls(c: FmController, p: PaneState) {
    if (p.fs == null) return
    val visible by remember(p) { derivedStateOf { p.visible() } }
    if (p.selection.isNotEmpty()) SelectionBar(c, p, visible) else PaneToolbar(c, p)
    if (p.filtering || p.results != null) SearchRow(p)
}

@Composable
private fun PaneTabs(pos: Float, left: String, right: String, onTab: (Int) -> Unit) {
    val shape = RoundedCornerShape(50)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 8.dp).height(44.dp).clip(shape).background(CardBrush).metallicBorder(shape)) {
        val w = maxWidth / 2
        Box(Modifier.offset(x = w * pos.coerceIn(0f, 1f)).width(w).fillMaxHeight().padding(3.dp).clip(shape).background(BlueGlossBrush).metallicBorder(shape, 1.dp))
        Row(Modifier.fillMaxSize()) {
            listOf(Icons.Filled.PhoneAndroid to left, Icons.Filled.Dns to right).forEachIndexed { i, (ic, t) ->
                val sel = (pos < 0.5f) == (i == 0)
                Row(Modifier.weight(1f).fillMaxHeight().clickable { onTab(i) }, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(ic, null, Modifier.size(18.dp), tint = if (sel) Color.White else Mtf.Highlight); Gap(6.dp)
                    Text(t, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge, color = if (sel) Color.White else Mtf.Highlight)
                }
            }
        }
    }
}

@Composable
private fun ClipboardBar(c: FmController, target: PaneState) {
    val clip = FmClipboard.clip ?: return
    MetalCard(Modifier.fillMaxWidth().padding(top = 6.dp), padding = 8.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(if (clip.move) Icons.Filled.ContentCut else Icons.Filled.ContentCopy, size = 32.dp); Gap(10.dp)
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (clip.move) R.string.fm_clip_move else R.string.fm_clip_copy, clip.items.size), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                Text(stringResource(R.string.fm_from, clip.label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton({ FmClipboard.clip = null }) { Text(stringResource(R.string.cancel)) }
            MetalButton(stringResource(R.string.fm_paste), { c.paste(target) }, icon = Icons.Filled.ContentPaste, enabled = target.fs != null)
        }
    }
}

@Composable
private fun TransferStrip(jobs: List<TransferJob>, onOpen: () -> Unit) {
    val live = jobs.filter { val st = it.progress.value.state; st == TState.RUNNING || st == TState.QUEUED }
    val j = live.firstOrNull { it.progress.value.state == TState.RUNNING } ?: live.firstOrNull() ?: return
    val p by j.progress.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(16.dp)).background(CardBrush).metallicBorder(RoundedCornerShape(16.dp), 1.dp)
        .clickable { expanded = !expanded }.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (j.move) Icons.Filled.ContentCut else if (j.dst.isLocal) Icons.Filled.Download else Icons.Filled.Upload, null, tint = Mtf.Accent, modifier = Modifier.size(20.dp)); Gap(8.dp)
            Column(Modifier.weight(1f)) {
                Text(p.current.ifBlank { j.title }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.fm_item_of, (p.files + if (p.state == TState.RUNNING && p.files < p.totalFiles) 1 else 0).coerceAtLeast(1), p.totalFiles.coerceAtLeast(j.items.size)) +
                    "  →  " + j.dst.label + (if (live.size > 1) "  ·  +${live.size - 1}" else ""), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text("${(p.fraction * 100).toInt()}%", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Mtf.Accent)
            IconButton({ Transfers.setPaused(j, !p.paused) }, Modifier.size(34.dp), enabled = p.state == TState.RUNNING) {
                Icon(if (p.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, stringResource(if (p.paused) R.string.fm_resume else R.string.fm_pause), Modifier.size(20.dp))
            }
            IconButton({ Transfers.cancel(j) }, Modifier.size(34.dp)) { Icon(Icons.Filled.Close, stringResource(R.string.cancel), Modifier.size(20.dp), tint = Mtf.Danger) }
            Icon(if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess, null, Modifier.size(20.dp), tint = Mtf.Highlight)
        }
        LinearProgressIndicator({ p.fraction }, Modifier.fillMaxWidth().padding(top = 5.dp).height(5.dp).clip(CircleShape), color = if (p.paused) Mtf.Warn else Mtf.Accent, trackColor = Color(0xFF1A1C20))
        Row(Modifier.padding(top = 4.dp)) {
            Text("${fmtBytes(p.done)} / ${fmtBytes(p.total)}", style = MaterialTheme.typography.labelSmall, color = Mtf.Highlight, modifier = Modifier.weight(1f))
            Text(if (p.paused) stringResource(R.string.fm_paused) else if (p.state == TState.QUEUED) stringResource(R.string.fm_queued) else speedEta(p),
                style = MaterialTheme.typography.labelSmall, color = if (p.paused) Mtf.Warn else Mtf.Accent, fontWeight = FontWeight.Bold)
        }
        if (expanded) {
            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = Color(0xFF1C1E22))
            Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) { jobs.reversed().forEach { TransferCard(it) } }
            TextButton(onOpen, Modifier.align(Alignment.End)) { Text(stringResource(R.string.fm_open_transfers), color = Mtf.Accent) }
        }
    }
}

/** Placeholder row in the destination list for the file currently being written there. */
@Composable
private fun IncomingRow(j: TransferJob) {
    val p by j.progress.collectAsState()
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(Mtf.ChipFill.copy(alpha = 0.45f)).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator({ p.curFraction }, Modifier.size(34.dp), color = if (p.paused) Mtf.Warn else Mtf.Accent, strokeWidth = 3.dp, trackColor = Color(0xFF1A1C20))
            Icon(Icons.Filled.Download, null, Modifier.size(16.dp), tint = Color.White)
        }
        Gap(10.dp)
        Column(Modifier.weight(1f)) {
            Text(p.current, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${fmtBytes(p.curDone)} / ${fmtBytes(p.curTotal)}  ·  " + if (p.paused) stringResource(R.string.fm_paused) else "${fmtBytes(p.speed.toLong())}/s",
                style = MaterialTheme.typography.labelSmall, color = Mtf.Highlight)
        }
        Text("${(p.curFraction * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, color = Mtf.Accent)
    }
}

fun speedEta(p: TProgress) = "${fmtBytes(p.speed.toLong())}/s" + (p.etaSec?.let { " · " + fmtDuration(it) } ?: "")
fun fmtDuration(s: Long) = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

// ---------------------------------------------------------------- one pane

@Composable
private fun Pane(c: FmController, p: PaneState, showToolbar: Boolean = true) {
    // Permission banner, toolbar, breadcrumb and list are stacked vertically, in that order.
    Column(Modifier.fillMaxSize()) {
        if (p.isLocal) StorageBanner(c, p)
        if (p.fs == null) { if (p.isLocal) { if (p.loading) Progress(null); ErrorText(p.error) } else ConnectForm(c, p) }
        else Box(Modifier.weight(1f).fillMaxWidth()) { PaneBody(c, p, showToolbar) }
    }
}

@Composable
private fun PaneBody(c: FmController, p: PaneState, showToolbar: Boolean = true) {
    LaunchedEffect(p, p.files, p.results, p.showHidden, p.filter, p.sort, p.asc, p.path) {
        val src = p.results ?: p.files; val h = p.showHidden; val fl = p.filter; val so = p.sort; val a = p.asc; val pa = p.path; val r = p.results != null
        p.shown = withContext(Dispatchers.Default) { p.computeVisible(src, h, fl, so, a, pa, r) }
    }
    val visible = p.shown
    val selMode = p.selection.isNotEmpty()
    var showLoading by remember { mutableStateOf(false) }
    LaunchedEffect(p.loading) { if (p.loading) { delay(150); showLoading = true } else showLoading = false }
    val tjobs by Transfers.jobs.collectAsState()
    var incoming: TransferJob? = null
    tjobs.forEach { j -> key(j.id) {
        val pr by j.progress.collectAsState()
        if (incoming == null && pr.state == TState.RUNNING && pr.curTotal > 0 && pr.current.isNotEmpty() && pr.curDir.trimEnd('/') == p.path.trimEnd('/') &&
            ((p.isLocal && j.dst.isLocal) || (!p.isLocal && j.dst == p.spec))) incoming = j
    } }
    val inc = incoming
    Column(Modifier.fillMaxSize()) {
        if (showToolbar) { if (selMode) SelectionBar(c, p, visible) else PaneToolbar(c, p) }
        if (showToolbar && (p.filtering || p.results != null)) SearchRow(p)
        if (p.results == null) Breadcrumbs(p) else Text(stringResource(R.string.fm_results, visible.size) + if (p.searching) " …" else "",
            style = MaterialTheme.typography.bodySmall, color = Mtf.Accent, modifier = Modifier.padding(vertical = 4.dp))
        if (showLoading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Mtf.Accent, trackColor = Color.Transparent) else Spacer(Modifier.height(2.dp))
        p.status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        ErrorText(p.error)
        Box(Modifier.weight(1f)) {
            if (visible.isEmpty() && !p.loading && (p.results ?: p.files).none { p.showHidden || !it.hidden } ) Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(Icons.Filled.FolderOpen, null, Modifier.size(56.dp), tint = Color(0xFF2A2E35))
                Text(stringResource(R.string.empty_folder), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val click: (RFile) -> Unit = { f -> if (selMode) p.selection = p.selection.toggle(f.path) else c.openFile(p, f) }
            val long: (RFile) -> Unit = { f -> p.selection = p.selection.toggle(f.path) }
            if (p.grid) {
                val (cell, icon) = when (p.view) { FmView.LARGE_ICON -> 150.dp to 104.dp; FmView.SMALL_ICON -> 76.dp to 40.dp; else -> 104.dp to 64.dp }
                LazyVerticalGrid(GridCells.Adaptive(cell), Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (inc != null) item(key = "incoming", span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) { IncomingRow(inc) }
                    items(visible, key = { it.path }) { f -> GridCell(p, f, f.path in p.selection, { click(f) }, { long(f) }, icon, p.view == FmView.SMALL_ICON) }
                }
            } else {
                val ls = rememberLazyListState()
                LaunchedEffect(p.path) { ls.scrollToItem(0) }
                LazyColumn(Modifier.fillMaxSize(), state = ls, contentPadding = PaddingValues(vertical = 4.dp)) {
                    if (inc != null) item(key = "incoming") { IncomingRow(inc) }
                    items(visible, key = { it.path }) { f -> FileRow(p, f, selMode, f.path in p.selection, { click(f) }, { long(f) }, { c.sheet = p to f }, p.view) }
                }
            }
        }
    }
}

private fun Set<String>.toggle(s: String) = if (s in this) this - s else this + s

@Composable
private fun StorageBanner(c: FmController, p: PaneState) {
    val ctx = LocalContext.current
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var granted by remember { mutableStateOf(StorageAccess.granted(ctx)) }
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted = StorageAccess.granted(ctx) }
    // Re-check when coming back from the system "All files access" screen.
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) granted = StorageAccess.granted(ctx) }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(granted) {
        val root = LocalFs.defaultRoot(ctx)
        val spec = p.spec
        if (granted) { if (spec == null) p.connect(ConnSpec("LOCAL", root)) else if (spec.host != root) p.connect(ConnSpec("LOCAL", root)) }
        else if (spec == null) p.connect(ConnSpec("LOCAL", root))   // fallback: app's own folder
    }
    if (granted) return
    MetalCard(Modifier.fillMaxWidth().padding(bottom = 8.dp), padding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(Icons.Filled.Storage, size = 34.dp); Gap(10.dp)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.fm_perm_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.fm_perm_text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (Build.VERSION.SDK_INT >= 30) Text(stringResource(R.string.fm_perm_steps), style = MaterialTheme.typography.bodySmall, color = Mtf.Accent, modifier = Modifier.padding(top = 4.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.End) {
            MetalButton(stringResource(R.string.fm_allow), {
                if (Build.VERSION.SDK_INT >= 30) {
                    runCatching { ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", ctx.packageName, null))) }
                        .recoverCatching { ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }.onFailure { toast(ctx, it.message ?: "Settings unavailable") }
                } else legacy.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
            }, icon = Icons.Filled.LockOpen)
        }
    }
}

@Composable
private fun PaneToolbar(c: FmController, p: PaneState) {
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        SmallIcon(Icons.Filled.ArrowUpward, stringResource(R.string.up), enabled = p.fs?.parent(p.path) != null) { p.up() }
        SmallIcon(Icons.Filled.Search, stringResource(R.string.fm_search)) { p.filtering = !p.filtering; if (!p.filtering) { p.filter = ""; p.stopSearch() } }
        SmallIcon(Icons.Filled.GridView, stringResource(R.string.fm_view_sort)) { c.dialog = FmDialog.Sort(p) }
        SmallIcon(Icons.Filled.CreateNewFolder, stringResource(R.string.new_folder)) { c.dialog = FmDialog.NewFolder(p) }
        SmallIcon(Icons.Filled.Refresh, stringResource(R.string.fm_refresh)) { p.refresh() }
        Spacer(Modifier.weight(1f))
        Box {
            SmallIcon(Icons.Filled.MoreVert, null) { menu = true }
            DropdownMenu(menu, { menu = false }, containerColor = Color(0xFF111215)) {
                @Composable fun item(t: Int, ic: ImageVector, a: () -> Unit) = DropdownMenuItem({ Text(stringResource(t)) }, { menu = false; a() }, leadingIcon = { Icon(ic, null) })
                item(R.string.fm_select_all, Icons.Filled.SelectAll) { p.selection = p.visible().map { it.path }.toSet() }
                item(R.string.fm_select_pattern, Icons.Filled.FilterAlt) { c.dialog = FmDialog.Pattern(p) }
                item(R.string.fm_new_file, Icons.AutoMirrored.Filled.NoteAdd) { c.dialog = FmDialog.NewFile(p) }
                item(if (p.showHidden) R.string.fm_hide_hidden else R.string.fm_show_hidden, if (p.showHidden) Icons.Filled.VisibilityOff else Icons.Filled.Visibility) { p.showHidden = !p.showHidden; p.savePrefs() }
                item(R.string.fm_fav_folder, Icons.Filled.StarBorder) { c.favorite(p, p.path, p.crumbs().lastOrNull()?.first ?: p.path) }
                item(R.string.fm_copy_path, Icons.Filled.Link) { copy(c.ctx, p.path) }
                if (p.isLocal) {
                    item(R.string.fm_storage, Icons.Filled.Storage) { c.dialog = FmDialog.Storage }
                    item(R.string.fm_recent, Icons.Filled.History) { c.dialog = FmDialog.Recent }
                } else item(R.string.disconnect, Icons.Filled.LinkOff) { p.disconnect() }
                item(R.string.fm_saved_devices, Icons.Filled.Dns) { c.dialog = FmDialog.SavedDevices }
            }
        }
    }
}

@Composable
private fun SmallIcon(icon: ImageVector, desc: String?, enabled: Boolean = true, tint: Color = Color.White, onClick: () -> Unit) =
    IconButton(onClick, Modifier.size(40.dp), enabled = enabled) { Icon(icon, desc, Modifier.size(21.dp), tint = if (enabled) tint else Color(0xFF3A3D42)) }

@Composable
private fun SelectionBar(c: FmController, p: PaneState, visible: List<RFile>) {
    var menu by remember { mutableStateOf(false) }
    val sel = p.selectedFiles
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(BlueGlossBrush).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        SmallIcon(Icons.Filled.Close, stringResource(R.string.cancel)) { p.selection = emptySet() }
        Text("${p.selection.size}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(end = 4.dp))
        Spacer(Modifier.weight(1f))
        SmallIcon(Icons.Filled.ContentCopy, stringResource(R.string.fm_copy)) { c.toClipboard(p, sel, false) }
        SmallIcon(Icons.Filled.ContentCut, stringResource(R.string.fm_cut)) { c.toClipboard(p, sel, true) }
        SmallIcon(Icons.Filled.SwapHoriz, stringResource(R.string.fm_send_other)) { c.sendToOther(p, sel) }
        SmallIcon(Icons.Filled.Delete, stringResource(R.string.delete), tint = Mtf.Danger) { c.dialog = FmDialog.Delete(p, sel) }
        Box {
            SmallIcon(Icons.Filled.MoreVert, null) { menu = true }
            DropdownMenu(menu, { menu = false }, containerColor = Color(0xFF111215)) {
                @Composable fun item(t: Int, ic: ImageVector, a: () -> Unit) = DropdownMenuItem({ Text(stringResource(t)) }, { menu = false; a() }, leadingIcon = { Icon(ic, null) })
                item(R.string.fm_select_all, Icons.Filled.SelectAll) { p.selection = visible.map { it.path }.toSet() }
                item(R.string.fm_invert, Icons.Filled.FlipToBack) { p.selection = visible.map { it.path }.toSet() - p.selection }
                if (sel.size == 1) item(R.string.fm_rename, Icons.Filled.DriveFileRenameOutline) { c.dialog = FmDialog.Rename(p, sel[0]) }
                if (sel.any { !it.dir }) item(R.string.fm_share, Icons.Filled.Share) { c.share(p, sel) }
                if (sel.any { !it.dir && com.aligap.lantoolkit.net.CastMedia.isMedia(it.name) }) item(R.string.cast_play_on, Icons.Filled.Cast) { c.playOnDevice(p, sel); p.selection = emptySet() }
                if (p.isLocal) item(R.string.fm_compress, Icons.Filled.FolderZip) { c.dialog = FmDialog.Zip(p, sel) }
                if (sel.size == 1) item(R.string.fm_properties, Icons.Filled.Info) { c.dialog = FmDialog.Props(p, sel[0]) }
            }
        }
    }
}

@Composable
private fun SearchRow(p: PaneState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(p.filter, { p.filter = it; if (p.results != null && !p.searching) p.results = null }, Modifier.weight(1f).padding(vertical = 4.dp), singleLine = true,
            placeholder = { Text(stringResource(R.string.fm_filter)) }, leadingIcon = { Icon(Icons.Filled.Search, null) }, textStyle = MaterialTheme.typography.bodyMedium,
            shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Mtf.Accent, unfocusedBorderColor = Color(0xFF2A2E35)))
        if (p.searching) SmallIcon(Icons.Filled.Stop, stringResource(R.string.stop)) { p.searching = false }
        else TextButton({ if (p.filter.isNotBlank()) { val q = p.filter; p.filter = ""; p.search(q) } }, enabled = p.filter.isNotBlank()) { Text(stringResource(R.string.fm_subfolders), fontSize = 12.sp) }
    }
}

@Composable
private fun Breadcrumbs(p: PaneState) {
    val crumbs = p.crumbs()
    val st = rememberLazyListState()
    LaunchedEffect(crumbs.size, p.path) { if (crumbs.isNotEmpty()) st.scrollToItem(crumbs.size - 1) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        LazyRow(Modifier.weight(1f), state = st, verticalAlignment = Alignment.CenterVertically) {
            itemsIndexed(crumbs) { i, (name, path) ->
                val last = i == crumbs.size - 1
                Text(name, Modifier.clip(RoundedCornerShape(50)).background(if (last) Mtf.ChipFill else Color.Transparent).clickable { if (!last) p.open(path) }.padding(horizontal = 10.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.labelLarge, color = if (last) Mtf.OnChip else Mtf.Highlight, maxLines = 1)
                if (!last) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp), tint = Color(0xFF50555C))
            }
        }
        if (p.isLocal) StorageChip()
    }
}

@Composable
private fun StorageChip() {
    val fin by Transfers.finished.collectAsState()
    var used by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(fin) { used = withContext(Dispatchers.IO) { runCatching {
        val st = android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path); (1.0 - st.availableBytes.toDouble() / st.totalBytes.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f) }.getOrDefault(0f) } }
    if (used <= 0f) return
    val pct = (used * 100).toInt()
    val col = if (pct >= 90) Mtf.Danger else if (pct >= 75) Mtf.Warn else Mtf.Accent
    Row(Modifier.padding(start = 6.dp).clip(RoundedCornerShape(50)).background(Color(0xFF0E0F12)).border(1.dp, Brush.verticalGradient(listOf(Color(0xFF5E646C), Color(0xFF23262B))), RoundedCornerShape(50))
        .padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.Storage, null, Modifier.size(13.dp), tint = col); Gap(4.dp)
        Text("$pct%", style = MaterialTheme.typography.labelMedium, color = col)
    }
}

private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
fun fileSub(f: RFile) = listOfNotNull(if (f.dir) null else fmtBytes(f.size), f.modified.takeIf { it > 0 }?.let { dateFmt.format(Date(it)) }).joinToString("  ·  ")

private val fullDateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

@Composable
private fun detailSub(p: PaneState, f: RFile): String {
    LaunchedEffect(f.path) { p.countChildren(f) }
    val sizeOrCount = if (f.dir) {
        val n = p.childCounts[f.path]
        when { n == null || n == -1 -> "…"; n < 0 -> ""; else -> stringResource(R.string.fm_items, n) }
    } else fmtBytes(f.size)
    return listOfNotNull(sizeOrCount.takeIf { it.isNotEmpty() }, p.permsOf(f).takeIf { it.isNotEmpty() }, f.modified.takeIf { it > 0 }?.let { fullDateFmt.format(Date(it)) }).joinToString("  ·  ")
}

@Composable
private fun FileRow(p: PaneState, f: RFile, selMode: Boolean, selected: Boolean, onClick: () -> Unit, onLong: () -> Unit, onMore: () -> Unit, view: FmView = FmView.MEDIUM_LIST) {
    val shape = RoundedCornerShape(14.dp)
    val large = view == FmView.LARGE_LIST || view == FmView.LARGE_DETAIL
    val small = view == FmView.SMALL_LIST || view == FmView.SMALL_DETAIL
    val iconSize = if (large) 56.dp else if (small) 26.dp else 40.dp
    val nameStyle = if (large) MaterialTheme.typography.titleMedium else if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(shape).background(if (selected) Mtf.ChipFill.copy(alpha = 0.85f) else Color.Transparent)
        .combinedClickable(onClick = onClick, onLongClick = onLong).padding(horizontal = 6.dp, vertical = if (large) 9.dp else if (small) 2.dp else 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box { FileThumb(f, p.isLocal, iconSize); if (selected) Icon(Icons.Filled.CheckCircle, null, Modifier.size(18.dp).align(Alignment.BottomEnd), tint = Mtf.Accent) }
        Gap(if (small) 10.dp else 12.dp)
        val detail = view.detail && p.results == null
        val faded = if (f.hidden) 0.5f else 1f
        if (detail) {
            Text(f.name, Modifier.weight(1f).graphicsLayer { alpha = faded }, style = nameStyle, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White)
            val (count, perms, date) = detailCols(p, f)
            val mono = if (small) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall
            Text(count, Modifier.width(if (small) 52.dp else 64.dp).graphicsLayer { alpha = faded }, style = mono, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 1)
            Text(perms, Modifier.width(if (small) 30.dp else 38.dp).graphicsLayer { alpha = faded }, style = mono.copy(fontFamily = FontFamily.Monospace), color = Mtf.Highlight, textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 1)
            Text(date, Modifier.width(if (small) 104.dp else if (large) 140.dp else 124.dp).padding(end = 4.dp).graphicsLayer { alpha = faded }, style = mono, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 1)
        } else Column(Modifier.weight(1f)) {
            Text(f.name, style = nameStyle, maxLines = if (large) 3 else 2, overflow = TextOverflow.Ellipsis, color = Color.White, modifier = Modifier.graphicsLayer { alpha = faded })
            val sub = if (p.results != null) (p.fs?.parent(f.path) ?: "").let { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") } else fileSub(f)
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selMode) Icon(if (selected) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank, null, Modifier.padding(if (detail) 4.dp else 8.dp).size(20.dp), tint = if (selected) Mtf.Accent else Color(0xFF50555C))
        else if (!detail) IconButton(onMore, Modifier.size(36.dp)) { Icon(Icons.Filled.MoreVert, null, Modifier.size(18.dp), tint = Mtf.Highlight) }
    }
}

@Composable
private fun detailCols(p: PaneState, f: RFile): Triple<String, String, String> {
    LaunchedEffect(f.path) { p.countChildren(f) }
    val count = if (f.dir) {
        when (val n = p.childCounts[f.path]) { null, -1 -> "…"; -2 -> ""; else -> "$n" }
    } else fmtBytes(f.size)
    return Triple(count, p.permsOf(f), f.modified.takeIf { it > 0 }?.let { fullDateFmt.format(Date(it)) } ?: "")
}

@Composable
private fun GridCell(p: PaneState, f: RFile, selected: Boolean, onClick: () -> Unit, onLong: () -> Unit, icon: androidx.compose.ui.unit.Dp = 72.dp, compact: Boolean = false) {
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.clip(shape).background(if (selected) Mtf.ChipFill else Color(0xFF0B0C0E)).border(1.dp, if (selected) Mtf.Accent else Color(0xFF1C1E22), shape)
        .combinedClickable(onClick = onClick, onLongClick = onLong).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        FileThumb(f, p.isLocal, icon)
        VGap(if (compact) 3.dp else 6.dp)
        Text(f.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
        if (!f.dir) Text(fmtBytes(f.size), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private val SteelBrush = Brush.verticalGradient(listOf(Color(0xFF2C3037), Color(0xFF17191D), Color(0xFF0E0F12)))

fun typeIcon(f: RFile): Pair<ImageVector, Color> {
    if (f.dir) return Icons.Filled.Folder to Color.White
    val m = mimeOf(f.name); val e = f.ext
    return when {
        m.startsWith("image") -> Icons.Filled.Image to Color(0xFF7FD6A4)
        m.startsWith("video") || e == "mkv" -> Icons.Filled.Movie to Color(0xFFFF8A80)
        m.startsWith("audio") -> Icons.Filled.MusicNote to Color(0xFFC59BFF)
        e == "apk" || e == "apks" -> Icons.Filled.Android to Color(0xFF9CCC65)
        e == "pdf" -> Icons.Filled.PictureAsPdf to Color(0xFFFF6B6B)
        Archive.isArchive(f.name) || e in setOf("rar", "7z", "xz", "bz2") -> Icons.Filled.FolderZip to Mtf.Warn
        e in setOf("doc", "docx", "odt", "rtf") -> Icons.Filled.Description to Mtf.Accent
        e in setOf("xls", "xlsx", "ods", "csv") -> Icons.Filled.TableChart to Color(0xFF66BB6A)
        e in setOf("ppt", "pptx", "odp") -> Icons.Filled.Slideshow to Color(0xFFFFA726)
        isTextFile(f.name) -> Icons.Filled.Code to Mtf.OnChip
        else -> Icons.AutoMirrored.Filled.InsertDriveFile to Mtf.Highlight
    }
}

private val FolderTopBrush = Brush.verticalGradient(listOf(Color(0xFF4F7FBE), Color(0xFF2C5489)))
private val FolderFrontBrush = Brush.verticalGradient(listOf(Color(0xFF35639E), Color(0xFF1B3A63)))
// DCIM / Download / Music: brighter, fully opaque blue so they stand out from regular folders
private val SpecialFolderTopBrush = Brush.verticalGradient(listOf(Color(0xFF8DBBFA), Color(0xFF5C95E6)))
private val SpecialFolderFrontBrush = Brush.verticalGradient(listOf(Color(0xFF6BA4F5), Color(0xFF3A78CE)))
private val FileTileBrush = Brush.verticalGradient(listOf(Color(0xFF2A2E35), Color(0xFF15171B), Color(0xFF0B0C0E)))

private val PINNED_ROOT_FOLDERS = listOf("DCIM", "Download", "Music")
private fun specialFolderGlyph(name: String): ImageVector? = when (name.lowercase()) {
    "dcim" -> Icons.Filled.PhotoCamera
    "download", "downloads" -> Icons.Filled.Download
    "music" -> Icons.Filled.MusicNote
    else -> null
}

/** ES-style square icons: folder shape (with special-folder glyph), file-type rounded-square tile, rounded-square thumbnails. */
@Composable
fun FileThumb(f: RFile, local: Boolean, size: androidx.compose.ui.unit.Dp) {
    val alpha = if (f.hidden) 0.45f else 1f
    if (local && !f.dir && (isImage(f.name) || isMedia(f.name) && mimeOf(f.name).startsWith("video"))) {
        val model = remember(f.path, f.modified) { com.aligap.lantoolkit.ui.LocalThumb(f.path, f.modified, f.size, !isImage(f.name)) }
        val st by coil3.compose.rememberAsyncImagePainter(model).state.collectAsState()
        if (st is coil3.compose.AsyncImagePainter.State.Success) {
            Image((st as coil3.compose.AsyncImagePainter.State.Success).painter, null, Modifier.size(size).graphicsLayer { this.alpha = alpha }.clip(RoundedCornerShape(size * 0.16f)).border(1.dp, Color(0xFF3A3D42), RoundedCornerShape(size * 0.16f)), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
            return
        }
    }
    Box(Modifier.size(size).graphicsLayer { this.alpha = alpha }, contentAlignment = Alignment.Center) {
        if (f.dir) {
            val glyph = specialFolderGlyph(f.name)
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val w = this.size.width; val h = this.size.height
                val r = androidx.compose.ui.geometry.CornerRadius(w * 0.07f)
                val top = if (glyph != null) SpecialFolderTopBrush else FolderTopBrush
                val front = if (glyph != null) SpecialFolderFrontBrush else FolderFrontBrush
                // back panel with the tab at the top-left
                val back = androidx.compose.ui.graphics.Path().apply {
                    val x0 = w * 0.05f; val x1 = w * 0.95f
                    moveTo(x0, h * 0.86f); lineTo(x0, h * 0.16f); lineTo(w * 0.40f, h * 0.16f); lineTo(w * 0.50f, h * 0.27f); lineTo(x1, h * 0.27f); lineTo(x1, h * 0.86f); close()
                }
                drawPath(back, top)
                // solid front panel
                drawRoundRect(front, topLeft = Offset(w * 0.05f, h * 0.34f), size = androidx.compose.ui.geometry.Size(w * 0.90f, h * 0.54f), cornerRadius = r)
                drawLine(Color.White.copy(alpha = if (glyph != null) 0.45f else 0.25f), Offset(w * 0.09f, h * 0.355f), Offset(w * 0.91f, h * 0.355f), strokeWidth = h * 0.015f)
            }
            glyph?.let { g -> Icon(g, null, Modifier.fillMaxSize(0.40f).offset(y = size * 0.11f), tint = Color.White) }
        } else {
            val (ic, tint) = typeIcon(f)
            val shape = RoundedCornerShape(size * 0.18f)
            Box(Modifier.fillMaxSize().clip(shape).background(FileTileBrush)
                .border(1.dp, Brush.linearGradient(listOf(Color(0xFF9AA1AA), Color(0xFF3A3D42), Color(0xFF7C828A))), shape), contentAlignment = Alignment.Center) {
                Icon(ic, null, Modifier.fillMaxSize(0.58f), tint = tint)
            }
        }
    }
}

// ---------------------------------------------------------------- connect form (remote pane)

@Composable
private fun ConnectForm(c: FmController, p: PaneState) {
    val ctx = LocalContext.current
    var servers by remember { mutableStateOf(FmStore.servers(ctx)) }
    LaunchedEffect(p.fs) { if (p.fs == null) servers = FmStore.servers(ctx) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SectionTitle(stringResource(R.string.fm_connect_title))
        ButtonRow { listOf("SMB", "FTP", "SFTP", "WebDAV").forEach { x -> Chip(x, p.proto == x, { p.proto = x }) } }
        Field(p.host, { p.host = it }, if (p.proto == "WebDAV") "URL (http(s)://host/path)" else stringResource(R.string.host))
        if (p.proto == "FTP" || p.proto == "SFTP") Field(p.port, { p.port = it }, stringResource(R.string.port) + " (" + (if (p.proto == "SFTP") "22" else "21") + ")", number = true)
        if (p.proto == "SMB") Field(p.share, { p.share = it }, stringResource(R.string.smb_share), placeholder = stringResource(R.string.smb_share_hint))
        Field(p.user, { p.user = it }, stringResource(R.string.username), placeholder = if (p.proto == "SFTP") null else stringResource(R.string.blank_guest))
        Field(p.pass, { p.pass = it }, stringResource(R.string.password), password = true)
        if (p.proto == "SMB") Field(p.domain, { p.domain = it }, stringResource(R.string.smb_domain))
        if (p.proto == "FTP") SwitchRow("FTPS (explicit TLS)", p.tls, { p.tls = it })
        ButtonRow {
            MetalButton(stringResource(R.string.connect), {
                p.connect(ConnSpec(p.proto, p.host.trim(), p.port.toIntOrNull() ?: 0, p.share.trim(), p.user, p.pass, p.domain, p.tls))
            }, icon = Icons.Filled.Link, enabled = !p.loading && p.host.isNotBlank())
        }
        if (p.loading) Progress(null)
        ErrorText(p.error)
        if (servers.isNotEmpty()) {
            SectionTitle(stringResource(R.string.fm_saved_devices))
            SavedDevicesList(servers, onChanged = { servers = FmStore.servers(ctx) }) { d ->
                p.proto = d.proto; p.host = d.host; p.port = if (d.port > 0) "${d.port}" else ""; p.share = d.share; p.user = d.user; p.pass = d.pass; p.domain = d.domain; p.tls = d.tls
                p.connect(d)
            }
        }
        val favs = remember { FmStore.bookmarks(ctx).filter { !it.spec.isLocal } }
        if (favs.isNotEmpty()) {
            SectionTitle(stringResource(R.string.fm_favorites))
            favs.forEach { b -> ListRow(b.name, b.spec.label, leading = { IconBadge(Icons.Filled.Star, size = 34.dp) }) { c.openBookmark(b) } }
        }
        Note(stringResource(R.string.fm_connect_note))
    }
}

// ---------------------------------------------------------------- file action sheet

@Composable
private fun FileSheet(c: FmController, p: PaneState, f: RFile) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val other = c.other(p)
    fun act(a: () -> Unit) { c.sheet = null; a() }
    ModalBottomSheet({ c.sheet = null }, sheetState = state, containerColor = Color(0xFF0B0C0E), contentColor = Color.White,
        dragHandle = { Box(Modifier.padding(top = 10.dp, bottom = 6.dp).size(36.dp, 4.dp).clip(CircleShape).background(MetallicSilverBrush)) }) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            FileThumb(f, p.isLocal, 40.dp); Gap(12.dp)
            Column(Modifier.weight(1f)) {
                Text(f.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(fileSub(f).ifEmpty { stringResource(R.string.fm_folder) }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 6.dp), color = Color(0xFF1C1E22))
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 18.dp)) {
            SheetRow(Icons.AutoMirrored.Filled.OpenInNew, stringResource(R.string.open)) { act { c.openFile(p, f) } }
            if (!f.dir) SheetRow(Icons.Filled.Apps, stringResource(R.string.fm_open_with)) { act { c.openFile(p, f, forceWith = true) } }
            if (!f.dir && com.aligap.lantoolkit.net.CastMedia.isMedia(f.name)) SheetRow(Icons.Filled.Cast, stringResource(R.string.cast_play_on)) { act { c.playOnDevice(p, listOf(f)) } }
            SheetRow(if (p.isLocal) Icons.Filled.Upload else Icons.Filled.Download, if (p.isLocal) stringResource(R.string.fm_copy_to, other.label) else stringResource(R.string.fm_copy_to_phone)) { act { c.sendToOther(p, listOf(f)) } }
            SheetRow(Icons.Filled.ContentCopy, stringResource(R.string.fm_copy)) { act { c.toClipboard(p, listOf(f), false) } }
            SheetRow(Icons.Filled.ContentCut, stringResource(R.string.fm_cut)) { act { c.toClipboard(p, listOf(f), true) } }
            SheetRow(Icons.Filled.DriveFileRenameOutline, stringResource(R.string.fm_rename)) { act { c.dialog = FmDialog.Rename(p, f) } }
            if (!f.dir) SheetRow(Icons.Filled.Share, stringResource(R.string.fm_share)) { act { c.share(p, listOf(f)) } }
            if (p.isLocal) {
                SheetRow(Icons.Filled.FolderZip, stringResource(R.string.fm_compress)) { act { c.dialog = FmDialog.Zip(p, listOf(f)) } }
                if (!f.dir && Archive.isArchive(f.name)) SheetRow(Icons.Filled.Unarchive, stringResource(R.string.fm_extract)) { act { c.dialog = FmDialog.Extract(p, f) } }
            }
            if (f.dir) SheetRow(Icons.Filled.StarBorder, stringResource(R.string.fm_add_fav)) { act { c.favorite(p, f.path, f.name) } }
            SheetRow(Icons.Filled.Link, stringResource(R.string.fm_copy_path)) { act { copy(c.ctx, f.path) } }
            SheetRow(Icons.Filled.Info, stringResource(R.string.fm_properties)) { act { c.dialog = FmDialog.Props(p, f) } }
            SheetRow(Icons.Filled.Delete, stringResource(R.string.delete), Mtf.Danger) { act { c.dialog = FmDialog.Delete(p, listOf(f)) } }
        }
    }
}

@Composable
private fun SheetRow(icon: ImageVector, text: String, tint: Color = Color.White, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 22.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = if (tint == Color.White) Mtf.Accent else tint); Gap(18.dp)
        Text(text, style = MaterialTheme.typography.bodyLarge, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ---------------------------------------------------------------- dialogs

@Composable
private fun FmAlert(title: String, onDismiss: () -> Unit, confirm: String, onConfirm: () -> Unit, danger: Boolean = false, enabled: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    AlertDialog(onDismiss, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp),
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Column(content = content) },
        confirmButton = { TextButton(onConfirm, enabled = enabled) { Text(confirm, color = if (danger) Mtf.Danger else Mtf.Accent) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun FmDialogs(c: FmController, d: FmDialog) {
    val ctx = LocalContext.current
    val close = { c.dialog = null }
    when (d) {
        is FmDialog.Rename -> {
            var name by remember { mutableStateOf(d.f.name) }
            FmAlert(stringResource(R.string.fm_rename), close, stringResource(R.string.fm_rename), {
                close(); val n = name.trim(); val p = d.p
                if (n.isNotEmpty() && n != d.f.name) p.io { fs -> fs.rename(d.f, fs.child(fs.parent(d.f.path) ?: p.path, n, d.f.dir)); val l = fs.list(p.path); withContext(Dispatchers.Main) { p.files = l; p.selection = emptySet() } }
            }, enabled = name.isNotBlank() && !name.contains('/')) { Field(name, { name = it }, stringResource(R.string.name)) }
        }
        is FmDialog.Delete -> FmAlert(stringResource(R.string.delete), close, stringResource(R.string.delete), {
            close(); val p = d.p
            p.io(ctx.getString(R.string.fm_deleting)) { fs -> d.files.forEach { FsOps.deleteRecursive(fs, it) }; val l = fs.list(p.path); withContext(Dispatchers.Main) { p.files = l; p.selection = emptySet(); if (p.results != null) p.results = p.results?.filter { r -> d.files.none { it.path == r.path } } } }
        }, danger = true) {
            Text(if (d.files.size == 1) stringResource(R.string.fm_delete_one, d.files[0].name) else stringResource(R.string.fm_delete_n, d.files.size), maxLines = 4, overflow = TextOverflow.Ellipsis)
            if (d.files.any { it.dir }) Text(stringResource(R.string.fm_delete_dirs), color = Mtf.Warn, style = MaterialTheme.typography.bodySmall)
        }
        is FmDialog.NewFolder, is FmDialog.NewFile -> {
            val folder = d is FmDialog.NewFolder; val p = if (d is FmDialog.NewFolder) d.p else (d as FmDialog.NewFile).p
            var name by remember { mutableStateOf(if (folder) "" else "new.txt") }
            FmAlert(stringResource(if (folder) R.string.new_folder else R.string.fm_new_file), close, stringResource(R.string.create), {
                close(); val n = name.trim()
                p.io { fs -> if (folder) fs.mkdir(p.path, n) else fs.upload(p.path, n, ByteArrayInputStream(ByteArray(0)), 0)
                    val l = fs.list(p.path); withContext(Dispatchers.Main) { p.files = l
                        if (!folder) l.firstOrNull { it.name == n }?.let { if (isTextFile(n)) c.openFile(p, it) } } }
            }, enabled = name.isNotBlank() && !name.contains('/')) { Field(name, { name = it }, stringResource(R.string.name)) }
        }
        is FmDialog.Pattern -> {
            var pat by remember { mutableStateOf("*.jpg") }
            FmAlert(stringResource(R.string.fm_select_pattern), close, stringResource(R.string.fm_select), {
                close(); val rx = globToRegex(pat)
                d.p.selection = d.p.visible().filter { rx.matches(it.name) }.map { it.path }.toSet()
            }) { Field(pat, { pat = it }, stringResource(R.string.fm_pattern)); Note(stringResource(R.string.fm_pattern_hint)) }
        }
        is FmDialog.Conflicts -> AlertDialog(close, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp),
            title = { Text(stringResource(R.string.fm_conflict_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.fm_conflict_text, d.count))
                    VGap(10.dp)
                    listOf(Triple(Conflict.RENAME, R.string.fm_keep_both, Icons.Filled.CopyAll), Triple(Conflict.OVERWRITE, R.string.fm_overwrite, Icons.Filled.SwapVert),
                        Triple(Conflict.SKIP, R.string.fm_skip, Icons.Filled.SkipNext)).forEach { (pol, t, ic) ->
                        ListRow(stringResource(t), null, leading = { Icon(ic, null, tint = Mtf.Accent) }) { close(); c.start(d.p, d.clip, pol) }
                    }
                }
            }, confirmButton = {}, dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
        is FmDialog.Zip -> {
            var name by remember { mutableStateOf((if (d.files.size == 1) d.files[0].name.substringBeforeLast('.').ifEmpty { d.files[0].name } else "archive") + ".zip") }
            FmAlert(stringResource(R.string.fm_compress), close, stringResource(R.string.fm_compress), {
                close(); val p = d.p; val n = name.trim().let { if (it.endsWith(".zip", true)) it else "$it.zip" }
                p.io(ctx.getString(R.string.fm_compressing)) { fs ->
                    val out = File(p.path, FsOps.uniqueName(n, p.files.map { it.name }.toSet()))
                    Archive.zip(d.files.map { File(it.path) }, out); val l = fs.list(p.path); withContext(Dispatchers.Main) { p.files = l; p.selection = emptySet() } }
            }, enabled = name.isNotBlank()) { Field(name, { name = it }, stringResource(R.string.name)); Text(stringResource(R.string.fm_items, d.files.size), style = MaterialTheme.typography.bodySmall) }
        }
        is FmDialog.Extract -> FmAlert(stringResource(R.string.fm_extract), close, stringResource(R.string.fm_extract), {
            close(); val p = d.p
            p.io(ctx.getString(R.string.fm_extracting)) { fs ->
                val base = d.f.name.removeSuffix(".gz").removeSuffix(".tar").removeSuffix(".tgz").removeSuffix(".zip").ifEmpty { "extracted" }
                val dest = File(p.path, FsOps.uniqueName(base, p.files.map { it.name }.toSet()))
                val n = Archive.extract(File(d.f.path), dest)
                val l = fs.list(p.path); withContext(Dispatchers.Main) { p.files = l; toast(ctx, ctx.getString(R.string.fm_extracted, n, dest.name)) } }
        }) { Text(d.f.name, maxLines = 2, overflow = TextOverflow.Ellipsis); Note(stringResource(R.string.fm_extract_note)) }
        is FmDialog.Sort -> ViewSortDialog(d.p, close)
        is FmDialog.Props -> PropertiesDialog(c, d.p, d.f, close)
        FmDialog.Storage -> StorageDialog(close)
        FmDialog.SavedDevices -> SavedDevicesDialog(c, close)
        FmDialog.Recent -> RecentDialog(close) { file -> close(); c.local.open(file.parent ?: "/"); c.goto = 0
            c.openFile(c.local, RFile(file.name, file.absolutePath, false, file.length(), file.lastModified())) }
        FmDialog.Favorites -> {
            var favs by remember { mutableStateOf(FmStore.bookmarks(ctx)) }
            AlertDialog(close, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp), title = { Text(stringResource(R.string.fm_favorites)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (favs.isEmpty()) Note(stringResource(R.string.fm_no_favs))
                        favs.forEach { b -> ListRow(b.name, b.spec.label + "  ·  " + b.path.takeLast(40), leading = { IconBadge(if (b.spec.isLocal) Icons.Filled.PhoneAndroid else Icons.Filled.Dns, size = 32.dp) },
                            trailing = { IconButton({ FmStore.removeBookmark(ctx, b); favs = FmStore.bookmarks(ctx) }) { Icon(Icons.Filled.Close, null, tint = Mtf.Highlight) } }) { c.openBookmark(b) } }
                    }
                }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
        }
    }
}

fun globToRegex(glob: String): Regex {
    val sb = StringBuilder()
    for (ch in glob.trim()) when (ch) { '*' -> sb.append(".*"); '?' -> sb.append('.'); else -> sb.append(Regex.escape(ch.toString())) }
    return Regex(sb.toString(), RegexOption.IGNORE_CASE)
}

@Composable
private fun PropertiesDialog(c: FmController, p: PaneState, f: RFile, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var size by remember { mutableStateOf<String?>(null) }
    var md5 by remember { mutableStateOf<String?>(null) }
    var sha by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var cancelled by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) { onDispose { cancelled = true } }
    suspend fun <T> withFs(block: (RemoteFs) -> T): T = withContext(Dispatchers.IO) {
        val s = p.spec!!; val fs = s.connect(ctx)
        try { block(fs) } finally { runCatching { fs.close() } }
    }
    LaunchedEffect(f.path) {
        if (f.dir) size = runCatching { withFs { fs -> FsOps.sizeOf(fs, f) { cancelled } }.let { (b, n) -> "${fmtBytes(b)}  ·  " + ctx.getString(R.string.fm_files_n, n) } }.getOrElse { it.message }
    }
    AlertDialog(onClose, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp),
        title = { Row(verticalAlignment = Alignment.CenterVertically) { FileThumb(f, p.isLocal, 36.dp); Gap(10.dp); Text(stringResource(R.string.fm_properties)) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                KeyValue(stringResource(R.string.name), f.name)
                KeyValue(stringResource(R.string.fm_location), (p.fs?.parent(f.path) ?: p.path))
                KeyValue(stringResource(R.string.fm_type), if (f.dir) stringResource(R.string.fm_folder) else mimeOf(f.name))
                KeyValue(stringResource(R.string.fm_size), if (f.dir) (size ?: "…") else "${fmtBytes(f.size)}  (${"%,d".format(f.size)} B)")
                KeyValue(stringResource(R.string.fm_modified), f.modified.takeIf { it > 0 }?.let { dateFmt.format(Date(it)) })
                if (p.isLocal) File(f.path).let { KeyValue(stringResource(R.string.fm_perms), (if (it.canRead()) "r" else "-") + (if (it.canWrite()) "w" else "-") + if (it.isHidden) "  hidden" else "") }
                if (!f.dir) {
                    VGap(8.dp)
                    md5?.let { Hash("MD5", it) }; sha?.let { Hash("SHA-256", it) }
                    if (md5 == null || sha == null) ButtonRow {
                        MetalOutlinedButton(stringResource(R.string.fm_checksum), {
                            busy = true
                            scope.launch { try { withFs { fs -> val a = FsOps.checksum(fs, f, "MD5") { cancelled }; md5 = a; sha = FsOps.checksum(fs, f, "SHA-256") { cancelled } } }
                                catch (e: Throwable) { if (e !is CancellationException) md5 = e.message } finally { busy = false } }
                        }, enabled = !busy, icon = Icons.Filled.Fingerprint)
                    }
                    if (busy) Progress(null)
                }
            }
        }, confirmButton = { TextButton(onClose) { Text(stringResource(R.string.close)) } })
    @Suppress("UNUSED_VARIABLE") val u = c
}

@Composable
private fun Hash(k: String, v: String) {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxWidth().clickable { copy(ctx, v) }.padding(vertical = 4.dp)) {
        Text(k, style = MaterialTheme.typography.labelMedium, color = Mtf.Accent)
        Text(v, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

// ---------------------------------------------------------------- ES-style View / Sort dialog

@Composable
private fun ViewSortDialog(p: PaneState, close: () -> Unit) {
    AlertDialog(close, containerColor = Color(0xFF0A0B0D), shape = RoundedCornerShape(22.dp),
        modifier = Modifier.border(1.dp, Brush.verticalGradient(listOf(Color(0xFF5E646C), Color(0xFF1C1E22))), RoundedCornerShape(22.dp)),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LabeledDivider(stringResource(R.string.fm_view), top = 0.dp)
                val views = listOf(
                    Triple(FmView.LARGE_ICON, R.string.fm_v_large_icon, 30.dp), Triple(FmView.MEDIUM_ICON, R.string.fm_v_medium_icon, 24.dp), Triple(FmView.SMALL_ICON, R.string.fm_v_small_icon, 18.dp),
                    Triple(FmView.LARGE_LIST, R.string.fm_v_large_list, 30.dp), Triple(FmView.MEDIUM_LIST, R.string.fm_v_medium_list, 24.dp), Triple(FmView.SMALL_LIST, R.string.fm_v_small_list, 18.dp),
                    Triple(FmView.LARGE_DETAIL, R.string.fm_v_large_detail, 30.dp), Triple(FmView.MEDIUM_DETAIL, R.string.fm_v_medium_detail, 24.dp), Triple(FmView.SMALL_DETAIL, R.string.fm_v_small_detail, 18.dp))
                views.chunked(3).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { (v, label, sz) -> ViewTile(Modifier.weight(1f), v, stringResource(label), sz, p.view == v) { p.view = v; p.savePrefs() } }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                LabeledDivider(stringResource(R.string.fm_sort))
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(BlueGlossBrush).padding(vertical = 6.dp)) {
                    listOf(FmSort.NAME to R.string.fm_sort_name, FmSort.TYPE to R.string.fm_sort_type, FmSort.SIZE to R.string.fm_sort_size, FmSort.DATE to R.string.fm_v_modified).forEach { (s, l) ->
                        Text(stringResource(l), Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.labelLarge,
                            color = if (p.sort == s) Mtf.Accent else Mtf.OnChip, maxLines = 1)
                    }
                }
                listOf(true, false).forEach { ascending ->
                    Row(Modifier.fillMaxWidth()) {
                        listOf(FmSort.NAME, FmSort.TYPE, FmSort.SIZE, FmSort.DATE).forEach { s ->
                            val sel = p.sort == s && p.asc == ascending
                            Box(Modifier.weight(1f).padding(4.dp).height(40.dp).clip(RoundedCornerShape(10.dp))
                                .background(if (sel) Mtf.ChipFill else Color.Transparent).border(if (sel) 1.5.dp else 1.dp, if (sel) Mtf.Accent else Color(0xFF2A2E35), RoundedCornerShape(10.dp))
                                .clickable { p.sort = s; p.asc = ascending; p.savePrefs() }, contentAlignment = Alignment.Center) {
                                Icon(if (ascending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward, null, tint = if (sel) Color.White else Mtf.Highlight)
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close), color = Mtf.Accent) } })
}

@Composable
private fun LabeledDivider(text: String, top: androidx.compose.ui.unit.Dp = 10.dp) {
    Row(Modifier.fillMaxWidth().padding(top = top, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = Color(0xFF3A3D42))
        Text(text, Modifier.padding(horizontal = 10.dp), color = Mtf.Accent, style = MaterialTheme.typography.labelLarge)
        HorizontalDivider(Modifier.weight(1f), color = Color(0xFF3A3D42))
    }
}

@Composable
private fun ViewTile(modifier: Modifier, v: FmView, label: String, iconSize: androidx.compose.ui.unit.Dp, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(modifier.height(92.dp).clip(shape).background(if (selected) Brush.verticalGradient(listOf(Color(0xFF183150), Color(0xFF0B1524))) else Brush.verticalGradient(listOf(Color(0xFF15171B), Color(0xFF0B0C0E))))
        .border(if (selected) 2.dp else 1.dp, if (selected) Mtf.Accent else Color(0xFF2A2E35), shape).clickable(onClick = onClick).padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        val tint = if (selected) Color.White else Color(0xFFC9CED4)
        if (v.icon) Icon(Icons.Filled.Apps, null, Modifier.size(iconSize), tint = tint)
        else Column(Modifier.size(iconSize + 6.dp), verticalArrangement = Arrangement.SpaceEvenly) {
            repeat(if (v.name.startsWith("SMALL")) 3 else if (v.name.startsWith("MEDIUM")) 3 else 2) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(iconSize / 3.2f).clip(RoundedCornerShape(2.dp)).background(tint))
                    Spacer(Modifier.width(3.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Box(Modifier.fillMaxWidth().height(2.dp).background(tint))
                        if (v.detail) Box(Modifier.fillMaxWidth(0.6f).height(1.5.dp).background(tint.copy(alpha = 0.6f)))
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 2, color = if (selected) Color.White else Mtf.Highlight)
    }
}

// ---------------------------------------------------------------- transfers screen

@Composable
fun TransfersScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    val jobs by Transfers.jobs.collectAsState()
    ToolScaffold(stringResource(R.string.fm_transfers), nav::back, actions = {
        IconButton({ Transfers.clearFinished() }) { Icon(Icons.Filled.ClearAll, stringResource(R.string.fm_clear_done)) }
        IconButton({ Transfers.cancelAll() }) { Icon(Icons.Filled.StopCircle, stringResource(R.string.fm_cancel_all), tint = Mtf.Danger) }
    }) {
        if (jobs.isEmpty()) Note(stringResource(R.string.fm_no_transfers))
        jobs.reversed().forEach { j -> TransferCard(j) }
    }
}

@Composable
private fun TransferCard(j: TransferJob) {
    val p by j.progress.collectAsState()
    MetalCard(Modifier.fillMaxWidth().padding(vertical = 4.dp), padding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(when (p.state) { TState.DONE -> Icons.Filled.CheckCircle; TState.FAILED -> Icons.Filled.ErrorOutline; TState.CANCELLED -> Icons.Filled.Block; else -> if (j.move) Icons.Filled.ContentCut else Icons.Filled.ContentCopy }, size = 34.dp,
                tint = when (p.state) { TState.DONE -> Mtf.Ok; TState.FAILED -> Mtf.Danger; else -> Color.White })
            Gap(10.dp)
            Column(Modifier.weight(1f)) {
                Text(j.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(j.src.label + " → " + j.dstDir.takeLast(40), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (p.state == TState.RUNNING || p.state == TState.QUEUED) IconButton({ Transfers.cancel(j) }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel), tint = Mtf.Danger) }
        }
        VGap(6.dp)
        if (p.state == TState.RUNNING) LinearProgressIndicator({ p.fraction }, Modifier.fillMaxWidth().height(4.dp).clip(CircleShape), color = Mtf.Accent, trackColor = Color(0xFF1A1C20))
        val stateText = when (p.state) {
            TState.QUEUED -> stringResource(R.string.fm_queued)
            TState.RUNNING -> "${fmtBytes(p.done)} / ${fmtBytes(p.total)}  ·  ${p.files}/${p.totalFiles}  ·  ${speedEta(p)}"
            TState.DONE -> stringResource(R.string.fm_done) + "  ·  ${fmtBytes(p.done)}  ·  ${fmtBytes(p.speed.toLong())}/s"
            TState.FAILED -> stringResource(R.string.fm_failed) + ": " + (p.error ?: "")
            TState.CANCELLED -> stringResource(R.string.fm_cancelled)
        }
        Text(stateText, style = MaterialTheme.typography.bodySmall, color = if (p.state == TState.FAILED) Mtf.Danger else Mtf.Highlight, modifier = Modifier.padding(top = 4.dp))
        if (p.state == TState.RUNNING && p.current.isNotEmpty()) Text(p.current, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
