package com.wichat.live

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

/** Everything a phone needs to join a broadcast; shown as a QR code by whoever is sharing it. */
class LiveTicket(
    val title: String,
    val ssid: String,
    val password: String,
    val wpa3: Boolean,
    /** Addresses the sharing phone may have on its own hotspot. */
    val hosts: List<String>,
    val port: Int,
    val key: ByteArray,
) {
    fun encode(): String = PREFIX + listOf(
        "t" to title, "s" to ssid, "p" to password, "w" to if (wpa3) "3" else "2",
        "h" to hosts.joinToString(","), "o" to port.toString(),
        "k" to Base64.getUrlEncoder().withoutPadding().encodeToString(key),
    ).joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }

    companion object {
        private const val PREFIX = "wichat://live?"
        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        /** Null for anything that isn't a WiChat live code. */
        fun parse(text: String): LiveTicket? = runCatching {
            val raw = text.trim()
            if (!raw.startsWith(PREFIX)) return null
            val f = raw.removePrefix(PREFIX).split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            }
            val hosts = f.getValue("h").split(',').filter { h -> IPV4.matches(h) && h.split('.').all { it.toInt() <= 255 } }.take(6)
            val key = Base64.getUrlDecoder().decode(f.getValue("k"))
            val port = f.getValue("o").toInt()
            if (key.size != LiveCipher.KEY_BYTES || port !in 1..65535 || f.getValue("s").isEmpty()) return null
            LiveTicket(f["t"].orEmpty().take(60), f.getValue("s"), f["p"].orEmpty(), f["w"] == "3", hosts, port, key)
        }.getOrNull()
    }
}
