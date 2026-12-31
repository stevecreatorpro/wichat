package com.wichat.live

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Sends a live stream to the phones on this phone's hotspot. The broadcaster runs one, and so does
 * every viewer who chose to pass the stream on, which makes a tree of phones.
 *
 * Every viewer has their own queue: a phone with a weak signal skips ahead to the next key frame
 * instead of slowing down the others or falling further and further behind.
 */
class LiveRelay(
    private val cipher: LiveCipher,
    /** 0 on the broadcaster, 1 on a viewer passing it on, ... */
    val depth: Int,
    private val maxViewers: Int = MAX_VIEWERS,
    private val maxQueueBytes: Int = MAX_QUEUE_BYTES,
    private val onAudience: () -> Unit = {},
) {
    private val server = ServerSocket(0)
    private val viewers = CopyOnWriteArrayList<Viewer>()
    private val lock = Any()
    /** Latest INFO and codec settings, which someone joining halfway needs first. */
    private val setup = LinkedHashMap<LiveType, ByteArray>()
    @Volatile private var closed = false

    val port: Int get() = server.localPort
    /** Phones connected straight to this one. */
    val direct: Int get() = viewers.size
    /** Everyone watching through this phone, including through the phones below it. */
    val audience: Int get() = viewers.sumOf { 1 + it.below }

    fun start() {
        thread(name = "live-accept", isDaemon = true) {
            while (!closed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(name = "live-viewer", isDaemon = true) { serve(socket) }
            }
        }
        thread(name = "live-watchdog", isDaemon = true) {
            while (!closed) {
                Thread.sleep(2_000)
                viewers.filter { it.stuck() }.forEach { it.close() }
            }
        }
    }

    /** Queues an already sealed packet for everyone. Never blocks. */
    fun publish(sealed: ByteArray) {
        val type = LiveCipher.typeOf(sealed) ?: return
        synchronized(lock) {
            if (type in SETUP) setup[type] = sealed
            viewers.forEach { it.offer(type, sealed) }
        }
    }

    /** Share of direct viewers (0..1) that had to skip video since the last call. */
    fun takeCongestion(): Double {
        val now = viewers.toList()
        return if (now.isEmpty()) 0.0 else now.count { it.takeSkipped() }.toDouble() / now.size
    }

    fun close() {
        closed = true
        runCatching { server.close() }
        viewers.forEach { it.close() }
    }

    /** Lets the last packets (END) go out before closing. */
    fun finish() {
        val deadline = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < deadline && viewers.any { it.busy() }) Thread.sleep(20)
        close()
    }

    private fun serve(socket: Socket) {
        var viewer: Viewer? = null
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 128 * 1024
            socket.soTimeout = HELLO_TIMEOUT_MS
            val input = DataInputStream(socket.getInputStream().buffered())
            val hello = ByteArray(LiveCipher.HELLO_BYTES).also(input::readFully)
            if (!cipher.checkHello(hello)) return
            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
            val joined = synchronized(lock) {
                if (closed || viewers.size >= maxViewers) null
                else Viewer(socket, out).also { v ->
                    setup.values.forEach { v.offer(LiveCipher.typeOf(it)!!, it) }
                    viewers += v
                }
            }
            out.writeByte(if (joined != null) LiveWire.ACCEPTED else LiveWire.FULL)
            out.writeByte(depth)
            out.flush()
            if (joined == null) return
            viewer = joined
            joined.startWriting()
            onAudience()
            // Viewers report how many people watch through them; silence means they are gone.
            socket.soTimeout = READ_TIMEOUT_MS
            while (!closed) {
                joined.below = input.readInt().coerceIn(0, 10_000)
                onAudience()
            }
        } catch (_: Exception) {
            // Out of range or left.
        } finally {
            runCatching { socket.close() }
            viewer?.let {
                it.close()
                viewers -= it
                onAudience()
            }
        }
    }

    private inner class Viewer(private val socket: Socket, private val out: DataOutputStream) {
        @Volatile var below = 0
        private val queue = ArrayDeque<Pair<LiveType, ByteArray>>()
        private val monitor = Object()
        private var queuedBytes = 0
        private var needsKey = true
        private var skipped = false
        private var writing = false
        private var gone = false
        @Volatile private var writeStarted = 0L

        fun offer(type: LiveType, bytes: ByteArray) = synchronized(monitor) {
            if (gone) return
            if (type == LiveType.VIDEO_CONFIG) needsKey = true
            if (type == LiveType.VIDEO) {
                if (LiveCipher.isKey(bytes)) needsKey = false else if (needsKey) return
            }
            if (queuedBytes + bytes.size > maxQueueBytes) {
                // Too slow: throw away what is waiting and pick up again at a key frame.
                skipped = true
                queue.removeAll { it.first == LiveType.VIDEO || it.first == LiveType.AUDIO }
                queuedBytes = queue.sumOf { it.second.size }
                if (type == LiveType.VIDEO && !LiveCipher.isKey(bytes)) { needsKey = true; return }
                if (type != LiveType.VIDEO) needsKey = true
            }
            queue.addLast(type to bytes)
            queuedBytes += bytes.size
            monitor.notifyAll()
        }

        fun startWriting() {
            thread(name = "live-writer", isDaemon = true) {
                try {
                    while (true) {
                        val next = synchronized(monitor) {
                            writing = false
                            while (queue.isEmpty() && !gone) {
                                writeStarted = 0
                                monitor.wait()
                            }
                            if (gone) return@thread
                            writing = true
                            queue.removeFirst().second.also { queuedBytes -= it.size }
                        }
                        writeStarted = System.nanoTime()
                        LiveWire.write(out, next)
                        out.flush()
                    }
                } catch (_: Exception) {
                    close()
                }
            }
        }

        fun busy() = synchronized(monitor) { !gone && (writing || queue.isNotEmpty()) }
        fun stuck() = writeStarted.let { it != 0L && System.nanoTime() - it > STUCK_NS }
        fun takeSkipped() = synchronized(monitor) { skipped.also { skipped = false } }

        fun close() {
            synchronized(monitor) { gone = true; monitor.notifyAll() }
            runCatching { socket.close() }
        }
    }

    companion object {
        /** Phones usually refuse more than 8-10 on their hotspot anyway. */
        const val MAX_VIEWERS = 16
        /** About three seconds of 720p. */
        const val MAX_QUEUE_BYTES = 512 * 1024
        /** Broadcaster, then up to three phones passing it on. */
        const val MAX_DEPTH = 3
        private const val HELLO_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 12_000
        private const val STUCK_NS = 8_000_000_000L
        private val SETUP = setOf(LiveType.INFO, LiveType.VIDEO_CONFIG, LiveType.AUDIO_CONFIG)
    }
}
