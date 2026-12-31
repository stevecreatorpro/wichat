package com.wichat.live

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import kotlin.concurrent.thread

class LiveFullException : IOException("That phone is full. Scan the code of someone who is passing it on.")

/** Receives a stream from a [LiveRelay]. [socket] must already be connected. */
class LiveClient(private val cipher: LiveCipher, private val socket: Socket) : Closeable {
    /** Steps between us and the broadcaster's phone (1 = watching straight from it). */
    var depth = 0
        private set

    /**
     * Blocks until the broadcast ends (returns normally) or the connection is lost (throws).
     * [onPacket] gets each packet both sealed, for passing on, and opened, for playing.
     */
    fun run(below: () -> Int, onJoined: () -> Unit, onPacket: (sealed: ByteArray, packet: LivePacket) -> Unit) {
        socket.use {
            socket.tcpNoDelay = true
            socket.soTimeout = 8_000
            val out = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream().buffered(64 * 1024))
            out.write(cipher.hello())
            out.flush()
            val answer = input.readUnsignedByte()
            depth = input.readUnsignedByte() + 1
            if (answer != LiveWire.ACCEPTED) throw LiveFullException()
            onJoined()
            thread(name = "live-report", isDaemon = true) {
                runCatching {
                    while (!socket.isClosed) {
                        out.writeInt(below())
                        out.flush()
                        Thread.sleep(3_000)
                    }
                }
            }
            while (true) {
                val sealed = LiveWire.read(input)
                val packet = cipher.open(sealed) ?: throw IOException("Stream can't be decrypted")
                onPacket(sealed, packet)
                if (packet.type == LiveType.END) return
            }
        }
    }

    override fun close() { runCatching { socket.close() } }
}
