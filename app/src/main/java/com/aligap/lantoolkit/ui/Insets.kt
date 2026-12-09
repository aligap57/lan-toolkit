package com.aligap.lantoolkit.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.view.View
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

private fun Context.findActivity(): Activity? = generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

private fun navBottomPx(v: View?): Int {
    val wi = v?.let { ViewCompat.getRootWindowInsets(it) } ?: return 0
    val a = wi.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
    val b = wi.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom
    val c = wi.getInsets(WindowInsetsCompat.Type.tappableElement()).bottom
    return maxOf(a, b, c)
}

/**
 * Height of the system navigation bar (3-button or gesture) in px, robust inside Compose Dialogs, which do not always get
 * the window insets dispatched. Takes the max of: the dialog's own decor view (live listener), the activity window, the Compose
 * insets, and — when everything reads 0 but a navigation bar exists — the platform `navigation_bar_height` dimen (~48dp 3-button).
 */
@Composable
fun rememberNavBarBottom(): State<Dp> {
    val view = LocalView.current
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val composeLocal = WindowInsets.navigationBars.getBottom(density)
    val px = remember { mutableIntStateOf(0) }

    fun recompute(fromListener: Int = 0) {
        val dialogView = (view.parent as? View) ?: view
        val activity = ctx.findActivity()
        var v = maxOf(fromListener, navBottomPx(view), navBottomPx(dialogView), navBottomPx(activity?.window?.decorView), composeLocal)
        if (v == 0) {
            val res = ctx.resources
            val id = res.getIdentifier("navigation_bar_height", "dimen", "android")
            val dimen = if (id > 0) res.getDimensionPixelSize(id) else 0
            val mode = runCatching { Settings.Secure.getInt(ctx.contentResolver, "navigation_mode", -1) }.getOrDefault(-1)
            // 3-button (0) / 2-button (1): the bar is ~48dp; gesture (2): a thin ~16-24dp handle area
            v = when (mode) { 2 -> with(density) { 24.dp.roundToPx() }; else -> if (dimen > 0) dimen else with(density) { 48.dp.roundToPx() } }
        }
        px.intValue = v
    }
    DisposableEffect(view) {
        val target = (view.parent as? View) ?: view
        val listener = androidx.core.view.OnApplyWindowInsetsListener { _, insets -> recompute(insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom); insets }
        ViewCompat.setOnApplyWindowInsetsListener(target, listener)
        ViewCompat.requestApplyInsets(target)
        onDispose { ViewCompat.setOnApplyWindowInsetsListener(target, null) }
    }
    LaunchedEffect(composeLocal) { recompute() }
    return remember(px.intValue, density) { mutableStateOf(with(density) { px.intValue.toDp() }) }
}
