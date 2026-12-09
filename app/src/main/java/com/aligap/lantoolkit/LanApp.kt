package com.aligap.lantoolkit

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.aligap.lantoolkit.data.Prefs

class LanApp : Application(), coil3.SingletonImageLoader.Factory {
    override fun newImageLoader(context: coil3.PlatformContext): coil3.ImageLoader = com.aligap.lantoolkit.ui.Images.loader(context)

    override fun onCreate() {
        super.onCreate()
        com.aligap.lantoolkit.data.Playback.app = applicationContext
        Thread { runCatching { com.aligap.lantoolkit.data.Updater.cleanupDownloads(applicationContext) } }.start()
        if (BuildConfig.DEBUG) android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().penaltyLog().build())
        // English is the default UI language unless the user picked another one in Settings.
        val lang = Prefs.get(this, "lang", "en")
        if (lang != "system" && AppCompatDelegate.getApplicationLocales().isEmpty) AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
    }
}
