package com.example.carwithin;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Objects;

/**
 * Generic EasyConn PXC test-pattern streaming session supporting Wi-Fi Direct P2P routes
 * ({@link P2pController.Route}, e.g. Wuyang-Honda NWG150 over {@code p2p0 -> 192.168.49.1}) as well
 * as ordinary Wi-Fi LAN / {@code WifiNetworkSpecifier} fallback routes ({@link WifiLanRoute}).
 *
 * <p>Completely isolated from {@link MirrorSession} and {@link TailingConnection}. Resolves the P2P
 * or Wi-Fi LAN route, optionally probes mDNS {@code _EasyConn._tcp.} with fast fallback, completes
 * the {@link PxcConnection} handshake, and initializes the H.264 hardware encoder ONLY AFTER
 * {@code MEDIA_NEGOTIATED} supplies the dashboard's real {@code width × height @ fps}.
 */
public final class PxcTestPatternSession {
    public static final long MDNS_DISCOVERY_TIMEOUT_MS = 1_500L;
    public static final int DEFAULT_WIDTH = 1024;
    public static final int DEFAULT_HEIGHT = 608;
    public static final int DEFAULT_FPS = 30;
    public static final int DEFAULT_BITRATE = 4_000_000;
    public static final int MAX_BITRATE = 6_000_000;

    public enum Preset {
        WUYANG_NWG150(
                "五羊本田 NWG150",
                "RSA-2048 · 唤醒探测 · SWITCH_FRONT · easy_conn · 1024×608/4M",
                "com.whmapp.wuyang.honda"),
        STANDARD(
                "标准亿连",
                "RSA-2048 · mDNS · 常规探测",
                "com.xmz28.carwithin"),
        NS125LA(
                "本田 NS125LA",
                "RSA-2048 · mDNS · SWITCH_FRONT · enc=3",
                "com.sundirohonda.app"),
        NS150GX(
                "本田 NS150GX",
                "RSA-2048 · 周期唤醒 · 回显ID · 0x103b0 · 空帧应答",
                "com.sundirohonda.app"),
        NS150LA(
                "本田 NS150LA(RSA-1024)",
                "RSA-1024 · 周期唤醒 · enc=3 · 空帧应答",
                "com.sundirohonda.app");

        private final String title;
        private final String summary;
        private final String defaultPackageName;

        Preset(String title, String summary, String defaultPackageName) {
            this.title = title;
            this.summary = summary;
            this.defaultPackageName = defaultPackageName;
        }

        public String title() { return title; }
        public String summary() { return summary; }
        public String defaultPackageName() { return defaultPackageName; }

        public PxcConfig baseConfig() {
            return switch (this) {
                case WUYANG_NWG150 -> PxcConfig.wuyangNwg150();
                case STANDARD -> PxcConfig.standard(defaultPackageName);
                case NS125LA -> PxcConfig.sundiroNs125la();
                case NS150GX -> PxcConfig.sundiroNs150gx25();
                case NS150LA -> PxcConfig.sundiroNs150la();
            };
        }
    }

    public record EncodingParams(int width, int height, int fps, int bitrate, int avcLevel) {}

    public interface Listener {
        void onLog(String message);
        void onStatus(String status);
        void onNegotiated(PxcProtocol.MediaSize mediaSize);
        void onMetrics(long pullCount, int framesSent, String summary);
        void onFinished(String reason);
    }

    private record EncodedFrame(byte[] annexB, boolean keyframe) {}

    private final Context context;
    private final P2pController.Route p2pRoute;
    private final WifiLanRoute.HotspotConfig hotspotConfig;
    private final String manualTargetIp;
    private final Preset preset;
    private final String packageOverride;
    private final Listener listener;

    private volatile boolean stopped;
    private volatile Thread workerThread;
    private volatile PxcConnection activeConnection;

    public PxcTestPatternSession(
            Context context,
            P2pController.Route p2pRoute,
            Preset preset,
            String packageOverride,
            Listener listener) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
        this.p2pRoute = Objects.requireNonNull(p2pRoute, "p2pRoute");
        this.hotspotConfig = null;
        this.manualTargetIp = "";
        this.preset = Objects.requireNonNull(preset, "preset");
        this.packageOverride = packageOverride == null ? "" : packageOverride.trim();
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    public PxcTestPatternSession(
            Context context,
            String manualTargetIp,
            Preset preset,
            String packageOverride,
            Listener listener) {
        this(context, null, manualTargetIp, preset, packageOverride, listener);
    }

    public PxcTestPatternSession(
            Context context,
            WifiLanRoute.HotspotConfig hotspotConfig,
            String manualTargetIp,
            Preset preset,
            String packageOverride,
            Listener listener) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
        this.p2pRoute = null;
        this.hotspotConfig = hotspotConfig;
        this.manualTargetIp = manualTargetIp == null ? "" : manualTargetIp.trim();
        this.preset = Objects.requireNonNull(preset, "preset");
        this.packageOverride = packageOverride == null ? "" : packageOverride.trim();
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    /** Pure JVM-testable helper constructing the effective {@link PxcConfig} from UI preset & override. */
    public static PxcConfig buildConfig(Preset preset, String packageOverride) {
        Objects.requireNonNull(preset, "preset");
        String trimmed = packageOverride == null ? "" : packageOverride.trim();
        String effectivePackage = trimmed.isEmpty() ? preset.defaultPackageName() : trimmed;
        return preset.baseConfig().toBuilder().packageName(effectivePackage).build();
    }

    /** Returns {@code true} when the user explicitly customized {@code packageName} away from the preset default. */
    public static boolean isCustomPackageOverride(Preset preset, String packageOverride) {
        Objects.requireNonNull(preset, "preset");
        String trimmed = packageOverride == null ? "" : packageOverride.trim();
        return !trimmed.isEmpty() && !trimmed.equals(preset.defaultPackageName());
    }

    /** Pure JVM-testable dynamic bitrate selector scaled by negotiated pixels and frame rate. */
    public static int chooseBitrate(int width, int height, int fps) {
        int safeW = Math.max(64, width);
        int safeH = Math.max(64, height);
        int safeFps = Math.max(15, Math.min(60, fps));
        long raw = ((long) safeW * safeH * safeFps) / 5L;
        long clamped = Math.max(1_500_000L, Math.min(MAX_BITRATE, raw));
        return (int) (Math.round(clamped / 100_000.0) * 100_000L);
    }

    /**
     * Pure JVM-testable encoder parameter resolver. Falls back to official NWG150 H.264 defaults
     * ({@code 1024×608 @ 30 FPS / 4 Mbps}) when the dashboard does not report explicit dimensions,
     * and preserves negotiated sizes whenever reported by {@code 0x10}.
     */
    public static EncodingParams resolveEncodingParams(PxcProtocol.MediaSize negotiated) {
        int width = (negotiated != null && negotiated.width() >= 64) ? negotiated.width() : DEFAULT_WIDTH;
        int height = (negotiated != null && negotiated.height() >= 64) ? negotiated.height() : DEFAULT_HEIGHT;
        int fps = (negotiated != null && negotiated.fps() >= 5) ? Math.min(60, negotiated.fps()) : DEFAULT_FPS;
        int bitrate = chooseBitrate(width, height, fps);
        if (width == DEFAULT_WIDTH && height == DEFAULT_HEIGHT && fps >= DEFAULT_FPS && bitrate < DEFAULT_BITRATE) {
            bitrate = DEFAULT_BITRATE;
        }
        int avcLevel = chooseAvcLevel(width, height, fps);
        return new EncodingParams(width, height, fps, bitrate, avcLevel);
    }

    /** Pure JVM-testable dynamic H.264 AVC level calculator (returns 30, 31, 32, 40, or 41). */
    public static int chooseAvcLevel(int width, int height, int fps) {
        int safeFps = Math.max(1, Math.min(60, fps));
        int mbW = (Math.max(16, width) + 15) / 16;
        int mbH = (Math.max(16, height) + 15) / 16;
        int mb = mbW * mbH;
        long mbPerSec = (long) mb * safeFps;
        if (mb <= 1620 && mbPerSec <= 40_500L && mbW * mbW <= 1620 * 8 && mbH * mbH <= 1620 * 8) {
            return 30;
        }
        if (mb <= 3600 && mbPerSec <= 108_000L && mbW * mbW <= 3600 * 8 && mbH * mbH <= 3600 * 8) {
            return 31;
        }
        if (mb <= 5120 && mbPerSec <= 216_000L && mbW * mbW <= 5120 * 8 && mbH * mbH <= 5120 * 8) {
            return 32;
        }
        if (mb <= 8192 && mbPerSec <= 245_760L && mbW * mbW <= 8192 * 8 && mbH * mbH <= 8192 * 8) {
            return 40;
        }
        return 41;
    }

    /**
     * Normalizes encoder H.264 output to Annex-B with a guaranteed 4-byte leading start code
     * ({@code 00 00 00 01}) as required by {@link PxcProtocol#encodeH264Frame(byte[])}.
     */
    public static byte[] normalizeAnnexB(byte[] raw) {
        byte[] annexB = Avc.annexB(raw);
        if (annexB.length >= 3 && annexB[0] == 0 && annexB[1] == 0 && annexB[2] == 1) {
            byte[] padded = new byte[annexB.length + 1];
            System.arraycopy(annexB, 0, padded, 1, annexB.length);
            return padded;
        }
        return annexB;
    }

    public void stop() {
        stopped = true;
        PxcConnection conn = activeConnection;
        if (conn != null) {
            conn.close();
        }
        Thread worker = workerThread;
        if (worker != null) {
            worker.interrupt();
        }
    }

    public void run() {
        workerThread = Thread.currentThread();
        MediaCodec codec = null;
        GpuEncoderSurface gpu = null;
        Bitmap bitmap = null;
        PxcConnection connection = null;
        WifiLanRoute baseRoute = null;
        String finishReason = null;

        try {
            if (stopped) {
                return;
            }
            if (p2pRoute != null) {
                baseRoute = WifiLanRoute.fromP2pRoute(p2pRoute);
                listener.onStatus("P2P 路由已就绪（" + baseRoute.interfaceName() + " → "
                        + baseRoute.remoteAddress().getHostAddress() + "），准备 PXC 握手…");
                listener.onLog("P2P 路由已就绪：仪表=" + p2pRoute.target().name()
                        + " (" + p2pRoute.target().mac() + ")"
                        + "，接口=" + baseRoute.interfaceName()
                        + "，本机=" + baseRoute.localAddress().getHostAddress()
                        + "，目标=" + baseRoute.remoteAddress().getHostAddress()
                        + "，Socket 绑定=" + (baseRoute.network() != null
                                ? "P2P Network + 本地 IP 直绑"
                                : "本地 IP 直绑（p2p0 local_network）"));
            } else {
                listener.onStatus(hotspotConfig != null && hotspotConfig.hasSsid()
                        ? "正在向系统请求连接热点 " + hotspotConfig.ssid() + "…"
                        : "正在解析当前 Wi-Fi 路由…");
                baseRoute = WifiLanRoute.resolveRoute(
                        context,
                        hotspotConfig,
                        manualTargetIp,
                        WifiLanRoute.DEFAULT_SPECIFIER_TIMEOUT_MS,
                        new WifiLanRoute.ConnectListener() {
                            @Override
                            public void onLog(String message) {
                                listener.onLog(message);
                            }

                            @Override
                            public void onStatus(String status) {
                                listener.onStatus(status);
                            }
                        });
                if (stopped) {
                    return;
                }
                String derivedGw = WifiLanRoute.deriveGateway(baseRoute.localAddress().getHostAddress());
                listener.onLog("Wi-Fi 路由已就绪：本机 " + baseRoute.localAddress().getHostAddress()
                        + (baseRoute.interfaceName().isEmpty() ? "" : "（" + baseRoute.interfaceName() + "）")
                        + "，默认网关=" + (derivedGw == null ? "-" : derivedGw)
                        + "，目标=" + baseRoute.remoteAddress().getHostAddress()
                        + (baseRoute.isManualTarget() ? "（手动 IP）" : "（自动网关）")
                        + "，Network 绑定=" + (baseRoute.isAppManagedNetwork()
                                ? "独占 WifiNetworkSpecifier"
                                : (baseRoute.network() != null ? "系统 Wi-Fi Network" : "直连")));
            }

            PxcConfig baseConfig = buildConfig(preset, packageOverride);
            boolean customPkg = isCustomPackageOverride(preset, packageOverride);

            EasyConnDiscovery.Endpoint discovered = null;
            if (baseConfig.discoverEasyConnMdns()) {
                // Best-effort fast mDNS discovery (never blocks longer than MDNS_DISCOVERY_TIMEOUT_MS).
                listener.onStatus("正在探测 mDNS _EasyConn._tcp.…");
                String expectedIp = (p2pRoute != null || !manualTargetIp.isEmpty())
                        ? baseRoute.remoteAddress().getHostAddress()
                        : null;
                discovered = EasyConnDiscovery.find(
                        context, baseRoute.network(), expectedIp, MDNS_DISCOVERY_TIMEOUT_MS);
                if (stopped) {
                    return;
                }
            }
            EasyConnDiscovery.ResolvedTarget resolved = EasyConnDiscovery.applyDiscovery(
                    baseRoute, baseConfig, discovered, customPkg);
            WifiLanRoute effectiveRoute = resolved.route();
            PxcConfig effectiveConfig = resolved.config();

            if (discovered != null) {
                listener.onLog("★★★ mDNS 发现 _EasyConn._tcp.：IP=" + discovered.address()
                        + ":" + discovered.port()
                        + "，packagename=" + discovered.packageName()
                        + (customPkg
                                ? "（保留手动覆盖：" + effectiveConfig.packageName() + "）★★★"
                                : "（已自动采用）★★★"));
            } else if (baseConfig.discoverEasyConnMdns()) {
                listener.onLog("mDNS _EasyConn._tcp. 未发现广播（" + MDNS_DISCOVERY_TIMEOUT_MS
                        + "ms 快速回退），使用目标 " + effectiveRoute.remoteAddress().getHostAddress()
                        + ":" + effectiveConfig.probePort());
            } else {
                listener.onLog("跳过 mDNS，直连目标 " + effectiveRoute.remoteAddress().getHostAddress()
                        + ":" + effectiveConfig.probePort());
            }

            listener.onLog("PXC 模板：" + preset.title()
                    + " | RSA-" + effectiveConfig.rsaKeyBits()
                    + " | package=" + effectiveConfig.packageName()
                    + " | client_set=" + effectiveConfig.serialResultClientSet()
                    + " | 探测=" + (effectiveConfig.useWakeProbe() ? "周期唤醒" : "常规")
                    + " | 空帧应答=" + effectiveConfig.respondToEveryPullWithEmptyFrame());

            connection = new PxcConnection(
                    effectiveRoute,
                    effectiveConfig,
                    PxcConnection.PhoneInfo.fromAndroidBuild(),
                    () -> PxcIdentity.loadOrCreateAndroid(context, effectiveConfig.rsaKeyBits()),
                    new PxcConnection.Listener() {
                        @Override
                        public void onStage(PxcConnection.Stage stage, String detail) {
                            listener.onStatus(stageStatusText(stage, detail));
                        }

                        @Override
                        public void onLog(String message) {
                            listener.onLog(message);
                        }

                        @Override
                        public void onMediaNegotiated(PxcProtocol.MediaSize mediaSize) {
                            listener.onLog("★★★ 收到 0x10 媒体协商：真实尺寸 " + mediaSize.width()
                                    + "×" + mediaSize.height() + " @ " + mediaSize.fps() + " FPS ★★★");
                            listener.onNegotiated(mediaSize);
                        }
                    });
            activeConnection = connection;

            listener.onStatus("正在监听三端口并探测 " + effectiveRoute.remoteAddress().getHostAddress()
                    + ":" + effectiveConfig.probePort() + "…");
            // Blocks until 10930 probe, 3-port reverse connect, RSA auth, 0x10 negotiation, and 0x70 DATA_START succeed.
            PxcProtocol.MediaSize negotiated = connection.start();
            if (stopped) {
                return;
            }

            // Initialize H.264 hardware encoder strictly AFTER MEDIA_NEGOTIATED with the negotiated dimensions.
            EncodingParams enc = resolveEncodingParams(negotiated);
            int width = enc.width();
            int height = enc.height();
            int fps = enc.fps();
            int bitrate = enc.bitrate();
            int avcLevel = enc.avcLevel();
            listener.onStatus("正在按 " + width + "×" + height + "@" + fps + " 初始化 H.264 硬编器…");

            EncoderHolder holder = openEncoder(width, height, fps, bitrate, avcLevel);
            codec = holder.codec;
            gpu = holder.gpu;
            listener.onLog("动态编码器就绪：" + holder.codecName
                    + " | " + width + "×" + height + " @ " + fps + " FPS | "
                    + (bitrate / 1000) + " kbps | Baseline L" + formatAvcLevel(avcLevel)
                    + " | 输入=" + (gpu != null ? "OpenGL Surface" : "YUV420Flexible")
                    + (Build.VERSION.SDK_INT >= 29
                            ? " | 硬件加速=" + codec.getCodecInfo().isHardwareAccelerated()
                            : ""));

            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            int[] rgb = gpu == null ? new int[width * height] : null;
            byte[] yRow = gpu == null ? new byte[width] : null;

            EncoderState encState = new EncoderState(codec, gpu, bitmap, canvas, paint, rgb, yRow, width, height, fps);
            long frameIntervalMs = Math.max(16L, Math.round(1000.0 / fps));
            boolean respondsToEveryPull = effectiveConfig.respondToEveryPullWithEmptyFrame();

            long startedAt = SystemClock.elapsedRealtime();
            long nextFrameAt = startedAt;
            long lastStatsAt = startedAt;
            long nextPeriodicLogAt = startedAt + 5_000L;
            int lastStatsFrames = 0;
            int sentFrames = 0;
            long emptyFrames = 0;
            long totalBytes = 0;
            boolean firstFrame = true;

            listener.onStatus("媒体协商完成（" + width + "×" + height + "@" + fps + "），等待仪表 0x72 拉帧…");

            while (!stopped) {
                connection.checkHealth();
                if (respondsToEveryPull) {
                    connection.waitForH264Request();
                }
                long now = SystemClock.elapsedRealtime();
                long remainingMs = nextFrameAt - now;
                if (remainingMs > 0) {
                    if (respondsToEveryPull) {
                        connection.sendEmptyFrame();
                        emptyFrames++;
                    } else {
                        sleepWhileRunning(Math.min(remainingMs, 40L));
                    }
                    long afterTick = SystemClock.elapsedRealtime();
                    if (afterTick - lastStatsAt >= 1_000L) {
                        reportStats(connection, width, height, fps, sentFrames, lastStatsFrames,
                                emptyFrames, totalBytes, afterTick - lastStatsAt, afterTick >= nextPeriodicLogAt);
                        lastStatsFrames = sentFrames;
                        lastStatsAt = afterTick;
                        if (afterTick >= nextPeriodicLogAt) {
                            nextPeriodicLogAt = afterTick + 5_000L;
                        }
                    }
                    continue;
                }

                if (!respondsToEveryPull) {
                    connection.waitForH264Request();
                }
                if (stopped) {
                    break;
                }
                nextFrameAt = SystemClock.elapsedRealtime() + frameIntervalMs;

                long pullsNow = connection.pullRequestsReceived();
                EncodedFrame encoded = encState.encodeOne(firstFrame, pullsNow);
                if (encoded == null) {
                    if (respondsToEveryPull) {
                        connection.sendEmptyFrame();
                        emptyFrames++;
                    }
                    continue;
                }

                connection.sendH264(encoded.annexB(), encoded.keyframe());
                sentFrames++;
                totalBytes += encoded.annexB().length;
                if (firstFrame) {
                    firstFrame = false;
                    listener.onMetrics(connection.pullRequestsReceived(), sentFrames,
                            "推流中 " + width + "×" + height + "@" + fps + " · 已发首帧 (" + encoded.annexB().length + "B)");
                }

                long afterSend = SystemClock.elapsedRealtime();
                if (afterSend - lastStatsAt >= 1_000L) {
                    reportStats(connection, width, height, fps, sentFrames, lastStatsFrames,
                            emptyFrames, totalBytes, afterSend - lastStatsAt, afterSend >= nextPeriodicLogAt);
                    lastStatsFrames = sentFrames;
                    lastStatsAt = afterSend;
                    if (afterSend >= nextPeriodicLogAt) {
                        nextPeriodicLogAt = afterSend + 5_000L;
                    }
                }
            }
            finishReason = "测试图推流已停止（0x72 拉帧 " + connection.pullRequestsReceived()
                    + " 次，已发 " + sentFrames + " 帧）";
        } catch (Throwable t) {
            if (!stopped) {
                String msg = t.getMessage();
                String detail = t.getClass().getSimpleName() + (msg == null || msg.isBlank() ? "" : ": " + msg);
                finishReason = "NWG150 推流中断：" + detail;
                listener.onLog("✗ " + finishReason);
            } else {
                finishReason = "测试图推流已停止";
            }
        } finally {
            activeConnection = null;
            if (connection != null) {
                try {
                    connection.close();
                } catch (Throwable ignored) {
                }
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
            if (gpu != null) {
                try {
                    gpu.close();
                } catch (Throwable ignored) {
                }
            }
            if (bitmap != null) {
                try {
                    bitmap.recycle();
                } catch (Throwable ignored) {
                }
            }
            if (baseRoute != null) {
                try {
                    baseRoute.close();
                } catch (Throwable ignored) {
                }
            }
            workerThread = null;
            try {
                listener.onFinished(finishReason == null ? "测试图推流已停止" : finishReason);
            } catch (Throwable ignored) {
            }
        }
    }

    private void reportStats(
            PxcConnection connection,
            int width,
            int height,
            int targetFps,
            int sentFrames,
            int lastStatsFrames,
            long emptyFrames,
            long totalBytes,
            long elapsedMs,
            boolean emitLog) {
        double actualFps = (sentFrames - lastStatsFrames) * 1000.0 / Math.max(1L, elapsedMs);
        long pulls = connection.pullRequestsReceived();
        String summary = String.format(
                Locale.US,
                "推流中 %d×%d · %.1f/%d FPS · 0x72 拉帧 %d · 已发 %d 帧 (%d KiB)",
                width, height, actualFps, targetFps, pulls, sentFrames, totalBytes / 1024L);
        listener.onMetrics(pulls, sentFrames, summary);
        if (emitLog) {
            listener.onLog(summary + (emptyFrames > 0 ? " · 空帧 " + emptyFrames : ""));
        }
    }

    private static String stageStatusText(PxcConnection.Stage stage, String detail) {
        return switch (stage) {
            case LISTENING -> "已监听 10922/10921/10920，准备探测…";
            case PROBE_SENT -> "已发送 10930 探测，等待仪表回应…";
            case PROBE_ACCEPTED -> "10930 探测成功，等待仪表反连三端口…";
            case REVERSE_CONNECTED -> "仪表已反连本机端口，进行 RSA 鉴权…";
            case IDENTITY_AUTHENTICATED -> "RSA 鉴权完成，等待 0x10 媒体协商…";
            case MEDIA_NEGOTIATED -> detail;
            case STREAM_STARTED -> "收到 0x70 开流，等待 0x72 拉帧…";
            case FIRST_PULL_RECEIVED -> "收到首个 0x72 拉帧，开始推送测试图";
            case CLOSED -> "PXC 会话已关闭";
            case FAILED -> "失败：" + detail;
        };
    }

    private void sleepWhileRunning(long millis) {
        if (millis <= 0 || stopped) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------ Dynamic H.264 Encoder

    private record EncoderHolder(MediaCodec codec, GpuEncoderSurface gpu, String codecName) {}

    private EncoderHolder openEncoder(int width, int height, int fps, int bitrate, int avcLevel) throws IOException {
        MediaCodec codec = null;
        GpuEncoderSurface gpu = null;

        // Attempt 1: Surface input + Baseline + computed AVC level
        try {
            MediaFormat format = buildAvcFormat(width, height, fps, bitrate,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface, avcLevel);
            String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
            if (name == null) {
                // Attempt 2: Surface input + Baseline without explicit level constraint
                format = buildAvcFormat(width, height, fps, bitrate,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface, 0);
                name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
            }
            codec = name != null ? MediaCodec.createByCodecName(name) : MediaCodec.createEncoderByType("video/avc");
            String resolvedName = codec.getName();
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            gpu = new GpuEncoderSurface(codec.createInputSurface(), width, height);
            codec.start();
            return new EncoderHolder(codec, gpu, resolvedName);
        } catch (Throwable surfaceError) {
            if (gpu != null) {
                try {
                    gpu.close();
                } catch (Throwable ignored) {
                }
                gpu = null;
            }
            if (codec != null) {
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
                codec = null;
            }
            listener.onLog("Surface 编码初始化回退 YUV420：" + surfaceError.getClass().getSimpleName()
                    + (surfaceError.getMessage() == null ? "" : ": " + surfaceError.getMessage()));
        }

        // Attempt 3: CPU YUV420Flexible fallback
        try {
            MediaFormat format = buildAvcFormat(width, height, fps, bitrate,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible, avcLevel);
            String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
            if (name == null) {
                format = buildAvcFormat(width, height, fps, bitrate,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible, 0);
                name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
            }
            codec = name != null ? MediaCodec.createByCodecName(name) : MediaCodec.createEncoderByType("video/avc");
            String resolvedName = codec.getName();
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            return new EncoderHolder(codec, null, resolvedName);
        } catch (Throwable yuvError) {
            if (codec != null) {
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
            throw new IOException("无法按 " + width + "×" + height + "@" + fps + " 初始化 H.264 编码器："
                    + yuvError.getClass().getSimpleName()
                    + (yuvError.getMessage() == null ? "" : ": " + yuvError.getMessage()), yuvError);
        }
    }

    private static MediaFormat buildAvcFormat(int width, int height, int fps, int bitrate, int colorFormat, int avcLevel) {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_LATENCY, 1);
        if (Build.VERSION.SDK_INT >= 29) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        }
        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        if (avcLevel > 0) {
            format.setInteger(MediaFormat.KEY_LEVEL, toMediaCodecAvcLevel(avcLevel));
        }
        return format;
    }

    private static int toMediaCodecAvcLevel(int level) {
        return switch (level) {
            case 30 -> MediaCodecInfo.CodecProfileLevel.AVCLevel3;
            case 31 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31;
            case 32 -> MediaCodecInfo.CodecProfileLevel.AVCLevel32;
            case 40 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4;
            default -> MediaCodecInfo.CodecProfileLevel.AVCLevel41;
        };
    }

    private static String formatAvcLevel(int level) {
        return (level / 10) + "." + (level % 10);
    }

    private final class EncoderState {
        private final MediaCodec codec;
        private final GpuEncoderSurface gpu;
        private final Bitmap bitmap;
        private final Canvas canvas;
        private final Paint paint;
        private final int[] rgb;
        private final byte[] yRow;
        private final int width;
        private final int height;
        private final int fps;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final ByteArrayOutputStream partial = new ByteArrayOutputStream();
        private final long startNs = SystemClock.elapsedRealtimeNanos();
        private byte[] csd = new byte[0];
        private long partialPts = -1L;
        private boolean partialKey = false;
        private long lastPtsUs = -1L;
        private long nextSyncAt = 0L;
        private int drawIndex = 0;

        EncoderState(
                MediaCodec codec,
                GpuEncoderSurface gpu,
                Bitmap bitmap,
                Canvas canvas,
                Paint paint,
                int[] rgb,
                byte[] yRow,
                int width,
                int height,
                int fps) {
            this.codec = codec;
            this.gpu = gpu;
            this.bitmap = bitmap;
            this.canvas = canvas;
            this.paint = paint;
            this.rgb = rgb;
            this.yRow = yRow;
            this.width = width;
            this.height = height;
            this.fps = fps;
        }

        EncodedFrame encodeOne(boolean requireKeyframe, long pullCount) throws IOException {
            int maxPrimes = requireKeyframe ? 4 : 2;
            for (int prime = 0; prime < maxPrimes && !stopped; prime++) {
                long nowMs = SystemClock.elapsedRealtime();
                if (requireKeyframe || nowMs >= nextSyncAt) {
                    Bundle sync = new Bundle();
                    sync.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    codec.setParameters(sync);
                    nextSyncAt = nowMs + 1_000L;
                }

                submitTestPattern(pullCount);

                long waitDeadline = SystemClock.elapsedRealtime() + (requireKeyframe ? 80L : 45L);
                while (!stopped) {
                    long remainMs = waitDeadline - SystemClock.elapsedRealtime();
                    long timeoutUs = remainMs > 0 ? Math.min(remainMs * 1000L, 15_000L) : 0L;
                    int outIndex = codec.dequeueOutputBuffer(info, timeoutUs);
                    if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (remainMs <= 0) {
                            break;
                        }
                        continue;
                    }
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat actual = codec.getOutputFormat();
                        csd = new byte[0];
                        for (String key : new String[] {"csd-0", "csd-1"}) {
                            if (actual.containsKey(key)) {
                                ByteBuffer buf = actual.getByteBuffer(key);
                                if (buf != null) {
                                    csd = Avc.join(csd, normalizeAnnexB(Avc.bytes(buf)));
                                }
                            }
                        }
                        listener.onLog("编码器输出格式：" + actual);
                        continue;
                    }
                    if (outIndex < 0) {
                        continue;
                    }

                    byte[] chunk;
                    try {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                        if (outBuf == null || info.size <= 0) {
                            continue;
                        }
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        chunk = Avc.bytes(outBuf);
                    } finally {
                        codec.releaseOutputBuffer(outIndex, false);
                    }

                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        csd = normalizeAnnexB(chunk);
                        continue;
                    }

                    boolean flagKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (partial.size() > 0 && partialPts != info.presentationTimeUs) {
                        partial.reset();
                        partialKey = false;
                    }
                    partialPts = info.presentationTimeUs;
                    partialKey |= flagKey;
                    partial.write(chunk, 0, chunk.length);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0) {
                        continue;
                    }

                    byte[] assembled = normalizeAnnexB(partial.toByteArray());
                    partial.reset();
                    boolean isKey = partialKey || Avc.hasNal(assembled, 5);
                    partialKey = false;

                    if (isKey && (!Avc.hasNal(assembled, 7) || !Avc.hasNal(assembled, 8))) {
                        if (csd.length > 0) {
                            assembled = normalizeAnnexB(Avc.join(csd, assembled));
                        }
                    }
                    if (requireKeyframe && (!isKey || !Avc.hasNal(assembled, 7) || !Avc.hasNal(assembled, 8))) {
                        // Discard non-IDR priming output until we obtain a clean SPS+PPS+IDR first frame.
                        continue;
                    }
                    return new EncodedFrame(assembled, isKey);
                }
            }
            return null;
        }

        private void submitTestPattern(long pullCount) throws IOException {
            drawScaledTestPattern(drawIndex++, pullCount);
            long ptsUs = Math.max(lastPtsUs + 1_000L, (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000L);
            lastPtsUs = ptsUs;
            if (gpu != null) {
                gpu.submit(bitmap, ptsUs, true);
                return;
            }
            int inputIndex = codec.dequeueInputBuffer(20_000L);
            if (inputIndex < 0) {
                return;
            }
            bitmap.getPixels(rgb, 0, width, 0, 0, width, height);
            Image image = codec.getInputImage(inputIndex);
            if (image == null) {
                throw new IOException("编码器未提供 YUV 输入图像");
            }
            try {
                writeYuv420(image, rgb, width, height, yRow);
            } finally {
                image.close();
            }
            codec.queueInputBuffer(inputIndex, 0, width * height * 3 / 2, ptsUs, 0);
        }

        private void drawScaledTestPattern(int frameIndex, long pullCount) {
            canvas.save();
            canvas.scale(width / (float) TestPattern.WIDTH, height / (float) TestPattern.HEIGHT);
            TestPattern.draw(canvas, paint, frameIndex, fps);
            // Replace the bottom P2P label with live NWG150 PXC resolution and pull telemetry.
            paint.setColor(0xff101a2b);
            canvas.drawRect(0, 428, TestPattern.WIDTH, TestPattern.HEIGHT, paint);
            paint.setColor(Color.WHITE);
            paint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            paint.setTextSize(20);
            canvas.drawText(
                    String.format(Locale.US, "NWG150 PXC  |  %dx%d @ %d FPS  |  0x72 #%d",
                            width, height, fps, pullCount),
                    32, 458, paint);
            canvas.restore();
        }
    }

    private static void writeYuv420(Image image, int[] rgb, int width, int height, byte[] yRow) {
        Image.Plane[] planes = image.getPlanes();
        if (planes.length != 3) {
            throw new IllegalStateException("不是三平面 YUV420 图像");
        }
        ByteBuffer y = planes[0].getBuffer();
        ByteBuffer u = planes[1].getBuffer();
        ByteBuffer v = planes[2].getBuffer();
        int y0 = y.position();
        int u0 = u.position();
        int v0 = v.position();
        int ys = planes[0].getRowStride();
        int yp = planes[0].getPixelStride();
        int us = planes[1].getRowStride();
        int up = planes[1].getPixelStride();
        int vs = planes[2].getRowStride();
        int vp = planes[2].getPixelStride();
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width; col++) {
                int color = rgb[row * width + col];
                int r = (color >> 16) & 255;
                int g = (color >> 8) & 255;
                int b = color & 255;
                byte luma = (byte) clampByte(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
                if (yp == 1) {
                    yRow[col] = luma;
                } else {
                    y.put(y0 + row * ys + col * yp, luma);
                }
                if ((row & 1) == 0 && (col & 1) == 0) {
                    int ar = 0;
                    int ag = 0;
                    int ab = 0;
                    for (int dy = 0; dy < 2; dy++) {
                        for (int dx = 0; dx < 2; dx++) {
                            int p = rgb[(row + dy) * width + col + dx];
                            ar += (p >> 16) & 255;
                            ag += (p >> 8) & 255;
                            ab += p & 255;
                        }
                    }
                    ar /= 4;
                    ag /= 4;
                    ab /= 4;
                    u.put(u0 + (row / 2) * us + (col / 2) * up,
                            (byte) clampByte(((-38 * ar - 74 * ag + 112 * ab + 128) >> 8) + 128));
                    v.put(v0 + (row / 2) * vs + (col / 2) * vp,
                            (byte) clampByte(((112 * ar - 94 * ag - 18 * ab + 128) >> 8) + 128));
                }
            }
            if (yp == 1) {
                y.position(y0 + row * ys);
                y.put(yRow, 0, width);
            }
        }
    }

    private static int clampByte(int n) {
        return Math.max(0, Math.min(255, n));
    }
}
