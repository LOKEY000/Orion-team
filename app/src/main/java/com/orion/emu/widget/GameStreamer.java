package com.orion.emu.widget;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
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
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import kotlin.Pair;

/**
 * Orion Host streamer for Display Link: encodes finished GL frames (before virtual touch controls)
 * sized cleanly from the active game capture rectangle at 16-pixel-aligned hardware H.264 sizes,
 * streams over either Wi-Fi / Phone Hotspot UDP (with optional adaptive bitrate) OR offline
 * Bluetooth RFCOMM, plus optional AAC audio and Tablet touch/controller passthrough.
 */
public class GameStreamer {
    private static final String TAG = "GameStreamer";
    private static final int AUDIO_SAMPLE_RATE = 48_000;
    private static final int AUDIO_CHUNK_BYTES = 1024 * 4;

    public enum TransportMode {
        WIFI,
        BLUETOOTH
    }

    public enum QualityPreset {
        TABLET_FAST(544, 60, 4_500_000, "544p60"),
        HD_BALANCED(720, 60, 7_000_000, "720p60"),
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

    public enum BtQualityPreset {
        BT_SMOOTH(368, 24, 680_000, "360p24"),
        BT_CLEAR(480, 30, 1_100_000, "480p30");

        public final int shortSide;
        public final int fps;
        public final int bitrate;
        public final String label;

        BtQualityPreset(int shortSide, int fps, int bitrate, String label) {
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
        public final TransportMode transportMode;
        public final QualityPreset preset;
        public final BtQualityPreset btPreset;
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
                TransportMode transportMode, QualityPreset preset, BtQualityPreset btPreset,
                boolean adaptiveBitrate, int width, int height, int fps,
                String pin, List<String> hostIps, String clientName, String clientIp,
                int streamFps, float mbps, float targetBitrateMbps, String error
        ) {
            this.active = active;
            this.starting = starting;
            this.dimmed = dimmed;
            this.audioOn = audioOn;
            this.transportMode = transportMode;
            this.preset = preset;
            this.btPreset = btPreset;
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

    // Bluetooth RFCOMM state
    private BluetoothServerSocket btServerSock;
    private volatile BluetoothSocket btClientSock;
    private volatile OutputStream btClientOut;
    private volatile String btClientName = "";
    private final Object btSendLock = new Object();
    private byte[] btPendingVideoPacket;
    private boolean btPendingVideoKey;
    private final ArrayDeque<byte[]> btAudioQueue = new ArrayDeque<>(4);

    private Thread controlThread, discoveryThread, drainThread, audioThread, btAcceptThread, btSendThread;

    private volatile boolean streaming, starting, paused, audioRunning, phoneDimmed;
    private volatile TransportMode transportMode = TransportMode.WIFI;
    private volatile QualityPreset preset = QualityPreset.TABLET_FAST;
    private volatile BtQualityPreset btPreset = BtQualityPreset.BT_CLEAR;
    private volatile boolean adaptiveBitrate = true;
    private volatile boolean wifiAudioWanted = true;
    private volatile boolean btAudioWanted = false;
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

    public TransportMode getTransportMode() {
        return transportMode;
    }

    public void setTransportMode(TransportMode mode) {
        if (mode != null) this.transportMode = mode;
    }

    public QualityPreset getPreset() {
        return preset;
    }

    public void setPreset(QualityPreset preset) {
        if (preset != null) this.preset = preset;
    }

    public BtQualityPreset getBtPreset() {
        return btPreset;
    }

    public void setBtPreset(BtQualityPreset btPreset) {
        if (btPreset != null) this.btPreset = btPreset;
    }

    public boolean isAdaptiveBitrate() {
        return adaptiveBitrate;
    }

    public void setAdaptiveBitrate(boolean adaptive) {
        this.adaptiveBitrate = adaptive;
    }

    public boolean isAudioWanted() {
        return transportMode == TransportMode.BLUETOOTH ? btAudioWanted : wifiAudioWanted;
    }

    public void setAudioWanted(boolean wanted) {
        if (transportMode == TransportMode.BLUETOOTH) {
            this.btAudioWanted = wanted;
        } else {
            this.wifiAudioWanted = wanted;
        }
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
        String activeName = transportMode == TransportMode.BLUETOOTH
                ? (btClientSock != null ? btClientName : "")
                : (c != null ? c.name : "");
        String activeAddr = transportMode == TransportMode.BLUETOOTH
                ? (btClientSock != null ? "Bluetooth RFCOMM" : "")
                : (c != null ? c.address.getHostAddress() : "");
        int baseBitrate = transportMode == TransportMode.BLUETOOTH ? btPreset.bitrate : preset.bitrate;
        float targetMbps = (activeBitrate > 0 ? activeBitrate : baseBitrate) / 1_000_000f;
        return new Status(
                streaming,
                starting,
                phoneDimmed,
                streaming ? audioRunning : isAudioWanted(),
                transportMode,
                preset,
                btPreset,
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

        TransportMode mode = this.transportMode;
        if (mode == TransportMode.BLUETOOTH && !checkBluetoothReady()) {
            return false;
        }

        starting = true;
        lastError = "";
        measuredFps = 0;
        measuredMbps = 0f;
        cachedSpsPps = null;
        cachedAudioConfig = null;
        client = null;
        btClientName = "";
        paused = false;
        cleanPingStreak = 0;

        try {
            int shortTarget = mode == TransportMode.BLUETOOTH ? btPreset.shortSide : preset.shortSide;
            int maxLong = mode == TransportMode.BLUETOOTH ? 864 : 1280;
            int baseBitrate = mode == TransportMode.BLUETOOTH ? btPreset.bitrate : preset.bitrate;
            int baseFps = mode == TransportMode.BLUETOOTH ? btPreset.fps : preset.fps;

            Pair<Integer, Integer> aligned = DisplayLinkProtocol.INSTANCE.computeAlignedStreamSize(vw, vh, shortTarget, maxLong);
            width = aligned.getFirst();
            height = aligned.getSecond();
            targetFps = baseFps;
            activeBitrate = baseBitrate;

            EncoderSelection enc = findEncoder(width, height, activeBitrate, targetFps);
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

            if (mode == TransportMode.BLUETOOTH) {
                if (!startBluetoothServer()) {
                    cleanup(true);
                    return false;
                }
            } else {
                streamSock = new DatagramSocket(new InetSocketAddress(DisplayLinkProtocol.DEFAULT_STREAM_PORT));
                streamSock.setReuseAddress(true);
                streamSock.setSendBufferSize(512 * 1024);
                streamSock.setReceiveBufferSize(128 * 1024);
                streamSock.setSoTimeout(500);
                sendExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "GameStreamer-tx"));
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

            if (mode == TransportMode.BLUETOOTH) {
                btSendThread = new Thread(this::btSendLoop, "GameStreamer-bttx");
                btSendThread.start();
                btAcceptThread = new Thread(this::btAcceptLoop, "GameStreamer-btacc");
                btAcceptThread.start();
            } else {
                controlThread = new Thread(this::controlRxLoop, "GameStreamer-ctrl");
                controlThread.start();
                discoveryThread = new Thread(this::discoveryLoop, "GameStreamer-disc");
                discoveryThread.start();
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
        OutputStream btOut = btClientOut;
        if (btOut != null) {
            try {
                DisplayLinkProtocol.INSTANCE.writeStreamFrame(btOut, bye);
                btOut.flush();
            } catch (Throwable ignored) {
            }
        }
        cleanup(true);
    }

    private boolean checkBluetoothReady() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            lastError = "Bluetooth hardware unavailable on this device";
            return false;
        }
        if (Build.VERSION.SDK_INT >= 31 &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            lastError = "Allow Nearby Devices (Bluetooth) permission first";
            return false;
        }
        if (!adapter.isEnabled()) {
            lastError = "Turn on Bluetooth before starting Bluetooth stream";
            return false;
        }
        return true;
    }

    @SuppressLint("MissingPermission")
    private boolean startBluetoothServer() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                lastError = "Bluetooth unavailable";
                return false;
            }
            btServerSock = adapter.listenUsingInsecureRfcommWithServiceRecord(
                    DisplayLinkProtocol.BT_SERVICE_NAME,
                    DisplayLinkProtocol.BT_SERVICE_UUID
            );
            return true;
        } catch (SecurityException se) {
            lastError = "Bluetooth permission required";
            return false;
        } catch (Throwable t) {
            lastError = "Bluetooth listen failed: " + t.getMessage();
            return false;
        }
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

    private EncoderSelection findEncoder(int w, int h, int bitrate, int fps) {
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        int[][] candidates = new int[][] {
                {w, h, fps},
                {w, h, Math.min(fps, 30)},
                {Math.min(w, 960), Math.min(h, 544), Math.min(fps, 30)},
                {848, 480, Math.min(fps, 30)},
                {640, 368, 24}
        };
        for (int[] c : candidates) {
            int cw = ((c[0] + 8) / 16) * 16;
            int ch = ((c[1] + 8) / 16) * 16;
            int cfps = c[2];
            MediaFormat probe = minimalAvcFormat(cw, ch, bitrate, cfps);
            String found = list.findEncoderForFormat(probe);
            if (found != null) {
                return new EncoderSelection(found, cw, ch, cfps);
            }
            // Fallback: check VideoCapabilities directly for vendor encoders picky about optional probe keys
            String capMatched = findCapableHardwareAvc(list, cw, ch);
            if (capMatched != null) {
                return new EncoderSelection(capMatched, cw, ch, cfps);
            }
        }
        return null;
    }

    private String findCapableHardwareAvc(MediaCodecList list, int w, int h) {
        String softwareFallback = null;
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder()) continue;
            for (String type : info.getSupportedTypes()) {
                if (!type.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_AVC)) continue;
                try {
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                    MediaCodecInfo.VideoCapabilities vcaps = caps != null ? caps.getVideoCapabilities() : null;
                    if (vcaps != null && vcaps.isSizeSupported(w, h)) {
                        boolean sw = Build.VERSION.SDK_INT >= 29
                                ? info.isSoftwareOnly()
                                : (info.getName().toLowerCase().contains("omx.google") || info.getName().toLowerCase().contains("c2.android"));
                        if (!sw) return info.getName();
                        if (softwareFallback == null) softwareFallback = info.getName();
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
        if (!adaptiveBitrate || transportMode != TransportMode.WIFI) return;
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
                        boolean hasTarget = transportMode == TransportMode.BLUETOOTH
                                ? (btClientOut != null)
                                : (client != null);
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
                            if (transportMode == TransportMode.BLUETOOTH) {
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
                                enqueueBtVideo(fullPkt, isKey);
                            } else {
                                ClientEndpoint target = client;
                                if (target != null) {
                                    List<byte[]> frags = DisplayLinkProtocol.INSTANCE.fragmentVideoFrame(
                                            seq, payload, pktFlags, stamp, DisplayLinkProtocol.MAX_FRAG_PAYLOAD
                                    );
                                    sendBatch(target, frags);
                                }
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

    private void enqueueBtVideo(byte[] pkt, boolean isKey) {
        boolean requestIdrAfterOverwrite = false;
        synchronized (btSendLock) {
            // Never let old P-frames pile up over slow RFCOMM; overwrite old P-frame cleanly.
            if (btPendingVideoPacket != null && !btPendingVideoKey && !isKey) {
                requestIdrAfterOverwrite = true;
            }
            btPendingVideoPacket = pkt;
            btPendingVideoKey = isKey;
            btSendLock.notifyAll();
        }
        if (requestIdrAfterOverwrite) {
            requestSyncFrame();
        }
    }

    private void btSendLoop() {
        while (streaming) {
            byte[] videoPkt = null;
            byte[] audioPkt = null;
            synchronized (btSendLock) {
                while (streaming && (btClientOut == null || (btPendingVideoPacket == null && btAudioQueue.isEmpty()))) {
                    try {
                        btSendLock.wait(250);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
                if (!streaming) break;
                if (btPendingVideoPacket != null) {
                    videoPkt = btPendingVideoPacket;
                    btPendingVideoPacket = null;
                    btPendingVideoKey = false;
                }
                if (!btAudioQueue.isEmpty()) {
                    audioPkt = btAudioQueue.pollFirst();
                }
            }
            OutputStream out = btClientOut;
            if (out == null) continue;
            try {
                if (videoPkt != null) {
                    DisplayLinkProtocol.INSTANCE.writeStreamFrame(out, videoPkt);
                }
                if (audioPkt != null) {
                    DisplayLinkProtocol.INSTANCE.writeStreamFrame(out, audioPkt);
                }
                out.flush();
            } catch (Throwable t) {
                closeActiveBtClient();
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void btAcceptLoop() {
        while (streaming) {
            BluetoothServerSocket srv = btServerSock;
            if (srv == null) break;
            try {
                BluetoothSocket sock = srv.accept();
                if (!streaming) {
                    try { sock.close(); } catch (Throwable ignored) {}
                    break;
                }
                closeActiveBtClient();
                btClientSock = sock;
                btClientOut = sock.getOutputStream();
                BluetoothDevice dev = sock.getRemoteDevice();
                String fallbackName = "Bluetooth Tablet";
                try {
                    if (dev != null && dev.getName() != null && !dev.getName().isEmpty()) {
                        fallbackName = dev.getName();
                    }
                } catch (SecurityException ignored) {
                }
                btClientName = fallbackName;

                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                while (streaming && btClientSock == sock) {
                    byte[] frame = DisplayLinkProtocol.INSTANCE.readStreamFrame(in);
                    if (frame == null) break;
                    DisplayLinkProtocol.PacketHeader hdr = DisplayLinkProtocol.INSTANCE.parseHeader(frame, frame.length);
                    if (hdr == null) continue;

                    switch (hdr.getType()) {
                        case DisplayLinkProtocol.TYPE_HELLO: {
                            Pair<String, String> parsed = DisplayLinkProtocol.INSTANCE.parseHelloPayload(
                                    frame, hdr.getPayloadOffset(), hdr.getPayloadLength()
                            );
                            String cname = parsed != null ? parsed.getFirst() : fallbackName;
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
                                closeActiveBtClient();
                            } else {
                                btClientName = cname;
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
                            closeActiveBtClient();
                            break;
                    }
                }
                closeActiveBtClient();
            } catch (Throwable t) {
                if (streaming) Log.d(TAG, "BT accept loop cycle: " + t.getMessage());
                closeActiveBtClient();
            }
        }
    }

    private void closeActiveBtClient() {
        btClientOut = null;
        BluetoothSocket sock = btClientSock;
        btClientSock = null;
        btClientName = "";
        measuredFps = 0;
        measuredMbps = 0f;
        synchronized (btSendLock) {
            btPendingVideoPacket = null;
            btAudioQueue.clear();
            btSendLock.notifyAll();
        }
        if (gamepadListener != null) gamepadListener.onRemoteGamepadRelease();
        if (sock != null) {
            try { sock.close(); } catch (Throwable ignored) {}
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
            format.setInteger(MediaFormat.KEY_BIT_RATE, transportMode == TransportMode.BLUETOOTH ? 64_000 : 96_000);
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
                            if (transportMode == TransportMode.BLUETOOTH) {
                                if (btClientOut != null) {
                                    synchronized (btSendLock) {
                                        if (btAudioQueue.size() >= 4) btAudioQueue.pollFirst();
                                        btAudioQueue.addLast(pkt);
                                        btSendLock.notifyAll();
                                    }
                                }
                            } else {
                                ClientEndpoint target = client;
                                if (target != null) {
                                    sendSingle(target, pkt);
                                }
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
        if (sendExecutor != null) {
            sendExecutor.shutdownNow();
            sendExecutor = null;
        }
        closeActiveBtClient();
        try {
            if (btServerSock != null) btServerSock.close();
        } catch (Throwable ignored) {
        }
        btServerSock = null;
        synchronized (btSendLock) {
            btSendLock.notifyAll();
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
