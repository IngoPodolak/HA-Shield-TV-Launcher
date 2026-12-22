package de.ingo.tvhome

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Ein Videostrom, wie ihn die Kamera anbietet. */
class StreamInfo(val token: String, val width: Int, val height: Int, val fps: Int, val kbps: Int)

/** Anmeldung per HTTP/RTSP (Digest oder Basic) und ONVIF (WS-UsernameToken). Reines Kotlin, ohne Android. */
class Login(val user: String, private val pass: () -> String) {
    val realm = "TV-Kamera"
    private val nonce = hex(Random.nextBytes(16))

    fun challenge(http: Boolean) = "Digest realm=\"$realm\", nonce=\"$nonce\", algorithm=MD5" + if (http) ", qop=\"auth\"" else ""

    fun header(h: String?, method: String): Boolean {
        h ?: return false
        if (h.startsWith("Basic ", true)) {
            val s = try { String(Base64.getDecoder().decode(h.substring(6).trim())) } catch (_: Exception) { return false }
            return same(s, "$user:${pass()}")
        }
        if (!h.startsWith("Digest ", true)) return false
        val p = Regex("(\\w+)=(?:\"([^\"]*)\"|([^\\s,]+))").findAll(h.substring(7)).associate { it.groupValues[1].lowercase() to (it.groupValues[2].ifEmpty { it.groupValues[3] }) }
        if (p["username"] != user || p["nonce"] != nonce) return false
        val a = md5("$user:${p["realm"]}:${pass()}")
        val b = md5("$method:${p["uri"]}")
        val want = if (p["qop"].isNullOrEmpty()) md5("$a:$nonce:$b") else md5("$a:$nonce:${p["nc"]}:${p["cnonce"]}:${p["qop"]}:$b")
        return same(want, p["response"]?.lowercase() ?: "")
    }

    fun soap(xml: String): Boolean {
        if (tag(xml, "Username") != user) return false
        val given = tag(xml, "Password") ?: return false
        val created = tag(xml, "Created", xml.indexOf("Username")) ?: ""
        val n = tag(xml, "Nonce") ?: return same(given, pass())
        val raw = try { Base64.getDecoder().decode(n.trim()) } catch (_: Exception) { return false }
        val d = MessageDigest.getInstance("SHA-1").apply { update(raw); update(created.toByteArray()); update(pass().toByteArray()) }.digest()
        return same(given, Base64.getEncoder().encodeToString(d)) || same(given, pass())
    }

    companion object {
        fun md5(s: String) = hex(MessageDigest.getInstance("MD5").digest(s.toByteArray()))
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
        fun tag(xml: String, name: String, from: Int = 0): String? =
            Regex("<(?:[\\w-]+:)?$name(?:\\s[^>]*)?>([^<]*)<").find(xml, maxOf(0, from))?.groupValues?.get(1)?.trim()
                ?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&quot;", "\"")?.replace("&apos;", "'")?.replace("&amp;", "&")
    }
}

/**
 * ONVIF-Kamera: Geräteauskunft, Videoströme, Standbild und Ereignisse (PullPoint).
 * Bewegung, Personen und Haustiere werden so gemeldet wie von einer Reolink
 * (tns1:RuleEngine/MyRuleDetector/PeopleDetect usw.). Reines Kotlin, ohne Android.
 */
class OnvifServer(
    private val port: Int, private val rtspPort: Int, private val login: Login,
    private val name: String, private val model: String, private val serial: String, private val mac: String, private val firmware: String,
    private val streams: () -> List<StreamInfo>, private val snapshot: () -> ByteArray, private val log: (String) -> Unit = {}
) {
    private class Sub { val q = LinkedBlockingQueue<String>(200); @Volatile var until = 0L }
    private val subs = ConcurrentHashMap<String, Sub>()
    private val state = ConcurrentHashMap<String, Boolean>().apply { TOPICS.keys.forEach { put(it, false) } }
    @Volatile private var run = true
    private var server: ServerSocket? = null
    private var disc: MulticastSocket? = null
    private val uuid = "urn:uuid:" + UUID.nameUUIDFromBytes(serial.toByteArray())

    val listeners get() = subs.size

    fun start() {
        thread("onvif") {
            while (run) {
                try {
                    ServerSocket().use { s ->
                        server = s; s.reuseAddress = true; s.bind(InetSocketAddress(port))
                        while (run) { val c = s.accept(); thread("onvif-c") { handle(c) } }
                    }
                } catch (e: Exception) { if (run) log("onvif: ${e.message}") }
                if (run) Thread.sleep(3000)
            }
        }
        thread("onvif-disc") { while (run) { try { discovery() } catch (e: Exception) { if (run) log("onvif-suche: ${e.message}") }; if (run) Thread.sleep(5000) } }
    }

    fun stop() { run = false; try { server?.close() } catch (_: Exception) {}; try { disc?.close() } catch (_: Exception) {}; subs.clear() }

    /** Zustand melden: kind = motion, person, pet */
    fun event(kind: String, on: Boolean) {
        if (state.put(kind, on) == on) return
        log("onvif: $kind=$on an ${subs.size} Empfänger")
        val now = System.currentTimeMillis()
        subs.entries.removeIf { it.value.until < now }
        subs.values.forEach { s -> messages(kind, on, "Changed").forEach { s.q.offer(it) } }
    }

    private fun messages(kind: String, on: Boolean, op: String) = TOPICS[kind]!!.map { (topic, src, data) ->
        "<wsnt:NotificationMessage><wsnt:Topic Dialect=\"http://www.onvif.org/ver10/tev/topicExpression/ConcreteSet\">$topic</wsnt:Topic><wsnt:Message>" +
            "<tt:Message UtcTime=\"${now()}\" PropertyOperation=\"$op\"><tt:Source>$src</tt:Source><tt:Data><tt:SimpleItem Name=\"$data\" Value=\"$on\"/></tt:Data></tt:Message></wsnt:Message></wsnt:NotificationMessage>"
    }

    // ------------------------------------------------------------------ HTTP
    private fun handle(c: Socket) = c.use { s ->
        try {
            s.soTimeout = 90_000; s.tcpNoDelay = true
            val inp = BufferedInputStream(s.getInputStream()); val out = s.getOutputStream()
            while (run) {
                val first = line(inp) ?: return
                if (first.isEmpty()) continue
                val h = HashMap<String, String>()
                while (true) { val l = line(inp) ?: return; if (l.isEmpty()) break; val i = l.indexOf(':'); if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
                val p = first.split(" "); if (p.size < 2) return
                if (h["expect"]?.contains("100") == true) { out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush() }
                val n = h["content-length"]?.toIntOrNull() ?: 0
                if (n > 200_000) return
                val body = if (h["transfer-encoding"]?.contains("chunked", true) == true) chunked(inp) else { val b = ByteArray(n); var o = 0; while (o < n) { val k = inp.read(b, o, n - o); if (k < 0) return; o += k }; String(b) }
                val path = p[1].substringAfter("://").let { if (p[1].contains("://")) "/" + it.substringAfter('/', "") else p[1] }
                val host = (h["host"] ?: "").substringBefore(':').ifEmpty { s.localAddress.hostAddress ?: "" }
                val close = h["connection"]?.contains("close", true) == true
                when {
                    path.startsWith("/snapshot") ->
                        if (!login.header(h["authorization"], p[0])) send(out, 401, "text/plain", ByteArray(0), close, "WWW-Authenticate: ${login.challenge(true)}\r\n")
                        else send(out, 200, "image/jpeg", snapshot(), close)
                    path.startsWith("/onvif") && p[0] == "POST" -> {
                        val op = Regex("<(?:[\\w-]+:)?Body[^>]*>\\s*<(?:[\\w-]+:)?(\\w+)").find(body)?.groupValues?.get(1) ?: ""
                        if (op !in OPEN && !login.soap(body) && !login.header(h["authorization"], p[0])) {
                            log("onvif: Anmeldung fehlt oder falsch ($op)")
                            send(out, 401, SOAP, fault("ter:NotAuthorized", "Sender not authorized").toByteArray(), close, "WWW-Authenticate: ${login.challenge(true)}\r\n")
                        } else {
                            val r = try { answer(op, body, path, host) } catch (e: Exception) { log("onvif $op: $e"); null }
                            if (r == null) { log("onvif: nicht unterstützt: $op"); send(out, 400, SOAP, fault("ter:ActionNotSupported", "$op not supported").toByteArray(), close) }
                            else send(out, 200, SOAP, (envelope(r)).toByteArray(), close)
                        }
                    }
                    else -> send(out, 404, "text/plain", ByteArray(0), close)
                }
                if (close) return
            }
        } catch (_: Exception) {}
    }

    private fun chunked(inp: InputStream): String {
        val b = java.io.ByteArrayOutputStream()
        while (true) { val n = (line(inp) ?: break).substringBefore(';').trim().toInt(16); if (n == 0) { line(inp); break }; for (i in 0 until n) b.write(inp.read()); line(inp); if (b.size() > 200_000) break }
        return b.toString("UTF-8")
    }

    private fun send(out: OutputStream, code: Int, type: String, b: ByteArray, close: Boolean, extra: String = "") {
        val t = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; else -> "Not Found" }
        out.write("HTTP/1.1 $code $t\r\nContent-Type: $type\r\nContent-Length: ${b.size}\r\nConnection: ${if (close) "close" else "keep-alive"}\r\n$extra\r\n".toByteArray() + b); out.flush()
    }

    private fun envelope(body: String) = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:wsa5=\"http://www.w3.org/2005/08/addressing\" " +
        "xmlns:tt=\"http://www.onvif.org/ver10/schema\" xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" " +
        "xmlns:tev=\"http://www.onvif.org/ver10/events/wsdl\" xmlns:wsnt=\"http://docs.oasis-open.org/wsn/b-2\" xmlns:wstop=\"http://docs.oasis-open.org/wsn/t-1\" " +
        "xmlns:tns1=\"http://www.onvif.org/ver10/topics\" xmlns:ter=\"http://www.onvif.org/ver10/error\" xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\"><s:Body>$body</s:Body></s:Envelope>"
    private fun fault(code: String, text: String) = envelope("<s:Fault><s:Code><s:Value>s:Sender</s:Value><s:Subcode><s:Value>$code</s:Value></s:Subcode></s:Code><s:Reason><s:Text xml:lang=\"en\">$text</s:Text></s:Reason></s:Fault>")

    // ------------------------------------------------------------------ Antworten
    private fun answer(op: String, x: String, path: String, host: String): String? {
        val base = "http://$host:$port"
        val s = streams()
        fun ask(n: String) = Login.tag(x, n)
        fun pick(t: String?) = s.firstOrNull { it.token == t || "vec_" + it.token == t } ?: s[0]
        return when (op) {
            "GetSystemDateAndTime" -> {
                val t = Instant.now().atOffset(ZoneOffset.UTC)
                val d = "<tt:Time><tt:Hour>${t.hour}</tt:Hour><tt:Minute>${t.minute}</tt:Minute><tt:Second>${t.second}</tt:Second></tt:Time><tt:Date><tt:Year>${t.year}</tt:Year><tt:Month>${t.monthValue}</tt:Month><tt:Day>${t.dayOfMonth}</tt:Day></tt:Date>"
                "<tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime><tt:DateTimeType>NTP</tt:DateTimeType><tt:DaylightSavings>false</tt:DaylightSavings><tt:TimeZone><tt:TZ>UTC0</tt:TZ></tt:TimeZone><tt:UTCDateTime>$d</tt:UTCDateTime><tt:LocalDateTime>$d</tt:LocalDateTime></tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse>"
            }
            "SetSystemDateAndTime", "SetSynchronizationPoint", "SetScopes", "SetHostname", "SetVideoEncoderConfiguration" -> {
                if (op == "SetSynchronizationPoint" && path.contains("PullSub")) sub(path)?.let { q -> TOPICS.keys.forEach { k -> messages(k, state[k] == true, "Initialized").forEach { m -> q.q.offer(m) } } }
                val ns = when (op) { "SetSynchronizationPoint" -> if (path.contains("media")) "trt" else "tev"; "SetVideoEncoderConfiguration" -> "trt"; else -> "tds" }
                "<$ns:${op}Response/>"
            }
            "GetDeviceInformation" -> "<tds:GetDeviceInformationResponse><tds:Manufacturer>$name</tds:Manufacturer><tds:Model>$model</tds:Model><tds:FirmwareVersion>$firmware</tds:FirmwareVersion><tds:SerialNumber>$serial</tds:SerialNumber><tds:HardwareId>$model</tds:HardwareId></tds:GetDeviceInformationResponse>"
            "GetHostname" -> "<tds:GetHostnameResponse><tds:HostnameInformation><tt:FromDHCP>false</tt:FromDHCP><tt:Name>tv-kamera</tt:Name></tds:HostnameInformation></tds:GetHostnameResponse>"
            "GetScopes" -> "<tds:GetScopesResponse>" + scopes().joinToString("") { "<tds:Scopes><tt:ScopeDef>Fixed</tt:ScopeDef><tt:ScopeItem>$it</tt:ScopeItem></tds:Scopes>" } + "</tds:GetScopesResponse>"
            "GetUsers" -> "<tds:GetUsersResponse><tds:User><tt:Username>${login.user}</tt:Username><tt:UserLevel>Administrator</tt:UserLevel></tds:User></tds:GetUsersResponse>"
            "GetDiscoveryMode" -> "<tds:GetDiscoveryModeResponse><tds:DiscoveryMode>Discoverable</tds:DiscoveryMode></tds:GetDiscoveryModeResponse>"
            "GetNTP" -> "<tds:GetNTPResponse><tds:NTPInformation><tt:FromDHCP>true</tt:FromDHCP></tds:NTPInformation></tds:GetNTPResponse>"
            "GetDNS" -> "<tds:GetDNSResponse><tds:DNSInformation><tt:FromDHCP>true</tt:FromDHCP></tds:DNSInformation></tds:GetDNSResponse>"
            "GetNetworkDefaultGateway" -> "<tds:GetNetworkDefaultGatewayResponse><tds:NetworkGateway/></tds:GetNetworkDefaultGatewayResponse>"
            "GetNetworkProtocols" -> "<tds:GetNetworkProtocolsResponse><tds:NetworkProtocols><tt:Name>HTTP</tt:Name><tt:Enabled>true</tt:Enabled><tt:Port>$port</tt:Port></tds:NetworkProtocols><tds:NetworkProtocols><tt:Name>RTSP</tt:Name><tt:Enabled>true</tt:Enabled><tt:Port>$rtspPort</tt:Port></tds:NetworkProtocols></tds:GetNetworkProtocolsResponse>"
            "GetNetworkInterfaces" -> "<tds:GetNetworkInterfacesResponse><tds:NetworkInterfaces token=\"eth0\"><tt:Enabled>true</tt:Enabled><tt:Info><tt:Name>eth0</tt:Name><tt:HwAddress>$mac</tt:HwAddress><tt:MTU>1500</tt:MTU></tt:Info><tt:IPv4><tt:Enabled>true</tt:Enabled><tt:Config><tt:FromDHCP><tt:Address>$host</tt:Address><tt:PrefixLength>24</tt:PrefixLength></tt:FromDHCP><tt:DHCP>true</tt:DHCP></tt:Config></tt:IPv4></tds:NetworkInterfaces></tds:GetNetworkInterfacesResponse>"
            "GetServices" -> "<tds:GetServicesResponse>" + SERVICES.joinToString("") { (ns, p) -> "<tds:Service><tds:Namespace>$ns</tds:Namespace><tds:XAddr>$base$p</tds:XAddr><tds:Version><tt:Major>2</tt:Major><tt:Minor>60</tt:Minor></tds:Version></tds:Service>" } + "</tds:GetServicesResponse>"
            "GetCapabilities" -> "<tds:GetCapabilitiesResponse><tds:Capabilities>" +
                "<tt:Device><tt:XAddr>$base/onvif/device_service</tt:XAddr><tt:Network><tt:IPFilter>false</tt:IPFilter><tt:ZeroConfiguration>false</tt:ZeroConfiguration><tt:IPVersion6>false</tt:IPVersion6><tt:DynDNS>false</tt:DynDNS></tt:Network><tt:System><tt:DiscoveryResolve>false</tt:DiscoveryResolve><tt:DiscoveryBye>false</tt:DiscoveryBye><tt:RemoteDiscovery>false</tt:RemoteDiscovery><tt:SystemBackup>false</tt:SystemBackup><tt:SystemLogging>false</tt:SystemLogging><tt:FirmwareUpgrade>false</tt:FirmwareUpgrade><tt:SupportedVersions><tt:Major>2</tt:Major><tt:Minor>60</tt:Minor></tt:SupportedVersions></tt:System></tt:Device>" +
                "<tt:Events><tt:XAddr>$base/onvif/event_service</tt:XAddr><tt:WSSubscriptionPolicySupport>false</tt:WSSubscriptionPolicySupport><tt:WSPullPointSupport>true</tt:WSPullPointSupport><tt:WSPausableSubscriptionManagerInterfaceSupport>false</tt:WSPausableSubscriptionManagerInterfaceSupport></tt:Events>" +
                "<tt:Media><tt:XAddr>$base/onvif/media_service</tt:XAddr><tt:StreamingCapabilities><tt:RTPMulticast>false</tt:RTPMulticast><tt:RTP_TCP>true</tt:RTP_TCP><tt:RTP_RTSP_TCP>true</tt:RTP_RTSP_TCP></tt:StreamingCapabilities></tt:Media></tds:Capabilities></tds:GetCapabilitiesResponse>"
            "GetServiceCapabilities" -> when {
                path.contains("media") -> "<trt:GetServiceCapabilitiesResponse><trt:Capabilities SnapshotUri=\"true\" Rotation=\"false\" VideoSourceMode=\"false\" OSD=\"false\"><trt:ProfileCapabilities MaximumNumberOfProfiles=\"2\"/><trt:StreamingCapabilities RTPMulticast=\"false\" RTP_TCP=\"true\" RTP_RTSP_TCP=\"true\" NonAggregateControl=\"false\" NoRTSPStreaming=\"false\"/></trt:Capabilities></trt:GetServiceCapabilitiesResponse>"
                path.contains("event") -> "<tev:GetServiceCapabilitiesResponse><tev:Capabilities WSSubscriptionPolicySupport=\"true\" WSPullPointSupport=\"true\" WSPausableSubscriptionManagerInterfaceSupport=\"false\" MaxNotificationProducers=\"10\" MaxPullPoints=\"10\" PersistentNotificationStorage=\"false\"/></tev:GetServiceCapabilitiesResponse>"
                else -> "<tds:GetServiceCapabilitiesResponse><tds:Capabilities><tds:Network IPFilter=\"false\" ZeroConfiguration=\"false\" IPVersion6=\"false\" DynDNS=\"false\"/><tds:Security UsernameToken=\"true\" HttpDigest=\"true\"/><tds:System DiscoveryResolve=\"false\" DiscoveryBye=\"false\"/></tds:Capabilities></tds:GetServiceCapabilitiesResponse>"
            }
            // Medien
            "GetProfiles" -> "<trt:GetProfilesResponse>" + s.joinToString("") { profile("trt:Profiles", it, s[0]) } + "</trt:GetProfilesResponse>"
            "GetProfile" -> "<trt:GetProfileResponse>${profile("trt:Profile", pick(ask("ProfileToken")), s[0])}</trt:GetProfileResponse>"
            "GetVideoSources" -> "<trt:GetVideoSourcesResponse><trt:VideoSources token=\"000\"><tt:Framerate>${s[0].fps}</tt:Framerate><tt:Resolution><tt:Width>${s[0].width}</tt:Width><tt:Height>${s[0].height}</tt:Height></tt:Resolution></trt:VideoSources></trt:GetVideoSourcesResponse>"
            "GetVideoSourceConfigurations" -> "<trt:GetVideoSourceConfigurationsResponse>${source("trt:Configurations", s[0])}</trt:GetVideoSourceConfigurationsResponse>"
            "GetVideoSourceConfiguration" -> "<trt:GetVideoSourceConfigurationResponse>${source("trt:Configuration", s[0])}</trt:GetVideoSourceConfigurationResponse>"
            "GetVideoEncoderConfigurations", "GetCompatibleVideoEncoderConfigurations" -> "<trt:${op}Response>" + s.joinToString("") { encoder("trt:Configurations", it) } + "</trt:${op}Response>"
            "GetVideoEncoderConfiguration" -> "<trt:GetVideoEncoderConfigurationResponse>${encoder("trt:Configuration", pick(ask("ConfigurationToken")))}</trt:GetVideoEncoderConfigurationResponse>"
            "GetVideoEncoderConfigurationOptions" -> { val e = pick(ask("ConfigurationToken") ?: ask("ProfileToken"))
                "<trt:GetVideoEncoderConfigurationOptionsResponse><trt:Options><tt:QualityRange><tt:Min>1</tt:Min><tt:Max>5</tt:Max></tt:QualityRange><tt:H264><tt:ResolutionsAvailable><tt:Width>${e.width}</tt:Width><tt:Height>${e.height}</tt:Height></tt:ResolutionsAvailable><tt:GovLengthRange><tt:Min>1</tt:Min><tt:Max>${e.fps * 2}</tt:Max></tt:GovLengthRange><tt:FrameRateRange><tt:Min>1</tt:Min><tt:Max>${e.fps}</tt:Max></tt:FrameRateRange><tt:EncodingIntervalRange><tt:Min>1</tt:Min><tt:Max>1</tt:Max></tt:EncodingIntervalRange><tt:H264ProfilesSupported>Main</tt:H264ProfilesSupported></tt:H264></trt:Options></trt:GetVideoEncoderConfigurationOptionsResponse>" }
            "GetAudioSources", "GetAudioSourceConfigurations", "GetAudioEncoderConfigurations", "GetAudioOutputs", "GetAudioOutputConfigurations", "GetAudioDecoderConfigurations", "GetMetadataConfigurations", "GetVideoAnalyticsConfigurations", "GetOSDs" -> "<trt:${op}Response/>"
            "GetStreamUri" -> "<trt:GetStreamUriResponse><trt:MediaUri><tt:Uri>rtsp://$host:$rtspPort/${pick(ask("ProfileToken")).token}</tt:Uri><tt:InvalidAfterConnect>false</tt:InvalidAfterConnect><tt:InvalidAfterReboot>false</tt:InvalidAfterReboot><tt:Timeout>PT0S</tt:Timeout></trt:MediaUri></trt:GetStreamUriResponse>"
            "GetSnapshotUri" -> "<trt:GetSnapshotUriResponse><trt:MediaUri><tt:Uri>$base/snapshot.jpg</tt:Uri><tt:InvalidAfterConnect>false</tt:InvalidAfterConnect><tt:InvalidAfterReboot>false</tt:InvalidAfterReboot><tt:Timeout>PT0S</tt:Timeout></trt:MediaUri></trt:GetSnapshotUriResponse>"
            // Ereignisse
            "GetEventProperties" -> {
                fun leaf(n: String, d: String) = "<$n wstop:topic=\"true\"><tt:MessageDescription IsProperty=\"true\"><tt:Source><tt:SimpleItemDescription Name=\"Source\" Type=\"tt:ReferenceToken\"/></tt:Source><tt:Data><tt:SimpleItemDescription Name=\"$d\" Type=\"xsd:boolean\"/></tt:Data></tt:MessageDescription></$n>"
                "<tev:GetEventPropertiesResponse><tev:TopicNamespaceLocation>http://www.onvif.org/onvif/ver10/topics/topicns.xml</tev:TopicNamespaceLocation><wsnt:FixedTopicSet>true</wsnt:FixedTopicSet><wstop:TopicSet>" +
                    "<tns1:VideoSource>${leaf("MotionAlarm", "State")}</tns1:VideoSource><tns1:RuleEngine><CellMotionDetector>${leaf("Motion", "IsMotion")}</CellMotionDetector><MyRuleDetector>${leaf("PeopleDetect", "State")}${leaf("DogCatDetect", "State")}</MyRuleDetector></tns1:RuleEngine></wstop:TopicSet>" +
                    "<wsnt:TopicExpressionDialect>http://www.onvif.org/ver10/tev/topicExpression/ConcreteSet</wsnt:TopicExpressionDialect><tev:MessageContentFilterDialect>http://www.onvif.org/ver10/tev/messageContentFilter/ItemFilter</tev:MessageContentFilterDialect><tev:MessageContentSchemaLocation>http://www.onvif.org/onvif/ver10/schema/onvif.xsd</tev:MessageContentSchemaLocation></tev:GetEventPropertiesResponse>"
            }
            "CreatePullPointSubscription" -> {
                val id = (100_000_000 + Random.nextInt(900_000_000)).toString()
                if (subs.size >= 20) subs.entries.minByOrNull { it.value.until }?.let { subs.remove(it.key) }
                val n = Sub().apply { until = System.currentTimeMillis() + span(ask("InitialTerminationTime")) }
                TOPICS.keys.forEach { k -> messages(k, state[k] == true, "Initialized").forEach { n.q.offer(it) } }
                subs[id] = n; log("onvif: Ereignis-Empfänger angemeldet (${subs.size})")
                "<tev:CreatePullPointSubscriptionResponse><tev:SubscriptionReference><wsa5:Address>$base/onvif/PullSubManager?Idx=$id</wsa5:Address></tev:SubscriptionReference><wsnt:CurrentTime>${now()}</wsnt:CurrentTime><wsnt:TerminationTime>${time(n.until)}</wsnt:TerminationTime></tev:CreatePullPointSubscriptionResponse>"
            }
            "PullMessages" -> {
                val n = sub(path) ?: return null
                val wait = minOf(span(ask("Timeout")), 60_000L)
                val max = (ask("MessageLimit")?.toIntOrNull() ?: 50).coerceIn(1, 100)
                n.until = maxOf(n.until, System.currentTimeMillis() + wait + 60_000)
                val got = ArrayList<String>(); n.q.poll(wait, TimeUnit.MILLISECONDS)?.let { got.add(it) }
                if (got.isNotEmpty()) n.q.drainTo(got, max - 1)
                "<tev:PullMessagesResponse><tev:CurrentTime>${now()}</tev:CurrentTime><tev:TerminationTime>${time(n.until)}</tev:TerminationTime>${got.joinToString("")}</tev:PullMessagesResponse>"
            }
            "Renew" -> { val n = sub(path) ?: return null; n.until = System.currentTimeMillis() + span(ask("TerminationTime"))
                "<wsnt:RenewResponse><wsnt:TerminationTime>${time(n.until)}</wsnt:TerminationTime><wsnt:CurrentTime>${now()}</wsnt:CurrentTime></wsnt:RenewResponse>" }
            "Unsubscribe" -> { subs.remove(id(path)); "<wsnt:UnsubscribeResponse/>" }
            else -> null
        }
    }

    private fun id(path: String) = path.substringAfter("Idx=", "").takeWhile { it.isDigit() }
    private fun sub(path: String) = subs[id(path)]?.takeIf { it.until >= System.currentTimeMillis() }

    /** „PT1M30S“ oder ein Zeitpunkt → Millisekunden ab jetzt */
    private fun span(s: String?): Long {
        s ?: return 120_000
        return try { if (s.startsWith("P")) java.time.Duration.parse(s).toMillis() else Instant.parse(s).toEpochMilli() - System.currentTimeMillis() } catch (_: Exception) { 120_000L }.coerceIn(0, 86_400_000)
    }

    private fun source(t: String, s: StreamInfo) = "<$t token=\"vsc\"><tt:Name>Kamera</tt:Name><tt:UseCount>2</tt:UseCount><tt:SourceToken>000</tt:SourceToken><tt:Bounds x=\"0\" y=\"0\" width=\"${s.width}\" height=\"${s.height}\"/></$t>"
    private fun encoder(t: String, s: StreamInfo) = "<$t token=\"vec_${s.token}\"><tt:Name>${s.token}</tt:Name><tt:UseCount>1</tt:UseCount><tt:Encoding>H264</tt:Encoding><tt:Resolution><tt:Width>${s.width}</tt:Width><tt:Height>${s.height}</tt:Height></tt:Resolution><tt:Quality>4</tt:Quality>" +
        "<tt:RateControl><tt:FrameRateLimit>${s.fps}</tt:FrameRateLimit><tt:EncodingInterval>1</tt:EncodingInterval><tt:BitrateLimit>${s.kbps}</tt:BitrateLimit></tt:RateControl><tt:H264><tt:GovLength>${s.fps * 2}</tt:GovLength><tt:H264Profile>Main</tt:H264Profile></tt:H264>" +
        "<tt:Multicast><tt:Address><tt:Type>IPv4</tt:Type><tt:IPv4Address>0.0.0.0</tt:IPv4Address></tt:Address><tt:Port>0</tt:Port><tt:TTL>0</tt:TTL><tt:AutoStart>false</tt:AutoStart></tt:Multicast><tt:SessionTimeout>PT60S</tt:SessionTimeout></$t>"
    private fun profile(t: String, s: StreamInfo, main: StreamInfo) = "<$t fixed=\"true\" token=\"${s.token}\"><tt:Name>${s.token}</tt:Name>${source("tt:VideoSourceConfiguration", main)}${encoder("tt:VideoEncoderConfiguration", s)}</$t>"

    // ------------------------------------------------------------------ Suche im Netz (WS-Discovery)
    private fun scopes() = listOf("onvif://www.onvif.org/type/video_encoder", "onvif://www.onvif.org/type/Network_Video_Transmitter", "onvif://www.onvif.org/Profile/Streaming", "onvif://www.onvif.org/hardware/${url(model)}", "onvif://www.onvif.org/name/${url(name)}")
    private fun url(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun discovery() {
        val group = InetAddress.getByName("239.255.255.250")
        MulticastSocket(null as java.net.SocketAddress?).use { s ->
            disc = s; s.reuseAddress = true; s.bind(InetSocketAddress(3702))
            val nets = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && it.supportsMulticast() && it.inetAddresses.toList().any { a -> a is java.net.Inet4Address } }
            nets.forEach { try { s.joinGroup(InetSocketAddress(group, 3702), it) } catch (_: Exception) {} }
            val buf = ByteArray(16384); s.soTimeout = 600_000
            while (run) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { return } // Netz neu beitreten
                val x = String(p.data, 0, p.length)
                if (!x.contains("Probe") || x.contains("ProbeMatches")) continue
                val types = Login.tag(x, "Types") ?: ""
                if (types.isNotEmpty() && !types.contains("NetworkVideoTransmitter") && !types.contains("Device")) continue
                val ip = local(p.address) ?: continue
                val rel = Login.tag(x, "MessageID") ?: ""
                val r = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:a=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\" xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\"><s:Header>" +
                    "<a:MessageID>urn:uuid:${UUID.randomUUID()}</a:MessageID><a:RelatesTo>$rel</a:RelatesTo><a:To>http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous</a:To><a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</a:Action></s:Header><s:Body><d:ProbeMatches><d:ProbeMatch>" +
                    "<a:EndpointReference><a:Address>$uuid</a:Address></a:EndpointReference><d:Types>dn:NetworkVideoTransmitter tds:Device</d:Types><d:Scopes>${scopes().joinToString(" ")}</d:Scopes><d:XAddrs>http://$ip:$port/onvif/device_service</d:XAddrs><d:MetadataVersion>1</d:MetadataVersion></d:ProbeMatch></d:ProbeMatches></s:Body></s:Envelope>"
                val b = r.toByteArray(); s.send(DatagramPacket(b, b.size, p.address, p.port))
            }
        }
    }

    /** Eigene Adresse aus Sicht des Fragenden */
    private fun local(to: InetAddress): String? = (try { java.net.DatagramSocket().use { it.connect(to, 9); it.localAddress } } catch (_: Exception) { null }).let { a ->
        // Anfragen kommen auch über IPv6; die Adresse in der Antwort muss trotzdem IPv4 sein, sonst scheitert die Suche in Home Assistant
        if (a is java.net.Inet4Address && !a.isAnyLocalAddress) a.hostAddress
        else NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }.firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
    }

    companion object {
        const val SOAP = "application/soap+xml; charset=utf-8"
        val OPEN = setOf("GetSystemDateAndTime")
        private val SERVICES = listOf("http://www.onvif.org/ver10/device/wsdl" to "/onvif/device_service", "http://www.onvif.org/ver10/media/wsdl" to "/onvif/media_service", "http://www.onvif.org/ver10/events/wsdl" to "/onvif/event_service")
        private const val SRC = "<tt:SimpleItem Name=\"Source\" Value=\"000\"/>"
        /** Art → Themen, Quelle, Name des Werts (wie bei Reolink) */
        private val TOPICS = linkedMapOf(
            "motion" to listOf(Triple("tns1:RuleEngine/CellMotionDetector/Motion", "<tt:SimpleItem Name=\"VideoSourceConfigurationToken\" Value=\"000\"/><tt:SimpleItem Name=\"VideoAnalyticsConfigurationToken\" Value=\"000\"/><tt:SimpleItem Name=\"Rule\" Value=\"000\"/>", "IsMotion"), Triple("tns1:VideoSource/MotionAlarm", SRC, "State")),
            "person" to listOf(Triple("tns1:RuleEngine/MyRuleDetector/PeopleDetect", SRC, "State")),
            "pet" to listOf(Triple("tns1:RuleEngine/MyRuleDetector/DogCatDetect", SRC, "State")))
        private fun time(ms: Long) = Instant.ofEpochMilli(ms).truncatedTo(ChronoUnit.SECONDS).toString()
        private fun now() = time(System.currentTimeMillis())
        fun thread(n: String, f: () -> Unit) = Thread(f, n).apply { isDaemon = true; start() }
        fun line(inp: InputStream): String? {
            val sb = StringBuilder()
            while (true) { val c = inp.read(); if (c < 0) return null; if (c == 10) return sb.toString().trimEnd('\r'); sb.append(c.toChar()); if (sb.length > 8000) return null }
        }
    }
}
