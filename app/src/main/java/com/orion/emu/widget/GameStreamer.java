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
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Orion Host streamer for Display Link: encodes finished GL frames (before virtual touch controls)
 * through a zero-B-frame hardware H.264 MediaCodec Surface, streams MTU-sized UDP packets +
 * optional AAC game audio to a tablet/phone receiver, and dispatches normalized touch input back.
 */
public class GameStreamer {
    private static final String TAG = "GameStreamer";
    private static final int AUDIO_SAMPLE_RATE = 48_000;
    private static final int AUDIO_CHUNK_BYTES = 1024 * 4;

    public enum QualityPreset {
        TABLET_FAST(540, 60, 4_500_000, "540p60 · Fast (Tablet)"),
        HD_BALANCED(720, 60, 7_000_000, "720p60 · HD"),
        WIFI_SAFE(540, 30, 3_000_000, "540p30 · Low Wi-Fi");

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

    public static final class Status {
        public final boolean active;
        public final boolean starting;
        public final boolean dimmed;
        public final boolean audioOn;
        public final QualityPreset preset;
        public final int width;
        public final int height;
        public final int fps;
        public final String pin;
        public final List<String> hostIps;
        public final String clientName;
        public final String clientIp;
        public final int streamFps;
        public final float mbps;
        public final String error;

        public Status(
                boolean active, boolean starting, boolean dimmed, boolean audioOn,
                QualityPreset preset, int width, int height, int fps,
                String pin, List<String> hostIps, String clientName, String clientIp,
                int streamFps, float mbps, String error
        ) {
            this.active = active;
            this.starting = starting;
            this.dimmed = dimmed;
            this.audioOn = audioOn;
            this.preset = preset;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.pin = pin;
            this.hostIps = hostIps;
            this.clientName = clientName;
            this.clientIp = clientIp;
            this.streamFps = streamFps;
            this.mbps = mbps;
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
    private final String gameTitle;
    private final String hostId = "orion-" + Integer.toHexString((int) (System.nanoTime() & 0xFFFFF));

    private MediaCodec encoder, audioEncoder;
    private Surface inputSurface;
    private InputStream audioIn;
    private DatagramSocket streamSock, discoverySock;
    private ExecutorService sendExecutor;
    private Thread controlThread, discoveryThread, drainThread, audioThread;

    private volatile boolean streaming, starting, paused, audioRunning, phoneDimmed;
    private volatile boolean audioWanted = true;
    private volatile QualityPreset preset = QualityPreset.TABLET_FAST;
    private volatile String pin = "";
    private volatile String lastError = "";
    private volatile ClientEndpoint client;
    private volatile byte[] cachedSpsPps;
    private volatile byte[] cachedAudioConfig;

    private int width, height, targetFps;
    private final AtomicInteger frameSeq = new AtomicInteger(0);
    private volatile int measuredFps;
    private volatile float measuredMbps;

    public GameStreamer(
            Context context,
            XServerView view,
            GameRecorder.AudioTap audioTap,
            String gameTitle,
            TouchListener touchListener
    ) {
        this.context = context.getApplicationContext();
        this.view = view;
        this.audioTap = audioTap;
        this.gameTitle = gameTitle != null && !gameTitle.isEmpty() ? gameTitle : "Orion Game";
        this.touchListener = touchListener;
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
        return new Status(
                streaming,
                starting,
                phoneDimmed,
                audioRunning,
                preset,
                width,
                height,
                targetFps,
                pin,
                DisplayLinkProtocol.NetworkUtil.INSTANCE.localIpAddresses(),
                c != null ? c.name : "",
                c != null ? c.address.getHostAddress() : "",
                measuredFps,
                measuredMbps,
                lastError
        );
    }

    public synchronized boolean start() {
        if (isStreaming()) return true;
        int vw = view.getWidth(), vh = view.getHeight();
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
        paused = false;

        try {
            if (vw >= vh) {
                height = Math.min(preset.shortSide, vh);
                width = Math.round(vw * (float) height / vh);
            } else {
                width = Math.min(preset.shortSide, vw);
                height = Math.round(vh * (float) width / vw);
            }
            int longSide = Math.max(width, height);
            if (longSide > 1280) {
                float shrink = 1280f / longSide;
                width = Math.round(width * shrink);
                height = Math.round(height * shrink);
            }
            width = Math.max(2, width & ~1);
            height = Math.max(2, height & ~1);
            targetFps = preset.fps;

            MediaFormat fmt = lowLatencyAvcFormat(width, height, preset.bitrate, targetFps);
            String codecName = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(fmt);
            if (codecName == null && targetFps > 30) {
                targetFps = 30;
                fmt = lowLatencyAvcFormat(width, height, preset.bitrate, targetFps);
                codecName = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(fmt);
            }
            if (codecName == null) {
                lastError = "No hardware H.264 encoder available for " + width + "x" + height;
                return false;
            }

            encoder = MediaCodec.createByCodecName(codecName);
            try {
                encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Exception e) {
                // Retry without profile/latency extras for stricter hardware encoders
                MediaFormat fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                fallback.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                fallback.setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrate);
                fallback.setInteger(MediaFormat.KEY_FRAME_RATE, targetFps);
                fallback.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                encoder.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }

            inputSurface = encoder.createInputSurface();
            encoder.start();

            streamSock = new DatagramSocket(new InetSocketAddress(DisplayLinkProtocol.DEFAULT_STREAM_PORT));
            streamSock.setReuseAddress(true);
            streamSock.setSendBufferSize(512 * 1024);
            streamSock.setReceiveBufferSize(128 * 1024);
            streamSock.setSoTimeout(500);

            sendExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "GameStreamer-tx"));

            view.nativeSetRecordingPaused(false);
            if (!view.nativeStartRecording(inputSurface, targetFps)) {
                lastError = "Renderer could not attach Display Link surface";
                cleanup(true);
                return false;
            }

            streaming = true;
            if (audioWanted) startAudio();

            drainThread = new Thread(this::drainVideoLoop, "GameStreamer-video");
            drainThread.start();
            controlThread = new Thread(this::controlRxLoop, "GameStreamer-ctrl");
            controlThread.start();
            discoveryThread = new Thread(this::discoveryLoop, "GameStreamer-disc");
            discoveryThread.start();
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
        ClientEndpoint c = client;
        DatagramSocket s = streamSock;
        if (c != null && s != null) {
            try {
                byte[] bye = DisplayLinkProtocol.INSTANCE.packPacket(
                        DisplayLinkProtocol.TYPE_BYE, 0, 0, 0, 1, 0, null, 0, 0
                );
                s.send(new DatagramPacket(bye, bye.length, c.address, c.port));
            } catch (Throwable ignored) {
            }
        }
        cleanup(true);
    }

    private MediaFormat lowLatencyAvcFormat(int w, int h, int bitrate, int fps) {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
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
                        ClientEndpoint target = client;
                        if (target != null) {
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
                            List<byte[]> frags = DisplayLinkProtocol.INSTANCE.fragmentVideoFrame(
                                    seq, payload, pktFlags, stamp, DisplayLinkProtocol.MAX_FRAG_PAYLOAD
                            );
                            sendBatch(target, frags);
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
                            ClientEndpoint target = client;
                            if (target != null) {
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
                                sendSingle(target, pkt);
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
                        kotlin.Pair<String, String> parsed = DisplayLinkProtocol.INSTANCE.parseHelloPayload(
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
                        if (c != null && c.address.equals(sender) && touchListener != null) {
                            c.lastSeenMs = now;
                            DisplayLinkProtocol.TouchEvent ev = DisplayLinkProtocol.INSTANCE.decodeTouchPayload(
                                    dp.getData(), hdr.getPayloadOffset(), hdr.getPayloadLength()
                            );
                            if (ev != null) {
                                touchListener.onRemoteTouch(ev.getAction(), ev.getXNorm(), ev.getYNorm());
                            }
                        }
                        break;
                    }
                    case DisplayLinkProtocol.TYPE_BYE: {
                        ClientEndpoint c = client;
                        if (c != null && c.address.equals(sender)) {
                            client = null;
                            measuredFps = 0;
                            measuredMbps = 0f;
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
                }
            } catch (Throwable t) {
                if (streaming) Log.w(TAG, "Control loop error: " + t);
            }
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

    private void sendBatch(ClientEndpoint target, List<byte[]> pkts) {
        ExecutorService exec = sendExecutor;
        if (exec == null || exec.isShutdown() || pkts.isEmpty()) return;
        final List<byte[]> copy = new ArrayList<>(pkts);
        exec.execute(() -> {
            DatagramSocket sock = streamSock;
            if (sock == null || sock.isClosed()) return;
            for (byte[] pkt : copy) {
                try {
                    sock.send(new DatagramPacket(pkt, pkt.length, target.address, target.port));
                } catch (Throwable ignored) {
                }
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
        if (sendExecutor != null) {
            sendExecutor.shutdownNow();
            sendExecutor = null;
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
}
