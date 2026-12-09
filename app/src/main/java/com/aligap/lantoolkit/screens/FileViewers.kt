package com.aligap.lantoolkit.screens

import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.RFile
import com.aligap.lantoolkit.net.fmtBytes
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

sealed interface Viewer {
    data class Images(val files: List<File>, val start: Int, val mtimes: List<Long> = emptyList()) : Viewer
    data class Media(val url: String, val title: String) : Viewer
    /** [save] is called after the text was written back to [file]; null = local file (saved in place). */
    data class Text(val file: File, val title: String, val save: ((File) -> Unit)?) : Viewer
}

/** Small LRU cache of decoded thumbnails for phone files. */
object Thumbs {
    private val cache = object : LruCache<String, ImageBitmap>(24 * 1024 * 1024) { override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4 }
    fun cached(path: String): ImageBitmap? = cache.get(path)
    fun load(path: String, px: Int): ImageBitmap? = runCatching {
        val f = File(path)
        val bmp = if (isImage(f.name)) decodeSampled(path, px)
            else if (Build.VERSION.SDK_INT >= 29) ThumbnailUtils.createVideoThumbnail(f, Size(px, px), null)
            else @Suppress("DEPRECATION") ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND)
        bmp?.asImageBitmap()?.also { cache.put(path, it) }
    }.getOrNull()

    fun decodeSampled(path: String, px: Int): android.graphics.Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(path, o)
        var s = 1; while (o.outWidth / (s * 2) >= px && o.outHeight / (s * 2) >= px) s *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s })
    }
}

/** A file viewer shown full-screen as an overlay in the activity (not a Dialog window, which on some phones leaves gaps at the edges). */
object ViewerOverlay {
    var current by mutableStateOf<Triple<Viewer, () -> Unit, FmController>?>(null)
}

@Composable
private fun FullScreen(title: String, onClose: () -> Unit, actions: @Composable RowScope.() -> Unit = {}, content: @Composable BoxScope.() -> Unit) {
    BackHandler(onBack = onClose)
    run {
        Box(Modifier.fillMaxSize().background(Color.Black).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}) {
            content()
            MetalHeaderBox(Modifier.align(Alignment.TopCenter).statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
                    Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    actions()
                }
            }
        }
    }
}

@Composable
fun ViewerHost(v: Viewer, c: FmController, onClose: () -> Unit) {
    when (v) {
        is Viewer.Images -> ImageViewer(v, c, onClose)
        is Viewer.Media -> FullScreen(v.title, onClose) {
            Box(Modifier.fillMaxSize().padding(top = 64.dp).navigationBarsPadding(), contentAlignment = Alignment.Center) {
                var err by remember { mutableStateOf<String?>(null) }
                MediaPlayerBox(v.url, modifier = Modifier.fillMaxWidth().fillMaxHeight(0.9f)) { err = it }
                err?.let { Text(it, Modifier.align(Alignment.BottomCenter).padding(16.dp), color = Mtf.Danger) }
            }
        }
        is Viewer.Text -> TextEditor(v, onClose)
    }
}

@Composable
private fun ImageViewer(v: Viewer.Images, c: FmController, onClose: () -> Unit) {
    val pager = rememberPagerState(v.start) { v.files.size }
    val cur = v.files.getOrNull(pager.currentPage)
    FullScreen((cur?.name ?: "") + if (v.files.size > 1) "   ${pager.currentPage + 1}/${v.files.size}" else "", onClose, actions = {
        cur?.let { f ->
            IconButton({ c.shareFiles(listOf(f)) }) { Icon(Icons.Filled.Share, stringResource(R.string.fm_share)) }
            IconButton({ c.openWith(f) }) { Icon(Icons.AutoMirrored.Filled.OpenInNew, stringResource(R.string.fm_open_with)) }
        }
    }) {
        val ctx = LocalContext.current
        val cfg = LocalConfiguration.current
        val density = androidx.compose.ui.platform.LocalDensity.current
        val screen = remember(cfg) { with(density) { coil3.size.Size(cfg.screenWidthDp.dp.roundToPx(), cfg.screenHeightDp.dp.roundToPx()) } }
        fun mt(f: File) = v.mtimes.getOrNull(v.files.indexOf(f)) ?: 0L
        fun request(f: File) = coil3.request.ImageRequest.Builder(ctx).data(f)
            .memoryCacheKey("full:${f.path}:${mt(f)}")
            .placeholderMemoryCacheKey(com.aligap.lantoolkit.ui.thumbKey(f.path, mt(f)))
            .size(screen).build()
        // preload the neighbours (±2) so swiping shows a ready, screen-sized bitmap
        LaunchedEffect(pager.settledPage) {
            val loader = coil3.SingletonImageLoader.get(ctx)
            listOf(1, -1, 2, -2).mapNotNull { v.files.getOrNull(pager.settledPage + it) }.forEach { f ->
                loader.enqueue(coil3.request.ImageRequest.Builder(ctx).data(com.aligap.lantoolkit.ui.LocalThumb(f.path, mt(f), 0, false)).build())
                loader.enqueue(request(f))
            }
        }
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 2, key = { v.files[it].path }) { i ->
            val f = v.files[i]
            val req = remember(f.path) { request(f) }
            // telephoto: pinch/double-tap zoom with sub-sampled tiles, so full-resolution detail is decoded only for the zoomed region
            me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage(
                model = req, contentDescription = f.name, modifier = Modifier.fillMaxSize(),
                state = me.saket.telephoto.zoomable.rememberZoomableImageState(me.saket.telephoto.zoomable.rememberZoomableState(zoomSpec = me.saket.telephoto.zoomable.ZoomSpec(maxZoomFactor = 10f))),
                contentScale = ContentScale.Fit,
            )
        }
    }
}

@Composable
private fun TextEditor(v: Viewer.Text, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf<String?>(null) }
    var original by remember { mutableStateOf("") }
    var wrap by remember { mutableStateOf(true) }
    var tooBig by remember { mutableStateOf(false) }
    var askClose by remember { mutableStateOf(false) }
    LaunchedEffect(v.file) {
        withContext(Dispatchers.IO) {
            if (v.file.length() > 3 * 1024 * 1024) { tooBig = true; original = v.file.inputStream().use { ins -> val b = ByteArray(256 * 1024); var n = 0; while (n < b.size) { val r = ins.read(b, n, b.size - n); if (r < 0) break; n += r }; String(b, 0, n) } }
            else original = runCatching { v.file.readText() }.getOrDefault("")
        }
        text = original
    }
    val dirty = text != null && text != original && !tooBig
    val tryClose = { if (dirty) askClose = true else onClose() }
    fun save() { val t = text ?: return; runCatching { v.file.writeText(t); original = t; v.save?.invoke(v.file); toast(ctx, ctx.getString(R.string.fm_saved)) }.onFailure { toast(ctx, it.message ?: "Save failed") } }
    FullScreen(v.title + if (dirty) " •" else "", tryClose, actions = {
        IconButton({ wrap = !wrap }) { Icon(Icons.AutoMirrored.Filled.WrapText, null, tint = if (wrap) Mtf.Accent else Color.White) }
        IconButton(::save, enabled = dirty) { Icon(Icons.Filled.Save, stringResource(R.string.fm_save), tint = if (dirty) Mtf.Accent else Color(0xFF3A3D42)) }
    }) {
        val t = text
        Column(Modifier.fillMaxSize().padding(top = 64.dp).navigationBarsPadding().imePadding().padding(10.dp)) {
            if (tooBig) Note(stringResource(R.string.fm_too_big))
            if (t == null) CircularProgressIndicator(color = Mtf.Accent)
            else {
                val hs = rememberScrollState()
                BasicTextField(t, { if (!tooBig) text = it }, Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).background(Color(0xFF07080A)).padding(10.dp)
                    .verticalScroll(rememberScrollState()).let { if (wrap) it else it.horizontalScroll(hs) },
                    textStyle = TextStyle(color = Color(0xFFE6E9ED), fontFamily = FontFamily.Monospace, fontSize = 13.sp), cursorBrush = SolidColor(Mtf.Accent), readOnly = tooBig)
            }
        }
    }
    if (askClose) AlertDialog({ askClose = false }, containerColor = Color(0xFF0E0F12), title = { Text(stringResource(R.string.fm_unsaved)) },
        confirmButton = { TextButton({ askClose = false; save(); onClose() }) { Text(stringResource(R.string.fm_save), color = Mtf.Accent) } },
        dismissButton = { TextButton({ askClose = false; onClose() }) { Text(stringResource(R.string.fm_discard), color = Mtf.Danger) } })
}

// ---------------------------------------------------------------- storage overview & recent files

@Composable
fun StorageDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    data class Info(val total: Long, val free: Long, val cats: List<Pair<Int, Long>>)
    val info by produceState<Info?>(null) {
        value = withContext(Dispatchers.IO) {
            val st = StatFs(Environment.getExternalStorageDirectory().path)
            fun sum(uri: android.net.Uri, sel: String? = null): Long = runCatching {
                ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), sel, null, null)?.use { c -> var s = 0L; while (c.moveToNext()) s += c.getLong(0); s } ?: 0L
            }.getOrDefault(0L)
            val files = MediaStore.Files.getContentUri("external")
            val cats = listOf(
                R.string.fm_cat_images to sum(MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
                R.string.fm_cat_video to sum(MediaStore.Video.Media.EXTERNAL_CONTENT_URI),
                R.string.fm_cat_audio to sum(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI),
                R.string.fm_cat_docs to sum(files, "${MediaStore.Files.FileColumns.MIME_TYPE} LIKE 'application/%' OR ${MediaStore.Files.FileColumns.MIME_TYPE} LIKE 'text/%'"),
            )
            Info(st.totalBytes, st.availableBytes, cats)
        }
    }
    AlertDialog(onClose, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp), title = { Text(stringResource(R.string.fm_storage)) },
        text = {
            val i = info
            if (i == null) CircularProgressIndicator(color = Mtf.Accent) else Column {
                val used = i.total - i.free
                Text("${fmtBytes(used)} / ${fmtBytes(i.total)}", style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator({ if (i.total > 0) used.toFloat() / i.total else 0f }, Modifier.fillMaxWidth().padding(vertical = 8.dp).height(8.dp).clip(CircleShape), color = Mtf.Accent, trackColor = Color(0xFF1A1C20))
                KeyValue(stringResource(R.string.fm_free), fmtBytes(i.free))
                i.cats.forEach { (t, b) -> KeyValue(stringResource(t), fmtBytes(b)) }
                KeyValue(stringResource(R.string.fm_cat_other), fmtBytes((used - i.cats.sumOf { it.second }).coerceAtLeast(0)))
            }
        }, confirmButton = { TextButton(onClose) { Text(stringResource(R.string.close)) } })
}

@Composable
fun RecentDialog(onClose: () -> Unit, onPick: (File) -> Unit) {
    val ctx = LocalContext.current
    val list by produceState<List<File>?>(null) {
        value = withContext(Dispatchers.IO) {
            val out = ArrayList<File>()
            runCatching {
                @Suppress("DEPRECATION") val dataCol = MediaStore.MediaColumns.DATA
                ctx.contentResolver.query(MediaStore.Files.getContentUri("external"), arrayOf(dataCol, MediaStore.Files.FileColumns.MEDIA_TYPE),
                    "${MediaStore.Files.FileColumns.MIME_TYPE} IS NOT NULL", null, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
                    while (c.moveToNext() && out.size < 100) { val p = c.getString(0) ?: continue; val f = File(p); if (f.isFile && !f.name.startsWith(".")) out += f }
                }
            }
            out
        }
    }
    AlertDialog(onClose, containerColor = Color(0xFF0E0F12), shape = RoundedCornerShape(22.dp), title = { Text(stringResource(R.string.fm_recent)) },
        text = {
            val l = list
            if (l == null) CircularProgressIndicator(color = Mtf.Accent)
            else Column(Modifier.verticalScroll(rememberScrollState())) {
                if (l.isEmpty()) Note(stringResource(R.string.empty_folder))
                l.forEach { f ->
                    val rf = RFile(f.name, f.absolutePath, false, f.length(), f.lastModified())
                    ListRow(f.name, fileSub(rf), leading = { FileThumb(rf, true, 34.dp) }) { onPick(f) }
                }
            }
        }, confirmButton = { TextButton(onClose) { Text(stringResource(R.string.close)) } })
}
