package com.fev.cev.ui.screens

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fev.cev.nativecore.NativeCore
import java.nio.ByteBuffer

/**
 * Hardware H.264 playback of the host's low-latency video stream.
 * Native layer reassembles `VideoChunk` access units; this object feeds MediaCodec
 * directly into a TextureView surface and falls back to JPEG polling when inactive.
 */
object VideoStream {
    var active by mutableStateOf(false)
    var width by mutableIntStateOf(0)
    var height by mutableIntStateOf(0)
    var fps by mutableIntStateOf(0)
    var decodedFps by mutableIntStateOf(0)
    var error by mutableStateOf<String?>(null)

    private val lock = Any()
    private var running = false
    private var worker: Thread? = null

    @Volatile
    private var surface: Surface? = null

    fun begin() {
        synchronized(lock) {
            if (running) return
            running = true
            active = true
            error = null
            worker = Thread({ loop() }, "cev-video").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun end() {
        val t: Thread?
        synchronized(lock) {
            running = false
            active = false
            t = worker
            worker = null
        }
        t?.join(300)
    }

    /** Attach (or detach with null) the TextureView surface. The player owns the wrapper Surface. */
    fun attachSurface(s: Surface?) {
        surface = s
    }

    private fun loop() {
        var codec: MediaCodec? = null
        var currentSurface: Surface? = null
        var dropUntilKeyframe = true
        var frames = 0
        var windowStart = 0L
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val target = surface
                if (target !== currentSurface) {
                    codec?.let { releaseQuietly(it) }
                    codec = null
                    currentSurface?.release()
                    currentSurface = target
                    dropUntilKeyframe = true
                }
                val packet = NativeCore.nativePollVideo(200) ?: continue
                if (packet.size < 10) continue
                val seq = (packet[0].toInt() and 0xff) or
                    ((packet[1].toInt() and 0xff) shl 8) or
                    ((packet[2].toInt() and 0xff) shl 16) or
                    ((packet[3].toInt() and 0xff) shl 24)
                val flags = packet[4].toInt() and 0xff
                val codecId = packet[5].toInt() and 0xff
                val len = (packet[6].toInt() and 0xff) or
                    ((packet[7].toInt() and 0xff) shl 8) or
                    ((packet[8].toInt() and 0xff) shl 16) or
                    ((packet[9].toInt() and 0xff) shl 24)
                if (codecId != 0 || len <= 0 || 10 + len > packet.size) continue
                val au = packet.copyOfRange(10, 10 + len)
                val keyframe = (flags and 1) != 0
                val outSurface = currentSurface ?: continue
                if (width <= 0 || height <= 0) continue

                if (codec == null) {
                    if (!keyframe) continue
                    val sps = findNal(au, 7) ?: continue
                    val pps = findNal(au, 8) ?: continue
                    codec = runCatching { createCodec(outSurface, width, height, sps, pps) }
                        .getOrElse { e ->
                            error = e.message ?: "decoder init failed"
                            null
                        } ?: continue
                    dropUntilKeyframe = false
                }
                if (dropUntilKeyframe) {
                    if (!keyframe) continue
                    dropUntilKeyframe = false
                }

                val fed = try {
                    feed(codec, au, keyframe, seq)
                } catch (_: Throwable) {
                    false
                }
                if (!fed) {
                    releaseQuietly(codec)
                    codec = null
                    dropUntilKeyframe = true
                    continue
                }
                try {
                    drain(codec, info)
                } catch (_: Throwable) {
                    releaseQuietly(codec)
                    codec = null
                    dropUntilKeyframe = true
                    continue
                }
                frames++
                val now = android.os.SystemClock.elapsedRealtime()
                if (windowStart == 0L) windowStart = now
                val span = now - windowStart
                if (span >= 1000L) {
                    decodedFps = (frames * 1000L / span).toInt()
                    frames = 0
                    windowStart = now
                }
            }
        } catch (t: Throwable) {
            error = t.message ?: "video error"
        } finally {
            codec?.let { releaseQuietly(it) }
            currentSurface?.release()
            surface = null
            active = false
            decodedFps = 0
        }
    }

    private fun createCodec(
        surface: Surface,
        width: Int,
        height: Int,
        sps: ByteArray,
        pps: ByteArray,
    ): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, surface, null, 0)
        codec.start()
        return codec
    }

    private fun feed(codec: MediaCodec, au: ByteArray, keyframe: Boolean, seq: Int): Boolean {
        val index = codec.dequeueInputBuffer(5_000)
        if (index < 0) return false
        val buffer = codec.getInputBuffer(index) ?: return false
        if (buffer.capacity() < au.size) return false
        buffer.clear()
        buffer.put(au)
        val flags = if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        val pts = (seq.toLong() and 0xffffffffL) * 1000L
        codec.queueInputBuffer(index, 0, au.size, pts, flags)
        return true
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val out = codec.dequeueOutputBuffer(info, 0)
            when {
                out >= 0 -> codec.releaseOutputBuffer(out, true)
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                else -> break
            }
        }
    }

    private fun releaseQuietly(codec: MediaCodec) {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    /** Extract one Annex-B NAL unit (including its start code) of the given type. */
    private fun findNal(au: ByteArray, type: Int): ByteArray? {
        var i = 0
        while (i + 3 < au.size) {
            val start: Int
            val nal: Int
            if (au[i] == 0.toByte() && au[i + 1] == 0.toByte() &&
                au[i + 2] == 0.toByte() && au[i + 3] == 1.toByte()
            ) {
                start = i
                nal = i + 4
            } else if (au[i] == 0.toByte() && au[i + 1] == 0.toByte() && au[i + 2] == 1.toByte()) {
                start = i
                nal = i + 3
            } else {
                i++
                continue
            }
            if (nal >= au.size) break
            if ((au[nal].toInt() and 0x1f) == type) {
                var j = nal + 1
                while (j + 2 < au.size) {
                    val isStart = au[j] == 0.toByte() && au[j + 1] == 0.toByte() && (
                        au[j + 2] == 1.toByte() ||
                            (j + 3 < au.size && au[j + 2] == 0.toByte() && au[j + 3] == 1.toByte())
                        )
                    if (isStart) break
                    j++
                }
                val end = if (j + 2 < au.size) j else au.size
                return au.copyOfRange(start, end)
            }
            i = nal + 1
        }
        return null
    }
}
