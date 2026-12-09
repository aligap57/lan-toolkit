package com.aligap.lantoolkit.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.net.Probe
import com.aligap.lantoolkit.net.ProbeType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class WatchCheck(val at: Long, val up: Boolean, val ms: Double?)

data class WatchTarget(val id: String, val name: String, val host: String, val type: ProbeType, val port: Int = 0, val enabled: Boolean = true,
                       val up: Boolean? = null, val since: Long = 0, val history: List<WatchCheck> = emptyList()) {
    val tag: String get() = if (type == ProbeType.TCP) "TCP:${if (port > 0) port else 80}" else if (type == ProbeType.ICMP) "PING" else type.name
    fun uptime(windowMs: Long = Long.MAX_VALUE, now: Long = System.currentTimeMillis()): Double? {
        val h = history.filter { now - it.at <= windowMs }
        return if (h.isEmpty()) null else h.count { it.up } * 100.0 / h.size
    }
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("host", host).put("type", type.name).put("port", port).put("enabled", enabled)
        .put("up", up ?: JSONObject.NULL).put("since", since)
        .put("h", JSONArray(history.map { JSONArray().put(it.at).put(if (it.up) 1 else 0).put(it.ms ?: -1.0) }))
    companion object {
        const val MAX_HISTORY = 500
        fun fromJson(o: JSONObject): WatchTarget {
            val h = o.optJSONArray("h") ?: JSONArray()
            return WatchTarget(o.getString("id"), o.getString("name"), o.getString("host"),
                runCatching { ProbeType.valueOf(o.getString("type")) }.getOrDefault(ProbeType.ICMP), o.optInt("port"), o.optBoolean("enabled", true),
                if (o.isNull("up") || !o.has("up")) null else o.getBoolean("up"), o.optLong("since"),
                (0 until h.length()).map { h.getJSONArray(it).let { a -> WatchCheck(a.getLong(0), a.getInt(1) == 1, a.getDouble(2).takeIf { d -> d >= 0 }) } })
        }
        /** Applies one probe result; returns the new target and whether the state flipped (for notifications). */
        fun applyResult(t: WatchTarget, ms: Double?, now: Long): Pair<WatchTarget, Boolean> {
            val up = ms != null
            val flipped = t.up != null && t.up != up
            val nt = t.copy(up = up, since = if (t.up != up) now else t.since, history = (t.history + WatchCheck(now, up, ms)).takeLast(MAX_HISTORY))
            return nt to flipped
        }
    }
}

object Watcher {
    val targets = MutableStateFlow<List<WatchTarget>>(emptyList())
    private val lock = Mutex()
    private var loaded = false
    const val NAME = "watcher"

    fun load(ctx: Context): List<WatchTarget> {
        if (!loaded) {
            loaded = true
            targets.value = runCatching { JSONArray(Prefs.get(ctx, "watch_targets", "[]")).let { a -> (0 until a.length()).map { WatchTarget.fromJson(a.getJSONObject(it)) } } }.getOrDefault(emptyList())
        }
        return targets.value
    }
    private fun persist(ctx: Context, l: List<WatchTarget>) { targets.value = l; Prefs.put(ctx, "watch_targets", JSONArray(l.map { it.toJson() }).toString()) }

    suspend fun upsert(ctx: Context, t: WatchTarget) = lock.withLock {
        val l = load(ctx); persist(ctx, if (l.any { it.id == t.id }) l.map { if (it.id == t.id) t.copy(history = it.history, up = it.up, since = it.since) else it } else l + t)
        reschedule(ctx)
    }
    suspend fun remove(ctx: Context, id: String) = lock.withLock { persist(ctx, load(ctx).filterNot { it.id == id }); reschedule(ctx) }
    suspend fun clearHistory(ctx: Context, id: String) = lock.withLock { persist(ctx, load(ctx).map { if (it.id == id) it.copy(history = emptyList()) else it }) }

    /** Probes every enabled target once, stores history and notifies on down/up changes. */
    suspend fun checkAll(ctx: Context, notify: Boolean = true) = withContext(Dispatchers.IO) {
        val snapshot = load(ctx).filter { it.enabled }
        val results = coroutineScope { snapshot.map { t -> async { t.id to Probe.run(t.type, t.host, t.port).let { ms -> if (ms == null) Probe.run(t.type, t.host, t.port) else ms } } }.awaitAll().toMap() }
        val now = System.currentTimeMillis()
        lock.withLock {
            val updated = load(ctx).map { t ->
                if (!results.containsKey(t.id)) return@map t
                val (nt, flipped) = WatchTarget.applyResult(t, results[t.id], now)
                if (flipped && notify) {
                    val title = ctx.getString(if (nt.up == true) R.string.watch_notif_up else R.string.watch_notif_down, nt.name)
                    val text = "${nt.tag} ${nt.host}" + (results[t.id]?.let { " · %.0f ms".format(it) } ?: "")
                    Notify.show(ctx, 3000 + (t.id.hashCode() and 0xFFF), title, text, "tool/watcher")
                }
                nt
            }
            persist(ctx, updated)
        }
    }

    fun minutes(ctx: Context) = Prefs.int(ctx, "watch_minutes", 15)
    fun reschedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        if (load(ctx).none { it.enabled }) { wm.cancelUniqueWork(NAME); return }
        val req = PeriodicWorkRequestBuilder<WatcherWorker>(minutes(ctx).coerceAtLeast(15).toLong(), TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        wm.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
    }
}

class WatcherWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result { runCatching { Watcher.checkAll(applicationContext) }; return Result.success() }
}
