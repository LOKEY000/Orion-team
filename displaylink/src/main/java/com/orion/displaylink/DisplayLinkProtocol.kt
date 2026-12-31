package com.orion.displaylink

import android.util.Base64
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Compact zero-bloat binary protocol for Orion Display Link.
 *
 * Designed for low-end receivers (Android 6+, 3 GB RAM, Snapdragon 4xx) over local Wi-Fi,
 * phone hotspot, or paired Bluetooth RFCOMM (0 internet data): small MTU-safe datagrams,
 * single-slot video assembly (never queues stale frames), instant IDR recovery on packet loss,
 * adaptive Wi-Fi bitrate feedback, and normalized touch + physical controller passthrough.
 */
object DisplayLinkProtocol {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_STREAM_PORT = 47984
    const val DISCOVERY_PORT = 47985
    @JvmField
    val BT_SERVICE_UUID: UUID = UUID.fromString("7d3f89a0-6e3a-4c8d-b219-4f10e6d2c101")
    const val BT_SERVICE_NAME = "OrionDisplayLink"

    const val TRANSPORT_WIFI = 0
    const val TRANSPORT_BLUETOOTH = 1

    const val MAGIC_0: Byte = 0x4F // 'O'
    const val MAGIC_1: Byte = 0x44 // 'D'
    const val HEADER_BYTES = 16
    const val MAX_FRAG_PAYLOAD = 1160 // stays cleanly under 1472/1500 MTU across Wi-Fi/hotspot
    const val MAX_STREAM_FRAME_BYTES = 1_048_576

    const val TYPE_HELLO: Byte = 1
    const val TYPE_HELLO_ACK: Byte = 2
    const val TYPE_VIDEO_FRAG: Byte = 3
    const val TYPE_AUDIO_AAC: Byte = 4
    const val TYPE_REQ_IDR: Byte = 5
    const val TYPE_PING: Byte = 6
    const val TYPE_PONG: Byte = 7
    const val TYPE_BYE: Byte = 8
    const val TYPE_TOUCH: Byte = 9
    const val TYPE_CONTROL: Byte = 10
    const val TYPE_DISCOVER_BEACON: Byte = 11
    const val TYPE_DISCOVER_PROBE: Byte = 12
    const val TYPE_GAMEPAD: Byte = 13

    const val FLAG_KEY_FRAME = 1 shl 0
    const val FLAG_HAS_CONFIG = 1 shl 1
    const val FLAG_AUDIO_ON = 1 shl 2

    const val TOUCH_DOWN: Byte = 0
    const val TOUCH_MOVE: Byte = 1
    const val TOUCH_UP: Byte = 2

    const val DPAD_UP_BIT = 1 shl 0
    const val DPAD_RIGHT_BIT = 1 shl 1
    const val DPAD_DOWN_BIT = 1 shl 2
    const val DPAD_LEFT_BIT = 1 shl 3

    data class PacketHeader(
        val type: Byte,
        val flags: Int,
        val frameSeq: Int,
        val fragIdx: Int,
        val fragCount: Int,
        val stampMs: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    data class DiscoveredHost(
        val id: String,
        val address: String,
        val name: String,
        val game: String,
        val port: Int,
        val width: Int,
        val height: Int,
        val fps: Int,
        val pinRequired: Boolean,
        val audio: Boolean,
        val seenAtMs: Long,
    )

    data class HelloAck(
        val ok: Boolean,
        val error: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val audio: Boolean,
        val spsPps: ByteArray?,
        val audioConfig: ByteArray?,
    )

    data class TouchEvent(
        val action: Byte,
        val xNorm: Float,
        val yNorm: Float,
    )

    data class GamepadPayload(
        val buttons: Short,
        val dpadMask: Byte,
        val lx: Float,
        val ly: Float,
        val rx: Float,
        val ry: Float,
        val lt: Float,
        val rt: Float,
    )

    fun packPacket(
        type: Byte,
        flags: Int = 0,
        frameSeq: Int = 0,
        fragIdx: Int = 0,
        fragCount: Int = 1,
        stampMs: Int = 0,
        payload: ByteArray? = null,
        payloadOffset: Int = 0,
        payloadLen: Int = payload?.size ?: 0,
    ): ByteArray {
        val len = payloadLen.coerceAtLeast(0)
        val out = ByteArray(HEADER_BYTES + len)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.put(MAGIC_0)
        bb.put(MAGIC_1)
        bb.put(type)
        bb.put((flags and 0xFF).toByte())
        bb.putInt(frameSeq)
        bb.putShort((fragIdx and 0xFFFF).toShort())
        bb.putShort((fragCount and 0xFFFF).toShort())
        bb.putInt(stampMs)
        if (payload != null && len > 0) {
            System.arraycopy(payload, payloadOffset, out, HEADER_BYTES, len)
        }
        return out
    }

    fun parseHeader(packet: ByteArray, length: Int = packet.size): PacketHeader? {
        if (length < HEADER_BYTES || length > packet.size) return null
        if (packet[0] != MAGIC_0 || packet[1] != MAGIC_1) return null
        val bb = ByteBuffer.wrap(packet, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        bb.position(2)
        val type = bb.get()
        val flags = bb.get().toInt() and 0xFF
        val seq = bb.int
        val fragIdx = bb.short.toInt() and 0xFFFF
        val fragCount = bb.short.toInt() and 0xFFFF
        val stampMs = bb.int
        return PacketHeader(
            type = type,
            flags = flags,
            frameSeq = seq,
            fragIdx = fragIdx,
            fragCount = fragCount,
            stampMs = stampMs,
            payloadOffset = HEADER_BYTES,
            payloadLength = length - HEADER_BYTES,
        )
    }

    fun fragmentVideoFrame(
        frameSeq: Int,
        frameBytes: ByteArray,
        flags: Int,
        stampMs: Int,
        maxFragPayload: Int = MAX_FRAG_PAYLOAD,
    ): List<ByteArray> {
        if (frameBytes.isEmpty() || maxFragPayload <= 0) return emptyList()
        val count = (frameBytes.size + maxFragPayload - 1) / maxFragPayload
        val packets = ArrayList<ByteArray>(count)
        var offset = 0
        for (i in 0 until count) {
            val chunkLen = minOf(maxFragPayload, frameBytes.size - offset)
            packets += packPacket(
                type = TYPE_VIDEO_FRAG,
                flags = flags,
                frameSeq = frameSeq,
                fragIdx = i,
                fragCount = count,
                stampMs = stampMs,
                payload = frameBytes,
                payloadOffset = offset,
                payloadLen = chunkLen,
            )
            offset += chunkLen
        }
        return packets
    }

    fun encodeHelloPayload(deviceName: String, pin: String): ByteArray =
        JSONObject().apply {
            put("v", PROTOCOL_VERSION)
            put("name", deviceName.take(40))
            put("pin", pin.take(16))
        }.toString().toByteArray(Charsets.UTF_8)

    fun parseHelloPayload(data: ByteArray, offset: Int, length: Int): Pair<String, String>? = runCatching {
        val obj = JSONObject(String(data, offset, length, Charsets.UTF_8))
        val name = obj.optString("name", "Display Receiver").ifBlank { "Display Receiver" }
        val pin = obj.optString("pin", "")
        name to pin
    }.getOrNull()

    fun encodeHelloAck(
        ok: Boolean,
        error: String = "",
        width: Int = 0,
        height: Int = 0,
        fps: Int = 60,
        audio: Boolean = false,
        spsPps: ByteArray? = null,
        audioConfig: ByteArray? = null,
    ): ByteArray = JSONObject().apply {
        put("ok", ok)
        put("error", error)
        put("width", width)
        put("height", height)
        put("fps", fps)
        put("audio", audio)
        if (spsPps != null && spsPps.isNotEmpty()) {
            put("spsPps", Base64.encodeToString(spsPps, Base64.NO_WRAP))
        }
        if (audioConfig != null && audioConfig.isNotEmpty()) {
            put("audioCfg", Base64.encodeToString(audioConfig, Base64.NO_WRAP))
        }
    }.toString().toByteArray(Charsets.UTF_8)

    fun parseHelloAck(data: ByteArray, offset: Int, length: Int): HelloAck? = runCatching {
        val obj = JSONObject(String(data, offset, length, Charsets.UTF_8))
        val spsStr = obj.optString("spsPps", "")
        val audStr = obj.optString("audioCfg", "")
        HelloAck(
            ok = obj.optBoolean("ok", false),
            error = obj.optString("error", ""),
            width = obj.optInt("width", 0),
            height = obj.optInt("height", 0),
            fps = obj.optInt("fps", 60),
            audio = obj.optBoolean("audio", false),
            spsPps = if (spsStr.isNotEmpty()) Base64.decode(spsStr, Base64.DEFAULT) else null,
            audioConfig = if (audStr.isNotEmpty()) Base64.decode(audStr, Base64.DEFAULT) else null,
        )
    }.getOrNull()

    fun encodeDiscoverBeacon(
        id: String,
        name: String,
        game: String,
        port: Int,
        width: Int,
        height: Int,
        fps: Int,
        pinRequired: Boolean,
        audio: Boolean,
    ): ByteArray = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("game", game)
        put("port", port)
        put("w", width)
        put("h", height)
        put("fps", fps)
        put("pin", pinRequired)
        put("aud", audio)
    }.toString().toByteArray(Charsets.UTF_8)

    fun decodeDiscoverBeacon(address: String, data: ByteArray, offset: Int, length: Int, nowMs: Long): DiscoveredHost? = runCatching {
        val obj = JSONObject(String(data, offset, length, Charsets.UTF_8))
        DiscoveredHost(
            id = obj.optString("id", address),
            address = address,
            name = obj.optString("name", "Orion Phone"),
            game = obj.optString("game", "Game"),
            port = obj.optInt("port", DEFAULT_STREAM_PORT),
            width = obj.optInt("w", 960),
            height = obj.optInt("h", 540),
            fps = obj.optInt("fps", 60),
            pinRequired = obj.optBoolean("pin", false),
            audio = obj.optBoolean("aud", false),
            seenAtMs = nowMs,
        )
    }.getOrNull()

    fun encodeTouchPayload(action: Byte, xNorm: Float, yNorm: Float): ByteArray {
        val bb = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
        bb.put(action)
        bb.putFloat(xNorm.coerceIn(0f, 1f))
        bb.putFloat(yNorm.coerceIn(0f, 1f))
        return bb.array()
    }

    fun decodeTouchPayload(data: ByteArray, offset: Int, length: Int): TouchEvent? {
        if (length < 9 || offset + 9 > data.size) return null
        val bb = ByteBuffer.wrap(data, offset, 9).order(ByteOrder.BIG_ENDIAN)
        val action = bb.get()
        val x = bb.float
        val y = bb.float
        if (!x.isFinite() || !y.isFinite()) return null
        return TouchEvent(action, x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    fun encodePingPayload(sentNanoOrMs: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(sentNanoOrMs).array()

    fun encodePingWithDrops(sentNanoOrMs: Long, droppedDelta: Int): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putLong(sentNanoOrMs)
            .putInt(droppedDelta.coerceAtLeast(0))
            .array()

    fun decodeLongPayload(data: ByteArray, offset: Int, length: Int): Long? {
        if (length < 8 || offset + 8 > data.size) return null
        return ByteBuffer.wrap(data, offset, 8).order(ByteOrder.BIG_ENDIAN).long
    }

    fun decodePingMetrics(data: ByteArray, offset: Int, length: Int): Pair<Long, Int>? {
        if (length < 8 || offset + 8 > data.size) return null
        val bb = ByteBuffer.wrap(data, offset, length.coerceAtMost(data.size - offset)).order(ByteOrder.BIG_ENDIAN)
        val sentAt = bb.long
        val drops = if (length >= 12) bb.int.coerceAtLeast(0) else 0
        return sentAt to drops
    }

    fun encodeGamepadPayload(
        buttons: Short,
        dpadMask: Byte,
        lx: Float,
        ly: Float,
        rx: Float,
        ry: Float,
        lt: Float,
        rt: Float,
    ): ByteArray {
        val bb = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
        bb.putShort(buttons)
        bb.put(dpadMask)
        bb.putShort((lx.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        bb.putShort((ly.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        bb.putShort((rx.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        bb.putShort((ry.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        bb.put((lt.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255).toByte())
        bb.put((rt.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255).toByte())
        return bb.array()
    }

    fun decodeGamepadPayload(data: ByteArray, offset: Int, length: Int): GamepadPayload? {
        if (length < 13 || offset + 13 > data.size) return null
        val bb = ByteBuffer.wrap(data, offset, 13).order(ByteOrder.BIG_ENDIAN)
        val buttons = bb.short
        val dpadMask = bb.get()
        val lx = (bb.short.toFloat() / Short.MAX_VALUE).coerceIn(-1f, 1f)
        val ly = (bb.short.toFloat() / Short.MAX_VALUE).coerceIn(-1f, 1f)
        val rx = (bb.short.toFloat() / Short.MAX_VALUE).coerceIn(-1f, 1f)
        val ry = (bb.short.toFloat() / Short.MAX_VALUE).coerceIn(-1f, 1f)
        val lt = ((bb.get().toInt() and 0xFF) / 255f).coerceIn(0f, 1f)
        val rt = ((bb.get().toInt() and 0xFF) / 255f).coerceIn(0f, 1f)
        return GamepadPayload(buttons, dpadMask, lx, ly, rx, ry, lt, rt)
    }

    @Throws(IOException::class)
    fun writeStreamFrame(out: OutputStream, packet: ByteArray) {
        val len = packet.size
        val lenBuf = byteArrayOf(
            ((len ushr 24) and 0xFF).toByte(),
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
        )
        out.write(lenBuf)
        out.write(packet)
    }

    @Throws(IOException::class)
    fun readStreamFrame(input: InputStream): ByteArray? {
        val hdr = ByteArray(4)
        var got = 0
        while (got < 4) {
            val n = input.read(hdr, got, 4 - got)
            if (n < 0) return if (got == 0) null else throw EOFException("Truncated frame header")
            got += n
        }
        val len = ((hdr[0].toInt() and 0xFF) shl 24) or
            ((hdr[1].toInt() and 0xFF) shl 16) or
            ((hdr[2].toInt() and 0xFF) shl 8) or
            (hdr[3].toInt() and 0xFF)
        if (len < HEADER_BYTES || len > MAX_STREAM_FRAME_BYTES) {
            throw IOException("Invalid stream frame length: $len")
        }
        val payload = ByteArray(len)
        var pos = 0
        while (pos < len) {
            val n = input.read(payload, pos, len - pos)
            if (n < 0) throw EOFException("Truncated stream frame body")
            pos += n
        }
        return payload
    }

    /**
     * Computes hardware-encoder-friendly aligned dimensions preserving the active game's aspect
     * ratio on both 16:9 screens and ultrawide 19.5:9/20:9/21:9 phones without crushing 720p into
     * 576p or 1080p into 864p.
     */
    fun computeAlignedStreamSize(srcW: Int, srcH: Int, targetShort: Int, maxLong: Int): Pair<Int, Int> {
        val safeW = srcW.coerceAtLeast(16)
        val safeH = srcH.coerceAtLeast(16)
        var w: Int
        var h: Int
        if (safeW >= safeH) {
            h = minOf(targetShort, safeH)
            w = Math.round(safeW * (h.toFloat() / safeH))
            if (w > maxLong) {
                val shrink = maxLong.toFloat() / w
                w = maxLong
                h = Math.round(h * shrink)
            }
        } else {
            w = minOf(targetShort, safeW)
            h = Math.round(safeH * (w.toFloat() / safeW))
            if (h > maxLong) {
                val shrink = maxLong.toFloat() / h
                h = maxLong
                w = Math.round(w * shrink)
            }
        }
        fun alignStep(v: Int, step: Int, cap: Int): Int {
            var a = (((v + step / 2) / step) * step).coerceAtLeast(16)
            if (cap >= 16 && a > cap) a = ((cap / step) * step).coerceAtLeast(16)
            return a
        }
        val stepW = if (w == 1080) 8 else 16
        val stepH = if (h == 1080) 8 else 16
        val outW = alignStep(w, stepW, maxLong)
        val outH = alignStep(h, stepH, maxLong)
        return outW to outH
    }

    /**
     * Single-slot frame assembler for low-latency H.264 decoding. Never buffers stale frames:
     * if an incomplete frame is preempted by a newer frameSeq, we drop it and wait cleanly for
     * the next IDR keyframe while issuing a throttled [REQ_IDR] signal.
     */
    class VideoFrameAssembler(
        private val minIdrIntervalMs: Long = 220L,
    ) {
        data class AssembledFrame(
            val frameSeq: Int,
            val keyFrame: Boolean,
            val hasConfig: Boolean,
            val stampMs: Int,
            val data: ByteArray,
        )

        data class StepResult(
            val frame: AssembledFrame? = null,
            val droppedFrames: Int = 0,
            val requestIdr: Boolean = false,
        )

        private var hasSeq = false
        private var currentSeq = 0
        private var expectedCount = 0
        private var receivedCount = 0
        private var totalBytes = 0
        private var currentFlags = 0
        private var currentStampMs = 0
        private var chunks: Array<ByteArray?> = emptyArray()
        private var needKeyframe = true
        private var lastIdrRequestMs = Long.MIN_VALUE / 4

        fun reset() {
            hasSeq = false
            expectedCount = 0
            receivedCount = 0
            totalBytes = 0
            chunks = emptyArray()
            needKeyframe = true
        }

        fun feed(header: PacketHeader, packet: ByteArray, nowMs: Long): StepResult {
            if (header.type != TYPE_VIDEO_FRAG || header.fragCount <= 0 || header.fragCount > 512) {
                return StepResult()
            }
            if (header.fragIdx < 0 || header.fragIdx >= header.fragCount || header.payloadLength <= 0) {
                return StepResult()
            }

            var dropped = 0
            var askIdr = false

            if (!hasSeq) {
                startSlot(header)
            } else {
                val delta = header.frameSeq - currentSeq
                if (delta < 0) {
                    // Stale packet from an already passed frame.
                    return StepResult()
                }
                if (delta > 0) {
                    // A newer frame arrived before the active one completed -> dropped frame.
                    if (receivedCount < expectedCount) {
                        dropped += 1 + (delta - 1).coerceAtLeast(0)
                        needKeyframe = true
                        if (nowMs - lastIdrRequestMs >= minIdrIntervalMs) {
                            lastIdrRequestMs = nowMs
                            askIdr = true
                        }
                    } else if (delta > 1) {
                        dropped += delta - 1
                        needKeyframe = true
                        if (nowMs - lastIdrRequestMs >= minIdrIntervalMs) {
                            lastIdrRequestMs = nowMs
                            askIdr = true
                        }
                    }
                    startSlot(header)
                }
            }

            if (header.fragCount != expectedCount) {
                needKeyframe = true
                return StepResult(droppedFrames = dropped + 1, requestIdr = maybeAskIdr(nowMs) || askIdr)
            }

            if (chunks[header.fragIdx] == null) {
                val copy = ByteArray(header.payloadLength)
                System.arraycopy(packet, header.payloadOffset, copy, 0, header.payloadLength)
                chunks[header.fragIdx] = copy
                receivedCount++
                totalBytes += copy.size
                currentFlags = currentFlags or header.flags
            }

            if (receivedCount == expectedCount) {
                val isKey = (currentFlags and FLAG_KEY_FRAME) != 0
                val hasConfig = (currentFlags and FLAG_HAS_CONFIG) != 0
                val out = ByteArray(totalBytes)
                var pos = 0
                for (part in chunks) {
                    if (part == null) return StepResult(droppedFrames = dropped, requestIdr = askIdr)
                    System.arraycopy(part, 0, out, pos, part.size)
                    pos += part.size
                }
                chunks = emptyArray()
                expectedCount = 0
                receivedCount = 0

                if (needKeyframe && !isKey) {
                    dropped++
                    return StepResult(
                        droppedFrames = dropped,
                        requestIdr = maybeAskIdr(nowMs) || askIdr,
                    )
                }
                needKeyframe = false
                return StepResult(
                    frame = AssembledFrame(
                        frameSeq = currentSeq,
                        keyFrame = isKey,
                        hasConfig = hasConfig,
                        stampMs = currentStampMs,
                        data = out,
                    ),
                    droppedFrames = dropped,
                    requestIdr = askIdr,
                )
            }

            return StepResult(droppedFrames = dropped, requestIdr = askIdr)
        }

        private fun maybeAskIdr(nowMs: Long): Boolean {
            if (nowMs - lastIdrRequestMs >= minIdrIntervalMs) {
                lastIdrRequestMs = nowMs
                return true
            }
            return false
        }

        private fun startSlot(header: PacketHeader) {
            hasSeq = true
            currentSeq = header.frameSeq
            expectedCount = header.fragCount
            receivedCount = 0
            totalBytes = 0
            currentFlags = header.flags
            currentStampMs = header.stampMs
            chunks = arrayOfNulls(expectedCount)
        }
    }

    object NetworkUtil {
        fun localIpAddresses(): List<String> = runCatching {
            val out = ArrayList<String>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching out
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let(out::add)
                    }
                }
            }
            out.distinct()
        }.getOrDefault(emptyList())

        fun broadcastTargets(): List<InetAddress> = runCatching {
            val targets = LinkedHashSet<InetAddress>()
            val ifaces = NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    for (ia in iface.interfaceAddresses) {
                        val b = ia.broadcast
                        if (b is Inet4Address) targets += b
                    }
                }
            }
            targets += InetAddress.getByName("255.255.255.255")
            targets.toList()
        }.getOrDefault(emptyList())
    }
}
