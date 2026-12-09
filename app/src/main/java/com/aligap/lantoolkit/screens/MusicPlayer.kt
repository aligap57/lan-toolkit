package com.aligap.lantoolkit.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.media3.common.Player
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.LyricsDoc
import com.aligap.lantoolkit.data.Playback
import com.aligap.lantoolkit.data.TagCache
import com.aligap.lantoolkit.net.TrackTags
import com.aligap.lantoolkit.ui.*
import kotlinx.coroutines.delay
import java.io.File

private fun mmss(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }

/** Full-screen music player (rendered as an overlay in the activity, so system-bar insets are the activity's). Controls the [Playback] service. */
@Composable
fun MusicPlayer(onClose: () -> Unit) {
    val player = Playback.controller
    if (player == null) { LaunchedEffect(Unit) { Playback.connect() }; Box(Modifier.fillMaxSize().background(Color.Black)); return }
    var index by remember(player) { mutableIntStateOf(player.currentMediaItemIndex) }
    var count by remember(player) { mutableIntStateOf(player.mediaItemCount) }
    var playing by remember(player) { mutableStateOf(player.isPlaying) }
    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) { index = p.currentMediaItemIndex; count = p.mediaItemCount; playing = p.isPlaying }
        }
        player.addListener(l); onDispose { player.removeListener(l) }
    }
    val files = remember(player, count) { (0 until count).map { File(player.getMediaItemAt(it).mediaId) } }
    val file = files.getOrNull(index) ?: run { Box(Modifier.fillMaxSize().background(Color.Black)); return }
    // Tags/lyrics of the track that is *shown*. When the song changes, the previous track's layout stays until the new
    // track's tags are loaded (or instantly from the cache), so the cover and the lyrics layouts never flash in between.
    var shown by remember { mutableStateOf<Pair<String, TrackTags?>?>(null) }
    LaunchedEffect(file.path) {
        val t = TagCache.get(file)
        shown = file.path to t
        // prefetch the neighbouring tracks' lyrics/art
        listOf(index + 1, index - 1).mapNotNull { files.getOrNull(it) }.forEach { TagCache.get(it) }
    }
    val tags = shown?.second
    val loaded = shown != null
    var pos by remember { mutableLongStateOf(player.currentPosition) }
    var dur by remember { mutableLongStateOf(player.duration.coerceAtLeast(0)) }
    val appVisible by com.aligap.lantoolkit.ui.rememberAppInForeground()
    LaunchedEffect(player, appVisible) {
        if (!appVisible) return@LaunchedEffect
        while (true) { pos = player.currentPosition; dur = player.duration.coerceAtLeast(0); delay(250) }
    }
    var showLyrics by remember { mutableStateOf(true) }
    var seekDrag by remember { mutableStateOf<Float?>(null) }

    // overlay: swallow touches so nothing underneath reacts; insets are those of the (edge-to-edge) activity window
    run {
        Column(Modifier.fillMaxSize().background(Color.Black).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}.statusBarsPadding()) {
            val collapsePx = with(androidx.compose.ui.platform.LocalDensity.current) { 90.dp.toPx() }
            var headerDrag by remember { mutableFloatStateOf(0f) }
            MetalHeaderBox(Modifier.pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = { headerDrag = 0f },
                    onVerticalDrag = { _, dy -> headerDrag += dy },
                    onDragEnd = { if (headerDrag > collapsePx) onClose() },
                )
            }) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.back), Modifier.size(30.dp)) }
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
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp).navigationBarsPadding().padding(bottom = 16.dp)) {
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
                    IconButton({ if (player.hasNextMediaItem()) player.seekToNextMediaItem() }, enabled = index < count - 1) { Icon(Icons.Filled.SkipNext, null, Modifier.size(34.dp)) }
                }
            }
        }
    }
}

@Composable
internal fun Cover(bytes: ByteArray?, size: androidx.compose.ui.unit.Dp) {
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

/** Compact "now playing" bar shown above the bottom navigation while music is playing in the background: cover, title/artist, play/pause, next, a thin progress line. Tap to expand. */
@Composable
fun MiniPlayer(withNavInset: Boolean) {
    if (!Playback.hasMedia || Playback.showPlayer) return
    val player = Playback.controller ?: return
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(player) {
        val l = object : Player.Listener { override fun onEvents(p: Player, events: Player.Events) { tick++ } }
        player.addListener(l); onDispose { player.removeListener(l) }
    }
    val appVisible by rememberAppInForeground()
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    LaunchedEffect(player, appVisible, tick) {
        while (appVisible) { pos = player.currentPosition; dur = player.duration.coerceAtLeast(0); delay(500) }
    }
    val path = remember(tick) { player.currentMediaItem?.mediaId }
    var tags by remember { mutableStateOf<TrackTags?>(null) }
    LaunchedEffect(path) { tags = path?.let { p -> TagCache.peek(p) ?: TagCache.get(File(p)) } }
    val artist = tags?.artist ?: player.mediaMetadata.artist?.toString()
    Column(Modifier.fillMaxWidth().background(HeaderBrush)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(MetallicSilverBrush))
        Box(Modifier.fillMaxWidth().height(3.dp).background(Color(0xFF1C1F24))) {
            val frac = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
            Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(Mtf.Accent))
        }
        Row(Modifier.fillMaxWidth().clickable { Playback.showPlayer = true }.padding(start = 10.dp, end = 2.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(tags?.cover, 44.dp)
            Gap(10.dp)
            Column(Modifier.weight(1f)) {
                Text(tags?.title ?: Playback.title ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content))
                if (!artist.isNullOrBlank()) Text(artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content), color = Mtf.Highlight)
            }
            IconButton({ if (player.isPlaying) player.pause() else player.play() }) {
                Icon(if (Playback.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, stringResource(R.string.mp_play_pause), tint = Color.White)
            }
            IconButton({ if (player.hasNextMediaItem()) player.seekToNextMediaItem() }, enabled = player.hasNextMediaItem()) { Icon(Icons.Filled.SkipNext, stringResource(R.string.mp_next), tint = Color.White) }
            IconButton({ Playback.stop() }) { Icon(Icons.Filled.Close, stringResource(R.string.mp_stop), tint = Color(0xFF9A9CA4)) }
        }
        if (withNavInset) Spacer(Modifier.navigationBarsPadding())
    }
}
