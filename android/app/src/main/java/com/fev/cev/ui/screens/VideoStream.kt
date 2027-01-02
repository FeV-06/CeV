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
 * Hardware H.264 / HEVC playback of the host's low-latency video stream.
 * Native layer reassembles `VideoChunk` access units; this object feeds MediaCodec
 * directly into a TextureView surface and falls back to JPEG polling when inactive.
 */
object VideoStream {
    private const val CODEC_H264 = 0
    private const val CODEC_HEVC = 1

    var active by mutableStateOf(false)
    var width by mutableIntStateOf(0)
    var height by mutableIntStateOf(0)
    var fps by mutableIntStateOf(0)
    var decodedFps by mutableIntStateOf(0)
    var bitrateKbps by mutableIntStateOf(0)
    var droppedFrames by mutableIntStateOf(0)
    var codecName by mutableStateOf("h264")
    var error by mutableStateOf<String?>(null)

    @Volatile
    var onCodecError: ((Int) -> Unit)? = null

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
            droppedFrames = 0
            bitrateKbps = 0
            worker = Thread({ loop() }, "cev-video").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY - 1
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
        var currentCodecId = -1
        var currentWidth = 0
        var currentHeight = 0
        var currentSurface: Surface? = null
        var dropUntilKeyframe = true
        var lastSeq: Int? = null
        var frames = 0
        var bytesInWindow = 0L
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
                    lastSeq = null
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
                if ((codecId != CODEC_H264 && codecId != CODEC_HEVC) || len <= 0 || 10 + len > packet.size) continue
                val keyframe = (flags and 1) != 0
                val outSurface = currentSurface ?: continue
                if (width <= 0 || height <= 0) continue

                // Reinitialize decoder cleanly when switching codec/resolution live.
                if (codec != null && (codecId != currentCodecId || width != currentWidth || height != currentHeight)) {
                    releaseQuietly(codec)
                    codec = null
                    dropUntilKeyframe = true
                    lastSeq = null
                }

                if (codec == null) {
                    if (!keyframe) continue
                    val created = runCatching { createCodec(codecId, outSurface, width, height, packet, 10, len) }
                        .getOrElse { e ->
                            error = e.message ?: "decoder init failed"
                            onCodecError?.invoke(codecId)
                            null
                        } ?: continue
                    codec = created
                    currentCodecId = codecId
                    currentWidth = width
                    currentHeight = height
                    codecName = if (codecId == CODEC_HEVC) "hevc" else "h264"
                    dropUntilKeyframe = false
                    lastSeq = null
                }

                // Detect lost frames (UDP) so we resync cleanly on the next keyframe.
                val prevSeq = lastSeq
                if (prevSeq != null && seq != prevSeq + 1) {
                    val gap = seq - prevSeq - 1
                    if (gap in 1..1000) droppedFrames += gap
                    if (!keyframe) {
                        dropUntilKeyframe = true
                    }
                }
                if (dropUntilKeyframe) {
                    if (!keyframe) continue
                    dropUntilKeyframe = false
                }
                lastSeq = seq

                val fed = try {
                    feed(codec, packet, 10, len, keyframe, seq)
                } catch (_: IllegalStateException) {
                    releaseQuietly(codec)
                    codec = null
                    dropUntilKeyframe = true
                    continue
                } catch (_: Throwable) {
                    false
                }
                if (!fed) {
                    // Input queue briefly full: skip this frame and resync at next keyframe
                    // without tearing down the warm hardware decoder.
                    droppedFrames++
                    dropUntilKeyframe = true
                    try { drainLatest(codec, info) } catch (_: Throwable) {}
                    continue
                }
                try {
                    drainLatest(codec, info)
                } catch (_: Throwable) {
                    releaseQuietly(codec)
                    codec = null
                    dropUntilKeyframe = true
                    continue
                }
                frames++
                bytesInWindow += len.toLong()
                val now = android.os.SystemClock.elapsedRealtime()
                if (windowStart == 0L) windowStart = now
                val span = now - windowStart
                if (span >= 1000L) {
                    decodedFps = (frames * 1000L / span).toInt()
                    bitrateKbps = ((bytesInWindow * 8L) / span).toInt()
                    frames = 0
                    bytesInWindow = 0L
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
            bitrateKbps = 0
        }
    }

    private fun createCodec(
        codecId: Int,
        surface: Surface,
        width: Int,
        height: Int,
        packet: ByteArray,
        offset: Int,
        len: Int,
    ): MediaCodec {
        val mime = if (codecId == CODEC_HEVC) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, width, height)
        if (codecId == CODEC_HEVC) {
            val vps = findNal(packet, offset, len, 32, isHevc = true)
            val sps = findNal(packet, offset, len, 33, isHevc = true)
            val pps = findNal(packet, offset, len, 34, isHevc = true)
            if (vps == null || sps == null || pps == null) {
                throw IllegalStateException("HEVC keyframe missing VPS/SPS/PPS")
            }
            val csd0 = ByteArray(vps.size + sps.size + pps.size)
            System.arraycopy(vps, 0, csd0, 0, vps.size)
            System.arraycopy(sps, 0, csd0, vps.size, sps.size)
            System.arraycopy(pps, 0, csd0, vps.size + sps.size, pps.size)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
        } else {
            val sps = findNal(packet, offset, len, 7, isHevc = false)
            val pps = findNal(packet, offset, len, 8, isHevc = false)
            if (sps == null || pps == null) {
                throw IllegalStateException("H.264 keyframe missing SPS/PPS")
            }
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        runCatching { format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt()) }
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, surface, null, 0)
        codec.start()
        return codec
    }

    private fun feed(
        codec: MediaCodec,
        packet: ByteArray,
        offset: Int,
        len: Int,
        keyframe: Boolean,
        seq: Int,
    ): Boolean {
        val index = codec.dequeueInputBuffer(2_000)
        if (index < 0) return false
        val buffer = codec.getInputBuffer(index) ?: return false
        if (buffer.capacity() < len) return false
        buffer.clear()
        buffer.put(packet, offset, len)
        val flags = if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        val pts = (seq.toLong() and 0xffffffffL) * 1000L
        codec.queueInputBuffer(index, 0, len, pts, flags)
        return true
    }

    /** Drain all ready output buffers and render only the newest one (latest-wins latency). */
    private fun drainLatest(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        var latest = -1
        while (true) {
            val out = codec.dequeueOutputBuffer(info, 0)
            when {
                out >= 0 -> {
                    if (latest >= 0) {
                        codec.releaseOutputBuffer(latest, false)
                        droppedFrames++
                    }
                    latest = out
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                else -> break
            }
        }
        if (latest >= 0) {
            codec.releaseOutputBuffer(latest, true)
        }
    }

    private fun releaseQuietly(codec: MediaCodec) {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    /** Extract one Annex-B NAL unit (including its start code) of the given type. */
    private fun findNal(
        data: ByteArray,
        offset: Int,
        len: Int,
        type: Int,
        isHevc: Boolean,
    ): ByteArray? {
        val limit = offset + len
        var i = offset
        while (i + 3 < limit) {
            val start: Int
            val nal: Int
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            ) {
                start = i
                nal = i + 4
            } else if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                start = i
                nal = i + 3
            } else {
                i++
                continue
            }
            if (nal >= limit) break
            val nalType = if (isHevc) (data[nal].toInt() and 0xff) shr 1 and 0x3f else data[nal].toInt() and 0x1f
            if (nalType == type) {
                var j = nal + 1
                while (j + 2 < limit) {
                    val isStart = data[j] == 0.toByte() && data[j + 1] == 0.toByte() && (
                        data[j + 2] == 1.toByte() ||
                            (j + 3 < limit && data[j + 2] == 0.toByte() && data[j + 3] == 1.toByte())
                        )
                    if (isStart) break
                    j++
                }
                val end = if (j + 2 < limit) j else limit
                return data.copyOfRange(start, end)
            }
            i = nal + 1
        }
        return null
    }
}
