package com.orion.emu.widget;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import com.orion.displaylink.DisplayLinkProtocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import kotlin.Pair;

/**
 * Orion Host streamer for Display Link: encodes finished GL frames (before virtual touch controls)
 * sized cleanly from the active game capture rectangle at encoder-aligned hardware H.264 sizes,
 * streams over Wi-Fi / Phone Hotspot UDP (adaptive bitrate) or zero-overhead USB (ADB) TCP,
 * plus optional AAC audio and tablet/PC touch + controller passthrough.
 */
public class GameStreamer {
    private static final String TAG = "GameStreamer";
    private static final int AUDIO_SAMPLE_RATE = 48_000;
    private static final int AUDIO_CHUNK_BYTES = 1024 * 4;

    public enum QualityPreset {
        TABLET_FAST(544, 60, 4_500_000, "544p60"),
        HD_BALANCED(720, 60, 7_000_000, "720p60"),
        FHD_ULTRA(1080, 60, 11_000_000, "1080p60"),
        WIFI_SAFE(544, 30, 3_000_000, "544p30");

        public final int shortSide;
        public final int fps;
        public final int bitrate;
        public final String label;

        QualityPreset(int shortSide, int fps, int bitrate, String label) {
            this.shortSide = shortSide;
            this.fps = fps;
            this.bitrate = bitrate;
            this.label = label;
        }
    }

    public interface TouchListener {
        void onRemoteTouch(byte action, float xNorm, float yNorm);
    }

    public interface GamepadListener {
        void onRemoteGamepad(short buttons, byte dpadMask, float lx, float ly, float rx, float ry, float lt, float rt);
        void onRemoteGamepadRelease();
    }

    public static final class Status {
        public final boolean active;
        public final boolean starting;
        public final boolean dimmed;
        public final boolean audioOn;
        public final QualityPreset preset;
        public final boolean adaptiveBitrate;
        public final int width;
        public final int height;
        public final int fps;
        public final String pin;
        public final List<String> hostIps;
        public final String clientName;
        public final String clientIp;
        public final int streamFps;
        public final float mbps;
        public final float targetBitrateMbps;
        public final String error;

        public Status(
                boolean active, boolean starting, boolean dimmed, boolean audioOn,
                QualityPreset preset, boolean adaptiveBitrate, int width, int height, int fps,
                String pin, List<String> hostIps, String clientName, String clientIp,
                int streamFps, float mbps, float targetBitrateMbps, String error
        ) {
            this.active = active;
            this.starting = starting;
            this.dimmed = dimmed;
            this.audioOn = audioOn;
            this.preset = preset;
            this.adaptiveBitrate = adaptiveBitrate;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.pin = pin;
            this.hostIps = hostIps;
            this.clientName = clientName;
            this.clientIp = clientIp;
            this.streamFps = streamFps;
            this.mbps = mbps;
            this.targetBitrateMbps = targetBitrateMbps;
            this.error = error;
        }
    }

    private static final class ClientEndpoint {
        final InetAddress address;
        final int port;
        final String name;
        volatile long lastSeenMs;

        ClientEndpoint(InetAddress address, int port, String name, long nowMs) {
            this.address = address;
            this.port = port;
            this.name = name;
            this.lastSeenMs = nowMs;
        }
    }

    private final Context context;
    private final XServerView view;
    private final GameRecorder.AudioTap audioTap;
    private final TouchListener touchListener;
    private final GamepadListener gamepadListener;
    private final String gameTitle;
    private final String hostId = "orion-" + Integer.toHexString((int) (System.nanoTime() & 0xFFFFF));

    private MediaCodec encoder, audioEncoder;
    private Surface inputSurface;
    private InputStream audioIn;

    // Wi-Fi UDP sockets
    private DatagramSocket streamSock, discoverySock;
    private ExecutorService sendExecutor;

    // USB (ADB forward) loopback TCP socket
    private ServerSocket tcpServerSock;
    private volatile Socket tcpClientSock;
    private volatile OutputStream tcpClientOut;
    private volatile String tcpClientName = "";
    private ExecutorService tcpSendExecutor;
    private Thread tcpAcceptThread;

    private Thread controlThread, discoveryThread, drainThread, audioThread;

    private volatile boolean streaming, starting, paused, audioRunning, phoneDimmed;
    private volatile QualityPreset preset = QualityPreset.TABLET_FAST;
    private volatile boolean adaptiveBitrate = true;
    private volatile boolean audioWanted = true;
    private volatile String pin = "";
    private volatile String lastError = "";
    private volatile ClientEndpoint client;
    private volatile byte[] cachedSpsPps;
    private volatile byte[] cachedAudioConfig;

    private int width, height, targetFps;
    private volatile int activeBitrate;
    private int cleanPingStreak = 0;
    private long lastBitrateAdjustMs = 0L;

    private final AtomicInteger frameSeq = new AtomicInteger(0);
    private volatile int measuredFps;
    private volatile float measuredMbps;

    public GameStreamer(
            Context context,
            XServerView view,
            GameRecorder.AudioTap audioTap,
            String gameTitle,
            TouchListener touchListener,
            GamepadListener gamepadListener
    ) {
        this.context = context.getApplicationContext();
        this.view = view;
        this.audioTap = audioTap;
        this.gameTitle = gameTitle != null && !gameTitle.isEmpty() ? gameTitle : "Orion Game";
        this.touchListener = touchListener;
        this.gamepadListener = gamepadListener;
    }

    public boolean isStreaming() {
        return streaming || starting;
    }

    public boolean isPhoneDimmed() {
        return phoneDimmed;
    }

    public QualityPreset getPreset() {
        return preset;
    }

    public void setPreset(QualityPreset preset) {
        if (preset != null) this.preset = preset;
    }

    public boolean isAdaptiveBitrate() {
        return adaptiveBitrate;
    }

    public void setAdaptiveBitrate(boolean adaptive) {
        this.adaptiveBitrate = adaptive;
    }

    public boolean isAudioWanted() {
        return audioWanted;
    }

    public void setAudioWanted(boolean wanted) {
        this.audioWanted = wanted;
    }

    public String getPin() {
        return pin;
    }

    public void setPin(String pin) {
        this.pin = pin != null ? pin.trim() : "";
    }

    public synchronized void setPhoneDimmed(boolean dimmed) {
        this.phoneDimmed = dimmed && streaming;
        try {
            view.nativeSetPhoneDim(this.phoneDimmed);
        } catch (Throwable ignored) {
        }
    }

    public synchronized void setPaused(boolean pause) {
        if (!streaming || pause == paused) return;
        paused = pause;
        try {
            view.nativeSetRecordingPaused(pause);
        } catch (Throwable ignored) {
        }
    }

    public Status status() {
        ClientEndpoint c = client;
        String activeName = c != null ? c.name : (tcpClientSock != null ? tcpClientName : "");
        String activeAddr = c != null ? c.address.getHostAddress() : (tcpClientSock != null ? "USB (ADB)" : "");
        int baseBitrate = preset.bitrate;
        float targetMbps = (activeBitrate > 0 ? activeBitrate : baseBitrate) / 1_000_000f;
        return new Status(
                streaming,
                starting,
                phoneDimmed,
                streaming ? audioRunning : isAudioWanted(),
                preset,
                adaptiveBitrate,
                width,
                height,
                targetFps,
                pin,
                DisplayLinkProtocol.NetworkUtil.INSTANCE.localIpAddresses(),
                activeName,
                activeAddr,
                measuredFps,
                measuredMbps,
                targetMbps,
                lastError
        );
    }

    public synchronized boolean start() {
        if (isStreaming()) return true;

        int[] cap = new int[2];
        try {
            view.nativeGetCaptureSize(cap);
        } catch (Throwable ignored) {
        }
        int vw = cap[0] > 0 && cap[1] > 0 ? cap[0] : view.getWidth();
        int vh = cap[0] > 0 && cap[1] > 0 ? cap[1] : view.getHeight();
        if (vw <= 0 || vh <= 0) {
            lastError = "Renderer surface not ready yet";
            return false;
        }

        starting = true;
        lastError = "";
        measuredFps = 0;
        measuredMbps = 0f;
        cachedSpsPps = null;
        cachedAudioConfig = null;
        client = null;
        tcpClientName = "";
        paused = false;
        cleanPingStreak = 0;

        try {
            int shortTarget = preset.shortSide;
            int maxLong;
            if (preset == QualityPreset.FHD_ULTRA) {
                maxLong = 2560;
            } else if (preset == QualityPreset.HD_BALANCED) {
                maxLong = 1728;
            } else {
                maxLong = 1280;
            }
            int baseBitrate = preset.bitrate;
            int baseFps = preset.fps;

            Pair<Integer, Integer> aligned = DisplayLinkProtocol.INSTANCE.computeAlignedStreamSize(vw, vh, shortTarget, maxLong);
            width = aligned.getFirst();
            height = aligned.getSecond();
            targetFps = baseFps;
            activeBitrate = baseBitrate;

            EncoderSelection enc = findEncoder(vw, vh, width, height, activeBitrate, targetFps);
            if (enc == null) {
                lastError = "No hardware H.264 encoder available for " + width + "x" + height;
                return false;
            }
            width = enc.width;
            height = enc.height;
            targetFps = enc.fps;

            encoder = MediaCodec.createByCodecName(enc.codecName);
            try {
                encoder.configure(lowLatencyAvcFormat(width, height, activeBitrate, targetFps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Exception e) {
                encoder.configure(minimalAvcFormat(width, height, activeBitrate, targetFps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }

            inputSurface = encoder.createInputSurface();
            encoder.start();

                streamSock = new DatagramSocket(new InetSocketAddress(DisplayLinkProtocol.DEFAULT_STREAM_PORT));
                streamSock.setReuseAddress(true);
                streamSock.setSendBufferSize(512 * 1024);
                streamSock.setReceiveBufferSize(128 * 1024);
                streamSock.setSoTimeout(500);
                try {
                    streamSock.setTrafficClass(0xB8);
                } catch (Throwable ignored) {
                }
                sendExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "GameStreamer-tx"));
                try {
                    tcpServerSock = new ServerSocket();
                    tcpServerSock.setReuseAddress(true);
                    tcpServerSock.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), DisplayLinkProtocol.DEFAULT_STREAM_PORT), 2);
                    tcpSendExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "GameStreamer-tcptx"));
                } catch (Throwable ignored) {
                }

            view.nativeSetRecordingPaused(false);
            if (!view.nativeStartRecording(inputSurface, targetFps)) {
                lastError = "Renderer could not attach Display Link surface";
                cleanup(true);
                return false;
            }

            streaming = true;
            if (isAudioWanted()) startAudio();

            drainThread = new Thread(this::drainVideoLoop, "GameStreamer-video");
            drainThread.start();

            controlThread = new Thread(this::controlRxLoop, "GameStreamer-ctrl");
            controlThread.start();
            discoveryThread = new Thread(this::discoveryLoop, "GameStreamer-disc");
            discoveryThread.start();
            if (tcpServerSock != null) {
                tcpAcceptThread = new Thread(this::tcpAcceptLoop, "GameStreamer-tcpacc");
                tcpAcceptThread.start();
            }
            requestSyncFrame();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Display Link start failed", t);
            lastError = t.getMessage() != null ? t.getMessage() : "Could not start Display Link";
            cleanup(true);
            return false;
        } finally {
            starting = false;
        }
    }

    public synchronized void stop() {
        if (!streaming && !starting) {
            setPhoneDimmed(false);
            return;
        }
        streaming = false;
        phoneDimmed = false;
        try {
            view.nativeSetPhoneDim(false);
        } catch (Throwable ignored) {
        }
        if (gamepadListener != null) gamepadListener.onRemoteGamepadRelease();

        byte[] bye = DisplayLinkProtocol.INSTANCE.packPacket(
                DisplayLinkProtocol.TYPE_BYE, 0, 0, 0, 1, 0, null, 0, 0
        );
        ClientEndpoint c = client;
        DatagramSocket s = streamSock;
        if (c != null && s != null) {
            try {
                s.send(new DatagramPacket(bye, bye.length, c.address, c.port));
            } catch (Throwable ignored) {
            }
        }
        cleanup(true);
    }

    private static final class EncoderSelection {
        final String codecName;
        final int width;
        final int height;
        final int fps;

        EncoderSelection(String codecName, int width, int height, int fps) {
            this.codecName = codecName;
            this.width = width;
            this.height = height;
            this.fps = fps;
        }
    }

    private EncoderSelection findEncoder(int srcW, int srcH, int w, int h, int bitrate, int fps) {
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        List<int[]> candidates = new ArrayList<>();
        candidates.add(new int[] {w, h, fps});
        if (fps > 30) {
            candidates.add(new int[] {w, h, 30});
        }
        if (w > 1920) {
            Pair<Integer, Integer> cap1920 = DisplayLinkProtocol.INSTANCE.computeAlignedStreamSize(srcW, srcH, h, 1920);
            candidates.add(new int[] {cap1920.getFirst(), cap1920.getSecond(), fps});
            if (fps > 30) candidates.add(new int[] {cap1920.getFirst(), cap1920.getSecond(), 30});
        }
        if (Math.min(w, h) > 720) {
            Pair<Integer, Integer> hd = DisplayLinkProtocol.INSTANCE.computeAlignedStreamSize(srcW, srcH, 720, 1728);
            candidates.add(new int[] {hd.getFirst(), hd.getSecond(), fps});
            if (fps > 30) candidates.add(new int[] {hd.getFirst(), hd.getSecond(), 30});
        }
        if (Math.min(w, h) > 544) {
            Pair<Integer, Integer> sd = DisplayLinkProtocol.INSTANCE.computeAlignedStreamSize(srcW, srcH, 544, 1280);
            candidates.add(new int[] {sd.getFirst(), sd.getSecond(), Math.min(fps, 30)});
        }
        candidates.add(new int[] {848, 480, Math.min(fps, 30)});
        candidates.add(new int[] {640, 368, 24});

        for (int[] c : candidates) {
            int cw = c[0];
            int ch = c[1];
            int cfps = c[2];
            MediaFormat probe = minimalAvcFormat(cw, ch, bitrate, cfps);
            String found = list.findEncoderForFormat(probe);
            if (found != null) {
                return new EncoderSelection(found, cw, ch, cfps);
            }
            EncoderSelection capMatched = findCapableHardwareAvc(list, cw, ch, cfps);
            if (capMatched != null) {
                return capMatched;
            }
        }
        return null;
    }

    private EncoderSelection findCapableHardwareAvc(MediaCodecList list, int w, int h, int fps) {
        EncoderSelection softwareFallback = null;
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder()) continue;
            for (String type : info.getSupportedTypes()) {
                if (!type.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_AVC)) continue;
                try {
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                    MediaCodecInfo.VideoCapabilities vcaps = caps != null ? caps.getVideoCapabilities() : null;
                    if (vcaps == null) continue;
                    int aw = Math.max(2, vcaps.getWidthAlignment());
                    int ah = Math.max(2, vcaps.getHeightAlignment());
                    int alignedW = ((w + aw / 2) / aw) * aw;
                    int alignedH = ((h + ah / 2) / ah) * ah;
                    if (vcaps.isSizeSupported(alignedW, alignedH)) {
                        boolean sw = Build.VERSION.SDK_INT >= 29
                                ? info.isSoftwareOnly()
                                : (info.getName().toLowerCase().contains("omx.google") || info.getName().toLowerCase().contains("c2.android"));
                        if (!sw) return new EncoderSelection(info.getName(), alignedW, alignedH, fps);
                        if (softwareFallback == null) {
                            softwareFallback = new EncoderSelection(info.getName(), alignedW, alignedH, fps);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return softwareFallback;
    }

    private MediaFormat minimalAvcFormat(int w, int h, int bitrate, int fps) {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        return f;
    }

    private MediaFormat lowLatencyAvcFormat(int w, int h, int bitrate, int fps) {
        MediaFormat f = minimalAvcFormat(w, h, bitrate, fps);
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        if (Build.VERSION.SDK_INT >= 23) {
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            f.setInteger(MediaFormat.KEY_LATENCY, 0);
        }
        return f;
    }

    private void requestSyncFrame() {
        MediaCodec mc = encoder;
        if (mc == null || !streaming) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            mc.setParameters(b);
        } catch (Throwable ignored) {
        }
    }

    private void adjustAdaptiveBitrate(int droppedDelta, int rttMs) {
        if (!adaptiveBitrate) return;
        MediaCodec mc = encoder;
        if (mc == null || !streaming) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastBitrateAdjustMs < 1_500L) return;

        int maxRate = preset.bitrate;
        int minRate = Math.max(1_500_000, maxRate / 3);
        int cur = activeBitrate > 0 ? activeBitrate : maxRate;
        int next = cur;

        if (droppedDelta > 1 || rttMs > 95) {
            cleanPingStreak = 0;
            next = Math.max(minRate, Math.round(cur * 0.78f));
        } else if (droppedDelta == 0 && rttMs < 55) {
            cleanPingStreak++;
            if (cleanPingStreak >= 5 && cur < maxRate) {
                cleanPingStreak = 0;
                next = Math.min(maxRate, Math.round(cur * 1.15f));
            }
        }
        if (next != cur) {
            activeBitrate = next;
            lastBitrateAdjustMs = now;
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next);
                mc.setParameters(b);
            } catch (Throwable ignored) {
            }
        }
    }

    private void drainVideoLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long winStart = SystemClock.elapsedRealtime();
        int framesSent = 0;
        long bytesSent = 0L;

        while (streaming) {
            MediaCodec mc = encoder;
            if (mc == null) break;
            try {
                int idx = mc.dequeueOutputBuffer(info, 15_000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    extractSpsPpsFromFormat(mc.getOutputFormat());
                    continue;
                }
                if (idx < 0) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - winStart >= 1_000L) {
                        measuredFps = (int) (framesSent * 1000L / Math.max(1L, now - winStart));
                        measuredMbps = (bytesSent * 8f / Math.max(0.1f, (now - winStart) / 1000f)) / 1_000_000f;
                        framesSent = 0;
                        bytesSent = 0L;
                        winStart = now;
                    }
                    continue;
                }

                ByteBuffer buf = mc.getOutputBuffer(idx);
                if (buf != null && info.size > 0) {
                    byte[] raw = new byte[info.size];
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    buf.get(raw);

                    boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (isConfig) {
                        cachedSpsPps = raw;
                    } else {
                        boolean hasTarget = (client != null || tcpClientOut != null);
                        if (hasTarget) {
                            byte[] sps = cachedSpsPps;
                            byte[] payload;
                            int pktFlags = isKey ? DisplayLinkProtocol.FLAG_KEY_FRAME : 0;
                            if (isKey && sps != null && sps.length > 0 && !startsWithBytes(raw, sps)) {
                                payload = new byte[sps.length + raw.length];
                                System.arraycopy(sps, 0, payload, 0, sps.length);
                                System.arraycopy(raw, 0, payload, sps.length, raw.length);
                                pktFlags |= DisplayLinkProtocol.FLAG_HAS_CONFIG;
                            } else {
                                payload = raw;
                            }

                            int seq = frameSeq.incrementAndGet();
                            int stamp = (int) (SystemClock.elapsedRealtime() & 0xFFFFFFFFL);

                                ClientEndpoint target = client;
                                if (target != null) {
                                    List<byte[]> frags = DisplayLinkProtocol.INSTANCE.fragmentVideoFrame(
                                            seq, payload, pktFlags, stamp, DisplayLinkProtocol.MAX_FRAG_PAYLOAD
                                    );
                                    sendBatch(target, frags, isKey);
                                }
                                if (tcpClientOut != null) {
                                    byte[] fullPkt = DisplayLinkProtocol.INSTANCE.packPacket(
                                            DisplayLinkProtocol.TYPE_VIDEO_FRAG,
                                            pktFlags,
                                            seq,
                                            0,
                                            1,
                                            stamp,
                                            payload,
                                            0,
                                            payload.length
                                    );
                                    sendTcpFrame(fullPkt, isKey);
                                }
                            framesSent++;
                            bytesSent += payload.length;
                        }
                    }
                }
                mc.releaseOutputBuffer(idx, false);

                long now = SystemClock.elapsedRealtime();
                if (now - winStart >= 1_000L) {
                    measuredFps = (int) (framesSent * 1000L / Math.max(1L, now - winStart));
                    measuredMbps = (bytesSent * 8f / Math.max(0.1f, (now - winStart) / 1000f)) / 1_000_000f;
                    framesSent = 0;
                    bytesSent = 0L;
                    winStart = now;
                }
            } catch (Throwable t) {
                if (streaming) Log.w(TAG, "Video drain error: " + t);
            }
        }
    }

    private void extractSpsPpsFromFormat(MediaFormat fmt) {
        if (fmt == null) return;
        ByteBuffer csd0 = fmt.getByteBuffer("csd-0");
        ByteBuffer csd1 = fmt.getByteBuffer("csd-1");
        if (csd0 == null && csd1 == null) return;
        int s0 = csd0 != null ? csd0.remaining() : 0;
        int s1 = csd1 != null ? csd1.remaining() : 0;
        byte[] merged = new byte[s0 + s1];
        if (csd0 != null) csd0.get(merged, 0, s0);
        if (csd1 != null) csd1.get(merged, s0, s1);
        if (merged.length > 0) cachedSpsPps = merged;
    }

    private boolean startsWithBytes(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }

    private void startAudio() {
        if (audioTap == null) return;
        try {
            InputStream in = audioTap.openRecordingTap();
            if (in == null) return;

            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_SAMPLE_RATE, 2);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 96_000);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_CHUNK_BYTES * 2);

            audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            audioEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            audioEncoder.start();
            audioIn = in;
            audioRunning = true;
            audioThread = new Thread(this::feedAndDrainAudioLoop, "GameStreamer-audio");
            audioThread.start();
        } catch (Throwable t) {
            Log.w(TAG, "Display Link audio unavailable: " + t);
            stopAudio();
        }
    }

    private void feedAndDrainAudioLoop() {
        byte[] pcm = new byte[AUDIO_CHUNK_BYTES];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int audSeq = 0;
        while (streaming && audioRunning) {
            InputStream in = audioIn;
            MediaCodec ac = audioEncoder;
            if (in == null || ac == null) break;
            try {
                int avail = in.available();
                if (paused) {
                    while (avail > 0) {
                        int n = in.read(pcm, 0, Math.min(avail, pcm.length));
                        if (n <= 0) break;
                        avail -= n;
                    }
                    Thread.sleep(15);
                    continue;
                }
                if (avail < AUDIO_CHUNK_BYTES) {
                    Thread.sleep(5);
                    continue;
                }
                int got = 0;
                while (got < AUDIO_CHUNK_BYTES && streaming && audioRunning) {
                    int n = in.read(pcm, got, AUDIO_CHUNK_BYTES - got);
                    if (n < 0) throw new IOException("audio tap EOF");
                    got += n;
                }
                int inIdx = ac.dequeueInputBuffer(8_000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = ac.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        inBuf.put(pcm, 0, AUDIO_CHUNK_BYTES);
                        ac.queueInputBuffer(inIdx, 0, AUDIO_CHUNK_BYTES, SystemClock.elapsedRealtime() * 1000L, 0);
                    }
                }
                while (streaming && audioRunning) {
                    int outIdx = ac.dequeueOutputBuffer(info, 0);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        ByteBuffer csd = ac.getOutputFormat().getByteBuffer("csd-0");
                        if (csd != null && csd.remaining() > 0) {
                            byte[] cfg = new byte[csd.remaining()];
                            csd.get(cfg);
                            cachedAudioConfig = cfg;
                        }
                    } else if (outIdx >= 0) {
                        ByteBuffer out = ac.getOutputBuffer(outIdx);
                        if (out != null && info.size > 0) {
                            byte[] bytes = new byte[info.size];
                            out.position(info.offset);
                            out.limit(info.offset + info.size);
                            out.get(bytes);
                            boolean cfgFlag = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            if (cfgFlag) cachedAudioConfig = bytes;
                            int flags = cfgFlag ? DisplayLinkProtocol.FLAG_HAS_CONFIG : 0;
                            byte[] pkt = DisplayLinkProtocol.INSTANCE.packPacket(
                                    DisplayLinkProtocol.TYPE_AUDIO_AAC,
                                    flags,
                                    audSeq++,
                                    0,
                                    1,
                                    0,
                                    bytes,
                                    0,
                                    bytes.length
                            );

                                ClientEndpoint target = client;
                                if (target != null) {
                                    sendSingle(target, pkt);
                                }
                                if (tcpClientOut != null) {
                                    sendTcpFrame(pkt);
                                }
                        }
                        ac.releaseOutputBuffer(outIdx, false);
                    } else {
                        break;
                    }
                }
            } catch (Throwable t) {
                if (streaming && audioRunning) Log.w(TAG, "Audio loop ended: " + t);
                break;
            }
        }
    }

    private void controlRxLoop() {
        byte[] buf = new byte[2048];
        DatagramPacket dp = new DatagramPacket(buf, buf.length);
        while (streaming) {
            DatagramSocket sock = streamSock;
            if (sock == null) break;
            try {
                sock.receive(dp);
                long now = SystemClock.elapsedRealtime();
                DisplayLinkProtocol.PacketHeader hdr = DisplayLinkProtocol.INSTANCE.parseHeader(dp.getData(), dp.getLength());
                if (hdr == null) continue;

                InetAddress sender = dp.getAddress();
                int senderPort = dp.getPort();

                switch (hdr.getType()) {
                    case DisplayLinkProtocol.TYPE_HELLO: {
                        Pair<String, String> parsed = DisplayLinkProtocol.INSTANCE.parseHelloPayload(
                                dp.getData(), hdr.getPayloadOffset(), hdr.getPayloadLength()
                        );
                        String cname = parsed != null ? parsed.getFirst() : "Display Receiver";
                        String rxPin = parsed != null ? parsed.getSecond() : "";
                        String requiredPin = pin;
                        if (!requiredPin.isEmpty() && !requiredPin.equals(rxPin)) {
                            byte[] rejJson = DisplayLinkProtocol.INSTANCE.encodeHelloAck(
                                    false, "Wrong PIN entered", 0, 0, 0, false, null, null
                            );
                            byte[] rej = DisplayLinkProtocol.INSTANCE.packPacket(
                                    DisplayLinkProtocol.TYPE_HELLO_ACK, 0, 0, 0, 1, 0, rejJson, 0, rejJson.length
                            );
                            sendTo(sender, senderPort, rej);
                        } else {
                            client = new ClientEndpoint(sender, senderPort, cname, now);
                            byte[] ackJson = DisplayLinkProtocol.INSTANCE.encodeHelloAck(
                                    true, "", width, height, targetFps, audioRunning, cachedSpsPps, cachedAudioConfig
                            );
                            byte[] ack = DisplayLinkProtocol.INSTANCE.packPacket(
                                    DisplayLinkProtocol.TYPE_HELLO_ACK, 0, 0, 0, 1, 0, ackJson, 0, ackJson.length
                            );
                            sendTo(sender, senderPort, ack);
                            requestSyncFrame();
                        }
                        break;
                    }
                    case DisplayLinkProtocol.TYPE_REQ_IDR: {
                        ClientEndpoint c = client;
                        if (c != null && c.address.equals(sender)) {
                            c.lastSeenMs = now;
                            requestSyncFrame();
                        }
                        break;
                    }
                    case DisplayLinkProtocol.TYPE_PING: {
                        ClientEndpoint c = client;
                        if (c != null && c.address.equals(sender)) {
                            c.lastSeenMs = now;
                        }
                        Pair<Long, Integer> metrics = DisplayLinkProtocol.INSTANCE.decodePingMetrics(
                                dp.getData(), hdr.getPayloadOffset(), hdr.getPayloadLength()
                        );
                        if (metrics != null) {
                            adjustAdaptiveBitrate(metrics.getSecond(), 0);
                        }
                        byte[] payload = new byte[hdr.getPayloadLength()];
                        System.arraycopy(dp.getData(), hdr.getPayloadOffset(), payload, 0, payload.length);
                        byte[] pong = DisplayLinkProtocol.INSTANCE.packPacket(
                                DisplayLinkProtocol.TYPE_PONG, 0, 0, 0, 1, 0, payload, 0, payload.length
                        );
                        sendTo(sender, senderPort, pong);
                        break;
                    }
                    case DisplayLinkProtocol.TYPE_TOUCH: {
                        ClientEndpoint c = client;
                        if (c != null && c.address.equals(sender)) {
                            c.lastSeenMs = now;
                            handleRemoteTouchPacket(dp.getData(), hdr);
                        }
                        break;
                    }
                    case DisplayLinkProtocol.TYPE_GAMEPAD: {
                        ClientEndpoint c = client;
                        if (c != null && c.address.equals(sender)) {
                            c.lastSeenMs = now;
                            handleRemoteGamepadPacket(dp.getData(), hdr);
                        }
                        break;
                    }
                    case DisplayLinkProtocol.TYPE_BYE: {
                        ClientEndpoint c = client;
                        if (c != null && c.address.equals(sender)) {
                            client = null;
                            measuredFps = 0;
                            measuredMbps = 0f;
                            if (gamepadListener != null) gamepadListener.onRemoteGamepadRelease();
                        }
                        break;
                    }
                }
            } catch (SocketTimeoutException e) {
                ClientEndpoint c = client;
                if (c != null && SystemClock.elapsedRealtime() - c.lastSeenMs > 10_000L) {
                    client = null;
                    measuredFps = 0;
                    measuredMbps = 0f;
                    if (gamepadListener != null) gamepadListener.onRemoteGamepadRelease();
                }
            } catch (Throwable t) {
                if (streaming) Log.w(TAG, "Control loop error: " + t);
            }
        }
    }

    private void handleRemoteTouchPacket(byte[] data, DisplayLinkProtocol.PacketHeader hdr) {
        if (touchListener == null) return;
        DisplayLinkProtocol.TouchEvent ev = DisplayLinkProtocol.INSTANCE.decodeTouchPayload(
                data, hdr.getPayloadOffset(), hdr.getPayloadLength()
        );
        if (ev != null) {
            touchListener.onRemoteTouch(ev.getAction(), ev.getXNorm(), ev.getYNorm());
        }
    }

    private void handleRemoteGamepadPacket(byte[] data, DisplayLinkProtocol.PacketHeader hdr) {
        if (gamepadListener == null) return;
        DisplayLinkProtocol.GamepadPayload gp = DisplayLinkProtocol.INSTANCE.decodeGamepadPayload(
                data, hdr.getPayloadOffset(), hdr.getPayloadLength()
        );
        if (gp != null) {
            gamepadListener.onRemoteGamepad(
                    gp.getButtons(),
                    gp.getDpadMask(),
                    gp.getLx(),
                    gp.getLy(),
                    gp.getRx(),
                    gp.getRy(),
                    gp.getLt(),
                    gp.getRt()
            );
        }
    }

    private void discoveryLoop() {
        try {
            discoverySock = new DatagramSocket(DisplayLinkProtocol.DISCOVERY_PORT);
            discoverySock.setReuseAddress(true);
            discoverySock.setBroadcast(true);
            discoverySock.setSoTimeout(800);
        } catch (Throwable t) {
            try {
                discoverySock = new DatagramSocket();
                discoverySock.setBroadcast(true);
                discoverySock.setSoTimeout(800);
            } catch (Throwable ignored) {
                return;
            }
        }

        byte[] rxBuf = new byte[512];
        DatagramPacket dp = new DatagramPacket(rxBuf, rxBuf.length);
        long lastAdvertiseMs = 0L;

        while (streaming) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastAdvertiseMs >= 900L) {
                lastAdvertiseMs = now;
                byte[] beacon = buildBeaconPacket();
                for (InetAddress bcast : DisplayLinkProtocol.NetworkUtil.INSTANCE.broadcastTargets()) {
                    try {
                        discoverySock.send(new DatagramPacket(beacon, beacon.length, bcast, DisplayLinkProtocol.DISCOVERY_PORT));
                    } catch (Throwable ignored) {
                    }
                }
            }
            try {
                discoverySock.receive(dp);
                DisplayLinkProtocol.PacketHeader hdr = DisplayLinkProtocol.INSTANCE.parseHeader(dp.getData(), dp.getLength());
                if (hdr != null && hdr.getType() == DisplayLinkProtocol.TYPE_DISCOVER_PROBE) {
                    byte[] beacon = buildBeaconPacket();
                    discoverySock.send(new DatagramPacket(beacon, beacon.length, dp.getAddress(), dp.getPort()));
                }
            } catch (SocketTimeoutException ignored) {
            } catch (Throwable t) {
                if (streaming) break;
            }
        }
    }

    private byte[] buildBeaconPacket() {
        String phoneName = (Build.MANUFACTURER + " " + Build.MODEL).trim();
        byte[] json = DisplayLinkProtocol.INSTANCE.encodeDiscoverBeacon(
                hostId,
                phoneName,
                gameTitle,
                DisplayLinkProtocol.DEFAULT_STREAM_PORT,
                width,
                height,
                targetFps,
                !pin.isEmpty(),
                audioRunning
        );
        return DisplayLinkProtocol.INSTANCE.packPacket(
                DisplayLinkProtocol.TYPE_DISCOVER_BEACON, 0, 0, 0, 1, 0, json, 0, json.length
        );
    }

    private final AtomicInteger pendingUdpFrames = new AtomicInteger(0);
    private final AtomicInteger pendingTcpFrames = new AtomicInteger(0);

    private void sendBatch(ClientEndpoint target, List<byte[]> pkts, boolean isKey) {
        ExecutorService exec = sendExecutor;
        if (exec == null || exec.isShutdown() || pkts.isEmpty()) return;
        int qDepth = pendingUdpFrames.get();
        if (!isKey && qDepth >= 2) {
            requestSyncFrame();
            return;
        }
        if (qDepth >= 4) return;
        pendingUdpFrames.incrementAndGet();
        final List<byte[]> copy = new ArrayList<>(pkts);
        exec.execute(() -> {
            try {
                DatagramSocket sock = streamSock;
                if (sock == null || sock.isClosed()) return;
                for (byte[] pkt : copy) {
                    try {
                        sock.send(new DatagramPacket(pkt, pkt.length, target.address, target.port));
                    } catch (Throwable ignored) {
                    }
                }
            } finally {
                pendingUdpFrames.decrementAndGet();
            }
        });
    }

    private void sendSingle(ClientEndpoint target, byte[] pkt) {
        ExecutorService exec = sendExecutor;
        if (exec == null || exec.isShutdown()) return;
        exec.execute(() -> {
            DatagramSocket sock = streamSock;
            if (sock == null || sock.isClosed()) return;
            try {
                sock.send(new DatagramPacket(pkt, pkt.length, target.address, target.port));
            } catch (Throwable ignored) {
            }
        });
    }

    private void sendTo(InetAddress dst, int port, byte[] pkt) {
        DatagramSocket sock = streamSock;
        if (sock == null || sock.isClosed()) return;
        try {
            sock.send(new DatagramPacket(pkt, pkt.length, dst, port));
        } catch (Throwable ignored) {
        }
    }

    private void stopAudio() {
        audioRunning = false;
        try {
            if (audioIn != null) audioIn.close();
        } catch (IOException ignored) {
        }
        audioIn = null;
        if (audioTap != null) {
            try {
                audioTap.stopRecordingTap();
            } catch (Throwable ignored) {
            }
        }
        try {
            if (audioEncoder != null) audioEncoder.stop();
        } catch (Throwable ignored) {
        }
        try {
            if (audioEncoder != null) audioEncoder.release();
        } catch (Throwable ignored) {
        }
        audioEncoder = null;
    }

    private void cleanup(boolean stopNative) {
        streaming = false;
        phoneDimmed = false;
        if (gamepadListener != null) gamepadListener.onRemoteGamepadRelease();
        if (stopNative) {
            try {
                view.nativeSetPhoneDim(false);
            } catch (Throwable ignored) {
            }
            try {
                view.nativeStopRecording();
            } catch (Throwable ignored) {
            }
        }
        stopAudio();
        try {
            if (discoverySock != null) discoverySock.close();
        } catch (Throwable ignored) {
        }
        discoverySock = null;
        try {
            if (streamSock != null) streamSock.close();
        } catch (Throwable ignored) {
        }
        streamSock = null;
        pendingUdpFrames.set(0);
        if (sendExecutor != null) {
            sendExecutor.shutdownNow();
            sendExecutor = null;
        }
        closeActiveTcpClient();
        try {
            if (tcpServerSock != null) tcpServerSock.close();
        } catch (Throwable ignored) {
        }
        tcpServerSock = null;
        pendingTcpFrames.set(0);
        if (tcpSendExecutor != null) {
            tcpSendExecutor.shutdownNow();
            tcpSendExecutor = null;
        }
        try {
            if (encoder != null) encoder.stop();
        } catch (Throwable ignored) {
        }
        try {
            if (encoder != null) encoder.release();
        } catch (Throwable ignored) {
        }
        encoder = null;
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
        client = null;
        paused = false;
        measuredFps = 0;
        measuredMbps = 0f;
    }

    private void sendTcpFrame(byte[] pkt) {
        sendTcpFrame(pkt, true);
    }

    private void sendTcpFrame(byte[] pkt, boolean isImportant) {
        ExecutorService exec = tcpSendExecutor;
        if (exec == null || exec.isShutdown()) return;
        int qDepth = pendingTcpFrames.get();
        if (!isImportant && qDepth >= 2) {
            requestSyncFrame();
            return;
        }
        if (qDepth >= 4) return;
        pendingTcpFrames.incrementAndGet();
        exec.execute(() -> {
            try {
                OutputStream out = tcpClientOut;
                if (out == null) return;
                try {
                    DisplayLinkProtocol.INSTANCE.writeStreamFrame(out, pkt);
                    out.flush();
                } catch (Throwable ignored) {
                    closeActiveTcpClient();
                }
            } finally {
                pendingTcpFrames.decrementAndGet();
            }
        });
    }

    private void tcpAcceptLoop() {
        while (streaming) {
            ServerSocket srv = tcpServerSock;
            if (srv == null || srv.isClosed()) break;
            try {
                Socket sock = srv.accept();
                if (!streaming) {
                    try { sock.close(); } catch (Throwable ignored) {}
                    break;
                }
                closeActiveTcpClient();
                sock.setTcpNoDelay(true);
                sock.setSendBufferSize(512 * 1024);
                tcpClientSock = sock;
                tcpClientOut = sock.getOutputStream();
                tcpClientName = "USB (ADB)";

                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                while (streaming && tcpClientSock == sock) {
                    byte[] frame = DisplayLinkProtocol.INSTANCE.readStreamFrame(in);
                    if (frame == null) break;
                    DisplayLinkProtocol.PacketHeader hdr = DisplayLinkProtocol.INSTANCE.parseHeader(frame, frame.length);
                    if (hdr == null) continue;

                    switch (hdr.getType()) {
                        case DisplayLinkProtocol.TYPE_HELLO: {
                            Pair<String, String> parsed = DisplayLinkProtocol.INSTANCE.parseHelloPayload(
                                    frame, hdr.getPayloadOffset(), hdr.getPayloadLength()
                            );
                            String cname = parsed != null ? parsed.getFirst() : "PC (USB ADB)";
                            String rxPin = parsed != null ? parsed.getSecond() : "";
                            String requiredPin = pin;
                            if (!requiredPin.isEmpty() && !requiredPin.equals(rxPin)) {
                                byte[] rejJson = DisplayLinkProtocol.INSTANCE.encodeHelloAck(
                                        false, "Wrong PIN entered", 0, 0, 0, false, null, null
                                );
                                byte[] rej = DisplayLinkProtocol.INSTANCE.packPacket(
                                        DisplayLinkProtocol.TYPE_HELLO_ACK, 0, 0, 0, 1, 0, rejJson, 0, rejJson.length
                                );
                                DisplayLinkProtocol.INSTANCE.writeStreamFrame(out, rej);
                                out.flush();
                                closeActiveTcpClient();
                            } else {
                                tcpClientName = cname;
                                byte[] ackJson = DisplayLinkProtocol.INSTANCE.encodeHelloAck(
                                        true, "", width, height, targetFps, audioRunning, cachedSpsPps, cachedAudioConfig
                                );
                                byte[] ack = DisplayLinkProtocol.INSTANCE.packPacket(
                                        DisplayLinkProtocol.TYPE_HELLO_ACK, 0, 0, 0, 1, 0, ackJson, 0, ackJson.length
                                );
                                DisplayLinkProtocol.INSTANCE.writeStreamFrame(out, ack);
                                out.flush();
                                requestSyncFrame();
                            }
                            break;
                        }
                        case DisplayLinkProtocol.TYPE_REQ_IDR:
                            requestSyncFrame();
                            break;
                        case DisplayLinkProtocol.TYPE_PING: {
                            byte[] payload = new byte[hdr.getPayloadLength()];
                            System.arraycopy(frame, hdr.getPayloadOffset(), payload, 0, payload.length);
                            byte[] pong = DisplayLinkProtocol.INSTANCE.packPacket(
                                    DisplayLinkProtocol.TYPE_PONG, 0, 0, 0, 1, 0, payload, 0, payload.length
                            );
                            DisplayLinkProtocol.INSTANCE.writeStreamFrame(out, pong);
                            out.flush();
                            break;
                        }
                        case DisplayLinkProtocol.TYPE_TOUCH:
                            handleRemoteTouchPacket(frame, hdr);
                            break;
                        case DisplayLinkProtocol.TYPE_GAMEPAD:
                            handleRemoteGamepadPacket(frame, hdr);
                            break;
                        case DisplayLinkProtocol.TYPE_BYE:
                            closeActiveTcpClient();
                            break;
                    }
                }
                closeActiveTcpClient();
            } catch (Throwable t) {
                if (streaming) Log.d(TAG, "TCP ADB accept cycle: " + t.getMessage());
                closeActiveTcpClient();
            }
        }
    }

    private void closeActiveTcpClient() {
        tcpClientOut = null;
        Socket sock = tcpClientSock;
        tcpClientSock = null;
        tcpClientName = "";
        if (sock != null) {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }
}
