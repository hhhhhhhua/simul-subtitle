package io.github.korenkrita.simulsub.dlna

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * A small UPnP / DLNA MediaRenderer (DMR) server: SSDP discovery ([SsdpResponder]), the device and service
 * descriptions, the SOAP control endpoints (AVTransport, RenderingControl, ConnectionManager) and GENA event
 * subscriptions. The platform player is [renderer]; this class keeps the UPnP-visible state (current URI, title,
 * metadata) and reports the player's state and volume.
 *
 * Everything runs on daemon threads owned by the server; [start] binds [preferredPort] (or any port when it is 0 or
 * taken), [stop] closes the sockets and sends ssdp:byebye.
 */
class DlnaServer(
    private val device: DlnaDevice,
    private val renderer: DlnaRenderer,
    private val serverHeader: String = "SimulSub/1.0 UPnP/1.0",
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val services = listOf("AVTransport", "RenderingControl", "ConnectionManager")
    private val subs = ConcurrentHashMap<String, Subscription>()

    @Volatile private var socket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var ssdp: SsdpResponder? = null
    private var workers: ExecutorService? = null
    private var notifyPool: ExecutorService? = null
    private var ticker: ScheduledExecutorService? = null

    /** The bound HTTP port (0 before start). */
    @Volatile var port: Int = 0; private set
    /** true when the SSDP socket on 1900 is open; false when another app holds it (HTTP still serves). */
    @Volatile var ssdpRunning: Boolean = false; private set

    @Volatile private var currentUri: String? = null
    @Volatile private var currentTitle: String? = null
    @Volatile private var currentUriMeta: String = ""
    @Volatile private var lastAvtEvent: String? = null
    @Volatile private var lastRcsEvent: String? = null
    /** State reported while shutting down (the player may already be gone); null = ask the renderer. */
    @Volatile private var forcedState: DlnaTransportState? = null

    private class Subscription(
        val sid: String, val service: String, val callback: String,
        @Volatile var expiresAt: Long, var seq: Int = 0,
    )

    private class SoapCall(val action: String, val args: Map<String, String>)
    private class SoapError(val code: Int, message: String) : Exception(message)

    /**
     * Binds the HTTP socket and starts SSDP. [preferredPort] = 0 asks for any free port; a taken preferred port falls
     * back to any free port. @return the bound port. @throws IOException when no socket could be bound at all.
     */
    fun start(preferredPort: Int = 0): Int {
        if (running) return port
        forcedState = null
        val ss = try {
            tryBind(preferredPort)
        } catch (e: IOException) {
            if (preferredPort == 0) throw e else tryBind(0)
        }
        socket = ss
        port = ss.localPort
        running = true
        workers = Executors.newFixedThreadPool(8) { r -> Thread(r, "dlna-http").apply { isDaemon = true } }
        notifyPool = Executors.newSingleThreadExecutor { r -> Thread(r, "dlna-event").apply { isDaemon = true } }
        Thread({
            while (running) {
                val s = try { ss.accept() } catch (e: IOException) {
                    if (running) log("DLNA: accept 失败", e)
                    break
                }
                runCatching { workers?.execute { handle(s) } }.onFailure { runCatching { s.close() } }
            }
        }, "dlna-accept").apply { isDaemon = true; start() }

        lastAvtEvent = avtEventXml()
        lastRcsEvent = rcsEventXml()
        val resp = SsdpResponder(device, serverHeader, location = { ni -> locationFor(ni) }, log = log)
        ssdp = resp
        ssdpRunning = resp.start()
        ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "dlna-tick").apply { isDaemon = true } }.also {
            it.scheduleWithFixedDelay({ runCatching { tick() }.onFailure { e -> log("DLNA: tick", e) } }, 1000, 1000, TimeUnit.MILLISECONDS)
        }
        return port
    }

    /** Stops serving, tells subscribed control points playback stopped (GENA LastChange) and the device is gone
     *  (ssdp:byebye), then closes every socket. */
    fun stop() {
        if (!running) return
        running = false
        runCatching { publishFinalStop() }
        runCatching { ssdp?.stop() }; ssdp = null; ssdpRunning = false
        runCatching { socket?.close() }; socket = null
        runCatching { ticker?.shutdownNow() }; ticker = null
        runCatching { workers?.shutdownNow() }; workers = null
        runCatching { notifyPool?.shutdownNow() }; notifyPool = null
        subs.clear()
    }

    /** Tells AVTransport subscribers the transport has stopped before the receiver goes away: casting clients
     *  otherwise keep showing "casting" until they time out. Best effort: gives the notifications a short moment
     *  to leave, but never holds the shutdown for long when a control point is unreachable. */
    private fun publishFinalStop() {
        // nothing was playing: the last event already said NO_MEDIA_PRESENT, no need to invent a STOPPED state
        if (renderer.transportState() == DlnaTransportState.NO_MEDIA_PRESENT) return
        forcedState = DlnaTransportState.STOPPED
        val body: String
        synchronized(lock) {
            val x = avtEventXml()
            lastAvtEvent = x
            body = eventBody("AVTransport", x)
        }
        val targets = subs.values.filter { it.service == "AVTransport" }
        if (targets.isEmpty()) return
        // send from dedicated threads, not the notify pool: an earlier slow notification must not delay this one
        val done = CountDownLatch(targets.size)
        for (sub in targets) {
            runCatching {
                Thread({ runCatching { sendNotify(sub, body, initial = false) }; done.countDown() }, "dlna-final-event")
                    .apply { isDaemon = true; start() }
            }
        }
        runCatching { done.await(800, TimeUnit.MILLISECONDS) }
    }

    private fun tryBind(p: Int): ServerSocket {
        val s = ServerSocket()
        s.reuseAddress = true
        try {
            s.bind(InetSocketAddress(p))
        } catch (e: Exception) {
            runCatching { s.close() }
            throw if (e is IOException) e else IOException(e)
        }
        return s
    }

    /** The SSDP LOCATION for an interface: its own site-local address when it has one. */
    private fun locationFor(ni: NetworkInterface?): String? {
        val ip = (ni?.let { DlnaNet.ipv4On(it) } ?: DlnaNet.localIpv4()) ?: return null
        return "http://$ip:$port/description.xml"
    }

    private fun tick() {
        if (!running) return
        val now = System.currentTimeMillis()
        val it = subs.entries.iterator()
        while (it.hasNext()) if (it.next().value.expiresAt < now) it.remove()
        publish("AVTransport")
        publish("RenderingControl")
    }

    // ---- HTTP -----------------------------------------------------------------------------------------------

    private fun handle(sock: Socket) {
        try {
            sock.use { s ->
                s.soTimeout = 15_000
                val inp = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val head = readHead(inp) ?: return
                val lines = head.split("\r\n")
                val parts = lines[0].split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.US)
                val target = parts[1]
                val path = if (target.startsWith("http://") || target.startsWith("https://"))
                    runCatching { java.net.URI(target).path ?: "/" }.getOrDefault("/") else target.substringBefore('?')
                val headers = HashMap<String, String>()
                for (l in lines.drop(1)) {
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase(Locale.US)] = l.substring(i + 1).trim()
                }
                val len = headers["content-length"]?.trim()?.toIntOrNull() ?: 0
                if (len > MAX_BODY) { respond(out, "413 Payload Too Large", "text/plain", ByteArray(0)); return }
                val body = if (method == "POST" && len > 0) {
                    val b = ByteArray(len)
                    readFully(inp, b)
                    String(b, Charsets.UTF_8)
                } else ""
                when (method) {
                    "GET", "HEAD" -> handleGet(out, path, headers, method == "HEAD")
                    "POST" -> handleSoap(out, path, body)
                    "SUBSCRIBE" -> handleSubscribe(out, path, headers)
                    "UNSUBSCRIBE" -> handleUnsubscribe(out, path, headers)
                    else -> respond(out, "405 Method Not Allowed", "text/plain", "Method Not Allowed".toByteArray())
                }
            }
        } catch (e: Exception) {
            if (running) log("DLNA: 请求失败", e)
        }
    }

    private fun readHead(inp: InputStream): String? {
        val buf = ByteArrayOutputStream(512)
        val pat = intArrayOf('\r'.code, '\n'.code, '\r'.code, '\n'.code)
        var match = 0
        while (true) {
            val c = inp.read()
            if (c < 0) return null
            buf.write(c)
            if (buf.size() > MAX_HEAD) throw IOException("请求头过大")
            if (c == pat[match]) {
                match++
                if (match == 4) break
            } else if (c == pat[0]) match = 1 else match = 0
        }
        return buf.toString(Charsets.UTF_8.name()).trimEnd('\r', '\n')
    }

    private fun readFully(inp: InputStream, b: ByteArray) {
        var off = 0
        while (off < b.size) {
            val n = inp.read(b, off, b.size - off)
            if (n < 0) break
            off += n
        }
    }

    private fun respond(
        out: OutputStream, status: String, contentType: String?, body: ByteArray,
        extra: List<String> = emptyList(), headOnly: Boolean = false,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        if (contentType != null) sb.append("CONTENT-TYPE: ").append(contentType).append("\r\n")
        sb.append("CONTENT-LENGTH: ").append(body.size).append("\r\n")
        sb.append("EXT:\r\n")
        sb.append("SERVER: ").append(serverHeader).append("\r\n")
        for (e in extra) sb.append(e).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (!headOnly && body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun handleGet(out: OutputStream, path: String, headers: Map<String, String>, headOnly: Boolean) {
        when {
            path == "/description.xml" -> {
                val xml = deviceDescription(headers["host"]).toByteArray(Charsets.UTF_8)
                respond(out, "200 OK", "text/xml; charset=\"utf-8\"", xml, headOnly = headOnly)
            }
            path.startsWith("/") && path.endsWith("/scpd.xml") -> {
                val service = path.removePrefix("/").substringBefore('/')
                val xml = scpd(service)
                if (xml == null) respond(out, "404 Not Found", "text/plain", ByteArray(0), headOnly = headOnly)
                else respond(out, "200 OK", "text/xml; charset=\"utf-8\"", xml.toByteArray(Charsets.UTF_8), headOnly = headOnly)
            }
            else -> respond(out, "404 Not Found", "text/plain", ByteArray(0), headOnly = headOnly)
        }
    }

    // ---- SOAP -----------------------------------------------------------------------------------------------

    private fun handleSoap(out: OutputStream, path: String, body: String) {
        val service = path.removePrefix("/").substringBefore('/')
        if (!path.endsWith("/control") || service !in services) {
            respond(out, "404 Not Found", "text/plain", ByteArray(0)); return
        }
        try {
            val call = parseSoap(body)
            val outArgs = dispatch(service, call)
            val xml = DlnaXml.envelope(serviceType(service), call.action, outArgs)
            respond(out, "200 OK", "text/xml; charset=\"utf-8\"", xml.toByteArray(Charsets.UTF_8))
        } catch (e: SoapError) {
            log("DLNA: ${path} error ${e.code} ${e.message}", null)
            val xml = DlnaXml.fault(e.code, e.message ?: "Action Failed")
            respond(out, "500 Internal Server Error", "text/xml; charset=\"utf-8\"", xml.toByteArray(Charsets.UTF_8))
        }
    }

    private fun parseSoap(body: String): SoapCall {
        val bodyContent = Regex("<(?:[A-Za-z0-9_]+:)?Body[^>]*>([\\s\\S]*?)</(?:[A-Za-z0-9_]+:)?Body>")
            .find(body)?.groupValues?.get(1) ?: throw SoapError(401, "Invalid Action")
        val m = Regex("<(?:[A-Za-z0-9_]+:)?([A-Za-z0-9]+)(?:\\s[^>]*)?>([\\s\\S]*?)</(?:[A-Za-z0-9_]+:)?\\1>")
            .find(bodyContent.trim()) ?: throw SoapError(401, "Invalid Action")
        val action = m.groupValues[1]
        val inner = m.groupValues[2]
        val args = HashMap<String, String>()
        val re = Regex("<(?:[A-Za-z0-9_]+:)?([A-Za-z0-9]+)(?:\\s[^>]*)?(?:/>|>([\\s\\S]*?)</(?:[A-Za-z0-9_]+:)?\\1>)")
        for (a in re.findAll(inner)) {
            var v = a.groupValues[2].trim()
            if (v.startsWith("<![CDATA[") && v.endsWith("]]>")) v = v.substring(9, v.length - 3) else v = DlnaXml.unesc(v)
            args[a.groupValues[1]] = v
        }
        return SoapCall(action, args)
    }

    private fun serviceType(service: String) = when (service) {
        "AVTransport" -> Upnp.AV_TRANSPORT
        "RenderingControl" -> Upnp.RENDERING_CONTROL
        "ConnectionManager" -> Upnp.CONNECTION_MANAGER
        else -> ""
    }

    private fun dispatch(service: String, call: SoapCall): List<Pair<String, String>> = when (service) {
        "AVTransport" -> avTransport(call)
        "RenderingControl" -> renderingControl(call)
        "ConnectionManager" -> connectionManager(call)
        else -> throw SoapError(401, "Invalid Action")
    }

    private fun instance(args: Map<String, String>) {
        val id = args["InstanceID"] ?: return
        if (id.trim() != "0") throw SoapError(718, "Invalid InstanceID")
    }

    private fun actionsFor(state: DlnaTransportState): String = when (state) {
        DlnaTransportState.NO_MEDIA_PRESENT -> ""
        DlnaTransportState.STOPPED -> "Play,Stop,Seek"
        DlnaTransportState.PLAYING -> "Pause,Stop,Seek,Play"
        DlnaTransportState.PAUSED_PLAYBACK -> "Play,Stop,Seek"
        DlnaTransportState.TRANSITIONING -> "Pause,Stop"
    }

    private fun avTransport(call: SoapCall): List<Pair<String, String>> {
        val args = call.args
        fun arg(k: String) = args[k] ?: ""
        instance(args)
        return when (call.action) {
            "SetAVTransportURI" -> {
                val uri = arg("CurrentURI").trim()
                val meta = arg("CurrentURIMetaData")
                val title = DlnaXml.tag(meta, "title")?.takeIf { it.isNotBlank() }
                log("DLNA: SetAVTransportURI $uri", null)
                if (uri.isEmpty()) {
                    renderer.stop()
                    currentUri = null; currentTitle = null; currentUriMeta = ""
                } else {
                    currentUri = uri; currentTitle = title; currentUriMeta = meta
                    renderer.setUri(uri, title)
                }
                publish("AVTransport")
                emptyList()
            }
            "SetNextAVTransportURI" -> emptyList()
            "GetMediaInfo" -> {
                val dur = formatUpnpTime(renderer.durationMs())
                listOf(
                    "NrTracks" to "1", "MediaDuration" to dur,
                    "CurrentURI" to (currentUri ?: ""), "CurrentURIMetaData" to currentUriMeta,
                    "NextURI" to "", "NextURIMetaData" to "",
                    "PlayMedium" to "NETWORK", "RecordMedium" to "NOT_IMPLEMENTED", "WriteStatus" to "NOT_IMPLEMENTED",
                )
            }
            "GetTransportInfo" -> listOf(
                "CurrentTransportState" to renderer.transportState().id,
                "CurrentTransportStatus" to "OK",
                "CurrentSpeed" to "1",
            )
            "GetPositionInfo" -> {
                val dur = renderer.durationMs()
                val pos = renderer.positionMs()
                val meta = currentUriMeta.ifEmpty { DlnaXml.didl(currentTitle, currentUri) }
                listOf(
                    "Track" to "1", "TrackDuration" to formatUpnpTime(dur), "TrackMetaData" to meta,
                    "TrackURI" to (currentUri ?: ""), "RelTime" to formatUpnpTime(pos), "AbsTime" to formatUpnpTime(pos),
                    "RelCount" to "2147483647", "AbsCount" to "2147483647",
                )
            }
            "GetDeviceCapabilities" -> listOf(
                "PlayMedia" to "NETWORK", "RecMedia" to "NOT_IMPLEMENTED", "RecQualityModes" to "NOT_IMPLEMENTED",
            )
            "GetTransportSettings" -> listOf("PlayMode" to "NORMAL", "RecQualityMode" to "NOT_IMPLEMENTED")
            "Stop" -> {
                if (currentUri != null) renderer.stop()
                publish("AVTransport")
                emptyList()
            }
            "Play" -> {
                if (currentUri == null) throw SoapError(701, "Transition not available")
                val speed = arg("Speed").ifBlank { "1" }
                if (speed != "1" && speed != "1.0") throw SoapError(717, "Play speed not supported")
                renderer.play()
                publish("AVTransport")
                emptyList()
            }
            "Pause" -> {
                if (currentUri == null) throw SoapError(701, "Transition not available")
                renderer.pause()
                publish("AVTransport")
                emptyList()
            }
            "Seek" -> {
                if (currentUri == null) throw SoapError(701, "Transition not available")
                val unit = arg("Unit").trim().uppercase(Locale.US)
                if (unit != "REL_TIME" && unit != "ABS_TIME") throw SoapError(710, "Seek mode not supported")
                val ms = parseUpnpTime(arg("Target")) ?: throw SoapError(711, "Illegal seek target")
                renderer.seekTo(ms)
                publish("AVTransport")
                emptyList()
            }
            "Next", "Previous" -> throw SoapError(701, "Transition not available")
            "SetPlayMode" -> {
                if (arg("NewPlayMode").trim().uppercase(Locale.US) != "NORMAL") throw SoapError(712, "Play mode not supported")
                emptyList()
            }
            "GetCurrentTransportActions" -> listOf("Actions" to actionsFor(renderer.transportState()))
            else -> throw SoapError(401, "Invalid Action")
        }
    }

    private fun renderingControl(call: SoapCall): List<Pair<String, String>> {
        val args = call.args
        fun arg(k: String) = args[k] ?: ""
        instance(args)
        return when (call.action) {
            "GetVolume" -> listOf("CurrentVolume" to renderer.volume().toString())
            "SetVolume" -> {
                val v = arg("DesiredVolume").trim().toIntOrNull() ?: throw SoapError(402, "Invalid Args")
                if (v !in 0..100) throw SoapError(601, "Argument Value Out of Range")
                renderer.setVolume(v)
                publish("RenderingControl")
                emptyList()
            }
            "GetMute" -> listOf("CurrentMute" to if (renderer.muted()) "1" else "0")
            "SetMute" -> {
                val m = when (arg("DesiredMute").trim().lowercase(Locale.US)) {
                    "1", "true", "yes" -> true
                    "0", "false", "no" -> false
                    else -> throw SoapError(402, "Invalid Args")
                }
                renderer.setMute(m)
                publish("RenderingControl")
                emptyList()
            }
            "ListPresets" -> listOf("CurrentPresetNameList" to "FactoryDefaults")
            "SelectPreset" -> emptyList()
            else -> throw SoapError(401, "Invalid Action")
        }
    }

    private fun connectionManager(call: SoapCall): List<Pair<String, String>> = when (call.action) {
        "GetProtocolInfo" -> listOf("Source" to "", "Sink" to Upnp.SINK_PROTOCOL_INFO)
        "GetCurrentConnectionIDs" -> listOf("ConnectionIDs" to "0")
        "GetCurrentConnectionInfo" -> {
            val id = call.args["ConnectionID"]?.trim() ?: throw SoapError(402, "Invalid Args")
            if (id != "0") throw SoapError(706, "Invalid connection reference")
            listOf(
                "RcsID" to "0", "AVTransportID" to "0", "ProtocolInfo" to "http-get:*:*:*",
                "PeerConnectionManager" to "", "PeerConnectionID" to "-1", "Direction" to "Input", "Status" to "OK",
            )
        }
        else -> throw SoapError(401, "Invalid Action")
    }

    // ---- GENA events ----------------------------------------------------------------------------------------

    private fun avtEventXml(): String {
        val st = forcedState ?: renderer.transportState()
        val dur = formatUpnpTime(renderer.durationMs())
        val uri = currentUri ?: ""
        val meta = currentUriMeta
        val trackMeta = meta.ifEmpty { DlnaXml.didl(currentTitle, currentUri) }
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\"><InstanceID val=\"0\">" +
            "<TransportState val=\"${st.id}\"/>" +
            "<TransportStatus val=\"OK\"/>" +
            "<PlaybackStorageMedium val=\"NETWORK\"/>" +
            "<RecordStorageMedium val=\"NOT_IMPLEMENTED\"/>" +
            "<PossiblePlaybackStorageMedia val=\"NETWORK\"/>" +
            "<PossibleRecordStorageMedia val=\"NOT_IMPLEMENTED\"/>" +
            "<CurrentPlayMode val=\"NORMAL\"/>" +
            "<TransportPlaySpeed val=\"1\"/>" +
            "<RecordMediumWriteStatus val=\"NOT_IMPLEMENTED\"/>" +
            "<CurrentRecordQualityMode val=\"NOT_IMPLEMENTED\"/>" +
            "<PossibleRecordQualityModes val=\"NOT_IMPLEMENTED\"/>" +
            "<NumberOfTracks val=\"1\"/>" +
            "<CurrentTrack val=\"1\"/>" +
            "<CurrentTrackDuration val=\"$dur\"/>" +
            "<CurrentMediaDuration val=\"$dur\"/>" +
            "<CurrentTrackMetaData val=\"${DlnaXml.esc(trackMeta)}\"/>" +
            "<CurrentTrackURI val=\"${DlnaXml.esc(uri)}\"/>" +
            "<AVTransportURI val=\"${DlnaXml.esc(uri)}\"/>" +
            "<AVTransportURIMetaData val=\"${DlnaXml.esc(meta)}\"/>" +
            "<NextAVTransportURI val=\"\"/>" +
            "<NextAVTransportURIMetaData val=\"\"/>" +
            "<CurrentTransportActions val=\"${DlnaXml.esc(actionsFor(st))}\"/>" +
            "</InstanceID></Event>"
    }

    private fun rcsEventXml(): String =
        "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\"><InstanceID val=\"0\">" +
            "<PresetNameList val=\"FactoryDefaults\"/>" +
            "<Volume channel=\"Master\" val=\"${renderer.volume()}\"/>" +
            "<Mute channel=\"Master\" val=\"${if (renderer.muted()) 1 else 0}\"/>" +
            "</InstanceID></Event>"

    private fun eventBody(service: String, avt: String? = null, rcs: String? = null): String = when (service) {
        "AVTransport" -> propertyset(listOf("LastChange" to (avt ?: avtEventXml())))
        "RenderingControl" -> propertyset(listOf("LastChange" to (rcs ?: rcsEventXml())))
        "ConnectionManager" -> propertyset(listOf(
            "SourceProtocolInfo" to "", "SinkProtocolInfo" to Upnp.SINK_PROTOCOL_INFO, "CurrentConnectionIDs" to "0",
        ))
        else -> ""
    }

    private fun propertyset(props: List<Pair<String, String>>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">")
        for ((k, v) in props) append("<e:property><").append(k).append(">").append(DlnaXml.esc(v)).append("</").append(k).append("></e:property>")
        append("</e:propertyset>")
    }

    private fun publish(service: String) {
        val body: String
        synchronized(lock) {
            body = when (service) {
                "AVTransport" -> {
                    val x = avtEventXml()
                    if (x == lastAvtEvent) return
                    lastAvtEvent = x
                    eventBody("AVTransport", x)
                }
                "RenderingControl" -> {
                    val x = rcsEventXml()
                    if (x == lastRcsEvent) return
                    lastRcsEvent = x
                    eventBody("RenderingControl", rcs = x)
                }
                else -> return
            }
        }
        notifySubscribers(service, body, initial = false)
    }

    private fun notifySubscribers(service: String, body: String, initial: Boolean) {
        val pool = notifyPool ?: return
        for (sub in subs.values) if (sub.service == service) {
            runCatching { pool.execute { sendNotify(sub, body, initial) } }
        }
    }

    private fun sendNotify(sub: Subscription, body: String, initial: Boolean) {
        val uri = runCatching { java.net.URI(sub.callback) }.getOrNull() ?: return
        val host = uri.host ?: return
        val port = if (uri.port > 0) uri.port else 80
        val path = uri.rawPath?.ifEmpty { "/" } ?: "/"
        val bytes = body.toByteArray(Charsets.UTF_8)
        val seq = synchronized(sub) { if (initial) sub.seq else ++sub.seq }
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 1500)
                s.soTimeout = 2000
                val req = "NOTIFY $path HTTP/1.1\r\n" +
                    "HOST: $host:$port\r\n" +
                    "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n" +
                    "CONTENT-LENGTH: ${bytes.size}\r\n" +
                    "NT: upnp:event\r\n" +
                    "NTS: upnp:propchange\r\n" +
                    "SID: ${sub.sid}\r\n" +
                    "SEQ: $seq\r\n" +
                    "Connection: close\r\n\r\n"
                val o = s.getOutputStream()
                o.write(req.toByteArray(Charsets.UTF_8)); o.write(bytes); o.flush()
                val status = s.getInputStream().bufferedReader().readLine() ?: ""
                if (status.contains(" 412 ") || status.contains(" 404 ") || status.contains(" 503 ")) subs.remove(sub.sid)
            }
        } catch (e: Exception) {
            log("DLNA: 事件通知失败 ${sub.callback}", e)
        }
    }

    private fun serviceFromEventPath(path: String): String? {
        val service = path.removePrefix("/").substringBefore('/')
        return service.takeIf { path == "/$it/event" && it in services }
    }

    private fun handleSubscribe(out: OutputStream, path: String, headers: Map<String, String>) {
        val service = serviceFromEventPath(path)
        if (service == null) { respond(out, "404 Not Found", "text/plain", ByteArray(0)); return }
        val now = System.currentTimeMillis()
        val timeoutSec = parseTimeout(headers["timeout"])
        val sidIn = headers["sid"]
        if (sidIn != null) {
            val sub = subs[sidIn]
            if (sub == null || sub.service != service) { respond(out, "412 Precondition Failed", "text/plain", ByteArray(0)); return }
            sub.expiresAt = now + timeoutSec * 1000L
            respond(out, "200 OK", null, ByteArray(0), extra = listOf("SID: ${sub.sid}", "TIMEOUT: Second-$timeoutSec"))
            return
        }
        if (headers["nt"]?.trim()?.lowercase(Locale.US) != "upnp:event") {
            respond(out, "412 Precondition Failed", "text/plain", ByteArray(0)); return
        }
        val cb = Regex("<([^>]+)>").find(headers["callback"].orEmpty())?.groupValues?.get(1)?.trim()
        if (cb == null || !cb.startsWith("http://")) { respond(out, "412 Precondition Failed", "text/plain", ByteArray(0)); return }
        val sid = "uuid:" + UUID.randomUUID()
        val sub = Subscription(sid, service, cb, now + timeoutSec * 1000L)
        subs[sid] = sub
        respond(out, "200 OK", null, ByteArray(0), extra = listOf("SID: $sid", "TIMEOUT: Second-$timeoutSec"))
        notifyPool?.execute { sendNotify(sub, eventBody(service), initial = true) }
    }

    private fun handleUnsubscribe(out: OutputStream, path: String, headers: Map<String, String>) {
        val service = serviceFromEventPath(path)
        if (service == null) { respond(out, "404 Not Found", "text/plain", ByteArray(0)); return }
        val sid = headers["sid"]
        val sub = sid?.let { subs[it] }
        if (sub == null || sub.service != service) { respond(out, "412 Precondition Failed", "text/plain", ByteArray(0)); return }
        subs.remove(sid)
        respond(out, "200 OK", null, ByteArray(0))
    }

    private fun parseTimeout(h: String?): Int {
        val v = h?.trim()?.lowercase(Locale.US) ?: return DEFAULT_TIMEOUT_SEC
        if (v == "second-infinite") return MAX_TIMEOUT_SEC
        val n = v.removePrefix("second-").toIntOrNull() ?: return DEFAULT_TIMEOUT_SEC
        return n.coerceIn(60, MAX_TIMEOUT_SEC)
    }

    // ---- descriptions ---------------------------------------------------------------------------------------

    private fun deviceDescription(host: String?): String {
        val h = host?.takeIf { it.isNotBlank() } ?: "${DlnaNet.localIpv4() ?: "127.0.0.1"}:$port"
        val base = "http://$h/"
        fun svc(type: String, id: String, name: String) =
            "<service><serviceType>$type</serviceType><serviceId>urn:upnp-org:serviceId:$id</serviceId>" +
                "<SCPDURL>/$name/scpd.xml</SCPDURL><controlURL>/$name/control</controlURL><eventSubURL>/$name/event</eventSubURL></service>"
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">" +
            "<specVersion><major>1</major><minor>0</minor></specVersion>" +
            "<URLBase>$base</URLBase>" +
            "<device>" +
            "<deviceType>${Upnp.DEVICE_TYPE}</deviceType>" +
            "<friendlyName>${DlnaXml.esc(device.friendlyName)}</friendlyName>" +
            "<manufacturer>${DlnaXml.esc(device.manufacturer)}</manufacturer>" +
            "<manufacturerURL>${DlnaXml.esc(device.manufacturerURL)}</manufacturerURL>" +
            "<modelDescription>${DlnaXml.esc(device.modelDescription)}</modelDescription>" +
            "<modelName>${DlnaXml.esc(device.modelName)}</modelName>" +
            "<modelNumber>${DlnaXml.esc(device.modelNumber)}</modelNumber>" +
            "<modelURL>${DlnaXml.esc(device.manufacturerURL)}</modelURL>" +
            "<UDN>${DlnaXml.esc(device.udn)}</UDN>" +
            "<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>" +
            "<serviceList>" +
            svc(Upnp.AV_TRANSPORT, "AVTransport", "AVTransport") +
            svc(Upnp.RENDERING_CONTROL, "RenderingControl", "RenderingControl") +
            svc(Upnp.CONNECTION_MANAGER, "ConnectionManager", "ConnectionManager") +
            "</serviceList>" +
            "</device></root>"
    }

    private fun scpd(service: String): String? = when (service) {
        "AVTransport" -> SCPD_AV_TRANSPORT
        "RenderingControl" -> SCPD_RENDERING_CONTROL
        "ConnectionManager" -> SCPD_CONNECTION_MANAGER
        else -> null
    }

    private companion object {
        const val MAX_HEAD = 16 * 1024
        const val MAX_BODY = 512 * 1024
        const val DEFAULT_TIMEOUT_SEC = 1800
        const val MAX_TIMEOUT_SEC = 1800

        fun arg(name: String, direction: String, relatedStateVariable: String) =
            "<argument><name>$name</name><direction>$direction</direction>" +
                "<relatedStateVariable>$relatedStateVariable</relatedStateVariable></argument>"

        fun action(name: String, args: String = "") = "<action><name>$name</name><argumentList>$args</argumentList></action>"

        fun varStr(name: String, evented: Boolean = false, values: String? = null, sendEvents: String = if (evented) "yes" else "no"): String =
            "<stateVariable sendEvents=\"$sendEvents\"><name>$name</name><dataType>string</dataType>" +
                (if (values != null) "<allowedValueList>${values.split(',').joinToString("") { "<allowedValue>$it</allowedValue>" }}</allowedValueList>" else "") +
                "</stateVariable>"

        fun varNum(name: String, type: String, evented: Boolean = false, range: String? = null): String =
            "<stateVariable sendEvents=\"${if (evented) "yes" else "no"}\"><name>$name</name><dataType>$type</dataType>" +
                (if (range != null) "<allowedValueRange>$range</allowedValueRange>" else "") + "</stateVariable>"

        fun scpdXml(actions: String, vars: String) =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">" +
                "<specVersion><major>1</major><minor>0</minor></specVersion>" +
                "<actionList>$actions</actionList><serviceStateTable>$vars</serviceStateTable></scpd>"

        val SCPD_AV_TRANSPORT = scpdXml(
            actions = action("SetAVTransportURI",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("CurrentURI", "in", "AVTransportURI") +
                    arg("CurrentURIMetaData", "in", "AVTransportURIMetaData")) +
                action("SetNextAVTransportURI",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("NextURI", "in", "NextAVTransportURI") +
                        arg("NextURIMetaData", "in", "NextAVTransportURIMetaData")) +
                action("GetMediaInfo",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("NrTracks", "out", "NumberOfTracks") +
                        arg("MediaDuration", "out", "CurrentMediaDuration") + arg("CurrentURI", "out", "AVTransportURI") +
                        arg("CurrentURIMetaData", "out", "AVTransportURIMetaData") + arg("NextURI", "out", "NextAVTransportURI") +
                        arg("NextURIMetaData", "out", "NextAVTransportURIMetaData") + arg("PlayMedium", "out", "PlaybackStorageMedium") +
                        arg("RecordMedium", "out", "RecordStorageMedium") + arg("WriteStatus", "out", "RecordMediumWriteStatus")) +
                action("GetTransportInfo",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("CurrentTransportState", "out", "TransportState") +
                        arg("CurrentTransportStatus", "out", "TransportStatus") + arg("CurrentSpeed", "out", "TransportPlaySpeed")) +
                action("GetPositionInfo",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("Track", "out", "CurrentTrack") +
                        arg("TrackDuration", "out", "CurrentTrackDuration") + arg("TrackMetaData", "out", "CurrentTrackMetaData") +
                        arg("TrackURI", "out", "CurrentTrackURI") + arg("RelTime", "out", "RelativeTimePosition") +
                        arg("AbsTime", "out", "AbsoluteTimePosition") + arg("RelCount", "out", "RelativeCounterPosition") +
                        arg("AbsCount", "out", "AbsoluteCounterPosition")) +
                action("GetDeviceCapabilities",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("PlayMedia", "out", "PossiblePlaybackStorageMedia") +
                        arg("RecMedia", "out", "PossibleRecordStorageMedia") + arg("RecQualityModes", "out", "PossibleRecordQualityModes")) +
                action("GetTransportSettings",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("PlayMode", "out", "CurrentPlayMode") +
                        arg("RecQualityMode", "out", "CurrentRecordQualityMode")) +
                action("Stop", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID")) +
                action("Play", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("Speed", "in", "TransportPlaySpeed")) +
                action("Pause", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID")) +
                action("Seek", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("Unit", "in", "A_ARG_TYPE_SeekMode") +
                    arg("Target", "in", "A_ARG_TYPE_SeekTarget")) +
                action("Next", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID")) +
                action("Previous", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID")) +
                action("SetPlayMode", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("NewPlayMode", "in", "CurrentPlayMode")) +
                action("GetCurrentTransportActions",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("Actions", "out", "CurrentTransportActions")),
            vars = varStr("TransportState", evented = true, values = "STOPPED,PLAYING,TRANSITIONING,PAUSED_PLAYBACK,NO_MEDIA_PRESENT") +
                varStr("TransportStatus", evented = true, values = "OK,ERROR_OCCURRED,CUSTOM") +
                varStr("PlaybackStorageMedium", evented = true, values = "NETWORK,NONE,NOT_IMPLEMENTED") +
                varStr("RecordStorageMedium", evented = true, values = "NOT_IMPLEMENTED") +
                varStr("PossiblePlaybackStorageMedia") + varStr("PossibleRecordStorageMedia") +
                varStr("CurrentPlayMode", evented = true, values = "NORMAL,REPEAT_ONE,REPEAT_ALL,SHUFFLE") +
                varStr("TransportPlaySpeed", evented = true, values = "1") +
                varStr("RecordMediumWriteStatus", evented = true, values = "NOT_IMPLEMENTED") +
                varStr("CurrentRecordQualityMode", evented = true, values = "NOT_IMPLEMENTED") +
                varStr("PossibleRecordQualityModes") +
                varNum("NumberOfTracks", "ui4", evented = true) + varNum("CurrentTrack", "ui4", evented = true) +
                varStr("CurrentTrackDuration", evented = true) + varStr("CurrentMediaDuration", evented = true) +
                varStr("CurrentTrackMetaData", evented = true) + varStr("CurrentTrackURI", evented = true) +
                varStr("AVTransportURI", evented = true) + varStr("AVTransportURIMetaData", evented = true) +
                varStr("NextAVTransportURI", evented = true) + varStr("NextAVTransportURIMetaData", evented = true) +
                varStr("RelativeTimePosition", evented = true) + varStr("AbsoluteTimePosition", evented = true) +
                varNum("RelativeCounterPosition", "i4", evented = true) + varNum("AbsoluteCounterPosition", "i4", evented = true) +
                varStr("CurrentTransportActions", evented = true) +
                varStr("LastChange", evented = true) +
                varStr("A_ARG_TYPE_SeekMode", values = "REL_TIME,ABS_TIME,TRACK_NR") +
                varStr("A_ARG_TYPE_SeekTarget") + varNum("A_ARG_TYPE_InstanceID", "ui4"),
        )

        val SCPD_RENDERING_CONTROL = scpdXml(
            actions = action("ListPresets",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("CurrentPresetNameList", "out", "PresetNameList")) +
                action("SelectPreset",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("PresetName", "in", "A_ARG_TYPE_PresetName")) +
                action("GetMute",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("Channel", "in", "A_ARG_TYPE_Channel") +
                        arg("CurrentMute", "out", "Mute")) +
                action("SetMute",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("Channel", "in", "A_ARG_TYPE_Channel") +
                        arg("DesiredMute", "in", "Mute")) +
                action("GetVolume",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("Channel", "in", "A_ARG_TYPE_Channel") +
                        arg("CurrentVolume", "out", "Volume")) +
                action("SetVolume",
                    arg("InstanceID", "in", "A_ARG_TYPE_InstanceID") + arg("Channel", "in", "A_ARG_TYPE_Channel") +
                        arg("DesiredVolume", "in", "Volume")),
            vars = varStr("PresetNameList", evented = true) +
                varStr("LastChange", evented = true) +
                "<stateVariable sendEvents=\"yes\"><name>Mute</name><dataType>boolean</dataType></stateVariable>" +
                varNum("Volume", "ui2", evented = true, range = "<minimum>0</minimum><maximum>100</maximum><step>1</step>") +
                varStr("A_ARG_TYPE_Channel", values = "Master") + varNum("A_ARG_TYPE_InstanceID", "ui4") +
                varStr("A_ARG_TYPE_PresetName", values = "FactoryDefaults"),
        )

        val SCPD_CONNECTION_MANAGER = scpdXml(
            actions = action("GetProtocolInfo",
                arg("Source", "out", "SourceProtocolInfo") + arg("Sink", "out", "SinkProtocolInfo")) +
                action("GetCurrentConnectionIDs", arg("ConnectionIDs", "out", "CurrentConnectionIDs")) +
                action("GetCurrentConnectionInfo",
                    arg("ConnectionID", "in", "A_ARG_TYPE_ConnectionID") + arg("RcsID", "out", "A_ARG_TYPE_RcsID") +
                        arg("AVTransportID", "out", "A_ARG_TYPE_AVTransportID") + arg("ProtocolInfo", "out", "A_ARG_TYPE_ProtocolInfo") +
                        arg("PeerConnectionManager", "out", "A_ARG_TYPE_ConnectionManager") +
                        arg("PeerConnectionID", "out", "A_ARG_TYPE_ConnectionID") + arg("Direction", "out", "A_ARG_TYPE_Direction") +
                        arg("Status", "out", "A_ARG_TYPE_ConnectionStatus")),
            vars = varStr("SourceProtocolInfo", evented = true) + varStr("SinkProtocolInfo", evented = true) +
                varStr("CurrentConnectionIDs", evented = true) +
                varStr("A_ARG_TYPE_ConnectionStatus", values = "OK,ContentFormatMismatch,InsufficientBandwidth,UnreliableChannel,Unknown") +
                varStr("A_ARG_TYPE_ConnectionManager") + varStr("A_ARG_TYPE_Direction", values = "Input,Output") +
                varStr("A_ARG_TYPE_ProtocolInfo") + varNum("A_ARG_TYPE_ConnectionID", "i4") +
                varNum("A_ARG_TYPE_AVTransportID", "i4") + varNum("A_ARG_TYPE_RcsID", "i4"),
        )
    }
}
