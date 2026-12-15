package com.aurallis.core

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

data class UpnpTrackMetadata(
    val streamUrl: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val artUrl: String? = null,
    val protocolInfo: String = "",
    val durationSec: Double = 0.0
)

data class UpnpRendererStatus(
    val enabled: Boolean = false,
    val friendlyName: String = "Aurallis Core (Android)",
    val endpoint: String = "",
    val transportState: String = "STOPPED", // STOPPED, PLAYING, PAUSED_PLAYBACK, TRANSITIONING
    val currentTrack: UpnpTrackMetadata? = null,
    val nextTrack: UpnpTrackMetadata? = null
)

/**
 * Lightweight, zero-dependency UPnP AV MediaRenderer (DMR) for Android.
 * Enables Qobuz / TIDAL / local LAN hi-res playback from BubbleUPnP, mconnect, etc.
 * directly into Aurallis Core's 64-bit FP64 DSP & Direct UAC2 USB driver.
 */
object UpnpAvRenderer {
    private const val TAG = "AurallisUPnP"
    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val PREFERRED_HTTP_PORT = 49158

    const val FRIENDLY_NAME = "Aurallis Core (Android)"

    interface PlaybackBridge {
        fun onUpnpSetUri(meta: UpnpTrackMetadata)
        fun onUpnpPlay(meta: UpnpTrackMetadata)
        fun onUpnpPause()
        fun onUpnpResume()
        fun onUpnpStop()
        fun onUpnpSeek(seconds: Double)
        fun onUpnpSetVolumePercent(percent: Int)
        fun onUpnpSetMute(muted: Boolean)
        fun getUpnpVolumePercent(): Int
        fun getUpnpMuted(): Boolean
        fun getUpnpTransportState(): String
        fun getUpnpPositionSec(): Double
        fun getUpnpDurationSec(): Double
    }

    private val running = AtomicBoolean(false)
    @Volatile private var bridge: PlaybackBridge? = null
    @Volatile private var udn: String = ""
    @Volatile private var httpPort: Int = PREFERRED_HTTP_PORT
    @Volatile private var advertisedHost: String = "127.0.0.1"
    @Volatile private var currentMeta: UpnpTrackMetadata? = null
    @Volatile private var nextMeta: UpnpTrackMetadata? = null
    @Volatile private var currentDidlXml: String = ""
    @Volatile private var nextDidlXml: String = ""

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var ssdpSocket: MulticastSocket? = null
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null
    private var httpAcceptThread: Thread? = null
    private var ssdpListenThread: Thread? = null
    private var ssdpAnnounceThread: Thread? = null
    private val httpPool = Executors.newCachedThreadPool { r ->
        Thread(r, "AurallisUpnpHttp").apply { isDaemon = true }
    }

    private data class GenaSubscription(
        val sid: String,
        val service: String,
        val callbackUrl: String,
        @Volatile var seq: Int = 0
    )

    private val subscriptions = ConcurrentHashMap<String, GenaSubscription>()

    val isRunning: Boolean get() = running.get()

    fun getCurrentEndpoint(): String = if (running.get()) "http://$advertisedHost:$httpPort" else ""

    fun consumeNextTrack(): UpnpTrackMetadata? {
        val nxt = nextMeta ?: return null
        currentMeta = nxt
        currentDidlXml = nextDidlXml
        nextMeta = null
        nextDidlXml = ""
        return nxt
    }

    fun start(context: Context, playbackBridge: PlaybackBridge): Boolean {
        if (!running.compareAndSet(false, true)) return true
        bridge = playbackBridge
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        udn = prefs.getString("upnp_device_uuid", null)?.takeIf { it.isNotBlank() } ?: run {
            val fresh = "uuid:" + UUID.randomUUID().toString()
            prefs.edit().putString("upnp_device_uuid", fresh).apply()
            fresh
        }
        advertisedHost = findBestIpv4Address()

        // Acquire Wi-Fi multicast lock so Android delivers SSDP M-SEARCH packets
        try {
            val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("AurallisCoreUPnP")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MulticastLock unavailable: ${t.message}")
        }

        // Open HTTP/SOAP server socket
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", PREFERRED_HTTP_PORT))
            }
        } catch (_: Throwable) {
            try {
                ServerSocket(0)
            } catch (t: Throwable) {
                DiagnosticLogger.log("UPNP", "HTTP ServerSocket bind failed: ${t.message}")
                stop()
                return false
            }
        }
        serverSocket = ss
        httpPort = ss.localPort

        httpAcceptThread = Thread({
            while (running.get() && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    httpPool.execute { handleHttpClient(client) }
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "AurallisUpnpAccept").apply {
            isDaemon = true
            start()
        }

        startSsdp()
        DiagnosticLogger.log("UPNP", "Renderer started: $FRIENDLY_NAME @ http://$advertisedHost:$httpPort/device.xml")
        return true
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { sendSsdpNotifyAll("ssdp:byebye") } catch (_: Throwable) {}
        try { ssdpSocket?.close() } catch (_: Throwable) {}
        ssdpSocket = null
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        try { httpAcceptThread?.interrupt() } catch (_: Throwable) {}
        try { ssdpListenThread?.interrupt() } catch (_: Throwable) {}
        try { ssdpAnnounceThread?.interrupt() } catch (_: Throwable) {}
        httpAcceptThread = null
        ssdpListenThread = null
        ssdpAnnounceThread = null
        subscriptions.clear()
        currentMeta = null
        nextMeta = null
        currentDidlXml = ""
        nextDidlXml = ""
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Throwable) {}
        multicastLock = null
        DiagnosticLogger.log("UPNP", "Renderer stopped")
    }

    fun notifyStateChanged() {
        if (!running.get() || subscriptions.isEmpty()) return
        val b = bridge ?: return
        val state = b.getUpnpTransportState()
        val vol = b.getUpnpVolumePercent()
        val muted = if (b.getUpnpMuted()) "1" else "0"
        val curUri = escapeXml(currentMeta?.streamUrl ?: "")
        val dur = formatUpnpTime(b.getUpnpDurationSec())

        val avLastChange = escapeXml(
            "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">" +
                "<InstanceID val=\"0\">" +
                "<TransportState val=\"$state\"/>" +
                "<TransportStatus val=\"OK\"/>" +
                "<CurrentTrackDuration val=\"$dur\"/>" +
                "<CurrentMediaDuration val=\"$dur\"/>" +
                "<AVTransportURI val=\"$curUri\"/>" +
                "</InstanceID></Event>"
        )
        val rcLastChange = escapeXml(
            "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\">" +
                "<InstanceID val=\"0\">" +
                "<Volume channel=\"Master\" val=\"$vol\"/>" +
                "<Mute channel=\"Master\" val=\"$muted\"/>" +
                "</InstanceID></Event>"
        )

        for (sub in subscriptions.values) {
            val payload = if (sub.service == "avtransport") avLastChange else rcLastChange
            httpPool.execute { sendGenaNotify(sub, payload) }
        }
    }

    // ---- SSDP Discovery ----

    private fun startSsdp() {
        ssdpListenThread = Thread({
            try {
                val sock = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(SSDP_PORT))
                    timeToLive = 4
                }
                val group = InetAddress.getByName(SSDP_ADDR)
                try {
                    val nif = findBestMulticastInterface()
                    if (nif != null) {
                        sock.joinGroup(InetSocketAddress(group, SSDP_PORT), nif)
                    } else {
                        @Suppress("DEPRECATION")
                        sock.joinGroup(group)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "SSDP joinGroup warning: ${t.message}")
                }
                ssdpSocket = sock

                val buf = ByteArray(4096)
                while (running.get() && !sock.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    if (msg.startsWith("M-SEARCH", ignoreCase = true)) {
                        handleMSearch(msg, pkt.address, pkt.port)
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    DiagnosticLogger.log("UPNP", "SSDP listener error: ${t.message}")
                }
            }
        }, "AurallisUpnpSsdp").apply {
            isDaemon = true
            start()
        }

        ssdpAnnounceThread = Thread({
            // Initial rapid announcements + periodic keep-alive every 30s
            var count = 0
            while (running.get()) {
                advertisedHost = findBestIpv4Address()
                sendSsdpNotifyAll("ssdp:alive")
                count++
                val sleepMs = if (count <= 2) 1500L else 30_000L
                try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { break }
            }
        }, "AurallisUpnpAnnounce").apply {
            isDaemon = true
            start()
        }
    }

    private val ssdpTargets: List<String>
        get() = listOf(
            "upnp:rootdevice",
            udn,
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:schemas-upnp-org:service:AVTransport:1",
            "urn:schemas-upnp-org:service:RenderingControl:1",
            "urn:schemas-upnp-org:service:ConnectionManager:1"
        )

    private fun handleMSearch(msg: String, senderAddr: InetAddress, senderPort: Int) {
        val stLine = msg.lineSequence().firstOrNull { it.trim().startsWith("ST:", ignoreCase = true) } ?: return
        val st = stLine.substringAfter(':').trim()
        val targetsToReply = when {
            st.equals("ssdp:all", ignoreCase = true) -> ssdpTargets
            ssdpTargets.any { it.equals(st, ignoreCase = true) } -> listOf(st)
            else -> return
        }
        val hostForReply = if (senderAddr.isLoopbackAddress) "127.0.0.1" else findBestIpv4Address()
        val location = "http://$hostForReply:$httpPort/device.xml"
        try {
            DatagramSocket().use { replySock ->
                for (target in targetsToReply) {
                    val usn = if (target == udn) udn else "$udn::$target"
                    val resp = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("CACHE-CONTROL: max-age=1800\r\n")
                        append("EXT:\r\n")
                        append("LOCATION: ").append(location).append("\r\n")
                        append("SERVER: Android/UPnP/1.0 AurallisCore/1.0\r\n")
                        append("ST: ").append(target).append("\r\n")
                        append("USN: ").append(usn).append("\r\n")
                        append("\r\n")
                    }.toByteArray(Charsets.UTF_8)
                    replySock.send(DatagramPacket(resp, resp.size, senderAddr, senderPort))
                }
            }
        } catch (_: Throwable) {}
    }

    private fun sendSsdpNotifyAll(nts: String) {
        val location = "http://$advertisedHost:$httpPort/device.xml"
        try {
            val group = InetAddress.getByName(SSDP_ADDR)
            DatagramSocket().use { sock ->
                for (nt in ssdpTargets) {
                    val usn = if (nt == udn) udn else "$udn::$nt"
                    val packetText = buildString {
                        append("NOTIFY * HTTP/1.1\r\n")
                        append("HOST: 239.255.255.250:1900\r\n")
                        append("CACHE-CONTROL: max-age=1800\r\n")
                        append("LOCATION: ").append(location).append("\r\n")
                        append("NT: ").append(nt).append("\r\n")
                        append("NTS: ").append(nts).append("\r\n")
                        append("SERVER: Android/UPnP/1.0 AurallisCore/1.0\r\n")
                        append("USN: ").append(usn).append("\r\n")
                        append("\r\n")
                    }.toByteArray(Charsets.UTF_8)
                    sock.send(DatagramPacket(packetText, packetText.size, group, SSDP_PORT))
                }
            }
        } catch (_: Throwable) {}
    }

    // ---- HTTP / SOAP / GENA Server ----

    private fun handleHttpClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 10_000
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()

                val headerBlock = readHttpHeaders(input) ?: return
                val lines = headerBlock.split("\r\n")
                val reqLine = lines.firstOrNull()?.split(' ') ?: return
                if (reqLine.size < 2) return
                val method = reqLine[0].uppercase(Locale.US)
                val path = reqLine[1].substringBefore('?')

                val headers = HashMap<String, String>()
                for (i in 1 until lines.size) {
                    val idx = lines[i].indexOf(':')
                    if (idx > 0) {
                        headers[lines[i].substring(0, idx).trim().lowercase(Locale.US)] =
                            lines[i].substring(idx + 1).trim()
                    }
                }
                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 512 * 1024) ?: 0
                val body = if (contentLength > 0) {
                    val b = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(b, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(b, 0, read, Charsets.UTF_8)
                } else ""

                when {
                    method == "GET" && path == "/device.xml" -> {
                        writeHttpResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", buildDeviceDescriptionXml())
                    }
                    method == "GET" && path == "/scpd/avtransport.xml" -> {
                        writeHttpResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", AVTRANSPORT_SCPD)
                    }
                    method == "GET" && path == "/scpd/renderingcontrol.xml" -> {
                        writeHttpResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", RENDERING_CONTROL_SCPD)
                    }
                    method == "GET" && path == "/scpd/connectionmanager.xml" -> {
                        writeHttpResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", CONNECTION_MANAGER_SCPD)
                    }
                    method == "POST" && path == "/ctrl/avtransport" -> {
                        val soapAction = (headers["soapaction"] ?: "").trim('"')
                        val resp = handleAvTransportSoap(soapAction, body)
                        writeHttpResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", resp)
                    }
                    method == "POST" && path == "/ctrl/renderingcontrol" -> {
                        val soapAction = (headers["soapaction"] ?: "").trim('"')
                        val resp = handleRenderingControlSoap(soapAction, body)
                        writeHttpResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", resp)
                    }
                    method == "POST" && path == "/ctrl/connectionmanager" -> {
                        val soapAction = (headers["soapaction"] ?: "").trim('"')
                        val resp = handleConnectionManagerSoap(soapAction)
                        writeHttpResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", resp)
                    }
                    method == "SUBSCRIBE" -> {
                        handleSubscribe(path, headers, out)
                    }
                    method == "UNSUBSCRIBE" -> {
                        val sid = headers["sid"]
                        if (sid != null) subscriptions.remove(sid)
                        writeHttpResponse(out, 200, "OK", "text/plain", "")
                    }
                    else -> {
                        writeHttpResponse(out, 404, "Not Found", "text/plain", "Not Found")
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun handleSubscribe(path: String, headers: Map<String, String>, out: OutputStream) {
        val existingSid = headers["sid"]
        val service = when {
            path.contains("avtransport") -> "avtransport"
            path.contains("renderingcontrol") -> "renderingcontrol"
            else -> "connectionmanager"
        }
        val sid = existingSid ?: ("uuid:" + UUID.randomUUID().toString())
        val callbackRaw = headers["callback"] ?: ""
        val callbackUrl = Regex("<(http[^>]+)>", RegexOption.IGNORE_CASE).find(callbackRaw)?.groupValues?.getOrNull(1)
        if (callbackUrl != null) {
            val sub = GenaSubscription(sid, service, callbackUrl)
            subscriptions[sid] = sub
            val resp = "HTTP/1.1 200 OK\r\n" +
                "SID: $sid\r\n" +
                "TIMEOUT: Second-1800\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            out.write(resp.toByteArray(Charsets.UTF_8))
            out.flush()
            notifyStateChanged()
        } else {
            val resp = "HTTP/1.1 200 OK\r\n" +
                "SID: $sid\r\n" +
                "TIMEOUT: Second-1800\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            out.write(resp.toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private fun sendGenaNotify(sub: GenaSubscription, lastChangeEscaped: String) {
        try {
            val url = URL(sub.callbackUrl)
            val port = if (url.port > 0) url.port else 80
            val path = if (url.file.isNullOrBlank()) "/" else url.file
            val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" +
                "<e:property><LastChange>$lastChangeEscaped</LastChange></e:property>" +
                "</e:propertyset>"
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val seq = sub.seq++
            Socket().use { s ->
                s.connect(InetSocketAddress(url.host, port), 2500)
                s.soTimeout = 2500
                val req = buildString {
                    append("NOTIFY ").append(path).append(" HTTP/1.1\r\n")
                    append("HOST: ").append(url.host).append(':').append(port).append("\r\n")
                    append("CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n")
                    append("CONTENT-LENGTH: ").append(bodyBytes.size).append("\r\n")
                    append("NT: upnp:event\r\n")
                    append("NTS: upnp:propchange\r\n")
                    append("SID: ").append(sub.sid).append("\r\n")
                    append("SEQ: ").append(seq).append("\r\n")
                    append("Connection: close\r\n\r\n")
                }
                s.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
                s.getOutputStream().write(bodyBytes)
                s.getOutputStream().flush()
            }
        } catch (_: Throwable) {}
    }

    private fun handleAvTransportSoap(soapAction: String, body: String): String {
        val action = soapAction.substringAfter('#', "")
        val b = bridge
        val ns = "urn:schemas-upnp-org:service:AVTransport:1"
        return when (action) {
            "SetAVTransportURI" -> {
                val uri = unescapeXml(extractXmlTag(body, "CurrentURI") ?: "").trim()
                val didl = unescapeXml(extractXmlTag(body, "CurrentURIMetaData") ?: "")
                if (uri.isNotBlank()) {
                    val meta = parseDidlMetadata(uri, didl)
                    currentMeta = meta
                    currentDidlXml = didl
                    DiagnosticLogger.log("UPNP", "SetAVTransportURI: title='${meta.title}' url=${uri.take(80)}")
                    b?.onUpnpSetUri(meta)
                    notifyStateChanged()
                }
                wrapSoapResponse("SetAVTransportURI", ns, "")
            }
            "SetNextAVTransportURI" -> {
                val uri = unescapeXml(extractXmlTag(body, "NextURI") ?: "").trim()
                val didl = unescapeXml(extractXmlTag(body, "NextURIMetaData") ?: "")
                if (uri.isNotBlank()) {
                    nextMeta = parseDidlMetadata(uri, didl)
                    nextDidlXml = didl
                    DiagnosticLogger.log("UPNP", "SetNextAVTransportURI: title='${nextMeta?.title}'")
                } else {
                    nextMeta = null
                    nextDidlXml = ""
                }
                wrapSoapResponse("SetNextAVTransportURI", ns, "")
            }
            "Play" -> {
                val cur = currentMeta
                if (cur != null) {
                    val st = b?.getUpnpTransportState() ?: "STOPPED"
                    if (st == "PAUSED_PLAYBACK") {
                        b?.onUpnpResume()
                    } else {
                        b?.onUpnpPlay(cur)
                    }
                    notifyStateChanged()
                }
                wrapSoapResponse("Play", ns, "")
            }
            "Pause" -> {
                b?.onUpnpPause()
                notifyStateChanged()
                wrapSoapResponse("Pause", ns, "")
            }
            "Stop" -> {
                b?.onUpnpStop()
                notifyStateChanged()
                wrapSoapResponse("Stop", ns, "")
            }
            "Seek" -> {
                val target = unescapeXml(extractXmlTag(body, "Target") ?: "")
                val sec = parseUpnpTimeSec(target)
                if (sec >= 0.0) {
                    b?.onUpnpSeek(sec)
                }
                wrapSoapResponse("Seek", ns, "")
            }
            "GetTransportInfo" -> {
                val st = b?.getUpnpTransportState() ?: "STOPPED"
                wrapSoapResponse(
                    "GetTransportInfo", ns,
                    "<CurrentTransportState>$st</CurrentTransportState>" +
                        "<CurrentTransportStatus>OK</CurrentTransportStatus>" +
                        "<CurrentSpeed>1</CurrentSpeed>"
                )
            }
            "GetPositionInfo" -> {
                val pos = formatUpnpTime(b?.getUpnpPositionSec() ?: 0.0)
                val dur = formatUpnpTime((b?.getUpnpDurationSec() ?: 0.0).takeIf { it > 0.0 } ?: (currentMeta?.durationSec ?: 0.0))
                val uri = escapeXml(currentMeta?.streamUrl ?: "")
                val metaEsc = escapeXml(currentDidlXml)
                wrapSoapResponse(
                    "GetPositionInfo", ns,
                    "<Track>1</Track>" +
                        "<TrackDuration>$dur</TrackDuration>" +
                        "<TrackMetaData>$metaEsc</TrackMetaData>" +
                        "<TrackURI>$uri</TrackURI>" +
                        "<RelTime>$pos</RelTime>" +
                        "<AbsTime>$pos</AbsTime>" +
                        "<RelCount>2147483647</RelCount>" +
                        "<AbsCount>2147483647</AbsCount>"
                )
            }
            "GetMediaInfo" -> {
                val dur = formatUpnpTime((b?.getUpnpDurationSec() ?: 0.0).takeIf { it > 0.0 } ?: (currentMeta?.durationSec ?: 0.0))
                val uri = escapeXml(currentMeta?.streamUrl ?: "")
                val metaEsc = escapeXml(currentDidlXml)
                val nxtUri = escapeXml(nextMeta?.streamUrl ?: "")
                val nxtEsc = escapeXml(nextDidlXml)
                wrapSoapResponse(
                    "GetMediaInfo", ns,
                    "<NrTracks>${if (currentMeta != null) 1 else 0}</NrTracks>" +
                        "<MediaDuration>$dur</MediaDuration>" +
                        "<CurrentURI>$uri</CurrentURI>" +
                        "<CurrentURIMetaData>$metaEsc</CurrentURIMetaData>" +
                        "<NextURI>$nxtUri</NextURI>" +
                        "<NextURIMetaData>$nxtEsc</NextURIMetaData>" +
                        "<PlayMedium>NETWORK</PlayMedium>" +
                        "<RecordMedium>NOT_IMPLEMENTED</RecordMedium>" +
                        "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>"
                )
            }
            "GetDeviceCapabilities" -> {
                wrapSoapResponse(
                    "GetDeviceCapabilities", ns,
                    "<PlayMedia>NETWORK</PlayMedia><RecMedia>NOT_IMPLEMENTED</RecMedia><RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>"
                )
            }
            "GetTransportSettings" -> {
                wrapSoapResponse(
                    "GetTransportSettings", ns,
                    "<PlayMode>NORMAL</PlayMode><RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>"
                )
            }
            "GetCurrentTransportActions" -> {
                wrapSoapResponse("GetCurrentTransportActions", ns, "<Actions>Play,Stop,Pause,Seek</Actions>")
            }
            else -> wrapSoapResponse(action.ifBlank { "Unknown" }, ns, "")
        }
    }

    private fun handleRenderingControlSoap(soapAction: String, body: String): String {
        val action = soapAction.substringAfter('#', "")
        val b = bridge
        val ns = "urn:schemas-upnp-org:service:RenderingControl:1"
        return when (action) {
            "GetVolume" -> {
                val vol = b?.getUpnpVolumePercent() ?: 50
                wrapSoapResponse("GetVolume", ns, "<CurrentVolume>$vol</CurrentVolume>")
            }
            "SetVolume" -> {
                val target = extractXmlTag(body, "DesiredVolume")?.trim()?.toIntOrNull()
                if (target != null) {
                    b?.onUpnpSetVolumePercent(target.coerceIn(0, 100))
                    notifyStateChanged()
                }
                wrapSoapResponse("SetVolume", ns, "")
            }
            "GetMute" -> {
                val m = if (b?.getUpnpMuted() == true) "1" else "0"
                wrapSoapResponse("GetMute", ns, "<CurrentMute>$m</CurrentMute>")
            }
            "SetMute" -> {
                val v = extractXmlTag(body, "DesiredMute")?.trim()
                val mute = v == "1" || v.equals("true", ignoreCase = true)
                b?.onUpnpSetMute(mute)
                notifyStateChanged()
                wrapSoapResponse("SetMute", ns, "")
            }
            "ListPresets" -> wrapSoapResponse("ListPresets", ns, "<CurrentPresetNameList>FactoryDefaults</CurrentPresetNameList>")
            else -> wrapSoapResponse(action.ifBlank { "Unknown" }, ns, "")
        }
    }

    private fun handleConnectionManagerSoap(soapAction: String): String {
        val action = soapAction.substringAfter('#', "")
        val ns = "urn:schemas-upnp-org:service:ConnectionManager:1"
        val sinkProtocols = listOf(
            "http-get:*:audio/flac:*",
            "http-get:*:audio/x-flac:*",
            "http-get:*:audio/wav:*",
            "http-get:*:audio/x-wav:*",
            "http-get:*:audio/L16:*",
            "http-get:*:audio/aiff:*",
            "http-get:*:audio/x-aiff:*",
            "http-get:*:audio/dsf:*",
            "http-get:*:audio/x-dsf:*",
            "http-get:*:audio/dff:*",
            "http-get:*:audio/mp4:*",
            "http-get:*:audio/m4a:*",
            "http-get:*:audio/x-m4a:*",
            "http-get:*:audio/aac:*",
            "http-get:*:audio/mpeg:*",
            "http-get:*:audio/ogg:*",
            "http-get:*:audio/opus:*",
            "http-get:*:*:*"
        ).joinToString(",")

        return when (action) {
            "GetProtocolInfo" -> wrapSoapResponse("GetProtocolInfo", ns, "<Source></Source><Sink>$sinkProtocols</Sink>")
            "GetCurrentConnectionIDs" -> wrapSoapResponse("GetCurrentConnectionIDs", ns, "<ConnectionIDs>0</ConnectionIDs>")
            "GetCurrentConnectionInfo" -> wrapSoapResponse(
                "GetCurrentConnectionInfo", ns,
                "<RcsID>0</RcsID><AVTransportID>0</AVTransportID><ProtocolInfo></ProtocolInfo>" +
                    "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>" +
                    "<Direction>Input</Direction><Status>OK</Status>"
            )
            else -> wrapSoapResponse(action.ifBlank { "Unknown" }, ns, "")
        }
    }

    private fun wrapSoapResponse(action: String, ns: String, innerXml: String): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:${action}Response xmlns:u=\"$ns\">$innerXml</u:${action}Response></s:Body>" +
            "</s:Envelope>"

    private fun writeHttpResponse(out: OutputStream, code: Int, reason: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "EXT:\r\n" +
            "Server: Android/UPnP/1.0 AurallisCore/1.0\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    private fun readHttpHeaders(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(1024)
        var state = 0
        while (baos.size() < 32 * 1024) {
            val b = input.read()
            if (b < 0) break
            baos.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }
        if (baos.size() == 0) return null
        return baos.toString("UTF-8").trimEnd('\r', '\n')
    }

    private fun buildDeviceDescriptionXml(): String = """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>${escapeXml(FRIENDLY_NAME)}</friendlyName>
    <manufacturer>Aurallis Core</manufacturer>
    <modelName>Aurallis Core FP64 Audio Engine</modelName>
    <modelNumber>1.0</modelNumber>
    <UDN>$udn</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <SCPDURL>/scpd/avtransport.xml</SCPDURL>
        <controlURL>/ctrl/avtransport</controlURL>
        <eventSubURL>/event/avtransport</eventSubURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <SCPDURL>/scpd/renderingcontrol.xml</SCPDURL>
        <controlURL>/ctrl/renderingcontrol</controlURL>
        <eventSubURL>/event/renderingcontrol</eventSubURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <SCPDURL>/scpd/connectionmanager.xml</SCPDURL>
        <controlURL>/ctrl/connectionmanager</controlURL>
        <eventSubURL>/event/connectionmanager</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""

    // ---- Pure XML / DIDL-Lite / Time Helpers (Unit-Testable) ----

    internal fun parseDidlMetadata(streamUrl: String, rawDidl: String): UpnpTrackMetadata {
        val didl = if (rawDidl.contains("&lt;")) unescapeXml(rawDidl) else rawDidl
        val title = unescapeXml(extractXmlTag(didl, "dc:title") ?: extractXmlTag(didl, "title") ?: "")
            .trim()
            .ifBlank { streamUrl.substringBefore('?').substringAfterLast('/').ifBlank { "UPnP Stream" } }
        val artist = unescapeXml(
            extractXmlTag(didl, "upnp:artist")
                ?: extractXmlTag(didl, "dc:creator")
                ?: extractXmlTag(didl, "artist")
                ?: ""
        ).trim()
        val album = unescapeXml(extractXmlTag(didl, "upnp:album") ?: extractXmlTag(didl, "album") ?: "").trim()
        val artUrl = unescapeXml(extractXmlTag(didl, "upnp:albumArtURI") ?: "").trim().ifBlank { null }
        val durAttr = Regex("duration=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(didl)?.groupValues?.getOrNull(1) ?: ""
        val protoAttr = Regex("protocolInfo=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(didl)?.groupValues?.getOrNull(1) ?: ""
        return UpnpTrackMetadata(
            streamUrl = streamUrl,
            title = title,
            artist = artist,
            album = album,
            artUrl = artUrl,
            protocolInfo = unescapeXml(protoAttr),
            durationSec = parseUpnpTimeSec(durAttr).coerceAtLeast(0.0)
        )
    }

    internal fun formatUpnpTime(seconds: Double): String {
        val total = seconds.coerceAtLeast(0.0).roundToInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    internal fun parseUpnpTimeSec(raw: String): Double {
        val s = raw.trim()
        if (s.isEmpty()) return -1.0
        val parts = s.split(':')
        return when (parts.size) {
            3 -> {
                val h = parts[0].toDoubleOrNull() ?: return -1.0
                val m = parts[1].toDoubleOrNull() ?: return -1.0
                val sec = parts[2].toDoubleOrNull() ?: return -1.0
                h * 3600.0 + m * 60.0 + sec
            }
            2 -> {
                val m = parts[0].toDoubleOrNull() ?: return -1.0
                val sec = parts[1].toDoubleOrNull() ?: return -1.0
                m * 60.0 + sec
            }
            else -> s.toDoubleOrNull() ?: -1.0
        }
    }

    private fun extractXmlTag(xml: String, tagName: String): String? {
        val esc = Regex.escape(tagName)
        val regex = Regex("<(?:[A-Za-z0-9_]+:)?$esc(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_]+:)?$esc>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val exact = Regex("<$esc(?:\\s[^>]*)?>(.*?)</$esc>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        return exact.find(xml)?.groupValues?.getOrNull(1)
            ?: regex.find(xml)?.groupValues?.getOrNull(1)
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun unescapeXml(s: String): String = s
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")

    private fun findBestIpv4Address(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            var fallback: String? = null
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ni.name.startsWith("wlan", ignoreCase = true) || ni.name.startsWith("eth", ignoreCase = true)) {
                            return ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
            if (fallback != null) return fallback
        } catch (_: Throwable) {}
        return "127.0.0.1"
    }

    private fun findBestMulticastInterface(): NetworkInterface? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: return null
            ifaces.firstOrNull { it.isUp && !it.isLoopback && it.supportsMulticast() && it.name.startsWith("wlan", true) }
                ?: ifaces.firstOrNull { it.isUp && !it.isLoopback && it.supportsMulticast() }
        } catch (_: Throwable) {
            null
        }
    }

    // Minimal valid SCPD XMLs
    private const val AVTRANSPORT_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>SetAVTransportURI</name></action>
    <action><name>SetNextAVTransportURI</name></action>
    <action><name>Play</name></action>
    <action><name>Pause</name></action>
    <action><name>Stop</name></action>
    <action><name>Seek</name></action>
    <action><name>GetTransportInfo</name></action>
    <action><name>GetPositionInfo</name></action>
    <action><name>GetMediaInfo</name></action>
    <action><name>GetDeviceCapabilities</name></action>
    <action><name>GetTransportSettings</name></action>
    <action><name>GetCurrentTransportActions</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>TransportState</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

    private const val RENDERING_CONTROL_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>GetVolume</name></action>
    <action><name>SetVolume</name></action>
    <action><name>GetMute</name></action>
    <action><name>SetMute</name></action>
    <action><name>ListPresets</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>Volume</name><dataType>ui2</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>Mute</name><dataType>boolean</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

    private const val CONNECTION_MANAGER_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>GetProtocolInfo</name></action>
    <action><name>GetCurrentConnectionIDs</name></action>
    <action><name>GetCurrentConnectionInfo</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""
}
