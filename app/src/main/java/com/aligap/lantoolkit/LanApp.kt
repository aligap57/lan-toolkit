package com.aligap.lantoolkit

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.aligap.lantoolkit.data.Prefs

class LanApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // English is the default UI language unless the user picked another one in Settings.
        val lang = Prefs.get(this, "lang", "en")
        if (lang != "system" && AppCompatDelegate.getApplicationLocales().isEmpty) AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
    }
}
