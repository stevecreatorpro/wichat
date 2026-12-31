package com.wichat.live

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** A Wi-Fi network without internet, created by this phone for people to watch on. */
class LiveHotspot(private val context: Context) {
    class Info(val ssid: String, val password: String, val wpa3: Boolean, val hosts: List<String>)

    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    /** Can this phone stay on someone's hotspot and run its own at the same time? */
    val canShareWhileWatching: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wifi.isStaApConcurrencySupported

    @SuppressLint("MissingPermission") // The live screen asks for it before anything starts.
    suspend fun start(onLost: () -> Unit): Info {
        val before = addresses()
        val started = CompletableDeferred<WifiManager.LocalOnlyHotspotReservation>()
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                if (!started.complete(r)) r.close()
            }
            override fun onStopped() = onLost()
            override fun onFailed(reason: Int) {
                started.completeExceptionally(IOException(
                    when (reason) {
                        ERROR_INCOMPATIBLE_MODE -> "Turn off your phone's own hotspot or tethering first, then try again."
                        ERROR_TETHERING_DISALLOWED -> "This phone doesn't allow apps to create a hotspot."
                        else -> "Couldn't create the hotspot. Turn on Wi-Fi and Location, then try again."
                    }
                ))
            }
        }
        try {
            wifi.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
        } catch (e: SecurityException) {
            throw IOException("WiChat needs the Nearby devices and Location permissions to create a hotspot.", e)
        } catch (e: IllegalStateException) {
            throw IOException("The hotspot is still busy. Wait a few seconds and try again.", e)
        }
        val r = try {
            withTimeoutOrNull(20_000) { started.await() }
        } finally {
            // Gave up or cancelled: a hotspot that still comes up later closes itself (see onStarted).
            started.cancel()
        } ?: throw IOException("The hotspot didn't start. Turn Wi-Fi off and on, then try again.")
        reservation = r
        // The hotspot's own address shows up a moment later.
        var hosts = emptyList<String>()
        for (i in 0 until 30) {
            hosts = addresses() - before.toSet()
            if (hosts.isNotEmpty()) break
            delay(100)
        }
        if (hosts.isEmpty()) hosts = addresses()
        val (ssid, password, wpa3) = credentials(r)
        return Info(ssid, password, wpa3, hosts)
    }

    fun stop() {
        runCatching { reservation?.close() }
        reservation = null
    }

    @Suppress("DEPRECATION")
    private fun credentials(r: WifiManager.LocalOnlyHotspotReservation): Triple<String, String, Boolean> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val c = r.softApConfiguration
            return Triple(c.ssid.orEmpty(), c.passphrase.orEmpty(), c.securityType == SoftApConfiguration.SECURITY_TYPE_WPA3_SAE)
        }
        val c = r.wifiConfiguration ?: throw IOException("This phone didn't share its hotspot name.")
        return Triple(c.SSID.trim('"'), c.preSharedKey.orEmpty().trim('"'), false)
    }

    private fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())
}

/** Gets this phone onto the hotspot from a scanned code, and opens a connection to the stream. */
class LiveJoiner(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var network: Network? = null
    @Volatile private var links: LinkProperties? = null

    /** Android shows its own "connect to this network?" question the first time. */
    suspend fun joinNetwork(ticket: LiveTicket) {
        // Already there (joined by hand, or everybody is on the same router)?
        if (runCatching { connect(ticket, 1_200) }.onSuccess { it.close() }.isSuccess) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IOException("On this phone, first join the Wi-Fi \"${ticket.ssid}\" in Settings (password ${ticket.password}), then scan again.")
        }
        leave()
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ticket.ssid).apply {
            if (ticket.password.isNotEmpty()) if (ticket.wpa3) setWpa3Passphrase(ticket.password) else setWpa2Passphrase(ticket.password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier).build()
        val joined = CompletableDeferred<Unit>()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { network = n }
            override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) {
                network = n
                links = p
                if (p.linkAddresses.any { it.address is Inet4Address }) joined.complete(Unit)
            }
            override fun onUnavailable() {
                joined.completeExceptionally(IOException("Couldn't join that hotspot. It may be full or too far away: move closer, or scan another person's code."))
            }
            override fun onLost(n: Network) { if (network == n) network = null }
        }
        callback = cb
        connectivity.requestNetwork(request, cb, 60_000)
        withTimeoutOrNull(65_000) { joined.await() } ?: throw IOException("Joining the hotspot took too long. Move closer and try again.")
    }

    /** Tries every address the sharing phone may have, on the hotspot network first. */
    fun connect(ticket: LiveTicket, timeoutMs: Int = 3_000): Socket {
        val hosts = buildList {
            links?.let { p ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) p.dhcpServerAddress?.hostAddress?.let(::add)
                p.routes.mapNotNull { it.gateway }.filter { it is Inet4Address && !it.isAnyLocalAddress }.forEach { add(it.hostAddress!!) }
            }
            addAll(ticket.hosts)
        }.distinct()
        val networks = listOfNotNull(network).ifEmpty { wifiNetworks() }
        var last: Exception = IOException("The broadcast can't be reached. Move closer and try again.")
        for (n in networks) for (host in hosts) {
            val socket = n.socketFactory.createSocket()
            try {
                socket.receiveBufferSize = 256 * 1024
                socket.connect(InetSocketAddress(host, ticket.port), timeoutMs)
                return socket
            } catch (e: Exception) {
                runCatching { socket.close() }
                last = e
            }
        }
        throw last
    }

    fun leave() {
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
        network = null
        links = null
    }

    @Suppress("DEPRECATION")
    private fun wifiNetworks() = connectivity.allNetworks.filter {
        connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
}
