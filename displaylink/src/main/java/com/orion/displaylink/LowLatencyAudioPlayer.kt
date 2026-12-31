package com.orion.displaylink

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue

/**
 * Low-latency AAC-LC audio player. Runs on its own thread and drops old queued packets whenever
 * Wi-Fi stalls cause >4 AAC frames (~85ms) of backlog so audio stays tight with video.
 */
class LowLatencyAudioPlayer {
    private val queue = ArrayBlockingQueue<ByteArray>(8)
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    private var worker: Thread? = null
    @Volatile
    private var running = false
    @Volatile
    var muted: Boolean = false

    fun start(audioSpecificConfig: ByteArray? = null): Boolean {
        stop()
        val cfg = if (audioSpecificConfig != null && audioSpecificConfig.isNotEmpty()) {
            audioSpecificConfig
        } else {
            // Default 48 kHz Stereo AAC-LC AudioSpecificConfig (0x11, 0x90)
            byteArrayOf(0x11.toByte(), 0x90.toByte())
        }
        return try {
            val mc = openAacDecoder(cfg) ?: return false

            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(8192)
            val bufBytes = maxOf(minBuf * 2, 8192)

            val at = createAudioTrack(bufBytes)
            at.play()

            codec = mc
            track = at
            running = true
            worker = Thread(::runLoop, "DL-AudioPlayer").apply { start() }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Audio player init failed: $t")
            stop()
            false
        }
    }

    private fun openAacDecoder(cfg: ByteArray): MediaCodec? {
        val candidates = ArrayList<String?>().apply {
            add(null)
            runCatching {
                for (info in MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos) {
                    if (!info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) }) {
                        add(info.name)
                    }
                }
            }
        }
        val formats = listOf(
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_IS_ADTS, 0)
                setByteBuffer("csd-0", ByteBuffer.wrap(cfg))
            },
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(cfg))
            },
        )
        for (name in candidates) {
            for (fmt in formats) {
                var mc: MediaCodec? = null
                try {
                    mc = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    mc.configure(fmt, null, null, 0)
                    mc.start()
                    return mc
                } catch (t: Throwable) {
                    Log.w(TAG, "AAC decoder (${name ?: "default"}) configure failed: $t")
                    runCatching { mc?.release() }
                }
            }
        }
        return null
    }

    private fun createAudioTrack(bufBytes: Int): AudioTrack {
        if (Build.VERSION.SDK_INT >= 26) {
            val lowLatency = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            }.getOrNull()
            if (lowLatency != null) return lowLatency
        }
        if (Build.VERSION.SDK_INT >= 23) {
            val modern = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull()
            if (modern != null) return modern
        }
        @Suppress("DEPRECATION")
        return AudioTrack(
            AudioManager.STREAM_MUSIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufBytes,
            AudioTrack.MODE_STREAM,
        )
    }

    fun offer(aacFrame: ByteArray) {
        if (!running || aacFrame.isEmpty()) return
        // Keep queue ultra shallow so audio never builds noticeable lag behind video.
        while (queue.size >= 3) {
            queue.poll()
        }
        queue.offer(aacFrame)
    }

    private fun runLoop() {
        val info = MediaCodec.BufferInfo()
        val mc = codec ?: return
        val at = track ?: return
        var pcmScratch = ByteArray(8192)
        while (running) {
            val pkt = try {
                queue.poll(40, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            try {
                val inIdx = mc.dequeueInputBuffer(8_000)
                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(pkt)
                        mc.queueInputBuffer(inIdx, 0, pkt.size, 0L, 0)
                    }
                }
                while (running) {
                    val outIdx = mc.dequeueOutputBuffer(info, 0)
                    if (outIdx >= 0) {
                        val outBuf = mc.getOutputBuffer(outIdx)
                        if (!muted && outBuf != null && info.size > 0) {
                            if (pcmScratch.size < info.size) pcmScratch = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(pcmScratch, 0, info.size)
                            at.write(pcmScratch, 0, info.size)
                        }
                        mc.releaseOutputBuffer(outIdx, false)
                    } else {
                        break
                    }
                }
            } catch (t: Throwable) {
                if (running) Log.w(TAG, "Audio decode error: $t")
            }
        }
    }

    fun stop() {
        running = false
        worker?.interrupt()
        runCatching { worker?.join(300) }
        worker = null
        queue.clear()
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.release() }
        track = null
    }

    companion object {
        private const val TAG = "DLAudioPlayer"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
    }
}
