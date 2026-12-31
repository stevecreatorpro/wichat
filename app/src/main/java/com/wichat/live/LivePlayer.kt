package com.wichat.live

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Plays the packets of a stream, keeping sound and picture together. */
class LivePlayer(private val onSize: (width: Int, height: Int, rotation: Int) -> Unit) {
    private class Item(val packet: LivePacket, val playAtUs: Long)

    private val clock = PlaybackClock()
    private val video = LinkedBlockingQueue<Item>(400)
    private val audio = LinkedBlockingQueue<Item>(400)
    @Volatile private var surface: Surface? = null
    @Volatile private var running = true

    init {
        thread(name = "live-play-video") { guarded("video", ::playVideo) }
        thread(name = "live-play-audio") { guarded("audio", ::playAudio) }
    }

    /** Null while the screen isn't showing: sound keeps playing. */
    fun setSurface(value: Surface?) { surface = value }

    fun offer(packet: LivePacket) {
        when (packet.type) {
            LiveType.VIDEO_CONFIG -> video.offer(Item(packet, 0))
            LiveType.AUDIO_CONFIG -> audio.offer(Item(packet, 0))
            LiveType.VIDEO -> video.offer(Item(packet, clock.arrive(packet.ptsUs, nowUs())))
            LiveType.AUDIO -> audio.offer(Item(packet, clock.arrive(packet.ptsUs, nowUs())))
            else -> Unit
        }
    }

    fun reconnected() = clock.reset()

    fun stop() { running = false }

    private fun nowUs() = System.nanoTime() / 1000

    /** A codec hiccup restarts that half of the player instead of ending the broadcast. */
    private fun guarded(what: String, play: () -> Unit) {
        while (running) {
            try {
                play()
            } catch (e: Exception) {
                Log.w("LivePlayer", "$what decoder restarted", e)
                Thread.sleep(300)
            }
        }
    }

    private var videoConfig: ByteArray? = null

    private fun playVideo() {
        var codec: MediaCodec? = null
        var shownOn: Surface? = null
        var needsKey = true
        val due = HashMap<Long, Long>()
        val info = MediaCodec.BufferInfo()
        fun drop() {
            codec?.let { runCatching { it.stop() }; it.release() }
            codec = null
            due.clear()
            needsKey = true
        }
        fun drain() {
            val c = codec ?: return
            while (true) {
                val index = c.dequeueOutputBuffer(info, 0)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (index < 0) continue
                val at = due.remove(info.presentationTimeUs) ?: nowUs()
                if (nowUs() - at > 200_000) c.releaseOutputBuffer(index, false) // too late to matter
                else c.releaseOutputBuffer(index, at * 1000)
            }
        }
        try {
            while (running) {
                val target = surface
                if (target !== shownOn) { drop(); shownOn = target }
                drain()
                val item = video.poll(10, TimeUnit.MILLISECONDS) ?: continue
                val p = item.packet
                if (p.type == LiveType.VIDEO_CONFIG) {
                    videoConfig = p.payload
                    val b = ByteBuffer.wrap(p.payload)
                    onSize(b.int, b.int, b.int)
                    drop()
                    continue
                }
                if (target == null || !target.isValid) { needsKey = true; continue }
                if (needsKey && !p.key) continue
                val c = codec ?: run {
                    val config = videoConfig ?: return@run null
                    val b = ByteBuffer.wrap(config)
                    val w = b.int; val h = b.int; val rotation = b.int
                    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(config, 12, config.size - 12).slice())
                        setInteger(MediaFormat.KEY_ROTATION, rotation)
                    }
                    MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                        codec = it
                        it.configure(format, target, null, 0)
                        it.start()
                    }
                } ?: continue
                var index = c.dequeueInputBuffer(10_000)
                var tries = 0
                while (index < 0 && tries++ < 30 && running) { drain(); index = c.dequeueInputBuffer(10_000) }
                if (index < 0) { needsKey = true; continue }
                val buffer = c.getInputBuffer(index)!!
                if (p.payload.size > buffer.capacity()) { c.queueInputBuffer(index, 0, 0, 0, 0); needsKey = true; continue }
                buffer.clear()
                buffer.put(p.payload)
                due[p.ptsUs] = item.playAtUs
                if (due.size > 200) due.clear()
                c.queueInputBuffer(index, 0, p.payload.size, p.ptsUs, 0)
                needsKey = false
            }
        } finally {
            drop()
        }
    }

    private var audioConfig: ByteArray? = null

    private fun playAudio() {
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        val due = HashMap<Long, Long>()
        val info = MediaCodec.BufferInfo()
        fun drop() {
            codec?.let { runCatching { it.stop() }; it.release() }
            track?.let { runCatching { it.stop() }; it.release() }
            codec = null; track = null
            due.clear()
        }
        try {
            while (running) {
                val item = audio.poll(20, TimeUnit.MILLISECONDS)
                if (item != null && item.packet.type == LiveType.AUDIO_CONFIG) { audioConfig = item.packet.payload; drop() }
                val c = codec ?: run {
                    val config = audioConfig ?: return@run null
                    val rate = ByteBuffer.wrap(config).int
                    track = AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), rate / 5))
                        .build().also { it.play() }
                    MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                        codec = it
                        it.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
                            setByteBuffer("csd-0", ByteBuffer.wrap(config, 4, config.size - 4).slice())
                        }, null, null, 0)
                        it.start()
                    }
                } ?: continue
                if (item != null && item.packet.type == LiveType.AUDIO) {
                    val index = c.dequeueInputBuffer(20_000)
                    if (index >= 0) {
                        val p = item.packet
                        c.getInputBuffer(index)!!.apply { clear(); put(p.payload) }
                        due[p.ptsUs] = item.playAtUs
                        if (due.size > 200) due.clear()
                        c.queueInputBuffer(index, 0, p.payload.size, p.ptsUs, 0)
                    }
                }
                while (true) {
                    val index = c.dequeueOutputBuffer(info, 0)
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (index < 0) continue
                    val at = due.remove(info.presentationTimeUs) ?: nowUs()
                    val wait = at - nowUs()
                    if (wait > -150_000 && info.size > 0) {
                        // The speaker buffer holds 100 ms, so hand sound over that much early.
                        if (wait > 105_000) Thread.sleep(minOf(wait / 1000 - 100, 500))
                        track?.write(c.getOutputBuffer(index)!!, info.size, AudioTrack.WRITE_BLOCKING)
                    }
                    c.releaseOutputBuffer(index, false)
                }
            }
        } finally {
            drop()
        }
    }
}
