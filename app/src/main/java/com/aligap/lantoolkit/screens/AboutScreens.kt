package com.aligap.lantoolkit.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aligap.lantoolkit.BuildConfig
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.ui.*

const val REPO_URL = "https://github.com/aligap57/lan-toolkit"

data class Credit(val name: String, val descEn: String, val descFa: String, val url: String)
data class OssLib(val name: String, val version: String, val license: String, val url: String)

/** Protocol references used to build the AirPlay features (read as documentation; no code from them is included). */
val CREDITS = listOf(
    Credit("UxPlay (FDH2)", "AirPlay receiver; its source documents the AirPlay mirroring protocol", "گیرنده AirPlay؛ سورس آن پروتکل آینه‌کردن AirPlay را مستند می‌کند", "https://github.com/FDH2/UxPlay"),
    Credit("android-airplay-server / Mirror (jqssun)", "AirPlay Server (Mirror) receiver based on UxPlay; reference for what receivers accept", "گیرنده AirPlay Server (Mirror) مبتنی بر UxPlay؛ مرجع برای اینکه گیرنده‌ها چه چیزی را می‌پذیرند", "https://github.com/jqssun/android-airplay-server"),
    Credit("android-display-mirror (jqssun)", "Android display mirroring app with an AirPlay sender; protocol reference", "برنامه آینه‌کردن صفحه اندروید با ارسال‌کننده AirPlay؛ مرجع پروتکل", "https://github.com/jqssun/android-display-mirror"),
    Credit("doubletake (omarroth)", "Desktop AirPlay mirroring sender; protocol reference for mirroring packets", "ارسال‌کننده آینه‌کردن AirPlay برای دسکتاپ؛ مرجع پروتکل بسته‌های آینه‌کردن", "https://github.com/omarroth/doubletake"),
)

/** Bundled open-source libraries (hand-maintained; keep in sync with app/build.gradle.kts). */
val OSS_LIBS = listOf(
    OssLib("AndroidX / Jetpack (Core, Activity, AppCompat, Lifecycle, Navigation, WorkManager)", "", "Apache-2.0", "https://github.com/androidx/androidx"),
    OssLib("Jetpack Compose (UI, Foundation, Material 3, Icons)", "2024.10.01", "Apache-2.0", "https://developer.android.com/jetpack/compose"),
    OssLib("AndroidX Media3 (ExoPlayer, RTSP, UI, Session)", "1.5.1", "Apache-2.0", "https://github.com/androidx/media"),
    OssLib("Kotlin & kotlinx.coroutines", "1.8.1", "Apache-2.0", "https://github.com/Kotlin/kotlinx.coroutines"),
    OssLib("OkHttp (Square)", "4.12.0", "Apache-2.0", "https://github.com/square/okhttp"),
    OssLib("Coil 3 (image loading)", "3.0.4", "Apache-2.0", "https://github.com/coil-kt/coil"),
    OssLib("Telephoto zoomable-image", "0.14.0", "Apache-2.0", "https://github.com/saket/telephoto"),
    OssLib("Apache Commons Net", "3.11.1", "Apache-2.0", "https://commons.apache.org/proper/commons-net/"),
    OssLib("dnsjava", "3.6.2", "BSD-3-Clause", "https://github.com/dnsjava/dnsjava"),
    OssLib("JSch (mwiede fork)", "0.2.21", "BSD-3-Clause", "https://github.com/mwiede/jsch"),
    OssLib("jcifs-ng (SMB)", "2.1.10", "LGPL-2.1", "https://github.com/AgNO3/jcifs-ng"),
    OssLib("Eclipse Paho MQTT client", "1.2.5", "EPL-2.0 / EDL-1.0", "https://github.com/eclipse-paho/paho.mqtt.java"),
    OssLib("NanoHTTPD", "2.3.1", "BSD-3-Clause", "https://github.com/NanoHttpd/nanohttpd"),
    OssLib("SLF4J", "2.0.16", "MIT", "https://www.slf4j.org/"),
    OssLib("jaudiotagger (music tags)", "3.0.1", "LGPL-2.1 / LGPL-3.0", "https://bitbucket.org/ijabz/jaudiotagger"),
    OssLib("Vazirmatn font", "", "SIL Open Font License 1.1", "https://github.com/rastikerdar/vazirmatn"),
    OssLib("IEEE OUI vendor database", "", "Public data (IEEE)", "https://standards-oui.ieee.org/"),
)

fun openLink(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable
private fun LinkRow(title: String, sub: String?, url: String) {
    val ctx = LocalContext.current
    ListRow(title, (if (sub.isNullOrBlank()) listOf() else listOf(sub)) .plus(url.removePrefix("https://")).joinToString("\n"), onClick = { openLink(ctx, url) },
        trailing = { Icon(Icons.Filled.OpenInNew, null, tint = Mtf.Highlight) })
}

/** Settings › About & credits. */
@Composable
fun AboutCreditsSettings() {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val fa = LocalContext.current.resources.configuration.locales[0].language == "fa"
    MetalCard(Modifier.fillMaxWidth()) {
        KeyValue("LAN Toolkit", BuildConfig.VERSION_NAME)
        KeyValue(stringResource(R.string.about_license), "GPL-3.0")
        ListRow(stringResource(R.string.about_repo), REPO_URL.removePrefix("https://"), onClick = { openLink(ctx, REPO_URL) },
            trailing = { Icon(Icons.Filled.OpenInNew, null, tint = Mtf.Highlight) })
    }
    Spacer(Modifier.height(8.dp))
    MetalCard(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.credits_thanks), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.credits_intro), style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA0A8))
        Spacer(Modifier.height(4.dp))
        CREDITS.forEach { c -> LinkRow(c.name, if (fa) c.descFa else c.descEn, c.url) }
        Spacer(Modifier.height(4.dp))
        MetalOutlinedButton(stringResource(R.string.oss_title), { nav.tool("licenses") }, Modifier.fillMaxWidth(), icon = Icons.Filled.Info)
    }
}

/** Tools route "licenses": bundled open-source libraries and their licenses. */
@Composable
fun LicensesScreen(@Suppress("UNUSED_PARAMETER") args: ToolArgs) {
    val nav = LocalNav.current
    ToolScaffold(stringResource(R.string.oss_title), nav::back) {
        Note(stringResource(R.string.oss_intro))
        OSS_LIBS.forEach { l ->
            LinkRow(l.name + if (l.version.isNotBlank()) " ${l.version}" else "", stringResource(R.string.oss_license, l.license), l.url)
        }
        Note("LGPL: ${stringResource(R.string.oss_lgpl_note)}")
    }
}
