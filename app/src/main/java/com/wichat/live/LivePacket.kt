package com.wichat.live

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class LiveType {
    /** Broadcast title; also the keep-alive when nothing else is sent. */
    INFO, VIDEO_CONFIG, AUDIO_CONFIG, VIDEO, AUDIO,
    /** The broadcaster ended the stream. */
    END,
}

class LivePacket(val type: LiveType, val key: Boolean, val ptsUs: Long, val payload: ByteArray)

/**
 * Encrypts stream packets with the key from the QR code (AES-256-GCM). The short header stays
 * readable so relaying phones can pick key frames, but it is authenticated with the rest.
 *
 * Layout: type(1) flags(1) pts(8) nonce(12) ciphertext+tag.
 */
class LiveCipher(private val key: ByteArray) {
    init { require(key.size == KEY_BYTES) { "Bad stream key" } }

    private val random = SecureRandom()
    // Only the broadcaster seals packets, and each broadcast has a fresh key, so a random salt plus
    // a counter never repeats a nonce.
    private val salt = ByteArray(4).also(random::nextBytes)
    private val counter = AtomicLong()
    private val streamKey = SecretKeySpec(key, "AES")
    private val helloKey = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(key + "wichat-live-hello".encodeToByteArray()), "AES")

    fun seal(packet: LivePacket): ByteArray {
        val header = ByteBuffer.allocate(HEADER).put(packet.type.ordinal.toByte()).put(if (packet.key) 1 else 0).putLong(packet.ptsUs).array()
        val nonce = ByteBuffer.allocate(NONCE).put(salt).putLong(counter.getAndIncrement()).array()
        val sealed = cipher(Cipher.ENCRYPT_MODE, streamKey, nonce).run { updateAAD(header); doFinal(packet.payload) }
        return header + nonce + sealed
    }

    /** Null if it was damaged, forged, or made with another key. */
    fun open(bytes: ByteArray): LivePacket? {
        if (bytes.size < HEADER + NONCE + TAG) return null
        val type = typeOf(bytes) ?: return null
        return try {
            val plain = cipher(Cipher.DECRYPT_MODE, streamKey, bytes.copyOfRange(HEADER, HEADER + NONCE)).run {
                updateAAD(bytes, 0, HEADER)
                doFinal(bytes, HEADER + NONCE, bytes.size - HEADER - NONCE)
            }
            LivePacket(type, isKey(bytes), ByteBuffer.wrap(bytes, 2, 8).long, plain)
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    /** Proves a viewer scanned the code, without sending the key. */
    fun hello(): ByteArray {
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, helloKey, nonce).doFinal(HELLO)
    }

    fun checkHello(bytes: ByteArray): Boolean = try {
        bytes.size == HELLO_BYTES &&
            cipher(Cipher.DECRYPT_MODE, helloKey, bytes.copyOf(NONCE)).doFinal(bytes, NONCE, bytes.size - NONCE).contentEquals(HELLO)
    } catch (e: GeneralSecurityException) {
        false
    }

    private fun cipher(mode: Int, k: SecretKeySpec, nonce: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, k, GCMParameterSpec(TAG * 8, nonce)) }

    companion object {
        const val KEY_BYTES = 32
        private const val HEADER = 10
        private const val NONCE = 12
        private const val TAG = 16
        private val HELLO = "WICHATLIVE1".encodeToByteArray()
        val HELLO_BYTES = NONCE + HELLO.size + TAG

        fun newKey() = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        fun typeOf(bytes: ByteArray): LiveType? = bytes.firstOrNull()?.let { LiveType.entries.getOrNull(it.toInt()) }
        fun isKey(bytes: ByteArray) = bytes.size > 1 && bytes[1].toInt() == 1
    }
}

/** Length-prefixed packets over TCP. */
internal object LiveWire {
    const val MAX_PACKET = 2 * 1024 * 1024
    const val ACCEPTED = 1
    const val FULL = 2

    fun write(out: DataOutputStream, bytes: ByteArray) {
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    fun read(input: DataInputStream): ByteArray {
        val size = input.readInt()
        if (size !in 1..MAX_PACKET) throw IOException("Bad packet size $size")
        return ByteArray(size).also(input::readFully)
    }
}
