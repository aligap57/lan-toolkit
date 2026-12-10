package com.aligap.lantoolkit

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.aligap.lantoolkit.data.Inventory
import com.aligap.lantoolkit.data.Notify
import com.aligap.lantoolkit.ui.AppShell
import com.aligap.lantoolkit.ui.LanTheme

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Notify.ensure(this)
        Thread { Inventory.load(applicationContext); com.aligap.lantoolkit.net.Oui.load(applicationContext) }.start()
        val route = intent?.getStringExtra("route")
        if (intent?.getBooleanExtra("open_player", false) == true) openPlayerFromIntent()
        com.aligap.lantoolkit.data.Playback.reconnectIfRunning()
        setContent { LanTheme { AppShell(route) } }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("route")?.takeIf { it != "home" }?.let { PendingRoute.route.value = it }
        if (intent.getBooleanExtra("open_player", false)) openPlayerFromIntent()
    }

    /** Tapped the media notification: reconnect to the playing service and show the player. */
    private fun openPlayerFromIntent() {
        com.aligap.lantoolkit.data.Playback.connect { c -> if (c.mediaItemCount > 0) com.aligap.lantoolkit.data.Playback.showPlayer = true }
    }
}

/** A route requested by a notification tap while the activity is already running (handled by AppShell). */
object PendingRoute { val route = kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }
