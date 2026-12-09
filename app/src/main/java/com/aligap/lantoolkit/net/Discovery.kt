package com.aligap.lantoolkit.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.xbill.DNS.DClass
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.PTRRecord
import org.xbill.DNS.Record
import org.xbill.DNS.ARecord
import org.xbill.DNS.SRVRecord
import org.xbill.DNS.Section
import org.xbill.DNS.TXTRecord
import org.xbill.DNS.Type
import org.xmlpull.v1.XmlPullParser
import android.util.Xml
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// ---------------------------------------------------------------- ping / traceroute

object Ping {
    data class Reply(val line: String, val ms: Double?)

    /** Runs the system ping binary (allowed without root) and streams each output line. */
    fun run(host: String, count: Int, intervalSec: Double = 1.0, size: Int = 56, ttl: Int? = null, timeoutSec: Int = 2, onLine: (Reply) -> Unit, isCancelled: () -> Boolean): Int {
        val bin = if (host.contains(":")) "/system/bin/ping6" else "/system/bin/ping"
        val cmd = mutableListOf(bin, "-c", count.toString(), "-s", size.toString(), "-W", timeoutSec.toString())
        if (intervalSec >= 0.2) { cmd += listOf("-i", intervalSec.toString()) }
        if (ttl != null) cmd += listOf("-t", ttl.toString())
        cmd += host
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        try {
            p.inputStream.bufferedReader().useLines { lines ->
                for (l in lines) {
                    if (isCancelled()) break
                    val ms = Regex("time[=<]([0-9.]+)").find(l)?.groupValues?.get(1)?.toDoubleOrNull()
                    onLine(Reply(l, ms))
                }
            }
        } finally { p.destroy() }
        return runCatching { p.waitFor() }.getOrDefault(-1)
    }

    /** Single quick reachability probe: ICMP via ping socket (isReachable) then the ping binary. */
    fun quick(ip: String, timeoutMs: Int): Double? {
        val t0 = System.nanoTime()
        if (runCatching { InetAddress.getByName(ip).isReachable(timeoutMs) }.getOrDefault(false)) return (System.nanoTime() - t0) / 1e6
        return null
    }

    data class Hop(val ttl: Int, val ip: String?, val host: String?, val ms: Double?, val reached: Boolean)

    /** Traceroute using `ping -t TTL`: routers answer "Time to live exceeded" and reveal themselves. */
    fun traceroute(host: String, maxHops: Int = 30, onHop: (Hop) -> Unit, isCancelled: () -> Boolean) {
        val target = runCatching { InetAddress.getByName(host).hostAddress }.getOrNull() ?: error("Cannot resolve $host")
        for (ttl in 1..maxHops) {
            if (isCancelled()) return
            var hopIp: String? = null; var reached = false
            val t0 = System.nanoTime()
            val p = ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "2", "-t", ttl.toString(), target).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText(); p.waitFor()
            val ms = (System.nanoTime() - t0) / 1e6
            Regex("[Ff]rom ([0-9.]+)").find(out)?.let { hopIp = it.groupValues[1] }
            Regex("bytes from ([0-9.]+)").find(out)?.let { hopIp = it.groupValues[1]; reached = true }
            val time = Regex("time=([0-9.]+)").find(out)?.groupValues?.get(1)?.toDoubleOrNull() ?: if (hopIp != null) ms else null
            val name = hopIp?.let { ip -> runCatching { InetAddress.getByName(ip).canonicalHostName }.getOrNull()?.takeIf { it != ip } }
            onHop(Hop(ttl, hopIp, name, time, reached))
            if (reached || hopIp == target) return
        }
    }
}

// ---------------------------------------------------------------- ARP / neighbours

object Arp {
    /** Reads the kernel neighbour table. Works up to Android 9 (/proc/net/arp) or 10 (`ip neigh`); later versions deny it to apps. */
    fun table(): Map<String, String> {
        val out = HashMap<String, String>()
        runCatching {
            java.io.File("/proc/net/arp").readLines().drop(1).forEach { l ->
                val c = l.split(Regex("\\s+")); if (c.size >= 4 && c[3] != "00:00:00:00:00:00") out[c[0]] = c[3].uppercase()
            }
        }
        if (out.isEmpty()) runCatching {
            val p = ProcessBuilder("ip", "neigh", "show").redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readLines().forEach { l ->
                val m = Regex("^([0-9.]+) .*lladdr ([0-9a-fA-F:]{17})").find(l)
                if (m != null && !l.contains("FAILED")) out[m.groupValues[1]] = m.groupValues[2].uppercase()
            }
            p.waitFor()
        }
        return out
    }
}

// ---------------------------------------------------------------- NetBIOS

object NetBios {
    data class Result(val ip: String, val names: List<Pair<String, String>>, val mac: String?) {
        val computer get() = names.firstOrNull { it.second == "<00> unique" }?.first ?: names.firstOrNull()?.first
        val group get() = names.firstOrNull { it.second == "<00> group" }?.first
    }

    private fun query(): ByteArray {
        val b = java.io.ByteArrayOutputStream()
        val id = (Math.random() * 65535).toInt()
        b.write(byteArrayOf((id shr 8).toByte(), id.toByte(), 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        b.write(32)
        val name = ByteArray(16).also { it[0] = '*'.code.toByte() }
        for (c in name) { val v = c.toInt() and 0xFF; b.write('A'.code + (v shr 4)); b.write('A'.code + (v and 0xF)) }
        b.write(byteArrayOf(0, 0, 0x21, 0, 1))
        return b.toByteArray()
    }

    fun parse(ip: String, d: ByteArray, len: Int): Result? {
        if (len < 57) return null
        var i = 12
        while (i < len && d[i].toInt() != 0) i += (d[i].toInt() and 0xFF) + 1
        i += 1 + 2 + 2 + 4 + 2 // name terminator, type, class, ttl, rdlength
        if (i >= len) return null
        val n = d[i].toInt() and 0xFF; i++
        val names = ArrayList<Pair<String, String>>()
        repeat(n) {
            if (i + 18 > len) return@repeat
            val nm = String(d, i, 15, Charsets.ISO_8859_1).trim()
            val suffix = d[i + 15].toInt() and 0xFF
            val flags = d[i + 16].toInt() and 0xFF
            names += nm to "<%02X> %s".format(suffix, if (flags and 0x80 != 0) "group" else "unique")
            i += 18
        }
        val mac = if (i + 6 <= len) (0 until 6).joinToString(":") { "%02X".format(d[i + it]) }.takeIf { it != "00:00:00:00:00:00" } else null
        return Result(ip, names, mac)
    }

    /** Sends node-status (NBSTAT) queries to every host and collects answers (names + MAC). */
    fun scan(hosts: List<String>, waitMs: Int = 2500): List<Result> {
        val res = ConcurrentHashMap<String, Result>()
        DatagramSocket().use { s ->
            s.soTimeout = 300
            val q = query()
            for (h in hosts) runCatching { s.send(DatagramPacket(q, q.size, InetAddress.getByName(h), 137)) }
            val end = System.currentTimeMillis() + waitMs
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                val ip = p.address.hostAddress ?: continue
                parse(ip, p.data, p.length)?.let { res[ip] = it }
            }
        }
        return res.values.sortedBy { Ip.sortKey(it.ip) }
    }
}

// ---------------------------------------------------------------- DNS-based multicast (mDNS, LLMNR)

object Mdns {
    data class Service(val instance: String, val type: String, val host: String?, val port: Int?, val ips: MutableSet<String>, val txt: MutableList<String>)

    private val GROUP = InetAddress.getByName("224.0.0.251")

    /** Legacy-unicast mDNS query (sent from an ephemeral port so responders answer us directly). */
    fun query(names: List<Pair<String, Int>>, waitMs: Int, onMessage: (Message, String) -> Unit) {
        DatagramSocket().use { s ->
            s.soTimeout = 250
            val m = Message()
            m.header.id = 0
            for ((n, t) in names) m.addRecord(Record.newRecord(Name.fromString(if (n.endsWith(".")) n else "$n."), t, DClass.IN), Section.QUESTION)
            val w = m.toWire()
            repeat(2) { runCatching { s.send(DatagramPacket(w, w.size, GROUP, 5353)) } }
            val end = System.currentTimeMillis() + waitMs
            val buf = ByteArray(9000)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                runCatching { onMessage(Message(p.data.copyOf(p.length)), p.address.hostAddress ?: "") }
            }
        }
    }

    /** Browses every service type advertised on the LAN (DNS-SD meta query), then resolves instances. */
    fun browseAll(ctx: Context, waitMs: Int = 2500, onUpdate: (List<Service>) -> Unit = {}): List<Service> = withMulticast(ctx) {
        val types = LinkedHashSet<String>()
        query(listOf("_services._dns-sd._udp.local" to Type.PTR), waitMs) { m, _ ->
            m.getSection(Section.ANSWER).filterIsInstance<PTRRecord>().forEach { types += it.target.toString().trimEnd('.') }
        }
        types += listOf("_http._tcp.local", "_googlecast._tcp.local", "_airplay._tcp.local", "_raop._tcp.local", "_ipp._tcp.local", "_printer._tcp.local", "_smb._tcp.local", "_workstation._tcp.local", "_ssh._tcp.local", "_spotify-connect._tcp.local")
        val services = LinkedHashMap<String, Service>()
        val hostIps = HashMap<String, MutableSet<String>>()
        val names = types.map { it to Type.PTR }
        names.chunked(12).forEach { chunk ->
            query(chunk, waitMs) { m, src -> absorb(m, src, services, hostIps) }
            onUpdate(services.values.toList())
        }
        // Resolve any remaining SRV / A records.
        val missing = services.values.filter { it.host == null }.map { it.instance to Type.SRV } +
            services.values.mapNotNull { it.host }.filter { hostIps[it].isNullOrEmpty() }.distinct().map { it to Type.A }
        if (missing.isNotEmpty()) missing.chunked(12).forEach { c -> query(c, 1500) { m, src -> absorb(m, src, services, hostIps) } }
        services.values.forEach { s -> s.host?.let { h -> hostIps[h]?.let { s.ips += it } } }
        services.values.toList().also(onUpdate)
    }

    /** Browses only the given service types (PTR -> SRV/TXT/A). */
    fun browseTypes(ctx: Context, types: List<String>, waitMs: Int = 2500): List<Service> = withMulticast(ctx) {
        val services = LinkedHashMap<String, Service>()
        val hostIps = HashMap<String, MutableSet<String>>()
        query(types.map { it to Type.PTR }, waitMs) { m, src -> absorb(m, src, services, hostIps) }
        val missing = services.values.filter { it.host == null || it.txt.isEmpty() }.flatMap { listOf(it.instance to Type.SRV, it.instance to Type.TXT) } +
            services.values.mapNotNull { it.host }.filter { hostIps[it].isNullOrEmpty() }.distinct().map { it to Type.A }
        if (missing.isNotEmpty()) missing.chunked(12).forEach { c -> query(c, 1200) { m, src -> absorb(m, src, services, hostIps) } }
        services.values.forEach { s -> s.host?.let { h -> hostIps[h]?.let { s.ips += it } } }
        services.values.toList()
    }

    private fun absorb(m: Message, src: String, services: MutableMap<String, Service>, hostIps: MutableMap<String, MutableSet<String>>) {
        val all = m.getSection(Section.ANSWER) + m.getSection(Section.ADDITIONAL)
        for (r in all) when (r) {
            is PTRRecord -> {
                val inst = r.target.toString().trimEnd('.'); val type = r.name.toString().trimEnd('.')
                if (!type.startsWith("_services")) services.getOrPut(inst) { Service(inst, type, null, null, mutableSetOf(), mutableListOf()) }
            }
            is SRVRecord -> {
                val inst = r.name.toString().trimEnd('.')
                val old = services[inst]
                val type = inst.substringAfter('.', "")
                services[inst] = (old ?: Service(inst, type, null, null, mutableSetOf(), mutableListOf())).copy(host = r.target.toString().trimEnd('.'), port = r.port)
                    .also { n -> old?.let { n.ips += it.ips; n.txt += it.txt } }
            }
            is TXTRecord -> services[r.name.toString().trimEnd('.')]?.let { s -> s.txt.clear(); s.txt += r.strings.map { it.toString() } }
            is ARecord -> hostIps.getOrPut(r.name.toString().trimEnd('.')) { mutableSetOf() } += r.address.hostAddress ?: ""
            else -> {}
        }
        services.values.filter { it.ips.isEmpty() && it.host == null && all.any { r -> r is PTRRecord } }.forEach { it.ips += src }
    }

    /** Reverse lookup of an IPv4 address via mDNS (x.x.x.x.in-addr.arpa PTR). */
    fun reverse(ip: String, waitMs: Int = 900): String? {
        val rev = ip.split(".").reversed().joinToString(".") + ".in-addr.arpa"
        var name: String? = null
        runCatching {
            query(listOf(rev to Type.PTR), waitMs) { m, _ -> m.getSection(Section.ANSWER).filterIsInstance<PTRRecord>().firstOrNull()?.let { name = it.target.toString().trimEnd('.') } }
        }
        return name
    }

    /** Batch reverse lookup for many IPs in one multicast round. */
    fun reverseMany(ctx: Context, ips: List<String>, waitMs: Int = 2000): Map<String, String> = withMulticast(ctx) {
        val out = ConcurrentHashMap<String, String>()
        ips.chunked(15).forEach { chunk ->
            runCatching {
                query(chunk.map { ip -> ip.split(".").reversed().joinToString(".") + ".in-addr.arpa" to Type.PTR }, waitMs) { m, _ ->
                    m.getSection(Section.ANSWER).filterIsInstance<PTRRecord>().forEach { r ->
                        val ip = r.name.toString().removeSuffix(".in-addr.arpa.").split(".").reversed().joinToString(".")
                        out[ip] = r.target.toString().trimEnd('.')
                    }
                }
            }
        }
        out
    }
}

/** Android's built-in NsdManager (DNS-SD) browsing + resolving for one service type. */
object Nsd {
    data class Found(val name: String, val type: String, val host: String?, val port: Int, val attrs: Map<String, String>)

    fun browse(ctx: Context, type: String): Flow<List<Found>> = callbackFlow {
        val nsd = ctx.getSystemService(NsdManager::class.java)
        val found = LinkedHashMap<String, Found>()
        val queue = ArrayDeque<NsdServiceInfo>()
        var resolving = false
        fun next() {
            if (resolving) return
            val info = queue.removeFirstOrNull() ?: return
            resolving = true
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, code: Int) { resolving = false; next() }
                override fun onServiceResolved(si: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = si.host?.hostAddress
                    found[si.serviceName] = Found(si.serviceName, si.serviceType, host, si.port,
                        si.attributes.mapValues { (_, v) -> v?.decodeToString() ?: "" })
                    trySend(found.values.toList())
                    resolving = false; next()
                }
            })
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String, c: Int) { close(IllegalStateException("NSD start failed ($c)")) }
            override fun onStopDiscoveryFailed(t: String, c: Int) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceFound(si: NsdServiceInfo) {
                found.putIfAbsent(si.serviceName, Found(si.serviceName, si.serviceType, null, 0, emptyMap()))
                trySend(found.values.toList()); queue += si; next()
            }
            override fun onServiceLost(si: NsdServiceInfo) { found.remove(si.serviceName); trySend(found.values.toList()) }
        }
        val hold = MulticastHold(ctx)
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        awaitClose { runCatching { nsd.stopServiceDiscovery(listener) }; hold.close() }
    }
}

object Llmnr {
    /** Resolves a single-label name via LLMNR multicast (224.0.0.252:5355); Windows hosts answer. */
    fun resolve(ctx: Context, name: String, waitMs: Int = 2000): List<String> = withMulticast(ctx) {
        val out = LinkedHashSet<String>()
        DatagramSocket().use { s ->
            s.soTimeout = 250
            for (t in listOf(Type.A, Type.AAAA)) {
                val m = Message.newQuery(Record.newRecord(Name.fromString("$name."), t, DClass.IN))
                m.header.unsetFlag(org.xbill.DNS.Flags.RD.toInt())
                val w = m.toWire()
                s.send(DatagramPacket(w, w.size, InetAddress.getByName("224.0.0.252"), 5355))
            }
            val end = System.currentTimeMillis() + waitMs
            val buf = ByteArray(1500)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                runCatching {
                    Message(p.data.copyOf(p.length)).getSection(Section.ANSWER).forEach { r -> out += "${r.rdataToString()}  (from ${p.address.hostAddress})" }
                }
            }
        }
        out.toList()
    }
}

// ---------------------------------------------------------------- SSDP / UPnP

object Ssdp {
    data class Response(val ip: String, val headers: Map<String, String>) {
        val location get() = headers["location"]
        val server get() = headers["server"]
        val st get() = headers["st"] ?: headers["nt"]
        val usn get() = headers["usn"]
    }
    data class Service(val type: String, val controlUrl: String, val scpdUrl: String)
    data class Desc(val friendlyName: String?, val manufacturer: String?, val model: String?, val deviceType: String?, val udn: String?,
                    val presentationUrl: String?, val services: List<Service>, val baseUrl: String, val appUrl: String? = null)

    fun search(ctx: Context, st: String = "ssdp:all", waitMs: Int = 3000, target: String = "239.255.255.250", onResp: (Response) -> Unit = {}): List<Response> = withMulticast(ctx) {
        val out = ArrayList<Response>()
        val seen = HashSet<String>()
        DatagramSocket().use { s ->
            s.soTimeout = 250
            val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\nUSER-AGENT: Android/UPnP/1.1 LANToolkit/1.0\r\n\r\n".toByteArray()
            repeat(2) { runCatching { s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(target), 1900)) } }
            val end = System.currentTimeMillis() + waitMs
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                val text = String(p.data, 0, p.length)
                val h = text.split("\r\n").drop(1).mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() } }.toMap()
                val key = (p.address.hostAddress ?: "") + (h["usn"] ?: "") + (h["st"] ?: "")
                if (seen.add(key)) { val r = Response(p.address.hostAddress ?: "", h); out += r; onResp(r) }
            }
        }
        out
    }

    private val descCache = ConcurrentHashMap<String, Desc>()

    fun describe(location: String): Desc? {
        descCache[location]?.let { return it }
        return runCatching {
            val c = URL(location).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 3000; c.readTimeout = 4000
            val appUrl = c.getHeaderField("Application-URL")
            val xml = c.inputStream.use { it.readBytes().decodeToString() }
            parseDesc(xml, location, appUrl)
        }.getOrNull()?.also { descCache[location] = it }
    }

    fun parseDesc(xml: String, location: String, appUrl: String? = null): Desc {
        val p = Xml.newPullParser(); p.setInput(xml.reader())
        var fn: String? = null; var mf: String? = null; var model: String? = null; var dt: String? = null; var udn: String? = null; var pres: String? = null; var base: String? = null
        val services = ArrayList<Service>()
        var sType = ""; var sCtl = ""; var sScpd = ""; var inService = false
        var tag = ""
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> { tag = p.name; if (tag == "service") { inService = true; sType = ""; sCtl = ""; sScpd = "" } }
                XmlPullParser.END_TAG -> { if (p.name == "service") { inService = false; services += Service(sType, sCtl, sScpd) }; tag = "" }
                XmlPullParser.TEXT -> {
                    val t = p.text.trim(); if (t.isEmpty()) continue
                    if (inService) when (tag) { "serviceType" -> sType = t; "controlURL" -> sCtl = t; "SCPDURL" -> sScpd = t }
                    else when (tag) {
                        "friendlyName" -> if (fn == null) fn = t
                        "manufacturer" -> if (mf == null) mf = t
                        "modelName" -> if (model == null) model = t
                        "deviceType" -> if (dt == null) dt = t
                        "UDN" -> if (udn == null) udn = t
                        "presentationURL" -> if (pres == null) pres = t
                        "URLBase" -> base = t
                    }
                }
            }
        }
        val baseUrl = base ?: URL(location).let { "${it.protocol}://${it.host}:${if (it.port > 0) it.port else it.defaultPort}" }
        return Desc(fn, mf, model, dt, udn, pres?.let { absolute(baseUrl, it) }, services.map { it.copy(controlUrl = absolute(baseUrl, it.controlUrl), scpdUrl = absolute(baseUrl, it.scpdUrl)) }, baseUrl, appUrl)
    }

    fun absolute(base: String, path: String): String = runCatching { URL(URL(base), path).toString() }.getOrDefault(path)

    /** Generic UPnP SOAP action. Returns the response body. */
    fun soap(controlUrl: String, serviceType: String, action: String, args: List<Pair<String, String>>): String {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
            append("<u:$action xmlns:u=\"$serviceType\">")
            for ((k, v) in args) append("<$k>${xmlEscape(v)}</$k>")
            append("</u:$action></s:Body></s:Envelope>")
        }
        val c = URL(controlUrl).openConnection() as java.net.HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 4000; c.readTimeout = 8000
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPACTION", "\"$serviceType#$action\"")
        c.outputStream.use { it.write(body.toByteArray()) }
        val code = c.responseCode
        val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() } ?: ""
        if (code >= 400) error("SOAP $action failed: HTTP $code ${Regex("<errorDescription>(.*?)</errorDescription>").find(text)?.groupValues?.get(1) ?: ""}")
        return text
    }
}

fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
fun xmlUnescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

// ---------------------------------------------------------------- WS-Discovery

object WsDiscovery {
    data class Match(val ip: String, val types: String, val xaddrs: List<String>, val scopes: List<String>) {
        val isCamera get() = types.contains("NetworkVideoTransmitter", true)
        val isPrinter get() = types.contains("Print", true)
        fun scope(key: String) = scopes.firstOrNull { it.contains("/$key/", true) }?.substringAfter("/$key/")?.let { java.net.URLDecoder.decode(it, "UTF-8") }
    }

    fun probe(ctx: Context, types: String? = null, waitMs: Int = 3000): List<Match> = withMulticast(ctx) {
        val out = LinkedHashMap<String, Match>()
        val typeEl = if (types != null) "<d:Types xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\">$types</d:Types>" else ""
        val msg = """<?xml version="1.0" encoding="UTF-8"?><e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery"><e:Header><w:MessageID>uuid:${UUID.randomUUID()}</w:MessageID><w:To e:mustUnderstand="true">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action e:mustUnderstand="true">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header><e:Body><d:Probe>$typeEl</d:Probe></e:Body></e:Envelope>""".toByteArray()
        DatagramSocket().use { s ->
            s.soTimeout = 250
            repeat(2) { runCatching { s.send(DatagramPacket(msg, msg.size, InetAddress.getByName("239.255.255.250"), 3702)) } }
            val end = System.currentTimeMillis() + waitMs
            val buf = ByteArray(16000)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                val x = String(p.data, 0, p.length)
                fun tag(n: String) = Regex("<[a-zA-Z0-9]*:?$n[^>]*>(.*?)</[a-zA-Z0-9]*:?$n>", RegexOption.DOT_MATCHES_ALL).find(x)?.groupValues?.get(1)?.trim() ?: ""
                val ip = p.address.hostAddress ?: continue
                out[ip + tag("Types")] = Match(ip, tag("Types"), tag("XAddrs").split(" ").filter { it.isNotBlank() }, tag("Scopes").split(" ").filter { it.isNotBlank() })
            }
        }
        out.values.toList()
    }
}

// ---------------------------------------------------------------- full LAN device scan

data class Device(
    val ip: String,
    var mac: String? = null,
    var vendor: String? = null,
    var hostname: String? = null,
    var netbios: String? = null,
    var mdnsName: String? = null,
    var latencyMs: Double? = null,
    val services: MutableSet<String> = sortedSetOf(),
    val sources: MutableSet<String> = sortedSetOf(),
    var openPorts: MutableSet<Int> = sortedSetOf(),
    var upnpName: String? = null,
    var model: String? = null,
    var isGateway: Boolean = false,
    var isSelf: Boolean = false,
) {
    val displayName: String get() = upnpName ?: mdnsName?.removeSuffix(".local") ?: netbios ?: hostname ?: vendor ?: ip
    val airplay: Boolean get() = services.any { it.contains("_airplay") || it.contains("_raop") }
    val kind: String get() = when {
        isGateway -> "router"; isSelf -> "phone"
        services.any { it.contains("_ipp") || it.contains("_printer") || it.contains("pdl") } -> "printer"
        services.any { it.contains("googlecast") || it.contains("MediaRenderer") || it.contains("airplay") } -> "tv"
        services.any { it.contains("NetworkVideoTransmitter") } || 554 in openPorts -> "camera"
        netbios != null || 445 in openPorts || 3389 in openPorts -> "computer"
        62078 in openPorts || vendor?.contains("Apple", true) == true || vendor?.contains("Samsung", true) == true || vendor?.contains("Xiaomi", true) == true -> "phone"
        else -> "device"
    }
}

object LanScanner {
    val PROBE_PORTS = intArrayOf(80, 443, 22, 445, 139, 62078, 8080, 554, 53, 5353, 7000, 8008, 9100, 3389, 5555, 1883)

    /** Ping + TCP sweep, then enrich with NetBIOS, mDNS, SSDP, reverse DNS, ARP (when readable) and OUI vendors. */
    suspend fun scan(ctx: Context, hosts: List<String>, timeoutMs: Int = 700, light: Boolean = false, onProgress: (Float, List<Device>) -> Unit): List<Device> = coroutineScope {
        val net = NetInfo.snapshot(ctx)
        val found = ConcurrentHashMap<String, Device>()
        fun dev(ip: String) = found.getOrPut(ip) { Device(ip) }
        val sem = Semaphore(48)
        var done = 0
        val total = hosts.size.coerceAtLeast(1)
        // NetBIOS/mDNS/SSDP in parallel with the sweep.
        // light (background monitor): skip the NetBIOS / mDNS / SSDP discovery and reverse lookups, which use multicast and extra radio time
        val nb = async(Dispatchers.IO) { if (light) emptyList() else runCatching { NetBios.scan(hosts) }.getOrDefault(emptyList()) }
        val md = async(Dispatchers.IO) { if (light) emptyList() else runCatching { Mdns.browseAll(ctx, 2000) }.getOrDefault(emptyList()) }
        val ss = async(Dispatchers.IO) { if (light) emptyList() else runCatching { Ssdp.search(ctx, waitMs = 3000) }.getOrDefault(emptyList()) }
        hosts.map { ip ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    if (!isActive) return@withPermit
                    var alive = false
                    Ping.quick(ip, timeoutMs)?.let { dev(ip).apply { latencyMs = it; sources += "ICMP" }; alive = true }
                    if (!alive) for (port in intArrayOf(80, 443, 22, 445, 62078, 8080, 139, 554)) {
                        val (a, open) = tcpAlive(ip, port, timeoutMs / 2)
                        if (a) { dev(ip).apply { sources += "TCP"; if (open) openPorts.add(port) }; alive = true; break }
                    }
                    synchronized(this@coroutineScope) { done++ }
                    onProgress(done * 0.8f / total, found.values.sortedBy { Ip.sortKey(it.ip) })
                }
            }
        }.awaitAll()
        for (r in nb.await()) dev(r.ip).apply { netbios = r.computer; r.mac?.let { mac = it }; sources += "NetBIOS"; r.group?.let { services += "Workgroup: $it" } }
        for (s in md.await()) for (ip in s.ips) if (ip.contains('.')) dev(ip).apply { services += s.type.removeSuffix(".local"); mdnsName = mdnsName ?: s.host; sources += "mDNS" }
        for (r in ss.await()) dev(r.ip).apply {
            sources += "SSDP"; r.st?.let { st -> if (st.startsWith("urn:")) services += st.substringAfter("urn:") }
            if (upnpName == null) r.location?.let { Ssdp.describe(it) }?.let { d -> upnpName = d.friendlyName; model = listOfNotNull(d.manufacturer, d.model).joinToString(" ").ifBlank { null } }
        }
        onProgress(0.85f, found.values.sortedBy { Ip.sortKey(it.ip) })
        val arp = Arp.table()
        for ((ip, mac) in arp) if (found.containsKey(ip) || ip in hosts) dev(ip).apply { this.mac = mac; sources += "ARP" }
        net.ip?.let { dev(it).apply { isSelf = true; hostname = android.os.Build.MODEL; sources += "This device" } }
        net.gateway?.let { dev(it).apply { isGateway = true; if (sources.isEmpty()) sources += "Gateway" } }
        val rev = if (light) emptyMap() else runCatching { Mdns.reverseMany(ctx, found.keys.toList(), 1500) }.getOrDefault(emptyMap())
        found.values.map { d ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    rev[d.ip]?.let { d.mdnsName = d.mdnsName ?: it }
                    val h = runCatching { InetAddress.getByName(d.ip).canonicalHostName }.getOrNull()
                    if (h != null && h != d.ip) d.hostname = h
                    d.vendor = Oui.vendor(ctx, d.mac)
                }
            }
        }.awaitAll()
        val list = found.values.sortedBy { Ip.sortKey(it.ip) }
        onProgress(1f, list)
        list
    }
}

fun localHosts(ctx: Context): List<String> {
    val n = NetInfo.snapshot(ctx)
    return n.ip?.let { Ip.hosts(it, n.prefix) } ?: emptyList()
}
