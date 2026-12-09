package com.aligap.lantoolkit.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.xbill.DNS.DClass
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.ReverseMap
import org.xbill.DNS.Section
import org.xbill.DNS.SimpleResolver
import org.xbill.DNS.Type
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Duration

// ---------------------------------------------------------------- port scan

object Ports {
    val NAMES = mapOf(
        20 to "FTP-data", 21 to "FTP", 22 to "SSH", 23 to "Telnet", 25 to "SMTP", 53 to "DNS", 67 to "DHCP", 69 to "TFTP", 80 to "HTTP",
        81 to "HTTP-alt", 88 to "Kerberos", 110 to "POP3", 111 to "RPCbind", 119 to "NNTP", 123 to "NTP", 135 to "MS-RPC", 137 to "NetBIOS-NS",
        138 to "NetBIOS-DGM", 139 to "NetBIOS-SSN", 143 to "IMAP", 161 to "SNMP", 162 to "SNMP-trap", 389 to "LDAP", 443 to "HTTPS",
        445 to "SMB", 465 to "SMTPS", 500 to "IKE", 515 to "LPD", 548 to "AFP", 554 to "RTSP", 587 to "SMTP-sub", 631 to "IPP", 636 to "LDAPS",
        873 to "rsync", 902 to "VMware", 993 to "IMAPS", 995 to "POP3S", 1080 to "SOCKS", 1194 to "OpenVPN", 1433 to "MSSQL", 1521 to "Oracle",
        1723 to "PPTP", 1883 to "MQTT", 1900 to "SSDP/UPnP", 2049 to "NFS", 2323 to "Telnet-alt", 3000 to "Dev-HTTP", 3306 to "MySQL",
        3389 to "RDP", 3702 to "WS-Discovery", 5000 to "UPnP/Synology", 5001 to "Synology-HTTPS", 5060 to "SIP", 5222 to "XMPP", 5353 to "mDNS",
        5355 to "LLMNR", 5432 to "PostgreSQL", 5555 to "ADB", 5683 to "CoAP", 5900 to "VNC", 5901 to "VNC-1", 6379 to "Redis", 6881 to "BitTorrent",
        7000 to "AirPlay", 7547 to "TR-069", 8000 to "HTTP-alt", 8008 to "Chromecast", 8009 to "Chromecast-TLS", 8080 to "HTTP-proxy",
        8081 to "HTTP-alt", 8123 to "Home Assistant", 8443 to "HTTPS-alt", 8883 to "MQTT-TLS", 8888 to "HTTP-alt", 9000 to "HTTP-alt",
        9100 to "JetDirect", 9200 to "Elasticsearch", 10000 to "Webmin", 11211 to "Memcached", 27017 to "MongoDB", 32400 to "Plex",
        37777 to "Dahua DVR", 49152 to "UPnP", 62078 to "iPhone-sync",
    )
    val COMMON = NAMES.keys.filter { it !in setOf(67, 69, 123, 137, 138, 161, 162, 500, 1900, 3702, 5353, 5355, 5683) }.sorted()

    /** Ports that are risky to expose on a home LAN, with the reason. */
    val RISKY = mapOf(
        21 to "FTP sends passwords in clear text", 23 to "Telnet: unencrypted remote shell, top IoT malware target",
        2323 to "Alternate Telnet, used by IoT botnets", 445 to "SMB file sharing: ransomware/worm vector if unpatched",
        139 to "Legacy NetBIOS file sharing", 3389 to "Remote Desktop: brute-force target", 5900 to "VNC often has weak/no password",
        5555 to "Android ADB over network: full device control", 7547 to "TR-069 router management, exploited by Mirai",
        1900 to "UPnP can open router ports automatically", 161 to "SNMP with default community leaks device info",
        6379 to "Redis without auth", 27017 to "MongoDB without auth", 9200 to "Elasticsearch without auth", 11211 to "Memcached (amplification)",
        3306 to "MySQL exposed", 1883 to "MQTT without TLS/auth", 37777 to "DVR service, frequently vulnerable", 554 to "RTSP camera stream may be unauthenticated",
        8080 to "Admin/proxy web UI over plain HTTP", 80 to "Web UI over plain HTTP (passwords readable on LAN)",
    )

    data class Result(val port: Int, val proto: String, val service: String, val banner: String?)

    fun parsePorts(spec: String): List<Int> = spec.split(",").flatMap { part ->
        val t = part.trim(); if (t.isEmpty()) emptyList()
        else if (t.contains("-")) { val (a, b) = t.split("-").map { it.trim().toInt() }; (a.coerceIn(1, 65535)..b.coerceIn(1, 65535)).toList() }
        else listOf(t.toInt())
    }.distinct().filter { it in 1..65535 }

    fun grabBanner(host: String, port: Int, s: Socket): String? = runCatching {
        s.soTimeout = 1200
        val ins = s.getInputStream(); val buf = ByteArray(512)
        var n = try { ins.read(buf) } catch (_: SocketTimeoutException) { 0 }
        if (n <= 0) {
            val req = if (port in setOf(443, 8443, 5001, 8009)) null else "HEAD / HTTP/1.0\r\nHost: $host\r\nUser-Agent: LANToolkit\r\n\r\n"
            if (req != null) { s.getOutputStream().write(req.toByteArray()); s.soTimeout = 1500; n = try { ins.read(buf) } catch (_: SocketTimeoutException) { 0 } }
        }
        if (n <= 0) null else {
            val t = String(buf, 0, n, Charsets.ISO_8859_1)
            if (t.startsWith("HTTP/")) {
                val server = Regex("(?im)^server:\\s*(.+)$").find(t)?.groupValues?.get(1)?.trim()
                (t.lineSequence().first().trim() + (server?.let { "  Server: $it" } ?: ""))
            } else t.filter { it == ' ' || it.code in 33..126 }.take(120).trim().ifBlank { null }
        }
    }.getOrNull()

    suspend fun tcpScan(host: String, ports: List<Int>, timeoutMs: Int, banners: Boolean, parallel: Int = 128,
                        onProgress: (Int, Result?) -> Unit): List<Result> = coroutineScope {
        val addr = InetAddress.getByName(host)
        val sem = Semaphore(parallel)
        var done = 0
        ports.map { p ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    if (!isActive) return@withPermit null
                    val r = runCatching {
                        Socket().use { s ->
                            s.connect(InetSocketAddress(addr, p), timeoutMs)
                            Result(p, "tcp", NAMES[p] ?: "unknown", if (banners) grabBanner(host, p, s) else null)
                        }
                    }.getOrNull()
                    synchronized(this@coroutineScope) { done++; onProgress(done, r) }
                    r
                }
            }
        }.awaitAll().filterNotNull().sortedBy { it.port }
    }

    /** UDP has no handshake, so we send a real protocol request per service and count any reply as open. */
    val UDP_PROBES: Map<Int, Pair<String, () -> ByteArray>> = mapOf(
        53 to ("DNS" to { Message.newQuery(Record.newRecord(Name.fromString("."), Type.NS, DClass.IN)).toWire() }),
        123 to ("NTP" to { ByteArray(48).also { it[0] = 0x1B } }),
        137 to ("NetBIOS" to { byteArrayOf(0x12, 0x34, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0x20) + ByteArray(32) { if (it < 2) 'C'.code.toByte() else 'A'.code.toByte() }.also { it[1] = 'K'.code.toByte() } + byteArrayOf(0, 0, 0x21, 0, 1) }),
        161 to ("SNMP" to { Snmp.encodeRequest(1, "public", 0xA0, 1, listOf("1.3.6.1.2.1.1.1.0")) }),
        1900 to ("SSDP" to { "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: ssdp:all\r\n\r\n".toByteArray() }),
        5353 to ("mDNS" to { Message.newQuery(Record.newRecord(Name.fromString("_services._dns-sd._udp.local."), Type.PTR, DClass.IN)).toWire() }),
        5683 to ("CoAP" to { Coap.encode(Coap.Request("GET", "/.well-known/core", null, true), 0x1234, byteArrayOf(1)) }),
        69 to ("TFTP" to { byteArrayOf(0, 1) + "lantoolkit-probe".toByteArray() + byteArrayOf(0) + "octet".toByteArray() + byteArrayOf(0) }),
        500 to ("IKE" to { ByteArray(28).also { for (i in 0 until 8) it[i] = (i + 1).toByte(); it[17] = 0x10; it[18] = 2; it[27] = 28 } }),
        3702 to ("WS-Discovery" to { "<?xml version=\"1.0\"?><e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\"><e:Header><w:MessageID>uuid:1</w:MessageID><w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header><e:Body><d:Probe/></e:Body></e:Envelope>".toByteArray() }),
        5355 to ("LLMNR" to { Message.newQuery(Record.newRecord(Name.fromString("wpad."), Type.A, DClass.IN)).toWire() }),
    )

    fun udpProbe(host: String, port: Int, timeoutMs: Int): Result? {
        val (name, payload) = UDP_PROBES[port] ?: return null
        return runCatching {
            DatagramSocket().use { s ->
                s.soTimeout = timeoutMs
                val d = payload()
                s.send(DatagramPacket(d, d.size, InetAddress.getByName(host), port))
                val buf = ByteArray(2048); val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                Result(port, "udp", name, "${p.length} byte reply")
            }
        }.getOrNull()
    }
}

// ---------------------------------------------------------------- DNS

object DnsTool {
    val TYPES = listOf("A", "AAAA", "CNAME", "MX", "NS", "TXT", "SOA", "SRV", "PTR", "CAA", "NAPTR", "DS", "DNSKEY", "HTTPS", "SVCB", "TLSA", "SSHFP", "HINFO", "ANY")

    fun lookup(name: String, typeName: String, server: String, tcp: Boolean = false): String {
        val type = Type.value(typeName)
        val qname = if (typeName == "PTR" && Ip.isV4(name.trim())) ReverseMap.fromAddress(name.trim()) else Name.fromString(name.trim().trimEnd('.') + ".")
        val res = SimpleResolver(server).apply { this.timeout = Duration.ofSeconds(5); this.setTCP(tcp) }
        val t0 = System.nanoTime()
        val resp = res.send(Message.newQuery(Record.newRecord(qname, type, DClass.IN)))
        val ms = (System.nanoTime() - t0) / 1_000_000
        return buildString {
            appendLine(";; server $server  ${if (tcp) "TCP" else "UDP"}  ${ms} ms  status ${org.xbill.DNS.Rcode.string(resp.header.rcode)}  flags ${resp.header.printFlags()}")
            for ((label, sec) in listOf("ANSWER" to Section.ANSWER, "AUTHORITY" to Section.AUTHORITY, "ADDITIONAL" to Section.ADDITIONAL)) {
                val rr = resp.getSection(sec); if (rr.isEmpty()) continue
                appendLine(); appendLine(";; $label (${rr.size})")
                rr.forEach { appendLine(it.toString()) }
            }
            if (resp.getSection(Section.ANSWER).isEmpty()) { appendLine(); appendLine(";; no answer records") }
        }
    }
}

// ---------------------------------------------------------------- whois

object Whois {
    private fun ask(server: String, q: String): String = Socket().use { s ->
        s.connect(InetSocketAddress(server, 43), 8000); s.soTimeout = 10000
        s.getOutputStream().write("$q\r\n".toByteArray())
        s.getInputStream().readBytes().toString(Charsets.UTF_8)
    }

    /** IANA first, then follow "refer:" / "Registrar WHOIS Server:" referrals (max 2 hops). */
    fun query(q: String): String {
        val sb = StringBuilder()
        var server = "whois.iana.org"
        val visited = HashSet<String>()
        repeat(3) {
            if (!visited.add(server)) return@repeat
            val query = if (server == "whois.arin.net" && Ip.isV4(q)) "n + $q" else q
            val r = ask(server, query)
            sb.append("===== $server =====\n").append(r.trim()).append("\n\n")
            val next = Regex("(?im)^\\s*(refer|whois|Registrar WHOIS Server|ReferralServer):\\s*(\\S+)").findAll(r)
                .map { it.groupValues[2].removePrefix("whois://").removePrefix("rwhois://").substringBefore(':').trim() }
                .firstOrNull { it.contains('.') && it !in visited } ?: return sb.toString()
            server = next
        }
        return sb.toString()
    }
}

// ---------------------------------------------------------------- SNMP v1 / v2c (own BER codec)

object Snmp {
    data class VarBind(val oid: String, val type: String, val value: String)

    private fun len(n: Int): ByteArray = when {
        n < 128 -> byteArrayOf(n.toByte())
        n < 256 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
    }
    private fun tlv(t: Int, v: ByteArray) = byteArrayOf(t.toByte()) + len(v.size) + v
    private fun int(v: Long): ByteArray {
        val out = ByteArrayOutputStream(); var x = v
        val bytes = ArrayList<Byte>()
        do { bytes.add(0, (x and 0xFF).toByte()); x = x shr 8 } while (x != 0L && x != -1L)
        if (v >= 0 && bytes[0] < 0) bytes.add(0, 0)
        bytes.forEach { out.write(it.toInt()) }
        return tlv(0x02, out.toByteArray())
    }
    private fun oid(s: String): ByteArray {
        val p = s.trim('.').split(".").map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((p[0] * 40 + p.getOrElse(1) { 0 }).toInt())
        for (n in p.drop(2)) {
            val st = ArrayList<Int>(); var x = n
            do { st.add(0, (x and 0x7F).toInt()); x = x shr 7 } while (x > 0)
            st.forEachIndexed { i, b -> out.write(if (i < st.size - 1) b or 0x80 else b) }
        }
        return tlv(0x06, out.toByteArray())
    }

    /** pdu: 0xA0 get, 0xA1 getnext, 0xA5 getbulk. version 0 = v1, 1 = v2c. */
    fun encodeRequest(version: Int, community: String, pdu: Int, reqId: Int, oids: List<String>, maxRep: Int = 10): ByteArray {
        val vbs = oids.map { tlv(0x30, oid(it) + byteArrayOf(0x05, 0)) }.fold(ByteArray(0)) { a, b -> a + b }
        val body = int(reqId.toLong()) + (if (pdu == 0xA5) int(0) + int(maxRep.toLong()) else int(0) + int(0)) + tlv(0x30, vbs)
        return tlv(0x30, int(version.toLong()) + tlv(0x04, community.toByteArray()) + tlv(pdu, body))
    }

    private class Reader(val b: ByteArray, var i: Int = 0) {
        fun tag() = b[i++].toInt() and 0xFF
        fun length(): Int { var l = b[i++].toInt() and 0xFF; if (l and 0x80 != 0) { val n = l and 0x7F; l = 0; repeat(n) { l = (l shl 8) or (b[i++].toInt() and 0xFF) } }; return l }
        fun bytes(n: Int) = b.copyOfRange(i, i + n).also { i += n }
    }

    private fun decodeOid(v: ByteArray): String {
        if (v.isEmpty()) return ""
        val first = v[0].toInt() and 0xFF
        val parts = mutableListOf((first / 40).toLong(), (first % 40).toLong())
        var acc = 0L
        for (k in 1 until v.size) { val x = v[k].toInt() and 0xFF; acc = (acc shl 7) or (x and 0x7F).toLong(); if (x and 0x80 == 0) { parts += acc; acc = 0 } }
        return parts.joinToString(".")
    }
    private fun unsigned(v: ByteArray) = v.fold(0L) { a, x -> (a shl 8) or (x.toLong() and 0xFF) }
    private fun signed(v: ByteArray) = if (v.isNotEmpty() && v[0] < 0) v.fold(-1L) { a, x -> (a shl 8) or (x.toLong() and 0xFF) } else unsigned(v)

    fun decodeResponse(data: ByteArray): Pair<Int, List<VarBind>> {
        val r = Reader(data)
        r.tag(); r.length()
        r.tag(); r.bytes(r.length())        // version
        r.tag(); r.bytes(r.length())        // community
        r.tag(); r.length()                  // pdu
        r.tag(); r.bytes(r.length())        // request id
        r.tag(); val err = signed(r.bytes(r.length())).toInt()
        r.tag(); r.bytes(r.length())        // error index
        r.tag(); val end = r.length() + r.i
        val out = ArrayList<VarBind>()
        while (r.i < end) {
            r.tag(); r.length()
            r.tag(); val o = decodeOid(r.bytes(r.length()))
            val t = r.tag(); val v = r.bytes(r.length())
            val (tn, vs) = when (t) {
                0x02 -> "INTEGER" to signed(v).toString()
                0x04 -> "STRING" to (if (v.all { it.toInt() == 0x09 || it.toInt() == 0x0A || it.toInt() == 0x0D || it in 0x20..0x7E || it < 0 }) v.decodeToString() else v.joinToString(":") { "%02X".format(it) })
                0x05 -> "NULL" to ""
                0x06 -> "OID" to decodeOid(v)
                0x40 -> "IpAddress" to v.joinToString(".") { (it.toInt() and 0xFF).toString() }
                0x41 -> "Counter32" to unsigned(v).toString()
                0x42 -> "Gauge32" to unsigned(v).toString()
                0x43 -> "Timeticks" to unsigned(v).let { val s = it / 100; "%dd %02d:%02d:%02d ($it)".format(s / 86400, s / 3600 % 24, s / 60 % 60, s % 60) }
                0x46 -> "Counter64" to unsigned(v).toString()
                0x80 -> "noSuchObject" to ""
                0x81 -> "noSuchInstance" to ""
                0x82 -> "endOfMibView" to ""
                else -> "0x%02X".format(t) to v.joinToString(" ") { "%02X".format(it) }
            }
            out += VarBind(o, tn, vs)
        }
        return err to out
    }

    fun request(host: String, port: Int, version: Int, community: String, pdu: Int, oids: List<String>, timeoutMs: Int = 2500, retries: Int = 1): List<VarBind> {
        val id = (Math.random() * 1_000_000).toInt()
        val req = encodeRequest(version, community, pdu, id, oids)
        DatagramSocket().use { s ->
            s.soTimeout = timeoutMs
            val addr = InetAddress.getByName(host)
            repeat(retries + 1) {
                s.send(DatagramPacket(req, req.size, addr, port))
                val buf = ByteArray(65535); val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { return@repeat }
                val (err, vbs) = decodeResponse(buf.copyOf(p.length))
                if (err != 0) error("SNMP error status $err (${listOf("noError", "tooBig", "noSuchName", "badValue", "readOnly", "genErr").getOrElse(err) { "code $err" }})")
                return vbs
            }
        }
        error("SNMP timeout (wrong community, SNMP disabled or firewalled)")
    }

    fun walk(host: String, port: Int, version: Int, community: String, root: String, max: Int = 2000, onVar: (VarBind) -> Unit, isCancelled: () -> Boolean) {
        var cur = root.trim('.')
        var n = 0
        while (n < max && !isCancelled()) {
            val vb = request(host, port, version, community, 0xA1, listOf(cur)).firstOrNull() ?: return
            if (vb.type == "endOfMibView" || !(vb.oid == root.trim('.') || vb.oid.startsWith(root.trim('.') + "."))) return
            if (vb.oid == cur) return
            onVar(vb); cur = vb.oid; n++
        }
    }

    val PRESETS = listOf(
        "1.3.6.1.2.1.1" to "system (description, uptime, name, location)",
        "1.3.6.1.2.1.2.2.1.2" to "ifDescr (interfaces)",
        "1.3.6.1.2.1.2.2.1.10" to "ifInOctets",
        "1.3.6.1.2.1.2.2.1.16" to "ifOutOctets",
        "1.3.6.1.2.1.4.20.1.1" to "ipAdEntAddr (IP addresses)",
        "1.3.6.1.2.1.4.22.1.2" to "ipNetToMedia (ARP table)",
        "1.3.6.1.2.1.25.1" to "hrSystem (host resources)",
        "1.3.6.1.2.1.25.3.2.1.3" to "hrDeviceDescr",
        "1.3.6.1.2.1.43.11.1.1.9" to "Printer supply levels",
        "1.3.6.1.2.1.1.1.0" to "sysDescr.0 (single GET)",
    )
}

// ---------------------------------------------------------------- Wake-on-LAN

object Wol {
    fun send(mac: String, broadcast: String, port: Int = 9, secureOn: String? = null) {
        val m = Oui.normalize(mac); require(m.length == 12) { "MAC must have 12 hex digits" }
        val macB = ByteArray(6) { m.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val pkt = ByteArrayOutputStream()
        repeat(6) { pkt.write(0xFF) }
        repeat(16) { pkt.write(macB) }
        secureOn?.let { s -> Oui.normalize(s).takeIf { it.length == 12 }?.let { h -> repeat(6) { i -> pkt.write(h.substring(i * 2, i * 2 + 2).toInt(16)) } } }
        val data = pkt.toByteArray()
        DatagramSocket().use { s ->
            s.broadcast = true
            for (target in linkedSetOf(broadcast, "255.255.255.255")) for (p in linkedSetOf(port, 7, 9)) {
                runCatching { s.send(DatagramPacket(data, data.size, InetAddress.getByName(target), p)) }
            }
        }
    }
}
