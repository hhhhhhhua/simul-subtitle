package io.github.korenkrita.simulsub.dlna

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

/** UPnP types and protocol constants the renderer needs. */
internal object Upnp {
    const val DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"
    const val SSDP_ADDR = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val MAX_AGE = 1800
    const val CONTENT_DIRECTORY = "urn:schemas-upnp-org:service:ContentDirectory:1"

    val SERVICES = listOf(AV_TRANSPORT, RENDERING_CONTROL, CONNECTION_MANAGER)

    /**
     * What the renderer says it can play (ConnectionManager GetProtocolInfo Sink). A wildcard covers the common
     * video and audio types a casting app sends; DMR-1.50 additionally allows the DLNA.ORG flags all receivers use.
     */
    val SINK_PROTOCOL_INFO = listOf(
        "http-get:*:video/mp4:*", "http-get:*:video/x-matroska:*", "http-get:*:video/webm:*", "http-get:*:video/mpeg:*",
        "http-get:*:video/mp2t:*", "http-get:*:video/quicktime:*", "http-get:*:video/3gpp:*", "http-get:*:video/x-flv:*",
        "http-get:*:application/vnd.apple.mpegurl:*", "http-get:*:application/x-mpegURL:*", "http-get:*:application/dash+xml:*",
        "http-get:*:audio/mpeg:*", "http-get:*:audio/mp4:*", "http-get:*:audio/aac:*", "http-get:*:audio/flac:*",
        "http-get:*:audio/x-flac:*", "http-get:*:audio/wav:*", "http-get:*:audio/ogg:*", "http-get:*:audio/x-matroska:*",
        "http-get:*:application/octet-stream:*", "http-get:*:*:*",
    ).joinToString(",")
}

/**
 * The transport states an AVTransport service reports. [id] is the UPnP name (CurrentTransportState).
 */
enum class DlnaTransportState(val id: String) {
    NO_MEDIA_PRESENT("NO_MEDIA_PRESENT"),
    STOPPED("STOPPED"),
    PLAYING("PLAYING"),
    PAUSED_PLAYBACK("PAUSED_PLAYBACK"),
    TRANSITIONING("TRANSITIONING"),
}

/** The UPnP device the description advertises. [uuid] is stored across starts so control points recognise us. */
data class DlnaDevice(
    val friendlyName: String,
    val uuid: String,
    val modelName: String = "SimulSub",
    val modelDescription: String = "同传字幕 DLNA 投屏接收",
    val modelNumber: String = "1",
    val manufacturer: String = "KorenKrita",
    val manufacturerURL: String = "https://github.com/KorenKrita/simul-subtitle",
) {
    /** uuid:xxxx, the UDN form used in the device description and SSDP USN. */
    val udn: String get() = "uuid:${uuid.removePrefix("uuid:")}"
}

/**
 * What the DLNA server asks the platform player to do. The server remembers the current URI and metadata itself;
 * the player plays, pauses, seeks and reports its state and volume. Called from the HTTP server threads, so a
 * platform needing its own loop must marshal to it (blocking briefly is fine).
 */
interface DlnaRenderer {
    /** A new media URI from SetAVTransportURI (already unescaped). [title]: dc:title of the DIDL metadata, if any. */
    fun setUri(uri: String, title: String?)
    fun play()
    fun pause()
    fun stop()
    fun seekTo(ms: Long)
    fun positionMs(): Long
    fun durationMs(): Long
    fun transportState(): DlnaTransportState
    /** 0..100 */
    fun setVolume(volume: Int)
    fun volume(): Int
    fun setMute(mute: Boolean)
    fun muted(): Boolean
}

/** HH:MM:SS as UPnP time values use it. */
fun formatUpnpTime(ms: Long): String {
    val t = (if (ms < 0) 0 else ms) / 1000
    return String.format(Locale.US, "%02d:%02d:%02d", t / 3600, (t % 3600) / 60, t % 60)
}

/** Parses HH:MM:SS, MM:SS or a plain number of seconds; null when it is not a time. */
fun parseUpnpTime(s: String): Long? {
    val t = s.trim()
    if (t.isEmpty()) return null
    val parts = t.split(':')
    return try {
        when (parts.size) {
            1 -> t.toDoubleOrNull()?.let { (it * 1000).toLong() }
            2 -> parts[0].toLong() * 60_000 + (parts[1].toDouble() * 1000).toLong()
            3 -> parts[0].toLong() * 3_600_000 + parts[1].toLong() * 60_000 + (parts[2].toDouble() * 1000).toLong()
            else -> null
        }
    } catch (_: NumberFormatException) { null }
}

/** The LAN address and interfaces SSDP and the device description use. */
object DlnaNet {
    private fun usable(ni: NetworkInterface): Boolean = runCatching {
        ni.isUp && !ni.isLoopback && ni.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
    }.getOrDefault(false)

    /** Order: Wi-Fi / Ethernet first, then hotpot / USB tethering, then anything else. */
    private fun rank(ni: NetworkInterface): Int {
        val n = ni.name.lowercase(Locale.US)
        return when {
            n.startsWith("wlan") || n.startsWith("en") || n.startsWith("eth") -> 0
            n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("bridge") -> 1
            else -> 2
        }
    }

    /** Interfaces that may carry multicast (the ones SSDP joins). */
    fun interfaces(): List<NetworkInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter(::usable).sortedBy(::rank)
    }.getOrDefault(emptyList())

    /** The site-local IPv4 address on [ni], or null when it has none. */
    fun ipv4On(ni: NetworkInterface): String? = runCatching {
        ni.inetAddresses.toList().filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && (it.isSiteLocalAddress || it.isLinkLocalAddress) }
            ?.hostAddress?.substringBefore('%')
    }.getOrNull()

    /**
     * True for a LAN host literal: loopback, private IPv4 ranges, link-local, and CGNAT (100.64.0.0/10, tailnets and
     * some carrier / hotspot links). Hostnames are not resolved here; they follow the system proxy.
     */
    fun isLanHost(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.US)
        if (h == "localhost" || h == "::1") return true
        val p = h.split('.')
        if (p.size != 4) return false
        val nums = p.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        val a = nums[0]; val b = nums[1]
        return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
            (a == 169 && b == 254) || (a == 100 && b in 64..127)
    }

    /** The IPv4 address on the local network (site-local), or null when not connected to one. */
    fun localIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter(::usable).sortedBy(::rank).asSequence()
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress?.substringBefore('%')
    }.getOrNull()
}
