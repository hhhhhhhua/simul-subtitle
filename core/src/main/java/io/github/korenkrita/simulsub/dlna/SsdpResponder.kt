package io.github.korenkrita.simulsub.dlna

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * SSDP discovery for a UPnP root device: answers M-SEARCH from control points (UDP multicast on 239.255.255.250:1900)
 * and announces the device with periodic ssdp:alive NOTIFYs. [location] is called for every answer, so a moved
 * network (a new Wi-Fi address) is picked up without restarting the server.
 */
internal class SsdpResponder(
    private val device: DlnaDevice,
    private val serverHeader: String,
    private val location: (NetworkInterface?) -> String?,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var sender: MulticastSocket? = null
    @Volatile private var running = false
    private var rx: Thread? = null
    private var ticker: java.util.concurrent.ScheduledExecutorService? = null
    @Volatile private var bootId = 1

    /** One (NT/ST, USN) pair for every announcement. */
    private fun targets(): List<Pair<String, String>> = buildList {
        val udn = device.udn
        add("upnp:rootdevice" to "$udn::upnp:rootdevice")
        add(udn to udn)
        add(Upnp.DEVICE_TYPE to "$udn::${Upnp.DEVICE_TYPE}")
        for (s in Upnp.SERVICES) add(s to "$udn::$s")
    }

    /**
     * The response lines to one M-SEARCH's ST header (or null when this device does not match it). One string per
     * response packet: a search for ssdp:all gets one answer per target, as the UPnP discovery spec asks.
     */
    fun searchResponses(st: String, location: String): List<String> {
        val wanted = st.trim()
        val entries = if (wanted == "ssdp:all") targets()
            else targets().filter { (t, _) -> t == wanted || (wanted.startsWith("urn:") && t == wanted && wanted == Upnp.DEVICE_TYPE) }
        if (entries.isEmpty()) return emptyList()
        return entries.map { (nt, usn) ->
            "HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age=${Upnp.MAX_AGE}\r\n" +
                "EXT:\r\n" +
                "LOCATION: $location\r\n" +
                "SERVER: $serverHeader\r\n" +
                "ST: $nt\r\n" +
                "USN: $usn\r\n" +
                "BOOTID.UPNP.ORG: $bootId\r\n" +
                "CONFIGID.UPNP.ORG: 0\r\n" +
                "X-User-Agent: $serverHeader\r\n" +
                "\r\n"
        }
    }

    /** One NOTIFY announcement (alive carries the location, byebye does not). */
    fun notifyMessage(nt: String, usn: String, alive: Boolean, location: String?): String =
        if (alive) "NOTIFY * HTTP/1.1\r\n" +
            "HOST: ${Upnp.SSDP_ADDR}:${Upnp.SSDP_PORT}\r\n" +
            "CACHE-CONTROL: max-age=${Upnp.MAX_AGE}\r\n" +
            "LOCATION: $location\r\n" +
            "NT: $nt\r\n" +
            "NTS: ssdp:alive\r\n" +
            "SERVER: $serverHeader\r\n" +
            "USN: $usn\r\n" +
            "BOOTID.UPNP.ORG: $bootId\r\n" +
            "CONFIGID.UPNP.ORG: 0\r\n\r\n"
        else "NOTIFY * HTTP/1.1\r\n" +
            "HOST: ${Upnp.SSDP_ADDR}:${Upnp.SSDP_PORT}\r\n" +
            "NT: $nt\r\n" +
            "NTS: ssdp:byebye\r\n" +
            "USN: $usn\r\n" +
            "BOOTID.UPNP.ORG: $bootId\r\n" +
            "CONFIGID.UPNP.ORG: 0\r\n\r\n"

    /** Binds 1900 and starts listening; false when another app holds the port. */
    fun start(): Boolean {
        if (running) return true
        val s = try {
            MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(Upnp.SSDP_PORT))
                soTimeout = 1000
            }
        } catch (e: Exception) {
            log("SSDP: 无法监听 1900 端口", e); return false
        }
        val group = InetSocketAddress(InetAddress.getByName(Upnp.SSDP_ADDR), Upnp.SSDP_PORT)
        for (ni in DlnaNet.interfaces()) {
            runCatching { s.joinGroup(group, ni) }.onFailure { log("SSDP: 加入组播失败 ${ni.name}", it) }
        }
        socket = s
        running = true
        rx = Thread({ receiveLoop(s) }, "dlna-ssdp-rx").apply { isDaemon = true; start() }
        ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "dlna-ssdp-tx").apply { isDaemon = true } }.also {
            it.scheduleWithFixedDelay({ runCatching { announceAlive() } }, 0, (Upnp.MAX_AGE / 3).toLong(), TimeUnit.SECONDS)
        }
        return true
    }

    private fun receiveLoop(s: MulticastSocket) {
        val buf = ByteArray(4096)
        while (running) {
            val p = DatagramPacket(buf, buf.size)
            try {
                s.receive(p)
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                if (running) log("SSDP: 接收出错", e)
                break
            }
            val text = String(p.data, p.offset, p.length, Charsets.US_ASCII)
            val first = text.lineSequence().firstOrNull().orEmpty().uppercase()
            if (!first.startsWith("M-SEARCH")) continue
            val st = text.lineSequence().firstOrNull { it.startsWith("ST:", true) }?.substringAfter(':')?.trim() ?: continue
            val loc = try { location(null) } catch (_: Exception) { null } ?: continue
            for (resp in searchResponses(st, loc)) {
                val bytes = resp.toByteArray(Charsets.UTF_8)
                runCatching { s.send(DatagramPacket(bytes, bytes.size, p.address, p.port)) }
                    .onFailure { log("SSDP: 回复 ${p.address.hostAddress} 失败", it) }
            }
        }
    }

    /** Sends alive NOTIFYs on every usable interface (so every subnet sees the device). */
    fun announceAlive() {
        if (!running) return
        val loc = location(null) ?: return
        val t = targets()
        for (ni in DlnaNet.interfaces()) {
            val sendSocket = try {
                MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(0))
                    networkInterface = ni
                    timeToLive = 2
                }
            } catch (_: Exception) { continue }
            try {
                val addr = InetAddress.getByName(Upnp.SSDP_ADDR)
                for ((nt, usn) in t) {
                    val bytes = notifyMessage(nt, usn, alive = true, loc).toByteArray(Charsets.UTF_8)
                    // spec: a burst of repeated announcements, so a lost datagram does not hide the device
                    repeat(2) { runCatching { sendSocket.send(DatagramPacket(bytes, bytes.size, addr, Upnp.SSDP_PORT)) } }
                }
            } catch (_: Exception) {
            } finally { runCatching { sendSocket.close() } }
        }
    }

    /** Sends byebye NOTIFYs, so control points drop the device now instead of after CACHE-CONTROL expires. */
    fun announceByebye() {
        val t = targets()
        for (ni in DlnaNet.interfaces()) {
            val sendSocket = try {
                MulticastSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(0)); networkInterface = ni; timeToLive = 2 }
            } catch (_: Exception) { continue }
            try {
                val addr = InetAddress.getByName(Upnp.SSDP_ADDR)
                for ((nt, usn) in t) {
                    val bytes = notifyMessage(nt, usn, alive = false, null).toByteArray(Charsets.UTF_8)
                    runCatching { sendSocket.send(DatagramPacket(bytes, bytes.size, addr, Upnp.SSDP_PORT)) }
                }
            } catch (_: Exception) {
            } finally { runCatching { sendSocket.close() } }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { announceByebye() }
        runCatching { ticker?.shutdownNow() }; ticker = null
        runCatching { socket?.close() }; socket = null
        runCatching { rx?.interrupt() }; rx = null
        runCatching { sender?.close() }; sender = null
    }
}
