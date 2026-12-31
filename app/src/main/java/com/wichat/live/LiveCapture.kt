package com.wichat.live

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlin.math.abs

/** Camera and microphone, compressed to H.264 and AAC. [emit] is called from background threads. */
class LiveCapture(
    context: Context,
    private val quality: LiveQuality,
    private val emit: (LivePacket) -> Unit,
    private val onSize: (width: Int, height: Int, rotation: Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val cameras = context.getSystemService(CameraManager::class.java)
    private val worker = HandlerThread("live-camera").apply { start() }
    private val handler = Handler(worker.looper)

    // Everything below is only touched on [handler].
    private var front = false
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderInput: Surface? = null
    private var preview: Surface? = null
    private var bitrate = quality.bitrate
    @Volatile private var generation = 0
    private var released = false

    @Volatile private var audioRunning = false
    @Volatile var muted = false

    fun start(frontCamera: Boolean) {
        startAudio()
        handler.post { front = frontCamera; open() }
    }

    fun flip() { handler.post { front = !front; preview = null; closeVideo(); open() } }

    /** Null while the app is in the background; the broadcast carries on. */
    fun setPreview(surface: Surface?) {
        handler.post {
            if (preview === surface || released) return@post
            preview = surface
            configureSession()
        }
    }

    fun setBitrate(value: Int) {
        handler.post {
            bitrate = value
            runCatching { encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, value) }) }
        }
    }

    fun stop() {
        audioRunning = false
        handler.post {
            released = true
            closeVideo()
            handler.postDelayed({ worker.quitSafely() }, 800) // after the encoder surface is released
        }
    }

    @SuppressLint("MissingPermission") // Asked for by the live screen before starting.
    private fun open() {
        if (released) return
        val mine = ++generation
        try {
            val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val ids = cameras.cameraIdList
            val id = ids.firstOrNull { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing }
                ?: ids.firstOrNull() ?: return onError("This phone has no camera WiChat can use.")
            val info = cameras.getCameraCharacteristics(id)
            val size = pickSize(info)
            val rotation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            startEncoder(size, rotation, mine)
            onSize(size.width, size.height, rotation)
            cameras.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (mine != generation || released) return device.close()
                    camera = device
                    configureSession()
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (mine == generation && !released) onError("Another app took over the camera. Tap the flip button to get it back.")
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (mine == generation && !released) this@LiveCapture.onError("The camera stopped (error $error). Tap the flip button to restart it.")
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't open the camera", e)
            onError("Couldn't start the camera. Close other camera apps and try again.")
        }
    }

    /** The size both the camera and the preview can do that is closest to the chosen quality. */
    private fun pickSize(info: CameraCharacteristics): Size {
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val codec = map?.getOutputSizes(MediaCodec::class.java).orEmpty().toSet()
        val both = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty().filter { it in codec }
        val want = quality.width * quality.height
        return both.filter { it.width >= it.height && it.width % 16 == 0 }
            .minByOrNull { abs(it.width * it.height - want) + if (it.width * quality.height == it.height * quality.width) 0 else want / 10 }
            ?: Size(640, 480)
    }

    private fun configureSession() {
        val device = camera ?: return
        val input = encoderInput ?: return
        val targets = listOfNotNull(input, preview?.takeIf { it.isValid })
        val mine = generation
        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (mine != generation || released) return
                    session = s
                    runCatching {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            targets.forEach(::addTarget)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            fpsRange(device.id)?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                        }
                        s.setRepeatingRequest(request.build(), null, handler)
                    }.onFailure { Log.w(TAG, "Couldn't start frames", it) }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (mine == generation && !released) onError("This phone's camera can't do that quality. Try a lower one.")
                }
            }, handler)
        } catch (e: Exception) {
            // The preview may have gone away just now; setPreview() configures again.
            Log.w(TAG, "Camera session failed", e)
        }
    }

    private fun fpsRange(id: String): Range<Int>? =
        cameras.getCameraCharacteristics(id).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.filter { it.upper in FPS..30 }?.minByOrNull { it.upper * 100 + abs(it.lower - 15) }

    private fun startEncoder(size: Size, rotation: Int, mine: Int) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            // A key frame every second, so people joining or catching up wait at most that long.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoderInput = codec.createInputSurface()
        codec.start()
        encoder = codec
        thread(name = "live-video-out") {
            val info = MediaCodec.BufferInfo()
            var offset: Long? = null
            try {
                while (mine == generation) {
                    val index = codec.dequeueOutputBuffer(info, 100_000)
                    if (index < 0) continue
                    val data = codec.getOutputBuffer(index)!!.run {
                        position(info.offset); limit(info.offset + info.size)
                        ByteArray(info.size).also(::get)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        val config = ByteBuffer.allocate(12 + data.size).putInt(size.width).putInt(size.height).putInt(rotation).put(data).array()
                        emit(LivePacket(LiveType.VIDEO_CONFIG, false, 0, config))
                    } else if (data.isNotEmpty()) {
                        // Some cameras count time from boot, others not: put everything on one clock.
                        val now = System.nanoTime() / 1000
                        val shift = offset ?: (now - info.presentationTimeUs).let { if (abs(it) > 1_000_000) it else 0 }.also { offset = it }
                        emit(LivePacket(LiveType.VIDEO, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, info.presentationTimeUs + shift, data))
                    }
                }
            } catch (e: IllegalStateException) {
                if (mine == generation) onError("The video encoder stopped. Tap the flip button to restart it.")
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
        }
    }

    private fun closeVideo() {
        generation++ // the encoder thread sees this and releases the encoder
        runCatching { session?.close() }
        runCatching { camera?.close() }
        encoderInput?.let { surface -> handler.postDelayed({ surface.release() }, 500) }
        session = null; camera = null; encoder = null; encoderInput = null
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        audioRunning = true
        thread(name = "live-audio") {
            var mic: AudioRecord? = null
            var codec: MediaCodec? = null
            try {
                val channel = AudioFormat.CHANNEL_IN_MONO
                val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, AudioFormat.ENCODING_PCM_16BIT)
                val record = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE, channel, AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, 8_192))
                mic = record
                check(record.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 48_000)
                }
                val aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                codec = aac
                aac.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                aac.start()
                record.startRecording()
                val pcm = ByteArray(2_048)
                val info = MediaCodec.BufferInfo()
                while (audioRunning) {
                    val read = record.read(pcm, 0, pcm.size)
                    if (read < 0) throw IllegalStateException("Microphone error $read")
                    if (muted) pcm.fill(0)
                    val input = aac.dequeueInputBuffer(20_000)
                    if (input >= 0 && read > 0) {
                        aac.getInputBuffer(input)!!.apply { clear(); put(pcm, 0, read) }
                        val pts = System.nanoTime() / 1000 - read / 2 * 1_000_000L / SAMPLE_RATE
                        aac.queueInputBuffer(input, 0, read, pts, 0)
                    }
                    while (true) {
                        val index = aac.dequeueOutputBuffer(info, 0)
                        if (index < 0) break
                        val data = aac.getOutputBuffer(index)!!.run {
                            position(info.offset); limit(info.offset + info.size)
                            ByteArray(info.size).also(::get)
                        }
                        aac.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            emit(LivePacket(LiveType.AUDIO_CONFIG, false, 0, ByteBuffer.allocate(4 + data.size).putInt(SAMPLE_RATE).put(data).array()))
                        } else if (data.isNotEmpty()) {
                            emit(LivePacket(LiveType.AUDIO, false, info.presentationTimeUs, data))
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Sound stopped", e)
                if (audioRunning) onError("The microphone isn't available, so there is no sound.")
            } finally {
                runCatching { mic?.stop() }
                runCatching { mic?.release() }
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
            }
        }
    }

    private companion object {
        const val TAG = "LiveCapture"
        const val FPS = 24
        const val SAMPLE_RATE = 44_100
    }
}
