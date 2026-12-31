package com.wichat.live

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.view.Surface
import com.wichat.data.prefs.AccountStore
import com.wichat.transport.MeshTransport
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

enum class LiveMode { IDLE, STARTING, BROADCASTING, JOINING, WATCHING, ENDED }

data class LiveState(
    val mode: LiveMode = LiveMode.IDLE,
    val title: String = "",
    /** Something to tell the person: what went wrong, or that we are reconnecting. */
    val notice: String? = null,
    /** The code others scan to watch through this phone. */
    val ticket: String? = null,
    val hotspotName: String = "",
    val hotspotPassword: String = "",
    val direct: Int = 0,
    val audience: Int = 0,
    val depth: Int = 0,
    val canPassOn: Boolean = false,
    val startingToPassOn: Boolean = false,
    val muted: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val rotation: Int = 0,
    /** Changes whenever the picture was set up again and needs its surface back. */
    val videoEpoch: Int = 0,
) {
    val active get() = mode != LiveMode.IDLE && mode != LiveMode.ENDED
}

/**
 * Phone-only live video: no internet, router or server. The broadcaster's phone opens a hotspot
 * and sends the stream to the phones on it; any of them can open a hotspot of its own and pass
 * the stream on.
 */
@Singleton
class LiveController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accounts: AccountStore,
    private val mesh: MeshTransport,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state.asStateFlow()

    private var job: Job? = null
    @Volatile private var passing: Job? = null
    @Volatile private var capture: LiveCapture? = null
    @Volatile private var player: LivePlayer? = null
    @Volatile private var relay: LiveRelay? = null
    @Volatile private var surface: Surface? = null
    @Volatile private var client: LiveClient? = null
    @Volatile private var ticket: LiveTicket? = null
    @Volatile private var hotspot: LiveHotspot? = null
    @Volatile private var ending = false
    /** Last settings packets, for a relay that starts in the middle of the stream. */
    private val setup = LinkedHashMap<LiveType, ByteArray>()

    fun broadcast(title: String, quality: LiveQuality, front: Boolean) = launch(LiveMode.STARTING, LiveService.Role.BROADCAST) {
        val name = title.trim().take(60).ifEmpty { "@${accounts.current?.userId ?: "someone"} is live" }
        _state.update { it.copy(title = name) }
        val key = LiveCipher.newKey()
        val cipher = LiveCipher(key)
        val out = LiveRelay(cipher, depth = 0, onAudience = ::audienceChanged)
        relay = out
        out.start()
        openHotspot(name, key, out)
        val control = BitrateControl(quality.bitrate)
        val camera = LiveCapture(
            context, quality,
            emit = { if (!ending) out.publish(cipher.seal(it)) },
            onSize = ::pictureChanged,
            onError = { m -> _state.update { it.copy(notice = m) } },
        )
        capture = camera
        camera.start(front)
        _state.update { it.copy(mode = LiveMode.BROADCASTING) }
        try {
            while (true) {
                out.publish(cipher.seal(LivePacket(LiveType.INFO, false, 0, name.encodeToByteArray())))
                control.update(out.takeCongestion())?.let(camera::setBitrate)
                delay(2_000)
            }
        } finally {
            ending = true
            camera.stop()
            out.publish(cipher.seal(LivePacket(LiveType.END, false, 0, ByteArray(0))))
            out.finish()
        }
    }

    fun watch(scanned: LiveTicket) = launch(LiveMode.JOINING, LiveService.Role.WATCH) {
        ticket = scanned
        _state.update { it.copy(title = scanned.title) }
        val cipher = LiveCipher(scanned.key)
        val joiner = LiveJoiner(context)
        val screen = LivePlayer(::pictureChanged)
        player = screen
        screen.setSurface(surface)
        try {
            joiner.joinNetwork(scanned)
            var everJoined = false
            var lostAt = 0L
            while (true) {
                try {
                    val c = LiveClient(cipher, joiner.connect(scanned))
                    client = c
                    c.run(
                        below = { relay?.audience ?: 0 },
                        onJoined = {
                            everJoined = true
                            lostAt = 0
                            screen.reconnected()
                            _state.update {
                                it.copy(mode = LiveMode.WATCHING, notice = null, depth = c.depth,
                                    canPassOn = c.depth < LiveRelay.MAX_DEPTH && LiveHotspot(context).canShareWhileWatching)
                            }
                        },
                    ) { sealed, packet -> received(sealed, packet, screen) }
                    // The broadcaster ended it.
                    relay?.finish()
                    _state.update { it.copy(notice = "The broadcast has ended.") }
                    return@launch
                } catch (e: IOException) {
                    if (!currentlyRunning() || e is LiveFullException) throw e
                    if (!everJoined) throw IOException("Couldn't open the broadcast. The code may be out of date: ask for it again.", e)
                    val now = System.currentTimeMillis()
                    if (lostAt == 0L) lostAt = now
                    if (now - lostAt > GIVE_UP_MS) throw IOException("Lost the broadcast. Move closer and scan the code again.", e)
                    _state.update { it.copy(notice = "Weak signal. Reconnecting…") }
                    delay(1_000)
                }
            }
        } finally {
            client?.close()
            client = null
            screen.stop()
            joiner.leave()
        }
    }

    /** A viewer opens their own hotspot so more people can watch. */
    fun passOn() {
        val t = ticket ?: return
        if (_state.value.mode != LiveMode.WATCHING || relay != null) return
        _state.update { it.copy(startingToPassOn = true, notice = null) }
        // Belongs to this viewing: ended together with it, even while the hotspot is still starting.
        passing = scope.launch {
            val out = LiveRelay(LiveCipher(t.key), depth = _state.value.depth, onAudience = ::audienceChanged)
            try {
                out.start()
                openHotspot(t.title, t.key, out)
                synchronized(setup) {
                    setup.values.forEach(out::publish)
                    relay = out
                }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't pass the stream on", e)
                out.close()
                hotspot?.stop()
                hotspot = null
                if (e is CancellationException) throw e
                _state.update { it.copy(notice = e.message ?: "Couldn't open a hotspot on this phone.") }
            }
            _state.update { it.copy(startingToPassOn = false) }
        }
    }

    fun stop() {
        job?.cancel()
        client?.close() // it may be waiting for the next packet
    }

    /** Back to the start after reading how it ended. */
    fun dismiss() = _state.update { if (it.active) it else LiveState() }
    fun clearNotice() = _state.update { it.copy(notice = null) }

    fun flipCamera() { capture?.flip(); clearNotice() }

    fun setMuted(muted: Boolean) {
        capture?.muted = muted
        _state.update { it.copy(muted = muted) }
    }

    fun showOn(value: Surface) {
        surface = value
        capture?.setPreview(value)
        player?.setSurface(value)
    }

    /** Ignored when a newer surface has already taken over. */
    fun surfaceGone(value: Surface) {
        if (surface !== value) return
        surface = null
        capture?.setPreview(null)
        player?.setSurface(null)
    }

    private fun received(sealed: ByteArray, packet: LivePacket, screen: LivePlayer) {
        synchronized(setup) {
            if (packet.type == LiveType.INFO || packet.type == LiveType.VIDEO_CONFIG || packet.type == LiveType.AUDIO_CONFIG) setup[packet.type] = sealed
            relay?.publish(sealed)
        }
        if (packet.type == LiveType.INFO) _state.update { it.copy(title = packet.payload.decodeToString().take(60)) }
        else screen.offer(packet)
    }

    private suspend fun openHotspot(title: String, key: ByteArray, out: LiveRelay) {
        val spot = LiveHotspot(context)
        hotspot = spot
        val info = spot.start(onLost = {
            _state.update { it.copy(ticket = null, notice = "Your hotspot was turned off, so nobody new can join. End this and start again.") }
        })
        val code = LiveTicket(title, info.ssid, info.password, info.wpa3, info.hosts, out.port, key)
        _state.update { it.copy(ticket = code.encode(), hotspotName = info.ssid, hotspotPassword = info.password) }
    }

    private fun audienceChanged() {
        val r = relay ?: return
        _state.update { it.copy(direct = r.direct, audience = r.audience) }
    }

    private fun pictureChanged(width: Int, height: Int, rotation: Int) =
        _state.update { it.copy(width = width, height = height, rotation = rotation, videoEpoch = it.videoEpoch + 1) }

    private fun currentlyRunning() = job?.isActive == true

    private fun launch(mode: LiveMode, role: LiveService.Role, block: suspend CoroutineScope.() -> Unit) {
        if (_state.value.active) return
        _state.value = LiveState(mode = mode)
        ending = false
        val started = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val locks = holdAwake()
            var problem: String? = null
            try {
                LiveService.start(context, role)
                // Nearby chat uses the same radio and would make the picture stutter.
                mesh.stop()
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Live ended", e)
                if (isActive) problem = e.message ?: "Something went wrong."
            } finally {
                withContext(NonCancellable) {
                    passing?.cancelAndJoin(); passing = null
                    relay?.close(); relay = null
                    hotspot?.stop(); hotspot = null
                    capture = null; player = null; ticket = null
                    synchronized(setup) { setup.clear() }
                    runCatching { mesh.start() }
                    locks()
                    val last = _state.value
                    val text = problem ?: last.notice?.takeIf { mode == LiveMode.JOINING && isActive }
                    _state.value = if (text != null) LiveState(mode = LiveMode.ENDED, title = last.title, notice = text) else LiveState()
                }
            }
        }
        job = started
        started.start()
    }

    @Suppress("DEPRECATION")
    private fun holdAwake(): () -> Unit {
        val cpu = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wichat:live")
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java).createWifiLock(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wichat:live")
        cpu.acquire(6 * 60 * 60_000L)
        wifi.acquire()
        return {
            runCatching { if (cpu.isHeld) cpu.release() }
            runCatching { if (wifi.isHeld) wifi.release() }
        }
    }

    private companion object {
        const val TAG = "LiveController"
        const val GIVE_UP_MS = 30_000L
    }
}
