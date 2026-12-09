package com.aligap.lantoolkit.data

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import com.aligap.lantoolkit.MainActivity
import com.aligap.lantoolkit.net.MusicTags
import com.aligap.lantoolkit.net.TrackTags
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/** Small shared cache of the tags/lyrics/cover of recently shown tracks (used by the player UI and the media notification). */
object TagCache {
    private val map = object : LinkedHashMap<String, TrackTags>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TrackTags>?) = size > 12
    }
    fun peek(path: String): TrackTags? = synchronized(map) { map[path] }
    suspend fun get(file: File): TrackTags {
        peek(file.path)?.let { return it }
        val t = withContext(Dispatchers.IO) { runCatching { MusicTags.read(file) }.getOrNull() } ?: TrackTags(null, null, null, null, null)
        synchronized(map) { map[file.path] = t }
        return t
    }
}

/**
 * Owns the ExoPlayer and the queue. Runs as a foreground media-playback service with a media notification, lock-screen controls,
 * audio focus and "pause when headphones are unplugged", so music keeps playing (and keeps its state) while the app UI comes and goes.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        Playback.serviceAlive = true
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).putExtra("open_player", true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, player).setId("lantoolkit").setSessionActivity(open).setCallback(object : MediaSession.Callback {
            override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
                Futures.immediateFuture(mediaItems.map { if (it.localConfiguration != null) it else it.buildUpon().setUri(Uri.fromFile(File(it.mediaId))).build() }.toMutableList())
        }).build()
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = enrich(player)
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (timeline.isEmpty) stopSelf() else enrich(player)
            }
            override fun onPlaybackStateChanged(state: Int) {
                // stopped (e.g. the media notification was dismissed while paused): drop the queue and stop the service
                if (state == Player.STATE_IDLE && player.mediaItemCount > 0 && player.playerError == null) { player.clearMediaItems(); stopSelf() }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (player.hasNextMediaItem()) { player.seekToNextMediaItem(); player.prepare(); player.play() }
            }
        })
    }

    /** Fills the title/artist/cover of the current item from its tags (for the notification and lock screen). Does not interrupt playback. */
    private fun enrich(player: Player) {
        val item = player.currentMediaItem ?: return
        if (item.mediaMetadata.extras?.getBoolean("tagged") == true) return
        scope.launch {
            val file = File(item.mediaId)
            val t = TagCache.get(file)
            val cur = player.currentMediaItem ?: return@launch
            if (cur.mediaId != item.mediaId || cur.mediaMetadata.extras?.getBoolean("tagged") == true) return@launch
            val art = t.cover?.let { withContext(Dispatchers.Default) { thumb(it) } }
            val md = MediaMetadata.Builder().setTitle(t.title ?: file.nameWithoutExtension).setArtist(t.artist).setAlbumTitle(t.album)
                .setExtras(Bundle().apply { putBoolean("tagged", true) })
                .apply { if (art != null) setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }.build()
            val idx = player.currentMediaItemIndex
            if (player.getMediaItemAt(idx).mediaId == item.mediaId) player.replaceMediaItem(idx, cur.buildUpon().setMediaMetadata(md).build())
        }
    }

    private fun thumb(bytes: ByteArray): ByteArray? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var s = 1; while (o.outWidth / s > 600 || o.outHeight / s > 600) s *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: return@runCatching null
        ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it); bmp.recycle() }.toByteArray()
    }.getOrNull()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Swiping the app away keeps music playing; if nothing is playing the service goes away with the app. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0 || p.playbackState == Player.STATE_ENDED) {
            Playback.release(); stopSelf()
        }
    }

    override fun onDestroy() {
        Playback.serviceAlive = false
        scope.cancel()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
        Playback.release()
    }
}

/** UI-side handle: connects a [MediaController] to the service and exposes the current playback state to Compose. */
object Playback {
    lateinit var app: Context
    @Volatile var serviceAlive = false
    var controller by mutableStateOf<MediaController?>(null); private set
    var hasMedia by mutableStateOf(false); private set
    var isPlaying by mutableStateOf(false); private set
    var title by mutableStateOf<String?>(null); private set
    /** Whether the full-screen player is shown. */
    var showPlayer by mutableStateOf(false)

    private var future: ListenableFuture<MediaController>? = null
    private val pending = ArrayList<(MediaController) -> Unit>()
    private var hadMedia = false

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            sync(player)
            if (hadMedia && player.mediaItemCount == 0) { hadMedia = false; android.os.Handler(android.os.Looper.getMainLooper()).post { release() } }
        }
    }

    private fun sync(p: Player) {
        hasMedia = p.mediaItemCount > 0
        if (hasMedia) hadMedia = true
        isPlaying = p.isPlaying
        title = p.mediaMetadata.title?.toString() ?: p.currentMediaItem?.mediaId?.let { File(it).nameWithoutExtension }
    }

    fun connect(onReady: ((MediaController) -> Unit)? = null) {
        controller?.let { onReady?.invoke(it); return }
        if (onReady != null) pending += onReady
        if (future != null) return
        val f = MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync()
        future = f
        f.addListener({
            val c = runCatching { f.get() }.getOrNull()
            if (c == null) { future = null; pending.clear(); return@addListener }
            c.addListener(listener); controller = c; sync(c)
            val todo = pending.toList(); pending.clear(); todo.forEach { it(c) }
        }, ContextCompat.getMainExecutor(app))
    }

    /** At app start: reattach to a running player (music kept playing in the background). */
    fun reconnectIfRunning() {
        if (!serviceAlive) return
        connect { c -> if (c.mediaItemCount == 0) release() }
    }

    fun release() {
        controller?.removeListener(listener)
        future?.let { MediaController.releaseFuture(it) }
        future = null; controller = null; hasMedia = false; isPlaying = false; title = null; hadMedia = false; showPlayer = false
        pending.clear()
    }

    /** Plays [files] starting at [start] and shows the player. The same queue keeps its position; another track in it is seeked to. */
    fun open(files: List<File>, start: Int) {
        if (files.isEmpty()) return
        showPlayer = true
        connect { c ->
            val same = c.mediaItemCount == files.size && files.indices.all { c.getMediaItemAt(it).mediaId == files[it].path }
            if (same) {
                if (c.currentMediaItemIndex != start) c.seekTo(start, 0L)
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                c.play()
            } else {
                c.setMediaItems(files.map { f ->
                    MediaItem.Builder().setMediaId(f.path).setUri(Uri.fromFile(f))
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(f.nameWithoutExtension).build()).build()
                }, start.coerceIn(0, files.lastIndex), 0L)
                c.prepare(); c.play()
            }
        }
    }

    fun stop() { controller?.stop() }
}
