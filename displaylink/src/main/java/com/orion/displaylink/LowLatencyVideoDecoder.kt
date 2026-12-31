package com.orion.displaylink

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Hardware-accelerated low-latency H.264 decoder targeting SurfaceView directly.
 * Configured with progressive low-latency -> compatibility -> explicit MediaCodecList fallbacks so
 * MediaTek, Snapdragon, Exynos, Unisoc, Android TV, and older Android 5+ devices all decode cleanly.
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
        if (spsPps != null && spsPps.isNotEmpty()) {
            cachedSpsPps = spsPps.copyOf()
        }

        val csd = cachedSpsPps ?: spsPps
        val attempts: List<Pair<String?, MediaFormat>> = buildList {
            // Tier 1: Default decoder with low-latency + priority hints
            add(null to buildAvcFormat(width, height, csd, allowPriority = true, allowLowLatency = true))
            // Tier 2: Drop KEY_LOW_LATENCY (some Dimensity / older OEM codecs reject it)
            if (Build.VERSION.SDK_INT >= 30) {
                add(null to buildAvcFormat(width, height, csd, allowPriority = true, allowLowLatency = false))
            }
            // Tier 3: Strip optional hints completely for strict OEM HALs
            if (Build.VERSION.SDK_INT >= 23) {
                add(null to buildAvcFormat(width, height, csd, allowPriority = false, allowLowLatency = false))
            }
            // Tier 4: Explicit MediaCodecList scan (hardware decoders first, software decoders last)
            for (codecName in findAvcDecoders()) {
                add(codecName to buildAvcFormat(width, height, csd, allowPriority = false, allowLowLatency = false))
            }
        }

        for ((codecName, format) in attempts) {
            var mc: MediaCodec? = null
            try {
                mc = if (codecName != null) {
                    MediaCodec.createByCodecName(codecName)
                } else {
                    MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                }
                mc.configure(format, surface, null, 0)
                mc.start()
                codec = mc
                this.surface = surface
                configuredWidth = width
                configuredHeight = height
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "Video decoder attempt (${codecName ?: "default"} ${width}x${height}) failed: $t")
                runCatching { mc?.release() }
            }
        }
        releaseLocked()
        return false
    }

    fun switchSurface(newSurface: Surface): Boolean = synchronized(lock) {
        val mc = codec ?: return false
        if (!newSurface.isValid || Build.VERSION.SDK_INT < 29) return false
        return try {
            mc.setOutputSurface(newSurface)
            this.surface = newSurface
            true
        } catch (t: Throwable) {
            Log.w(TAG, "setOutputSurface failed, will reconfigure: $t")
            false
        }
    }

    private fun buildAvcFormat(
        width: Int,
        height: Int,
        spsPps: ByteArray?,
        allowPriority: Boolean,
        allowLowLatency: Boolean,
    ): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        if (spsPps != null && spsPps.isNotEmpty()) {
            setByteBuffer("csd-0", ByteBuffer.wrap(spsPps))
        }
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, 512 * 1024))
        if (allowPriority && Build.VERSION.SDK_INT >= 23) {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        if (allowLowLatency && Build.VERSION.SDK_INT >= 30) {
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
    }

    private fun findAvcDecoders(): List<String> = runCatching {
        val infos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val hw = ArrayList<String>()
        val sw = ArrayList<String>()
        for (info in infos) {
            if (info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
            val isSw = if (Build.VERSION.SDK_INT >= 29) {
                info.isSoftwareOnly
            } else {
                val n = info.name.lowercase()
                n.startsWith("omx.google.") || n.startsWith("c2.android.")
            }
            if (isSw) sw += info.name else hw += info.name
        }
        hw + sw
    }.getOrDefault(emptyList())

    fun decode(frameData: ByteArray, isKeyFrame: Boolean, stampMs: Int): Boolean = synchronized(lock) {
        val mc = codec ?: return false
        if (surface?.isValid != true || frameData.isEmpty()) return false
        return try {
            var inIdx = mc.dequeueInputBuffer(8_000)
            if (inIdx < 0) {
                drainOutputsLocked(mc)
                inIdx = mc.dequeueInputBuffer(12_000)
            }
            if (inIdx < 0) {
                return false
            }
            val buf = mc.getInputBuffer(inIdx) ?: return false
            buf.clear()
            if (frameData.size > buf.remaining()) {
                Log.w(TAG, "Dropping oversized frame (${frameData.size} > ${buf.remaining()})")
                mc.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                return false
            }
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
        val validSurface = surface?.isValid == true
        var pendingRenderIdx = -1
        while (true) {
            val outIdx = mc.dequeueOutputBuffer(bufferInfo, 0)
            if (outIdx >= 0) {
                val hasContent = bufferInfo.size > 0 && validSurface
                if (hasContent) {
                    if (pendingRenderIdx >= 0) {
                        mc.releaseOutputBuffer(pendingRenderIdx, false)
                    }
                    pendingRenderIdx = outIdx
                } else {
                    mc.releaseOutputBuffer(outIdx, false)
                }
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Log.d(TAG, "Decoder output format: ${mc.outputFormat}")
            } else {
                break
            }
        }
        if (pendingRenderIdx >= 0) {
            mc.releaseOutputBuffer(pendingRenderIdx, true)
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
