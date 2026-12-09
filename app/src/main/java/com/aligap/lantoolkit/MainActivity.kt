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
        setContent { LanTheme { AppShell(route) } }
    }
}
