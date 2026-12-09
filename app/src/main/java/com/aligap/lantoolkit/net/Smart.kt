package com.aligap.lantoolkit.net

import android.content.Context
import android.util.Base64
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// ---------------------------------------------------------------- MQTT

class Mqtt(host: String, port: Int, tls: Boolean, clientId: String, user: String, pass: String, private val onEvent: (String) -> Unit) {
    private val client = MqttClient("${if (tls) "ssl" else "tcp"}://$host:$port", clientId.ifBlank { "lantoolkit-" + System.currentTimeMillis() % 100000 }, MemoryPersistence())
    init {
        client.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable?) { onEvent("✖ Connection lost: ${cause?.message ?: ""}") }
            override fun messageArrived(topic: String, message: MqttMessage) { onEvent("◀ [$topic] q${message.qos}${if (message.isRetained) " retained" else ""}: ${String(message.payload)}") }
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })
        val o = MqttConnectOptions().apply {
            isCleanSession = true; connectionTimeout = 10; keepAliveInterval = 30; isAutomaticReconnect = true
            if (user.isNotBlank()) { userName = user; password = pass.toCharArray() }
        }
        client.connect(o)
        onEvent("✔ Connected to ${client.serverURI}")
    }
    fun subscribe(topic: String, qos: Int) { client.subscribe(topic, qos); onEvent("Subscribed to $topic (QoS $qos)") }
    fun unsubscribe(topic: String) { client.unsubscribe(topic); onEvent("Unsubscribed $topic") }
    fun publish(topic: String, payload: String, qos: Int, retain: Boolean) { client.publish(topic, payload.toByteArray(), qos, retain); onEvent("▶ [$topic] $payload") }
    fun close() { runCatching { client.disconnect(2000) }; runCatching { client.close() } }
    val connected get() = client.isConnected
}

// ---------------------------------------------------------------- CoAP (RFC 7252), own codec

object Coap {
    data class Request(val method: String, val path: String, val payload: String?, val confirmable: Boolean, val contentFormat: Int? = null)
    data class Response(val code: String, val type: Int, val options: List<Pair<Int, ByteArray>>, val payload: ByteArray, val from: String) {
        val contentFormat get() = options.firstOrNull { it.first == 12 }?.second?.fold(0) { a, b -> (a shl 8) or (b.toInt() and 0xFF) }
        fun pretty() = buildString {
            append("$code from $from")
            contentFormat?.let { append("  content-format=$it (${FORMATS[it] ?: "?"})") }
            append("\n"); append(String(payload))
        }
    }
    val FORMATS = mapOf(0 to "text/plain", 40 to "application/link-format", 41 to "application/xml", 42 to "application/octet-stream", 47 to "application/exi", 50 to "application/json", 60 to "application/cbor")

    private fun methodCode(m: String) = when (m) { "GET" -> 1; "POST" -> 2; "PUT" -> 3; "DELETE" -> 4; else -> 1 }

    fun encode(r: Request, msgId: Int, token: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write((1 shl 6) or ((if (r.confirmable) 0 else 1) shl 4) or token.size)
        o.write(methodCode(r.method)); o.write(msgId shr 8); o.write(msgId and 0xFF); o.write(token)
        val opts = ArrayList<Pair<Int, ByteArray>>()
        val path = r.path.substringBefore('?'); val query = r.path.substringAfter('?', "")
        path.split('/').filter { it.isNotEmpty() }.forEach { opts += 11 to it.toByteArray() }
        r.contentFormat?.let { cf -> opts += 12 to (if (cf == 0) ByteArray(0) else if (cf < 256) byteArrayOf(cf.toByte()) else byteArrayOf((cf shr 8).toByte(), cf.toByte())) }
        query.split('&').filter { it.isNotEmpty() }.forEach { opts += 15 to it.toByteArray() }
        var last = 0
        for ((num, v) in opts.sortedBy { it.first }) {
            val d = num - last; last = num
            fun nib(x: Int) = when { x < 13 -> x; x < 269 -> 13; else -> 14 }
            o.write((nib(d) shl 4) or nib(v.size))
            for (x in listOf(d, v.size)) when { x in 13..268 -> o.write(x - 13); x >= 269 -> { o.write((x - 269) shr 8); o.write((x - 269) and 0xFF) } }
            o.write(v)
        }
        r.payload?.takeIf { it.isNotEmpty() }?.let { o.write(0xFF); o.write(it.toByteArray()) }
        return o.toByteArray()
    }

    fun decode(d: ByteArray, len: Int, from: String): Response {
        val type = (d[0].toInt() shr 4) and 3; val tkl = d[0].toInt() and 0xF
        val code = d[1].toInt() and 0xFF
        var i = 4 + tkl; var num = 0
        val opts = ArrayList<Pair<Int, ByteArray>>()
        while (i < len && (d[i].toInt() and 0xFF) != 0xFF) {
            val b = d[i++].toInt() and 0xFF
            fun ext(n: Int): Int = when (n) { 13 -> (d[i++].toInt() and 0xFF) + 13; 14 -> (((d[i++].toInt() and 0xFF) shl 8) or (d[i++].toInt() and 0xFF)) + 269; else -> n }
            val delta = ext(b shr 4); val l = ext(b and 0xF)
            num += delta; opts += num to d.copyOfRange(i, i + l); i += l
        }
        val payload = if (i < len) d.copyOfRange(i + 1, len) else ByteArray(0)
        return Response("%d.%02d".format(code shr 5, code and 31), type, opts, payload, from)
    }

    /** Sends a request (unicast, or multicast to 224.0.1.187 for discovery) and returns every response within the wait. */
    fun send(host: String, port: Int, r: Request, waitMs: Int = 4000): List<Response> {
        val out = ArrayList<Response>()
        DatagramSocket().use { s ->
            s.soTimeout = 300
            val id = (Math.random() * 65535).toInt(); val token = ByteArray(4).also { SecureRandom().nextBytes(it) }
            val pkt = encode(r, id, token); val addr = InetAddress.getByName(host)
            s.send(DatagramPacket(pkt, pkt.size, addr, port))
            val multicast = addr.isMulticastAddress
            val end = System.currentTimeMillis() + waitMs
            val buf = ByteArray(65535)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                val resp = decode(buf, p.length, "${p.address.hostAddress}:${p.port}")
                if (resp.type == 0) { // CON separate response -> ACK it
                    val ack = byteArrayOf((1 shl 6 or (2 shl 4)).toByte(), 0, buf[2], buf[3])
                    s.send(DatagramPacket(ack, ack.size, p.address, p.port))
                }
                if (resp.code == "0.00") continue // empty ACK, wait for separate response
                out += resp
                if (!multicast) break
            }
        }
        return out
    }
}

// ---------------------------------------------------------------- ONVIF

object Onvif {
    data class Profile(val token: String, val name: String)
    data class Info(val manufacturer: String?, val model: String?, val firmware: String?, val serial: String?)

    private fun security(user: String, pass: String): String {
        if (user.isBlank()) return ""
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val created = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        val digest = MessageDigest.getInstance("SHA-1").digest(nonce + created.toByteArray() + pass.toByteArray())
        val b64 = { b: ByteArray -> Base64.encodeToString(b, Base64.NO_WRAP) }
        return "<s:Header><Security s:mustUnderstand=\"1\" xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\"><UsernameToken><Username>${xmlEscape(user)}</Username><Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">${b64(digest)}</Password><Nonce EncodingType=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary\">${b64(nonce)}</Nonce><Created xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\">$created</Created></UsernameToken></Security></s:Header>"
    }

    private fun call(url: String, user: String, pass: String, body: String): String {
        val env = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" xmlns:tt=\"http://www.onvif.org/ver10/schema\">${security(user, pass)}<s:Body>$body</s:Body></s:Envelope>"
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 5000; c.readTimeout = 8000
        c.setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8")
        c.outputStream.use { it.write(env.toByteArray()) }
        val code = c.responseCode
        val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() } ?: ""
        if (code >= 400) error("ONVIF HTTP $code " + (Regex("<[^>]*Text[^>]*>(.*?)</").find(text)?.groupValues?.get(1) ?: if (code == 401 || code == 400) "(check username/password)" else ""))
        return text
    }
    private fun tag(x: String, n: String) = Regex("<[A-Za-z0-9]*:?$n>([^<]*)</", RegexOption.DOT_MATCHES_ALL).find(x)?.groupValues?.get(1)?.trim()

    fun info(deviceUrl: String, user: String, pass: String): Info {
        val x = call(deviceUrl, user, pass, "<tds:GetDeviceInformation/>")
        return Info(tag(x, "Manufacturer"), tag(x, "Model"), tag(x, "FirmwareVersion"), tag(x, "SerialNumber"))
    }
    fun mediaUrl(deviceUrl: String, user: String, pass: String): String = runCatching {
        val x = call(deviceUrl, user, pass, "<tds:GetCapabilities><tds:Category>Media</tds:Category></tds:GetCapabilities>")
        Regex("<[A-Za-z0-9]*:?Media>.*?<[A-Za-z0-9]*:?XAddr>([^<]+)</", RegexOption.DOT_MATCHES_ALL).find(x)?.groupValues?.get(1)?.trim()
    }.getOrNull() ?: deviceUrl
    fun profiles(mediaUrl: String, user: String, pass: String): List<Profile> {
        val x = call(mediaUrl, user, pass, "<trt:GetProfiles/>")
        return Regex("<[A-Za-z0-9]*:?Profiles[^>]*token=\"([^\"]+)\"[^>]*>.*?<[A-Za-z0-9]*:?Name>([^<]*)</", RegexOption.DOT_MATCHES_ALL).findAll(x).map { Profile(it.groupValues[1], it.groupValues[2]) }.toList()
    }
    fun streamUri(mediaUrl: String, user: String, pass: String, token: String): String {
        val x = call(mediaUrl, user, pass, "<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup><trt:ProfileToken>$token</trt:ProfileToken></trt:GetStreamUri>")
        return xmlUnescape(tag(x, "Uri") ?: error("No stream URI in response"))
    }
    fun withCredentials(rtsp: String, user: String, pass: String): String {
        if (user.isBlank() || rtsp.contains("@")) return rtsp
        val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
        return rtsp.replaceFirst("rtsp://", "rtsp://${enc(user)}:${enc(pass)}@")
    }

    /** Common RTSP URL patterns by brand, for cameras without ONVIF. */
    val RTSP_PATTERNS = listOf(
        "Hikvision" to "rtsp://IP:554/Streaming/Channels/101", "Dahua / Amcrest" to "rtsp://IP:554/cam/realmonitor?channel=1&subtype=0",
        "Reolink" to "rtsp://IP:554/h264Preview_01_main", "TP-Link Tapo" to "rtsp://IP:554/stream1", "Xiaomi (hacked)" to "rtsp://IP:554/live/ch00_0",
        "Uniview" to "rtsp://IP:554/unicast/c1/s0/live", "Axis" to "rtsp://IP/axis-media/media.amp", "Generic" to "rtsp://IP:554/live",
    )
}

// ---------------------------------------------------------------- Chromecast / DIAL

object Dial {
    data class Device(val name: String, val ip: String, val model: String?, val source: String, val appUrl: String?, val extra: String?)

    fun discover(ctx: Context): List<Device> {
        val out = LinkedHashMap<String, Device>()
        runCatching {
            Mdns.browseAll(ctx, 2000).filter { it.type.startsWith("_googlecast") || it.type.startsWith("_androidtvremote") || it.type.startsWith("_airplay") }.forEach { s ->
                val txt = s.txt.associate { it.substringBefore('=') to it.substringAfter('=', "") }
                val ip = s.ips.firstOrNull { it.contains('.') } ?: return@forEach
                out["m$ip${s.type}"] = Device(txt["fn"] ?: s.instance.substringBefore("._"), ip, txt["md"] ?: txt["model"],
                    when { s.type.startsWith("_googlecast") -> "Chromecast (mDNS)"; s.type.startsWith("_airplay") -> "AirPlay (mDNS)"; else -> "Android TV (mDNS)" }, null,
                    listOfNotNull(s.port?.let { "port $it" }, txt["rs"]?.takeIf { it.isNotBlank() }?.let { "playing: $it" }).joinToString("  ").ifBlank { null })
            }
        }
        runCatching {
            Ssdp.search(ctx, "urn:dial-multiscreen-org:service:dial:1", 3000).mapNotNull { it.location }.distinct().forEach { loc ->
                val d = Ssdp.describe(loc) ?: return@forEach
                val ip = URI(loc).host
                out["d$ip"] = Device(d.friendlyName ?: ip, ip, listOfNotNull(d.manufacturer, d.model).joinToString(" "), "DIAL (SSDP)", d.appUrl, null)
            }
        }
        return out.values.toList()
    }

    fun appState(appUrl: String, app: String): String = runCatching {
        val c = URL(appUrl.trimEnd('/') + "/" + app).openConnection() as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 4000
        if (c.responseCode == 404) "not installed" else Regex("<state>([^<]+)</state>").find(c.inputStream.readBytes().decodeToString())?.groupValues?.get(1) ?: "unknown"
    }.getOrElse { "error: ${it.message}" }

    fun launch(appUrl: String, app: String, body: String?): Int {
        val c = URL(appUrl.trimEnd('/') + "/" + app).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 4000; c.readTimeout = 6000
        c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
        c.outputStream.use { it.write((body ?: "").toByteArray()) }
        return c.responseCode
    }
}
