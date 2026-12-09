package com.aligap.lantoolkit.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.LyricsDoc
import com.aligap.lantoolkit.net.MusicTags
import com.aligap.lantoolkit.net.TrackTags
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private fun mmss(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }

/** Music player with album art and synced lyrics (LRC embedded in the file, ID3 SYLT, or a sidecar .lrc). */
@Composable
fun MusicPlayer(files: List<File>, start: Int, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var index by remember { mutableIntStateOf(start.coerceIn(0, (files.size - 1).coerceAtLeast(0))) }
    val file = files.getOrNull(index) ?: return
    val player = remember {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItems(files.map { MediaItem.fromUri(android.net.Uri.fromFile(it)) }, index, 0L); prepare(); playWhenReady = true
        }
    }
    DisposableEffect(player) {
        val l = object : Player.Listener { override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { index = player.currentMediaItemIndex } }
        player.addListener(l); onDispose { player.removeListener(l); player.release() }
    }
    // Tags/lyrics of the track that is *shown*. When the song changes, the previous track's layout stays until the new
    // track's tags are loaded (or instantly from the cache), so the cover and the lyrics layouts never flash in between.
    val tagCache = remember { HashMap<String, TrackTags>() }
    var shown by remember { mutableStateOf<Pair<String, TrackTags?>?>(null) }
    LaunchedEffect(file.path) {
        if (!tagCache.containsKey(file.path)) {
            val t = withContext(Dispatchers.IO) { runCatching { MusicTags.read(file) }.getOrNull() } ?: TrackTags(null, null, null, null, null)
            tagCache[file.path] = t
        }
        shown = file.path to tagCache[file.path]
        // prefetch the neighbouring tracks' lyrics/art
        listOf(index + 1, index - 1, index + 2).mapNotNull { files.getOrNull(it) }.forEach { n ->
            if (!tagCache.containsKey(n.path)) tagCache[n.path] = withContext(Dispatchers.IO) { runCatching { MusicTags.read(n) }.getOrNull() ?: TrackTags(null, null, null, null, null) }
        }
    }
    val tags = shown?.second
    val loaded = shown != null
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(true) }
    val appVisible by com.aligap.lantoolkit.ui.rememberAppInForeground()
    LaunchedEffect(player, appVisible) {
        if (!appVisible) return@LaunchedEffect
        while (true) { pos = player.currentPosition; dur = player.duration.coerceAtLeast(0); playing = player.isPlaying; delay(250) }
    }
    var showLyrics by remember { mutableStateOf(true) }
    var seekDrag by remember { mutableStateOf<Float?>(null) }

    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // Compose dialogs do not always receive the window insets (Compose < 1.8), so also take them from the activity window
        val view = androidx.compose.ui.platform.LocalView.current
        val density = androidx.compose.ui.platform.LocalDensity.current
        val activityInsets = remember(view) {
            val act = generateSequence(view.context) { (it as? android.content.ContextWrapper)?.baseContext }.filterIsInstance<android.app.Activity>().firstOrNull()
            act?.window?.decorView?.let { androidx.core.view.ViewCompat.getRootWindowInsets(it) }
        }
        fun bottomInset(local: Int) = maxOf(local, activityInsets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars() or androidx.core.view.WindowInsetsCompat.Type.systemGestures())?.bottom ?: 0)
        val navBottom = with(density) { bottomInset(WindowInsets.navigationBars.getBottom(this)).toDp() }
        Column(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding()) {
            MetalHeaderBox {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
                    Column(Modifier.weight(1f)) {
                        val shownFile = files.firstOrNull { it.path == shown?.first } ?: file
                        Text(tags?.title ?: shownFile.nameWithoutExtension, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Content))
                        Text(listOfNotNull(tags?.artist, tags?.album).joinToString(" · ").ifEmpty { shownFile.name }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content), color = Mtf.Highlight)
                    }
                    if (tags?.lyrics != null) IconButton({ showLyrics = !showLyrics }) { Icon(if (showLyrics) Icons.Filled.Album else Icons.Filled.Lyrics, stringResource(R.string.mp_lyrics), tint = Mtf.Accent) }
                }
            }
            val doc = tags?.lyrics
            Box(Modifier.weight(1f).fillMaxWidth().animateContentSize()) {
                if (!loaded) {
                    // first open: keep the area empty (black) instead of flashing the cover layout
                } else if (doc != null && showLyrics) {
                    Column(Modifier.fillMaxSize()) {
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Cover(tags?.cover, 52.dp)
                            Gap(10.dp)
                            Text(if (doc.synced) stringResource(R.string.mp_synced, doc.source) else stringResource(R.string.mp_plain, doc.source), style = MaterialTheme.typography.labelSmall, color = Color(0xFF8A8F98))
                        }
                        LyricsView(doc, pos) { player.seekTo(it); player.play() }
                    }
                } else Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Cover(tags?.cover, 300.dp)
                    if (tags != null && doc == null) { VGap(14.dp); Text(stringResource(R.string.mp_no_lyrics), color = Color(0xFF8A8F98), style = MaterialTheme.typography.bodySmall) }
                }
            }
            // transport
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = navBottom + 12.dp)) {
                Slider(seekDrag ?: pos.toFloat().coerceIn(0f, dur.toFloat().coerceAtLeast(1f)), { seekDrag = it }, valueRange = 0f..dur.toFloat().coerceAtLeast(1f),
                    onValueChangeFinished = { seekDrag?.let { player.seekTo(it.toLong()) }; seekDrag = null },
                    colors = SliderDefaults.colors(thumbColor = Mtf.Accent, activeTrackColor = Mtf.Accent, inactiveTrackColor = Color(0xFF2A2E35)))
                Row { Text(mmss(seekDrag?.toLong() ?: pos), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)); Text(mmss(dur), style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ if (player.currentPosition > 3000 || !player.hasPreviousMediaItem()) player.seekTo(0) else player.seekToPreviousMediaItem() }) { Icon(Icons.Filled.SkipPrevious, null, Modifier.size(34.dp)) }
                    IconButton({ player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0)) }) { Icon(Icons.Filled.Replay10, null, Modifier.size(30.dp)) }
                    Box(Modifier.size(64.dp).clip(RoundedCornerShape(32.dp)).background(BlueGlossBrush).metallicBorder(RoundedCornerShape(32.dp)).clickable { if (player.isPlaying) player.pause() else player.play() }, contentAlignment = Alignment.Center) {
                        Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, Modifier.size(36.dp), tint = Color.White)
                    }
                    IconButton({ player.seekTo(player.currentPosition + 10_000) }) { Icon(Icons.Filled.Forward10, null, Modifier.size(30.dp)) }
                    IconButton({ if (player.hasNextMediaItem()) player.seekToNextMediaItem() }, enabled = index < files.lastIndex) { Icon(Icons.Filled.SkipNext, null, Modifier.size(34.dp)) }
                }
            }
        }
    }
}

@Composable
private fun Cover(bytes: ByteArray?, size: androidx.compose.ui.unit.Dp) {
    val shape = RoundedCornerShape(if (size > 100.dp) 22.dp else 10.dp)
    if (bytes != null) coil3.compose.AsyncImage(bytes, null, Modifier.size(size).clip(shape).metallicBorder(shape), contentScale = ContentScale.Crop)
    else Box(Modifier.size(size).clip(shape).background(CardBrush).metallicBorder(shape), contentAlignment = Alignment.Center) { Icon(Icons.Filled.MusicNote, null, Modifier.fillMaxSize(0.45f), tint = Mtf.Accent) }
}

/** Lyrics list: current line highlighted (word-by-word for enhanced LRC) and kept centred; tap a line to seek; manual scroll pauses following for 3 s. */
@Composable
fun LyricsView(doc: LyricsDoc, posMs: Long, onSeek: (Long) -> Unit) {
    val state = rememberLazyListState()
    val cur = doc.indexAt(posMs)
    var userScrollAt by remember { mutableLongStateOf(0L) }
    val nested = remember { object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset { if (source == NestedScrollSource.UserInput) userScrollAt = System.currentTimeMillis(); return Offset.Zero }
    } }
    LaunchedEffect(cur, userScrollAt) {
        if (!doc.synced || cur < 0) return@LaunchedEffect
        val wait = 3000 - (System.currentTimeMillis() - userScrollAt)
        if (wait > 0) delay(wait)
        val viewport = state.layoutInfo.viewportSize.height
        val item = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == cur }?.size ?: 120
        // +1: a leading spacer item
        state.animateScrollToItem(cur + 1, -(viewport / 2 - item / 2))
    }
    LazyColumn(Modifier.fillMaxSize().nestedScroll(nested), state = state, horizontalAlignment = Alignment.CenterHorizontally) {
        item { Spacer(Modifier.height(160.dp)) }
        itemsIndexed(doc.lines) { i, l ->
            val active = i == cur
            val past = doc.synced && cur >= 0 && i < cur
            val color = when { !doc.synced -> Color(0xFFDADDE2); active -> Color.White; past -> Color(0xFF6E737B); else -> Color(0xFF9AA0A8) }
            val style = TextStyle(fontSize = if (active) 24.sp else 19.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, lineHeight = if (active) 32.sp else 27.sp,
                textAlign = TextAlign.Center, textDirection = TextDirection.Content)
            val text = if (active && l.words.isNotEmpty()) buildAnnotatedString {
                l.words.forEach { w -> withStyle(SpanStyle(color = if (w.timeMs <= posMs) Mtf.Accent else Color.White)) { append(w.text) } }
            } else buildAnnotatedString { append(l.text.ifBlank { "♪" }) }
            Text(text, Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).then(if (doc.synced && l.timeMs >= 0) Modifier.clickable { onSeek(l.timeMs) } else Modifier)
                .padding(horizontal = 22.dp, vertical = 9.dp), color = if (active && l.words.isEmpty()) Mtf.Accent else color, style = style)
        }
        item { Spacer(Modifier.height(240.dp)) }
    }
}
