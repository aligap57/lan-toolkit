package com.aligap.lantoolkit.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.aligap.lantoolkit.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** A GitHub release of the app. */
data class ReleaseInfo(val tag: String, val body: String, val apkUrl: String?, val apkName: String?, val apkSize: Long)

sealed interface CheckResult {
    data class Available(val release: ReleaseInfo) : CheckResult
    data class UpToDate(val latest: String) : CheckResult
    object Offline : CheckResult
    object RateLimited : CheckResult
    data class Failed(val message: String) : CheckResult
}

/** In-app update checker/installer backed by the public GitHub releases of aligap57/lan-toolkit. */
object Updater {
    const val API = "https://api.github.com/repos/aligap57/lan-toolkit/releases/latest"
    private const val DAY = 24 * 60 * 60 * 1000L

    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).followRedirects(true).build() }

    // ------------------------------------------------------------ pure helpers (unit tested)

    /** "v1.2.10" / "1.3" / "1.3.0-beta" -> [1,2,10]; null when there is no leading number. */
    fun parseVersion(v: String): List<Int>? {
        val m = Regex("""^\s*[vV]?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:\.(\d+))?""").find(v) ?: return null
        return m.groupValues.drop(1).filter { it.isNotEmpty() }.map { it.toInt() }
    }

    fun isNewer(remote: String, local: String): Boolean {
        val r = parseVersion(remote) ?: return false
        val l = parseVersion(local) ?: return true
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }; val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    fun parseRelease(json: String): ReleaseInfo? = runCatching {
        val o = JSONObject(json)
        val tag = o.optString("tag_name").ifBlank { return null }
        val assets = o.optJSONArray("assets")
        var url: String? = null; var name: String? = null; var size = 0L
        if (assets != null) for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name").endsWith(".apk", true)) { url = a.optString("browser_download_url").ifBlank { null }; name = a.optString("name"); size = a.optLong("size"); break }
        }
        ReleaseInfo(tag, o.optString("body"), url, name, size)
    }.getOrNull()

    /** The part of the release notes in the app language: English before the `---` line, Persian inside `<div dir="rtl">`. */
    fun notesFor(body: String, persian: Boolean): String {
        val parts = body.replace("\r\n", "\n").split(Regex("(?m)^\\s*---\\s*$"), limit = 2)
        val en = parts[0].trim()
        val faRaw = parts.getOrNull(1)
        val fa = faRaw?.let { Regex("(?s)<div[^>]*dir=\"rtl\"[^>]*>(.*?)</div>").find(it)?.groupValues?.get(1) ?: it }?.trim()
        return if (persian && !fa.isNullOrBlank()) fa else en
    }

    // ------------------------------------------------------------ check

    suspend fun check(): CheckResult = withContext(Dispatchers.IO) {
        try {
            http.newCall(Request.Builder().url(API).header("Accept", "application/vnd.github+json").header("User-Agent", "LAN-Toolkit/${BuildConfig.VERSION_NAME}").build()).execute().use { r ->
                if (r.code == 429 || (r.code == 403 && r.header("x-ratelimit-remaining") == "0")) return@withContext CheckResult.RateLimited
                if (r.code == 404) return@withContext CheckResult.UpToDate(BuildConfig.VERSION_NAME)
                if (!r.isSuccessful) return@withContext CheckResult.Failed("HTTP ${r.code}")
                val rel = parseRelease(r.body?.string().orEmpty()) ?: return@withContext CheckResult.Failed("bad response")
                if (isNewer(rel.tag, BuildConfig.VERSION_NAME)) CheckResult.Available(rel) else CheckResult.UpToDate(rel.tag.trimStart('v', 'V'))
            }
        } catch (e: java.net.UnknownHostException) { CheckResult.Offline }
        catch (e: java.net.SocketTimeoutException) { CheckResult.Offline }
        catch (e: java.net.ConnectException) { CheckResult.Offline }
        catch (e: IOException) { CheckResult.Failed(e.message ?: "network error") }
        catch (e: Exception) { CheckResult.Failed(e.message ?: e.javaClass.simpleName) }
    }

    /** Release notes of the installed version (by tag v<versionName>, then <versionName>); null if unavailable. */
    suspend fun installedNotes(): ReleaseInfo? = withContext(Dispatchers.IO) {
        for (tag in listOf("v${BuildConfig.VERSION_NAME}", BuildConfig.VERSION_NAME)) {
            val r = runCatching {
                http.newCall(Request.Builder().url("https://api.github.com/repos/aligap57/lan-toolkit/releases/tags/$tag").header("Accept", "application/vnd.github+json").header("User-Agent", "LAN-Toolkit/${BuildConfig.VERSION_NAME}").build()).execute().use { resp ->
                    if (resp.isSuccessful) parseRelease(resp.body?.string().orEmpty()) else null
                }
            }.getOrNull()
            if (r != null) return@withContext r
        }
        null
    }

    fun autoEnabled(ctx: Context) = Prefs.bool(ctx, "update_auto", true)
    fun skipped(ctx: Context) = Prefs.get(ctx, "update_skip", "")
    fun skip(ctx: Context, tag: String) = Prefs.put(ctx, "update_skip", tag)

    /** Automatic check: at most once a day, honouring the setting and the skipped version. Returns a release to offer, or null. */
    suspend fun autoCheck(ctx: Context, now: Long = System.currentTimeMillis()): ReleaseInfo? {
        if (!autoEnabled(ctx)) return null
        val last = Prefs.get(ctx, "update_last", "0").toLongOrNull() ?: 0L
        if (now - last < DAY && now >= last) return null
        val r = check()
        if (r !is CheckResult.Offline) Prefs.put(ctx, "update_last", now.toString())
        return (r as? CheckResult.Available)?.release?.takeIf { it.tag != skipped(ctx) }
    }

    /**
     * Deletes downloaded update APKs in cacheDir/update whose version is not newer than the installed app
     * (i.e. the update was installed, or is stale). Version comes from the APK itself, falling back to the file name.
     */
    @Suppress("DEPRECATION")
    fun cleanupDownloads(ctx: Context) {
        val dir = File(ctx.cacheDir, "update")
        val files = dir.listFiles() ?: return
        val installed = BuildConfig.VERSION_NAME
        for (f in files) {
            if (!f.isFile) continue
            val fromApk = if (f.name.endsWith(".apk", true)) runCatching { ctx.packageManager.getPackageArchiveInfo(f.path, 0)?.versionName }.getOrNull() else null
            val v = fromApk ?: Regex("""(\d+(?:\.\d+)+)""").find(f.name)?.groupValues?.get(1)
            if (v == null || !isNewer(v, installed)) f.delete()
        }
    }

    // ------------------------------------------------------------ download / verify / install

    /** Downloads the release APK into the cache dir, reporting progress as 0..1 (or null when the size is unknown). */
    suspend fun download(ctx: Context, rel: ReleaseInfo, onProgress: (Float?) -> Unit): File = withContext(Dispatchers.IO) {
        val url = rel.apkUrl ?: throw IOException("no apk")
        val dir = File(ctx.cacheDir, "update").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val out = File(dir, "LAN-Toolkit-${rel.tag.trimStart('v', 'V')}.apk")
        http.newCall(Request.Builder().url(url).header("User-Agent", "LAN-Toolkit/${BuildConfig.VERSION_NAME}").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val body = r.body ?: throw IOException("empty")
            val total = body.contentLength().takeIf { it > 0 } ?: rel.apkSize.takeIf { it > 0 }
            var done = 0L
            body.byteStream().use { inp -> out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = inp.read(buf); if (n < 0) break
                    o.write(buf, 0, n); done += n
                    onProgress(total?.let { (done.toFloat() / it).coerceIn(0f, 1f) })
                }
            } }
            if (total != null && done != total) throw IOException("incomplete download")
        }
        out
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Suppress("DEPRECATION")
    private fun signers(pi: PackageInfo?): Set<String> {
        if (pi == null) return emptySet()
        return if (Build.VERSION.SDK_INT >= 28) {
            val si = pi.signingInfo ?: return emptySet()
            (if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory)?.map { sha256(it.toByteArray()) }?.toSet() ?: emptySet()
        } else pi.signatures?.map { sha256(it.toByteArray()) }?.toSet() ?: emptySet()
    }

    /** True when the downloaded APK is this app (same package), is newer, and is signed with the same certificate as the installed app. */
    @Suppress("DEPRECATION")
    fun verifyApk(ctx: Context, apk: File): Boolean {
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = runCatching { pm.getPackageArchiveInfo(apk.path, flags) }.getOrNull() ?: return false
        if (archive.packageName != ctx.packageName) return false
        val installed = runCatching { pm.getPackageInfo(ctx.packageName, flags) }.getOrNull() ?: return false
        val a = signers(archive); val b = signers(installed)
        return a.isNotEmpty() && a.any { it in b }
    }

    fun canInstall(ctx: Context) = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(ctx: Context) {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
