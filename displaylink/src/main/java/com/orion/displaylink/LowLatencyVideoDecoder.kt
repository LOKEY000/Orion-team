package com.orion.displaylink

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Hardware-accelerated low-latency H.264 decoder targeting SurfaceView directly.
 * Configured with zero B-frame reordering delay and immediate output rendering so older devices
 * (e.g. Snapdragon 4xx / 3 GB RAM tablets) decode 540p/720p smoothly with minimal memory pressure.
 */
class LowLatencyVideoDecoder {
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private var surface: Surface? = null
    private var cachedSpsPps: ByteArray? = null
    private val bufferInfo = MediaCodec.BufferInfo()

    fun configure(surface: Surface, width: Int, height: Int, spsPps: ByteArray?): Boolean = synchronized(lock) {
        releaseLocked()
        if (!surface.isValid || width <= 0 || height <= 0) return false
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            if (spsPps != null && spsPps.isNotEmpty()) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(spsPps))
                cachedSpsPps = spsPps.copyOf()
            }
            if (Build.VERSION.SDK_INT >= 23) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            if (Build.VERSION.SDK_INT >= 30) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mc.configure(format, surface, null, 0)
            mc.start()
            codec = mc
            this.surface = surface
            configuredWidth = width
            configuredHeight = height
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Video decoder configure failed (${width}x${height}): $t")
            releaseLocked()
            false
        }
    }

    fun decode(frameData: ByteArray, isKeyFrame: Boolean, stampMs: Int): Boolean = synchronized(lock) {
        val mc = codec ?: return false
        if (surface?.isValid != true) return false
        return try {
            var inIdx = mc.dequeueInputBuffer(8_000)
            if (inIdx < 0) {
                drainOutputsLocked(mc)
                inIdx = mc.dequeueInputBuffer(12_000)
            }
            if (inIdx < 0) {
                return false
            }
            val buf = if (Build.VERSION.SDK_INT >= 21) mc.getInputBuffer(inIdx) else @Suppress("DEPRECATION") mc.inputBuffers[inIdx]
            if (buf == null) return false
            buf.clear()
            buf.put(frameData)
            val flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            val ptsUs = (stampMs.toLong() and 0xFFFFFFFFL) * 1000L
            mc.queueInputBuffer(inIdx, 0, frameData.size, ptsUs, flags)
            drainOutputsLocked(mc)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Video decode error: $t")
            false
        }
    }

    private fun drainOutputsLocked(mc: MediaCodec) {
        while (true) {
            val outIdx = mc.dequeueOutputBuffer(bufferInfo, 0)
            if (outIdx >= 0) {
                val render = bufferInfo.size > 0 && surface?.isValid == true
                mc.releaseOutputBuffer(outIdx, render)
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Log.d(TAG, "Decoder output format: ${mc.outputFormat}")
            } else {
                break
            }
        }
    }

    fun flush() = synchronized(lock) {
        runCatching { codec?.flush() }
    }

    fun release() = synchronized(lock) {
        releaseLocked()
    }

    private fun releaseLocked() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        surface = null
        configuredWidth = 0
        configuredHeight = 0
    }

    companion object {
        private const val TAG = "DLVideoDecoder"
    }
}
