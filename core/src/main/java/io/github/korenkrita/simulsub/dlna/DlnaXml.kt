package io.github.korenkrita.simulsub.dlna

import java.util.Locale

/** Minimal XML helpers for the UPnP descriptions and SOAP envelopes (no Android dependency, no XML parser). */
internal object DlnaXml {
    fun esc(s: String): String = buildString(s.length + 16) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> if (c >= ' ' || c == '\t' || c == '\n' || c == '\r') append(c)
        }
    }

    fun unesc(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '&') { append(c); i++; continue }
            val semi = s.indexOf(';', i)
            if (semi < 0) { append(c); i++; continue }
            val name = s.substring(i + 1, semi)
            val v = when (name) {
                "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"
                else -> if (name.startsWith("#x") || name.startsWith("#X")) name.substring(2).toIntOrNull(16)?.let { cp -> String(Character.toChars(cp)) }
                        else if (name.startsWith("#")) name.substring(1).toIntOrNull()?.let { cp -> String(Character.toChars(cp)) } else null
            }
            if (v != null) { append(v); i = semi + 1 } else { append(c); i++ }
        }
    }

    /** Text of the first `<tag>` element in [xml] (CDATA and entities decoded), or null when it is absent. */
    fun tag(xml: String, tag: String): String? {
        val open = Regex("<(?:[A-Za-z0-9_]+:)?$tag(?:\\s[^>]*)?>").find(xml) ?: return null
        val rest = xml.substring(open.range.last + 1)
        val close = Regex("</(?:[A-Za-z0-9_]+:)?$tag\\s*>").find(rest) ?: return null
        var body = rest.substring(0, close.range.first)
        val cdata = Regex("^\\s*<!\\[CDATA\\[([\\s\\S]*?)]]>\\s*$").find(body)
        if (cdata != null) body = cdata.groupValues[1] else body = unesc(body)
        return body
    }

    /** All `<tag>` elements' text, in order. */
    fun tags(xml: String, tag: String): List<String> {
        val out = ArrayList<String>()
        val re = Regex("<(?:[A-Za-z0-9_]+:)?$tag(?:\\s[^>]*)?>([\\s\\S]*?)</(?:[A-Za-z0-9_]+:)?$tag\\s*>")
        for (m in re.findAll(xml)) {
            val body = m.groupValues[1]
            val cdata = Regex("^\\s*<!\\[CDATA\\[([\\s\\S]*?)]]>\\s*$").find(body)
            out += if (cdata != null) cdata.groupValues[1] else unesc(body)
        }
        return out
    }

    /** The text of the first `<tag attr="value">`; null when absent. */
    fun attr(xml: String, tag: String, attr: String): String? {
        val m = Regex("<(?:[A-Za-z0-9_]+:)?$tag\\b[^>]*\\b$attr\\s*=\\s*\"([^\"]*)\"").find(xml) ?: return null
        return unesc(m.groupValues[1])
    }

    /** Replaces namespace prefixes in an argument name: `upnp:class` → `class`, `dc:title` → `title`. */
    fun localName(s: String): String = s.substringAfterLast(':')

    /**
     * The SOAP envelope for [action] of [serviceType], with [args] (name → value). Values are escaped; empty strings
     * are written as an empty element (allowed by UPnP for out arguments).
     */
    fun envelope(serviceType: String, action: String, args: List<Pair<String, String>>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
        append("<s:Body><u:$action xmlns:u=\"$serviceType\">")
        for ((k, v) in args) append("<$k>").append(esc(v)).append("</$k>")
        append("</u:$action></s:Body></s:Envelope>")
    }

    /** A SOAP fault (UPnPError) for HTTP 500 with [message]. */
    fun fault(code: Int, message: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
        append("<s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>")
        append("<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>$code</errorCode><errorDescription>")
        append(esc(message)).append("</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>")
    }

    /** The `DIDL-Lite` metadata the transport state reports: the current URI and its title, or an empty document. */
    fun didl(title: String?, uri: String?, upnpClass: String = "object.item.videoItem"): String {
        if (uri == null) return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\"></DIDL-Lite>"
        val t = title?.takeIf { it.isNotBlank() } ?: uri.substringAfterLast('/').substringBefore('?').ifBlank { "投屏内容" }
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title xmlns:dc=\"http://purl.org/dc/elements/1.1/\">${esc(t)}</dc:title>" +
            "<upnp:class xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">$upnpClass</upnp:class>" +
            "<res protocolInfo=\"http-get:*:${mimeOf(uri)}:*\">${esc(uri)}</res></item></DIDL-Lite>"
    }

    private fun mimeOf(uri: String): String {
        val path = uri.substringBefore('?').lowercase(Locale.US)
        return when {
            path.endsWith(".mp4") || path.endsWith(".m4v") -> "video/mp4"
            path.endsWith(".mkv") -> "video/x-matroska"
            path.endsWith(".webm") -> "video/webm"
            path.endsWith(".mp3") -> "audio/mpeg"
            path.endsWith(".m4a") -> "audio/mp4"
            path.endsWith(".flac") -> "audio/flac"
            path.endsWith(".wav") -> "audio/wav"
            path.endsWith(".ogg") || path.endsWith(".oga") -> "audio/ogg"
            path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            else -> "video/mp4"
        }
    }
}
