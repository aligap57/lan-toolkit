package com.aligap.lantoolkit.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.aligap.lantoolkit.R

internal fun Context.findActivityOrNull(): Activity? = generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

/**
 * True full-screen video player: an overlay in the (edge-to-edge) activity, immersive (system bars hidden, swipe brings them back),
 * with the PlayerView's own controls (auto-hide), a rotate button (sensor landscape / portrait) and a fit / fill / zoom toggle.
 * Orientation and system bars are restored when it closes.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun VideoPlayerScreen(url: String, title: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val activity = remember { ctx.findActivityOrNull() }
    var err by remember { mutableStateOf<String?>(null) }
    var landscape by remember { mutableStateOf(false) }
    var resize by remember { mutableIntStateOf(0) }
    var chromeVisible by remember { mutableStateOf(true) }   // 0 fit, 1 fill (stretch), 2 zoom (crop)
    val player = remember(url) {
        ExoPlayer.Builder(ctx).build().apply {
            addListener(object : Player.Listener { override fun onPlayerError(error: PlaybackException) { err = error.errorCodeName + ": " + (error.cause?.message ?: error.message ?: "") } })
            setMediaItem(MediaItem.fromUri(url)); prepare(); playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    DisposableEffect(activity) {
        val act = activity
        val original = act?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val controller = act?.let { WindowCompat.getInsetsController(it.window, it.window.decorView) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            act?.requestedOrientation = original
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    BackHandler(onBack = onClose)
    val modes = listOf(AspectRatioFrameLayout.RESIZE_MODE_FIT, AspectRatioFrameLayout.RESIZE_MODE_FILL, AspectRatioFrameLayout.RESIZE_MODE_ZOOM)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { c ->
                PlayerView(c).apply {
                    this.player = player
                    useController = true
                    controllerShowTimeoutMs = 3000
                    controllerAutoShow = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    setBackgroundColor(android.graphics.Color.BLACK)
                    setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> chromeVisible = v == android.view.View.VISIBLE })
                }
            },
            update = { it.player = player; it.resizeMode = modes[resize] },
            modifier = Modifier.fillMaxSize(),
        )
        // top bar follows the PlayerView controller: tap the video to show/hide both
        androidx.compose.animation.AnimatedVisibility(chromeVisible, Modifier.align(Alignment.TopCenter),
            enter = androidx.compose.animation.fadeIn(), exit = androidx.compose.animation.fadeOut()) {
        Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.45f)).statusBarsPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = Color.White) }
            Text(title, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            IconButton({ resize = (resize + 1) % 3 }) {
                Icon(when (resize) { 1 -> Icons.Filled.AspectRatio; 2 -> Icons.Filled.ZoomOutMap; else -> Icons.Filled.FitScreen }, stringResource(R.string.vp_resize), tint = Color.White)
            }
            IconButton({
                landscape = !landscape
                activity?.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }) { Icon(if (landscape) Icons.Filled.StayCurrentPortrait else Icons.Filled.ScreenRotation, stringResource(R.string.vp_rotate), tint = Color.White) }
        }
        }
        err?.let { Text(it, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp), color = MtfDanger) }
    }
}

private val MtfDanger get() = com.aligap.lantoolkit.ui.Mtf.Danger
