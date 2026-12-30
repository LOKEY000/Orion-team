package com.orion.displaylink

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Receiver-side Display Link engine: handles local discovery, handshake, low-latency UDP
 * H.264 + AAC streaming, automatic IDR keyframe recovery, RTT ping, and optional touch forwarding.
 */
class DisplayLinkClient(
    private val listener: Listener,
) {
    enum class State { IDLE, CONNECTING, STREAMING, ERROR, DISCONNECTED }

    data class Stats(
        val state: State,
        val hostName: String = "",
        val gameTitle: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val mbps: Float = 0f,
        val pingMs: Int = 0,
        val droppedFrames: Int = 0,
        val audioActive: Boolean = false,
        val message: String = "",
    )

    interface Listener {
        fun onHostsChanged(hosts: List<DisplayLinkProtocol.DiscoveredHost>)
        fun onStatsChanged(stats: Stats)
        fun onVideoSizeChanged(width: Int, height: Int)
    }

    private val main = Handler(Looper.getMainLooper())
    private val sendExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "DL-Send") }

    // Discovery state
    @Volatile
    private var discovering = false
    private var discoverySocket: DatagramSocket? = null
    private var discoveryThread: Thread? = null
    private val hosts = ConcurrentHashMap<String, DisplayLinkProtocol.DiscoveredHost>()

    // Stream state
    @Volatile
    private var streaming = false
    private var streamSocket: DatagramSocket? = null
    private var hostAddress: InetAddress? = null
    private var hostPort: Int = DisplayLinkProtocol.DEFAULT_STREAM_PORT
    private var streamThread: Thread? = null
    private var pingThread: Thread? = null

    private val surfaceLock = Any()
    private var currentSurface: Surface? = null
    private var ack: DisplayLinkProtocol.HelloAck? = null
    private val videoDecoder = LowLatencyVideoDecoder()
    private val audioPlayer = LowLatencyAudioPlayer()
    private val assembler = DisplayLinkProtocol.VideoFrameAssembler()

    @Volatile
    private var state: State = State.IDLE
    @Volatile
    private var hostName = ""
    @Volatile
    private var gameTitle = ""
    @Volatile
    private var droppedTotal = 0
    @Volatile
    private var pingMs = 0
    @Volatile
    private var audioActive = false
    @Volatile
    private var lastMessage = ""
    @Volatile
    private var cachedSpsPps: ByteArray? = null

    var audioMuted: Boolean
        get() = audioPlayer.muted
        set(value) {
            audioPlayer.muted = value
        }

    fun startDiscovery() {
        if (discovering) return
        discovering = true
        hosts.clear()
        discoveryThread = Thread(::discoveryLoop, "DL-Discover").apply { start() }
    }

    fun stopDiscovery() {
        discovering = false
        runCatching { discoverySocket?.close() }
        discoverySocket = null
        discoveryThread?.interrupt()
        discoveryThread = null
    }

    fun setSurface(surface: Surface?) {
        var needIdr = false
        synchronized(surfaceLock) {
            currentSurface = surface
            val info = ack
            if (surface != null && surface.isValid && info != null && info.ok) {
                val cfg = cachedSpsPps ?: info.spsPps
                videoDecoder.configure(surface, info.width, info.height, cfg)
                needIdr = true
            } else if (surface == null) {
                videoDecoder.release()
            }
        }
        if (needIdr && streaming) {
            requestKeyframe()
        }
    }

    fun connect(ip: String, port: Int = DisplayLinkProtocol.DEFAULT_STREAM_PORT, pin: String = "", discovered: DisplayLinkProtocol.DiscoveredHost? = null) {
        disconnect()
        hostName = discovered?.name ?: ip
        gameTitle = discovered?.game ?: "Game"
        lastMessage = "Connecting to $ip..."
        state = State.CONNECTING
        emitStats(0, 0f)

        streaming = true
        streamThread = Thread({ runStreamLoop(ip.trim(), port, pin.trim()) }, "DL-ClientRx").apply { start() }
    }

    fun requestKeyframe() {
        val dst = hostAddress ?: return
        val pkt = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_REQ_IDR)
        sendPacketAsync(dst, hostPort, pkt)
    }

    fun sendTouch(action: Byte, xNorm: Float, yNorm: Float) {
        if (!streaming || state != State.STREAMING) return
        val dst = hostAddress ?: return
        val payload = DisplayLinkProtocol.encodeTouchPayload(action, xNorm, yNorm)
        val pkt = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_TOUCH, payload = payload)
        sendPacketAsync(dst, hostPort, pkt)
    }

    fun disconnect() {
        val wasStreaming = streaming
        val dst = hostAddress
        streaming = false
        if (wasStreaming && dst != null) {
            runCatching {
                val bye = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_BYE)
                sendExecutor.execute {
                    runCatching {
                        streamSocket?.send(DatagramPacket(bye, bye.size, dst, hostPort))
                    }
                }
            }
        }
        pingThread?.interrupt()
        pingThread = null
        runCatching { streamSocket?.close() }
        streamSocket = null
        streamThread?.interrupt()
        streamThread = null
        audioPlayer.stop()
        synchronized(surfaceLock) {
            videoDecoder.release()
            ack = null
            cachedSpsPps = null
        }
        assembler.reset()
        hostAddress = null
        audioActive = false
        droppedTotal = 0
        pingMs = 0
        if (state != State.IDLE) {
            state = State.DISCONNECTED
            emitStats(0, 0f)
        }
    }

    fun release() {
        stopDiscovery()
        disconnect()
        sendExecutor.shutdownNow()
    }

    private fun discoveryLoop() {
        val sock = runCatching {
            DatagramSocket(DisplayLinkProtocol.DISCOVERY_PORT).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 900
            }
        }.getOrElse {
            // Fallback ephemeral port if bound by another local app on same phone
            runCatching {
                DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 900
                }
            }.getOrNull()
        } ?: return
        discoverySocket = sock

        val buf = ByteArray(2048)
        var lastProbeMs = 0L
        val probe = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_DISCOVER_PROBE)

        while (discovering) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastProbeMs >= 1_200L) {
                lastProbeMs = now
                for (target in DisplayLinkProtocol.NetworkUtil.broadcastTargets()) {
                    runCatching {
                        sock.send(DatagramPacket(probe, probe.size, target, DisplayLinkProtocol.DISCOVERY_PORT))
                    }
                }
                val staleBefore = now - 4_500L
                val removed = hosts.entries.removeIf { it.value.seenAtMs < staleBefore }
                if (removed) notifyHosts()
            }

            try {
                val dp = DatagramPacket(buf, buf.size)
                sock.receive(dp)
                val hdr = DisplayLinkProtocol.parseHeader(dp.data, dp.length) ?: continue
                if (hdr.type == DisplayLinkProtocol.TYPE_DISCOVER_BEACON) {
                    val senderIp = dp.address?.hostAddress ?: continue
                    val host = DisplayLinkProtocol.decodeDiscoverBeacon(
                        senderIp,
                        dp.data,
                        hdr.payloadOffset,
                        hdr.payloadLength,
                        SystemClock.elapsedRealtime(),
                    ) ?: continue
                    hosts[host.id] = host
                    notifyHosts()
                }
            } catch (_: SocketTimeoutException) {
            } catch (t: Throwable) {
                if (discovering) Log.w(TAG, "Discovery error: $t")
                break
            }
        }
        runCatching { sock.close() }
    }

    private fun runStreamLoop(ip: String, port: Int, pin: String) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        val addr = try {
            InetAddress.getByName(ip)
        } catch (t: Throwable) {
            fail("Invalid host address: $ip")
            return
        }
        hostAddress = addr
        hostPort = port

        val sock = try {
            DatagramSocket().apply {
                receiveBufferSize = 512 * 1024
                sendBufferSize = 64 * 1024
                soTimeout = 400
            }
        } catch (t: Throwable) {
            fail("Could not open UDP socket: ${t.message}")
            return
        }
        streamSocket = sock

        val myName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val helloPayload = DisplayLinkProtocol.encodeHelloPayload(myName, pin)
        val helloPkt = DisplayLinkProtocol.packPacket(DisplayLinkProtocol.TYPE_HELLO, payload = helloPayload)

        var handshakeAck: DisplayLinkProtocol.HelloAck? = null
        val rxBuf = ByteArray(2048)
        val dp = DatagramPacket(rxBuf, rxBuf.size)
        val startMs = SystemClock.elapsedRealtime()
        var lastSendMs = 0L

        while (streaming && handshakeAck == null) {
            val now = SystemClock.elapsedRealtime()
            if (now - startMs > 5_000L) {
                fail("Timed out waiting for Orion host ($ip:$port). Check Wi-Fi/Hotspot.")
                return
            }
            if (now - lastSendMs >= 350L) {
                lastSendMs = now
                runCatching { sock.send(DatagramPacket(helloPkt, helloPkt.size, addr, port)) }
            }
            try {
                sock.receive(dp)
                val hdr = DisplayLinkProtocol.parseHeader(dp.data, dp.length) ?: continue
                if (hdr.type == DisplayLinkProtocol.TYPE_HELLO_ACK) {
                    val parsed = DisplayLinkProtocol.parseHelloAck(dp.data, hdr.payloadOffset, hdr.payloadLength)
                    if (parsed != null) {
                        if (!parsed.ok) {
                            fail(parsed.error.ifBlank { "Host rejected connection" })
                            return
                        }
                        handshakeAck = parsed
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (t: Throwable) {
                if (streaming) fail("Connection error: ${t.message}")
                return
            }
        }

        val info = handshakeAck ?: return
        if (!streaming) return

        synchronized(surfaceLock) {
            ack = info
            cachedSpsPps = info.spsPps
            val surf = currentSurface
            if (surf != null && surf.isValid) {
                videoDecoder.configure(surf, info.width, info.height, info.spsPps)
            }
        }
        main.post { listener.onVideoSizeChanged(info.width, info.height) }

        if (info.audio) {
            audioActive = audioPlayer.start(info.audioConfig)
        } else {
            audioActive = false
        }

        state = State.STREAMING
        lastMessage = ""
        emitStats(0, 0f)
        requestKeyframe()

        // Start 1 Hz ping & stats ticker
        var framesInWindow = 0
        var bytesInWindow = 0L
        var statWindowStart = SystemClock.elapsedRealtime()
        var lastPacketMs = SystemClock.elapsedRealtime()

        pingThread = Thread({
            while (streaming) {
                val ping = DisplayLinkProtocol.packPacket(
                    DisplayLinkProtocol.TYPE_PING,
                    payload = DisplayLinkProtocol.encodePingPayload(SystemClock.elapsedRealtime()),
                )
                sendPacketAsync(addr, port, ping)
                try {
                    Thread.sleep(1_000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "DL-Ping").apply { start() }

        while (streaming) {
            try {
                sock.receive(dp)
                val now = SystemClock.elapsedRealtime()
                lastPacketMs = now
                bytesInWindow += dp.length

                val hdr = DisplayLinkProtocol.parseHeader(dp.data, dp.length) ?: continue
                when (hdr.type) {
                    DisplayLinkProtocol.TYPE_VIDEO_FRAG -> {
                        val step = assembler.feed(hdr, dp.data, now)
                        if (step.droppedFrames > 0) droppedTotal += step.droppedFrames
                        if (step.requestIdr) requestKeyframe()
                        val frame = step.frame
                        if (frame != null) {
                            if (frame.hasConfig && frame.keyFrame) {
                                // Keep latest SPS/PPS prefix cached in case Surface is recreated
                            }
                            val ok = videoDecoder.decode(frame.data, frame.keyFrame, frame.stampMs)
                            if (ok) {
                                framesInWindow++
                            } else {
                                requestKeyframe()
                            }
                        }
                    }

                    DisplayLinkProtocol.TYPE_AUDIO_AAC -> {
                        if (hdr.payloadLength > 0) {
                            val copy = ByteArray(hdr.payloadLength)
                            System.arraycopy(dp.data, hdr.payloadOffset, copy, 0, hdr.payloadLength)
                            if ((hdr.flags and DisplayLinkProtocol.FLAG_HAS_CONFIG) != 0) {
                                if (!audioActive) audioActive = audioPlayer.start(copy)
                            } else {
                                if (!audioActive) audioActive = audioPlayer.start(info.audioConfig)
                                audioPlayer.offer(copy)
                            }
                        }
                    }

                    DisplayLinkProtocol.TYPE_PONG -> {
                        val sentAt = DisplayLinkProtocol.decodeLongPayload(dp.data, hdr.payloadOffset, hdr.payloadLength)
                        if (sentAt != null) {
                            pingMs = (now - sentAt).coerceIn(0L, 9999L).toInt()
                        }
                    }

                    DisplayLinkProtocol.TYPE_BYE -> {
                        fail("Host stopped Display Link")
                        return
                    }
                }

                val elapsed = now - statWindowStart
                if (elapsed >= 500L) {
                    val fpsNow = (framesInWindow * 1000f / elapsed).toInt()
                    val mbpsNow = (bytesInWindow * 8f / (elapsed / 1000f)) / 1_000_000f
                    framesInWindow = 0
                    bytesInWindow = 0L
                    statWindowStart = now
                    emitStats(fpsNow, mbpsNow)
                }
            } catch (_: SocketTimeoutException) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastPacketMs > 7_000L) {
                    fail("Lost connection to Orion host")
                    return
                }
                val elapsed = now - statWindowStart
                if (elapsed >= 500L) {
                    val fpsNow = (framesInWindow * 1000f / elapsed).toInt()
                    val mbpsNow = (bytesInWindow * 8f / (elapsed / 1000f)) / 1_000_000f
                    framesInWindow = 0
                    bytesInWindow = 0L
                    statWindowStart = now
                    emitStats(fpsNow, mbpsNow)
                }
            } catch (t: Throwable) {
                if (streaming) fail("Stream stopped: ${t.message}")
                return
            }
        }
    }

    private fun fail(reason: String) {
        streaming = false
        audioPlayer.stop()
        synchronized(surfaceLock) {
            videoDecoder.release()
            ack = null
        }
        assembler.reset()
        lastMessage = reason
        state = State.ERROR
        emitStats(0, 0f)
    }

    private fun sendPacketAsync(dst: InetAddress, port: Int, data: ByteArray) {
        if (sendExecutor.isShutdown) return
        sendExecutor.execute {
            runCatching {
                streamSocket?.send(DatagramPacket(data, data.size, dst, port))
            }
        }
    }

    private fun notifyHosts() {
        val list = hosts.values.sortedByDescending { it.seenAtMs }
        main.post { listener.onHostsChanged(list) }
    }

    private fun emitStats(fpsNow: Int, mbpsNow: Float) {
        val info = ack
        val snapshot = Stats(
            state = state,
            hostName = hostName,
            gameTitle = gameTitle,
            width = info?.width ?: 0,
            height = info?.height ?: 0,
            fps = fpsNow,
            mbps = mbpsNow,
            pingMs = pingMs,
            droppedFrames = droppedTotal,
            audioActive = audioActive && !audioMuted,
            message = lastMessage,
        )
        main.post { listener.onStatsChanged(snapshot) }
    }

    companion object {
        private const val TAG = "DLClient"
    }
}
