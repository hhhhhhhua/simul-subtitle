package io.github.korenkrita.simulsub

import io.github.korenkrita.simulsub.dlna.DlnaNet
import okhttp3.OkHttpClient
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * The HTTP client for cast media (the player's data source and the subtitle preprocessor): a system VPN's HTTP proxy
 * answers 502 for LAN addresses (the phone's own network, a NAS, a PC on the same Wi-Fi). ONLY LAN / loopback hosts
 * bypass the proxy; anything else follows the system default like every other request.
 */
object LanHttp {
    fun client(readTimeoutSec: Long = 20): OkHttpClient {
        val systemProxy = ProxySelector.getDefault()
        val selector = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> =
                if (DlnaNet.isLanHost(uri.host.orEmpty())) listOf(Proxy.NO_PROXY)
                else runCatching { systemProxy?.select(uri) }.getOrNull() ?: listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, e: java.io.IOException) {
                runCatching { systemProxy?.connectFailed(uri, sa, e) }
            }
        }
        return OkHttpClient.Builder()
            .proxySelector(selector)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .build()
    }
}
