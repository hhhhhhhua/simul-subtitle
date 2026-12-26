package io.github.korenkrita.simulsub.dlna

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The DLNA MediaRenderer server: descriptions, SOAP control, timing, GENA events and SSDP answers. */
class DlnaServerTest {
    private class FakeRenderer : DlnaRenderer {
        @Volatile var uri: String? = null; @Volatile var title: String? = null
        @Volatile var state = DlnaTransportState.NO_MEDIA_PRESENT
        @Volatile var position = 0L; @Volatile var duration = 120_000L
        @Volatile var vol = 40; @Volatile var isMuted = false
        val calls = CopyOnWriteArrayList<String>()
        override fun setUri(uri: String, title: String?) { this.uri = uri; this.title = title; state = DlnaTransportState.STOPPED; calls += "setUri:$uri" }
        override fun play() { state = DlnaTransportState.PLAYING; calls += "play" }
        override fun pause() { state = DlnaTransportState.PAUSED_PLAYBACK; calls += "pause" }
        override fun stop() { state = DlnaTransportState.STOPPED; calls += "stop" }
        override fun seekTo(ms: Long) { position = ms; calls += "seek:$ms" }
        override fun positionMs() = position
        override fun durationMs() = duration
        override fun transportState() = state
        override fun setVolume(volume: Int) { vol = volume; calls += "vol:$volume" }
        override fun volume() = vol
        override fun setMute(mute: Boolean) { this.isMuted = mute; calls += "mute:$mute" }
        override fun muted() = isMuted
    }

    private val renderer = FakeRenderer()
    private val device = DlnaDevice("同传字幕", "12345678-1234-1234-1234-123456789abc")
    private lateinit var server: DlnaServer
    private var port = 0

    @Before fun start() {
        server = DlnaServer(device, renderer, log = { m, e -> System.err.println("dlna test: $m ${e ?: ""}") })
        port = server.start()
    }

    @After fun stop() { server.stop() }

    private class Resp(val status: Int, val headers: Map<String, String>, val body: String)

    private fun request(method: String, path: String, headers: Map<String, String> = emptyMap(), body: String = ""): Resp {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5000
            val b = body.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder("$method $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n")
            for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
            if (body.isNotEmpty()) sb.append("Content-Length: ").append(b.size).append("\r\n")
            sb.append("\r\n")
            s.getOutputStream().write(sb.toString().toByteArray()); s.getOutputStream().write(b); s.getOutputStream().flush()
            val inp = s.getInputStream()
            val head = ByteArrayOutputStream()
            var state = 0
            val pat = "\r\n\r\n".toByteArray()
            while (state < 4) {
                val c = inp.read(); if (c < 0) break
                head.write(c)
                if (c.toByte() == pat[state]) state++ else state = if (c.toByte() == pat[0]) 1 else 0
            }
            val lines = head.toString(Charsets.UTF_8.name()).trimEnd('\r', '\n').split("\r\n")
            val status = lines[0].split(' ')[1].toInt()
            val hs = HashMap<String, String>()
            for (l in lines.drop(1)) { val i = l.indexOf(':'); if (i > 0) hs[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
            val len = hs["content-length"]?.toIntOrNull() ?: 0
            val out = ByteArray(len); var off = 0
            while (off < len) { val n = inp.read(out, off, len - off); if (n < 0) break; off += n }
            return Resp(status, hs, String(out, 0, off, Charsets.UTF_8))
        }
    }

    private fun soap(service: String, action: String, args: List<Pair<String, String>> = emptyList()): Resp =
        request("POST", "/$service/control", mapOf("Content-Type" to "text/xml; charset=\"utf-8\""),
            DlnaXml.envelope(serviceType(service), action, args))

    private fun serviceType(s: String) = when (s) {
        "AVTransport" -> Upnp.AV_TRANSPORT; "RenderingControl" -> Upnp.RENDERING_CONTROL; else -> Upnp.CONNECTION_MANAGER
    }

    private fun valOf(xml: String, tag: String) = DlnaXml.tag(xml, tag)

    @Test fun descriptionAndScpd() {
        val r = request("GET", "/description.xml")
        assertEquals(200, r.status)
        assertTrue(r.body.contains("<deviceType>${Upnp.DEVICE_TYPE}</deviceType>"))
        assertTrue(r.body.contains("<friendlyName>同传字幕</friendlyName>"))
        assertTrue(r.body.contains("<UDN>${device.udn}</UDN>"))
        assertTrue(r.body.contains("AVTransport/control"))
        assertTrue(r.body.contains("RenderingControl/control"))
        assertTrue(r.body.contains("ConnectionManager/control"))
        assertTrue(r.body.contains("DMR-1.50"))
        for (s in listOf("AVTransport", "RenderingControl", "ConnectionManager")) {
            val sc = request("GET", "/$s/scpd.xml")
            assertEquals(200, sc.status)
            assertTrue(sc.body.contains("<scpd"))
        }
        assertEquals(404, request("GET", "/nope/scpd.xml").status)
    }

    @Test fun scpdArgumentsUseUpnpDirectionsAndStateVariables() {
        // UPnP SCPD: <direction> is in/out, <relatedStateVariable> names the state variable (Platinum/CP clients
        // reject the SCPD otherwise, e.g. "Invalid argument for action SetAVTransportURI")
        for (s in listOf("AVTransport", "RenderingControl", "ConnectionManager")) {
            val body = request("GET", "/$s/scpd.xml").body
            val args = Regex("<argument>([\\s\\S]*?)</argument>").findAll(body).map { it.groupValues[1] }.toList()
            assertTrue(args.isNotEmpty())
            for (a in args) {
                val dir = Regex("<direction>([^<]*)</direction>").find(a)?.groupValues?.get(1)
                val rel = Regex("<relatedStateVariable>([^<]*)</relatedStateVariable>").find(a)?.groupValues?.get(1)
                assertTrue("bad direction in $s: $a", dir == "in" || dir == "out")
                assertTrue("missing relatedStateVariable in $s: $a", !rel.isNullOrBlank())
                assertTrue("unknown state variable $rel in $s", body.contains("<name>$rel</name>"))
            }
        }
    }

    @Test fun avTransportControlsThePlayer() {
        assertEquals("NO_MEDIA_PRESENT", valOf(soap("AVTransport", "GetTransportInfo", listOf("InstanceID" to "0")).body, "CurrentTransportState"))
        val meta = DlnaXml.didl("测试视频", "http://192.168.1.2/a.mp4")
        assertEquals(200, soap("AVTransport", "SetAVTransportURI", listOf("InstanceID" to "0", "CurrentURI" to "http://192.168.1.2/a.mp4", "CurrentURIMetaData" to meta)).status)
        assertEquals("http://192.168.1.2/a.mp4", renderer.uri)
        assertEquals("测试视频", renderer.title)
        assertEquals(200, soap("AVTransport", "Play", listOf("InstanceID" to "0", "Speed" to "1")).status)
        assertEquals(DlnaTransportState.PLAYING, renderer.state)
        assertEquals("PLAYING", valOf(soap("AVTransport", "GetTransportInfo", listOf("InstanceID" to "0")).body, "CurrentTransportState"))
        val pos = soap("AVTransport", "GetPositionInfo", listOf("InstanceID" to "0")).body
        assertEquals("http://192.168.1.2/a.mp4", valOf(pos, "TrackURI"))
        assertTrue(pos.contains("http://192.168.1.2/a.mp4"))
        assertEquals(200, soap("AVTransport", "Seek", listOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to "00:00:30")).status)
        assertEquals(30_000L, renderer.position)
        assertEquals("00:00:30", valOf(soap("AVTransport", "GetPositionInfo", listOf("InstanceID" to "0")).body, "RelTime"))
        assertEquals(200, soap("AVTransport", "Pause", listOf("InstanceID" to "0")).status)
        assertEquals(DlnaTransportState.PAUSED_PLAYBACK, renderer.state)
        assertEquals(200, soap("AVTransport", "Stop", listOf("InstanceID" to "0")).status)
        assertEquals(DlnaTransportState.STOPPED, renderer.state)
        val info = soap("AVTransport", "GetMediaInfo", listOf("InstanceID" to "0")).body
        assertEquals("http://192.168.1.2/a.mp4", valOf(info, "CurrentURI"))
        assertEquals("00:02:00", valOf(info, "MediaDuration"))
    }

    @Test fun upnpErrorsUseTheStandardCodes() {
        val badInstance = soap("AVTransport", "GetTransportInfo", listOf("InstanceID" to "7"))
        assertEquals(500, badInstance.status)
        assertTrue(badInstance.body.contains("<errorCode>718</errorCode>"))
        val badAction = soap("AVTransport", "NoSuchAction", listOf("InstanceID" to "0"))
        assertTrue(badAction.body.contains("<errorCode>401</errorCode>"))
        val noMedia = soap("AVTransport", "Play", listOf("InstanceID" to "0", "Speed" to "1"))
        assertTrue(noMedia.body.contains("<errorCode>701</errorCode>"))
        assertTrue(soap("AVTransport", "SetPlayMode", listOf("InstanceID" to "0", "NewPlayMode" to "SHUFFLE")).body.contains("<errorCode>712</errorCode>"))
        assertTrue(soap("AVTransport", "SetAVTransportURI", listOf("InstanceID" to "0", "CurrentURI" to "http://x/a.mp4", "CurrentURIMetaData" to "")).status == 200)
        assertTrue(soap("AVTransport", "Seek", listOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to "xx")).body.contains("<errorCode>711</errorCode>"))
        assertTrue(soap("AVTransport", "Seek", listOf("InstanceID" to "0", "Unit" to "TRACK_NR", "Target" to "1")).body.contains("<errorCode>710</errorCode>"))
        assertTrue(soap("AVTransport", "Play", listOf("InstanceID" to "0", "Speed" to "2")).body.contains("<errorCode>717</errorCode>"))
        assertEquals(404, soap("NoSuchService", "GetProtocolInfo").status)
    }

    @Test fun renderingControlAndConnectionManager() {
        assertEquals("40", valOf(soap("RenderingControl", "GetVolume", listOf("InstanceID" to "0", "Channel" to "Master")).body, "CurrentVolume"))
        assertEquals(200, soap("RenderingControl", "SetVolume", listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "75")).status)
        assertEquals(75, renderer.vol)
        assertTrue(soap("RenderingControl", "SetVolume", listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "101")).body.contains("<errorCode>601</errorCode>"))
        assertTrue(soap("RenderingControl", "SetVolume", listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "x")).body.contains("<errorCode>402</errorCode>"))
        assertEquals("0", valOf(soap("RenderingControl", "GetMute", listOf("InstanceID" to "0", "Channel" to "Master")).body, "CurrentMute"))
        assertEquals(200, soap("RenderingControl", "SetMute", listOf("InstanceID" to "0", "Channel" to "Master", "DesiredMute" to "1")).status)
        assertTrue(renderer.isMuted)
        val proto = soap("ConnectionManager", "GetProtocolInfo").body
        assertNotNull(valOf(proto, "Sink"))
        assertTrue(valOf(proto, "Sink")!!.contains("video/mp4"))
        assertEquals("0", valOf(soap("ConnectionManager", "GetCurrentConnectionIDs").body, "ConnectionIDs"))
        assertTrue(soap("ConnectionManager", "GetCurrentConnectionInfo", listOf("ConnectionID" to "9")).body.contains("<errorCode>706</errorCode>"))
    }

    @Test fun genaSubscribeAndLastChange() {
        val events = CopyOnWriteArrayList<String>()
        val first = CountDownLatch(1)
        val changed = CountDownLatch(1)
        val cb = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        Thread {
            while (!cb.isClosed) {
                val s = runCatching { cb.accept() }.getOrNull() ?: break
                s.use { sock ->
                    val inp = sock.getInputStream()
                    val head = ByteArrayOutputStream()
                    var st = 0; val pat = "\r\n\r\n".toByteArray()
                    while (st < 4) { val c = inp.read(); if (c < 0) return@use; head.write(c); if (c.toByte() == pat[st]) st++ else st = if (c.toByte() == pat[0]) 1 else 0 }
                    val lines = head.toString(Charsets.UTF_8.name()).trimEnd('\r', '\n').split("\r\n")
                    val len = lines.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val b = ByteArray(len); var off = 0
                    while (off < len) { val n = inp.read(b, off, len - off); if (n < 0) break; off += n }
                    val sid = lines.firstOrNull { it.startsWith("SID:", true) }?.substringAfter(':')?.trim()
                    val seq = lines.firstOrNull { it.startsWith("SEQ:", true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: -1
                    val text = String(b, 0, off, Charsets.UTF_8)
                    events += "$seq|$text"
                    if (text.contains("TransportState")) { if (seq == 0) first.countDown() else if (text.contains("PLAYING")) changed.countDown() }
                    sock.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray()); sock.getOutputStream().flush()
                    assertNotNull(sid)
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val sub = request("SUBSCRIBE", "/AVTransport/event", mapOf(
                "CALLBACK" to "<http://127.0.0.1:${cb.localPort}/cb>", "NT" to "upnp:event", "TIMEOUT" to "Second-300"))
            assertEquals(200, sub.status)
            val sid = sub.headers["sid"]!!
            assertTrue(sub.headers["timeout"]!!.contains("300"))
            assertTrue("initial event", first.await(5, TimeUnit.SECONDS))
            soap("AVTransport", "SetAVTransportURI", listOf("InstanceID" to "0", "CurrentURI" to "http://x/b.mp4", "CurrentURIMetaData" to ""))
            soap("AVTransport", "Play", listOf("InstanceID" to "0", "Speed" to "1"))
            assertTrue("change event", changed.await(5, TimeUnit.SECONDS))
            assertTrue(events.last().contains("PLAYING"))
            // renew: same SID, pushes expiry out
            assertEquals(200, request("SUBSCRIBE", "/AVTransport/event", mapOf("SID" to sid, "TIMEOUT" to "Second-600")).status)
            // wrong service with that SID is refused
            assertEquals(412, request("SUBSCRIBE", "/RenderingControl/event", mapOf("SID" to sid)).status)
            assertEquals(200, request("UNSUBSCRIBE", "/AVTransport/event", mapOf("SID" to sid)).status)
            assertEquals(412, request("UNSUBSCRIBE", "/AVTransport/event", mapOf("SID" to sid)).status)
            // no NT, not upnp:event
            assertEquals(412, request("SUBSCRIBE", "/AVTransport/event", mapOf("CALLBACK" to "<http://127.0.0.1:1/cb>", "NT" to "x")).status)
        } finally { cb.close() }
    }

    @Test fun genaSubscribersHearStopWhenTheServerShutsDown() {
        val events = CopyOnWriteArrayList<String>()
        val first = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val cb = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        Thread {
            while (!cb.isClosed) {
                val s = runCatching { cb.accept() }.getOrNull() ?: break
                s.use { sock ->
                    val inp = sock.getInputStream()
                    val head = ByteArrayOutputStream()
                    var st = 0; val pat = "\r\n\r\n".toByteArray()
                    while (st < 4) { val c = inp.read(); if (c < 0) return@use; head.write(c); if (c.toByte() == pat[st]) st++ else st = if (c.toByte() == pat[0]) 1 else 0 }
                    val lines = head.toString(Charsets.UTF_8.name()).trimEnd('\r', '\n').split("\r\n")
                    val len = lines.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val b = ByteArray(len); var off = 0
                    while (off < len) { val n = inp.read(b, off, len - off); if (n < 0) break; off += n }
                    val seq = lines.firstOrNull { it.startsWith("SEQ:", true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: -1
                    val text = String(b, 0, off, Charsets.UTF_8)
                    events += "$seq|$text"
                    if (text.contains("TransportState") && seq == 0) first.countDown()
                    if (DlnaXml.unesc(text).contains("TransportState val=\"STOPPED\"")) stopped.countDown()
                    sock.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray()); sock.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val sub = request("SUBSCRIBE", "/AVTransport/event", mapOf(
                "CALLBACK" to "<http://127.0.0.1:${cb.localPort}/cb>", "NT" to "upnp:event", "TIMEOUT" to "Second-300"))
            assertEquals(200, sub.status)
            assertTrue("initial event", first.await(5, TimeUnit.SECONDS))
            soap("AVTransport", "SetAVTransportURI", listOf("InstanceID" to "0", "CurrentURI" to "http://x/c.mp4", "CurrentURIMetaData" to ""))
            soap("AVTransport", "Play", listOf("InstanceID" to "0", "Speed" to "1"))
            assertEquals(DlnaTransportState.PLAYING, renderer.state)
            server.stop()
            assertTrue("stop event", stopped.await(5, TimeUnit.SECONDS))
            val last = DlnaXml.unesc(events.last())
            assertTrue(last.contains("TransportState val=\"STOPPED\""))
            assertEquals("sequence numbers grow", 0, events.map { it.substringBefore('|').toInt() }.sorted().first())
        } finally { cb.close() }
    }

    @Test fun ssdpAnswersEachSearchTargetOnce() {
        val loc = "http://192.168.1.5:1234/description.xml"
        val r = SsdpResponder(device, "SimulSub/test UPnP/1.0", location = { loc })
        val all = r.searchResponses("ssdp:all", loc)
        assertEquals(1 + 1 + 1 + Upnp.SERVICES.size, all.size)
        assertTrue(all.all { it.startsWith("HTTP/1.1 200 OK") && it.contains("LOCATION: $loc") && it.contains("CACHE-CONTROL: max-age=1800") })
        val root = r.searchResponses("upnp:rootdevice", loc)
        assertEquals(1, root.size)
        assertTrue(root[0].contains("ST: upnp:rootdevice") && root[0].contains("USN: ${device.udn}::upnp:rootdevice"))
        assertEquals(1, r.searchResponses(Upnp.DEVICE_TYPE, loc).size)
        assertEquals(1, r.searchResponses(device.udn, loc).size)
        assertTrue(r.searchResponses("urn:schemas-upnp-org:device:MediaServer:1", loc).isEmpty())
        val alive = r.notifyMessage("upnp:rootdevice", "${device.udn}::upnp:rootdevice", true, loc)
        assertTrue(alive.contains("NTS: ssdp:alive") && alive.contains("LOCATION: $loc"))
        val bye = r.notifyMessage("upnp:rootdevice", "${device.udn}::upnp:rootdevice", false, null)
        assertTrue(bye.contains("NTS: ssdp:byebye") && !bye.contains("LOCATION"))
    }

    @Test fun lanHostsSkipTheProxyAndPublicHostsDoNot() {
        assertTrue(DlnaNet.isLanHost("192.168.1.20"))
        assertTrue(DlnaNet.isLanHost("10.0.0.5"))
        assertTrue(DlnaNet.isLanHost("172.16.0.1"))
        assertTrue(DlnaNet.isLanHost("172.31.255.254"))
        assertTrue(DlnaNet.isLanHost("127.0.0.1"))
        assertTrue(DlnaNet.isLanHost("localhost"))
        assertTrue(DlnaNet.isLanHost("[::1]"))
        assertTrue(DlnaNet.isLanHost("169.254.1.2"))
        assertTrue(DlnaNet.isLanHost("100.64.0.1"))
        assertFalse(DlnaNet.isLanHost("172.32.0.1"))
        assertFalse(DlnaNet.isLanHost("8.8.8.8"))
        assertFalse(DlnaNet.isLanHost("example.com"))
        assertFalse(DlnaNet.isLanHost("192.168.1.300"))
        assertFalse(DlnaNet.isLanHost("192.168.1"))
    }

    @Test fun timeFormatAndParseRoundTrip() {
        assertEquals("00:00:00", formatUpnpTime(0))
        assertEquals("01:02:03", formatUpnpTime(3_723_000))
        assertEquals(3_723_000L, parseUpnpTime("01:02:03.000"))
        assertEquals(90_000L, parseUpnpTime("1:30"))
        assertEquals(5000L, parseUpnpTime("5"))
        assertEquals(null, parseUpnpTime("abc"))
        assertEquals(null, parseUpnpTime("1:2:3:4"))
    }

    @Test fun xmlHelpers() {
        assertEquals("a &amp; b &lt;c&gt;", DlnaXml.esc("a & b <c>"))
        assertEquals("a & b <c>", DlnaXml.unesc("a &amp; b &lt;c&gt;"))
        assertEquals("x\ny", DlnaXml.tag("<a><dc:title><![CDATA[x\ny]]></dc:title></a>", "title"))
        assertEquals("测试视频", DlnaXml.tag(DlnaXml.didl("测试视频", "http://x/a.mp4"), "title"))
        assertEquals("a", DlnaXml.localName("dc:a"))
        assertFalse(DlnaXml.didl(null, null).contains("<item"))
        assertFalse(DlnaXml.didl("x", null).contains("<item"))
    }
}
