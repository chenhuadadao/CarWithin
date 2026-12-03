package com.example.carwithin;

import android.os.Build;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Generic EasyConn / CarbitLink PXC session ported from iOS {@code App/PxcConnection.swift}.
 *
 * <p>Completely decoupled from {@link TailingConnection} and {@link P2pController}: binds over an
 * ordinary Wi-Fi LAN {@link WifiLanRoute}, listens on TCP 10922 (control), 10921 (media), and
 * 10920 (video), sends the {@code 0x70000010} wake/probe handshake to port 10930, completes RSA
 * identity authentication, SN/time-sync/heartbeat exchanges, {@code 0x10} media negotiation,
 * optional {@code 0x201d0 SWITCH_FRONT}, and pull-paced H.264 Annex-B delivery on {@code 0x72}.
 */
public final class PxcConnection implements AutoCloseable {
    public enum Stage {
        LISTENING,
        PROBE_SENT,
        PROBE_ACCEPTED,
        REVERSE_CONNECTED,
        IDENTITY_AUTHENTICATED,
        MEDIA_NEGOTIATED,
        STREAM_STARTED,
        FIRST_PULL_RECEIVED,
        CLOSED,
        FAILED
    }

    public interface Listener {
        default void onStage(Stage stage, String detail) {}
        default void onLog(String message) {}
        default void onMediaNegotiated(PxcProtocol.MediaSize mediaSize) {}
    }

    public record PhoneInfo(String brand, String model, String osVersion, String bluetoothName) {
        public PhoneInfo {
            brand = brand == null ? "" : brand;
            model = model == null ? "" : model;
            osVersion = osVersion == null ? "" : osVersion;
            bluetoothName = bluetoothName == null ? "CarWithin" : bluetoothName;
        }

        public static PhoneInfo fromAndroidBuild() {
            return new PhoneInfo(Build.BRAND, Build.MODEL, Integer.toString(Build.VERSION.SDK_INT), "CarWithin");
        }
    }

    public interface IdentitySupplier {
        PxcIdentity load() throws IOException;
    }

    private final WifiLanRoute route;
    private final PxcConfig config;
    private final PhoneInfo phoneInfo;
    private final IdentitySupplier identitySupplier;
    private final Listener listener;

    private final Object stateLock = new Object();
    private final List<Closeable> resources = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "CarWithin-PXC");
        t.setDaemon(true);
        return t;
    });

    private boolean closed;
    private IOException failure;
    private PxcIdentity identity;
    private String huid;
    private Socket videoSocket;
    private Socket c2pChannel;
    private Socket p2cChannel;
    private int controlConnectionsAccepted;
    private boolean firstControlHeartbeatLogged;
    private boolean firstMediaHeartbeatLogged;
    private boolean pendingSwitchFront;
    private boolean configured;
    private boolean mediaStarted;
    private boolean reverseConnectedReported;
    private boolean firstPullReported;
    private int pendingFrameRequests;
    private long pullRequestsReceived;
    private int framesSent;
    private PxcProtocol.MediaSize negotiated = new PxcProtocol.MediaSize(
            PxcTestPatternSession.DEFAULT_WIDTH,
            PxcTestPatternSession.DEFAULT_HEIGHT,
            PxcTestPatternSession.DEFAULT_FPS);

    private volatile int boundControlPort;
    private volatile int boundMediaPort;
    private volatile int boundVideoPort;

    public PxcConnection(
            P2pController.Route route,
            PxcConfig config,
            PhoneInfo phoneInfo,
            IdentitySupplier identitySupplier,
            Listener listener) {
        this(WifiLanRoute.fromP2pRoute(route), config, phoneInfo, identitySupplier, listener);
    }

    public PxcConnection(
            WifiLanRoute route,
            PxcConfig config,
            PhoneInfo phoneInfo,
            IdentitySupplier identitySupplier,
            Listener listener) {
        this.route = Objects.requireNonNull(route, "route");
        this.config = Objects.requireNonNull(config, "config");
        this.phoneInfo = Objects.requireNonNull(phoneInfo, "phoneInfo");
        this.identitySupplier = Objects.requireNonNull(identitySupplier, "identitySupplier");
        this.listener = listener == null ? new Listener() {} : listener;
    }

    public PxcProtocol.MediaSize mediaSize() {
        synchronized (stateLock) {
            return negotiated;
        }
    }

    public String instrumentHuid() {
        synchronized (stateLock) {
            return huid;
        }
    }

    public int controlConnectionsAccepted() {
        synchronized (stateLock) {
            return controlConnectionsAccepted;
        }
    }

    public boolean hasDualControlChannels() {
        synchronized (stateLock) {
            return c2pChannel != null && p2cChannel != null && c2pChannel != p2cChannel;
        }
    }

    public int boundControlPort() { return boundControlPort; }
    public int boundMediaPort() { return boundMediaPort; }
    public int boundVideoPort() { return boundVideoPort; }

    public long pullRequestsReceived() {
        synchronized (stateLock) {
            return pullRequestsReceived;
        }
    }

    public int framesSent() {
        synchronized (stateLock) {
            return framesSent;
        }
    }

    /**
     * Starts listeners on 10922/10921/10920, probes 10930, and blocks until RSA identity, media
     * configuration, {@code DATA_START} ({@code 0x70}), and video reverse-connection all complete.
     */
    public PxcProtocol.MediaSize start() throws IOException {
        try {
            validateRoute();
            PxcIdentity loaded = identitySupplier.load();
            if (loaded.keyBits() != config.rsaKeyBits()) {
                throw new IOException("加载的 RSA 密钥位数(" + loaded.keyBits()
                        + ")与配置(" + config.rsaKeyBits() + ")不一致");
            }
            synchronized (stateLock) {
                checkLocked();
                this.identity = loaded;
            }
            log(config.dashboardName() + " RSA-" + loaded.keyBits()
                    + " 公钥指纹 SHA256/64=" + loaded.publicKeyFingerprintHex());

            ServerSocket controlServer = openListener(config.controlPort());
            ServerSocket mediaServer = openListener(config.mediaPort());
            ServerSocket videoServer = openListener(config.videoPort());
            boundControlPort = controlServer.getLocalPort();
            boundMediaPort = mediaServer.getLocalPort();
            boundVideoPort = videoServer.getLocalPort();

            threads.execute(() -> acceptLoop(controlServer, ChannelKind.CONTROL));
            threads.execute(() -> acceptLoop(mediaServer, ChannelKind.MEDIA));
            threads.execute(() -> acceptLoop(videoServer, ChannelKind.VIDEO));

            String listenDetail = route.localAddress().getHostAddress() + ":"
                    + boundControlPort + "/" + boundMediaPort + "/" + boundVideoPort;
            stage(Stage.LISTENING, "已监听 " + listenDetail + "，准备探测 "
                    + route.remoteAddress().getHostAddress() + ":" + config.probePort());

            long deadlineNanos;
            if (config.useWakeProbe()) {
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.handshakeTimeoutMs());
                wakeProbeLoop(deadlineNanos);
            } else {
                standardProbe();
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.handshakeTimeoutMs());
            }

            synchronized (stateLock) {
                while (!closed && failure == null && (huid == null || !configured || !mediaStarted || videoSocket == null)) {
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                    if (remainingMs <= 0) {
                        String summary = "身份已回应=" + (huid != null)
                                + "，媒体已配置=" + configured
                                + "，收到开流请求=" + mediaStarted
                                + "，视频已回连=" + (videoSocket != null);
                        throw new SocketTimeoutException(config.dashboardName()
                                + " 媒体协商超时（" + summary + "），请确认仪表停在「手机互联」页面并退出官方投屏");
                    }
                    try {
                        stateLock.wait(Math.min(remainingMs, 100));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("等待 PXC 协商被中断", e);
                    }
                }
                checkLocked();
                log(config.dashboardName() + " 媒体协商完成：" + negotiated.width() + "×"
                        + negotiated.height() + "@" + negotiated.fps() + "，等待仪表 0x72 逐帧拉取");
                return negotiated;
            }
        } catch (IOException e) {
            fail(e);
            throw e;
        } catch (RuntimeException e) {
            IOException wrapped = new IOException("PXC 启动异常：" + e.getMessage(), e);
            fail(wrapped);
            throw wrapped;
        }
    }

    private void validateRoute() throws IOException {
        if (!config.allowLoopbackRemote() && route.remoteAddress().isLoopbackAddress()) {
            throw new IOException("拒绝连接到回环地址作为仪表目标：" + route.remoteAddress().getHostAddress());
        }
        if (!config.allowLoopbackRemote() && route.localAddress().equals(route.remoteAddress())) {
            throw new IOException("仪表目标地址不能与本机 Wi-Fi 地址相同");
        }
    }

    private ServerSocket openListener(int port) throws IOException {
        try {
            return track(route.listenTcp(port));
        } catch (BindException e) {
            throw new IOException(config.dashboardName() + " TCP " + port + " 被占用，请退出官方投屏 App 后重试", e);
        }
    }

    // ------------------------------------------------------------ 10930 Probe / Wake Probe

    private void standardProbe() throws IOException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= 4; attempt++) {
            checkHealth();
            try (Socket s = track(route.connectTcp(config.probePort(), 3_000, 4_000))) {
                exchangeProbe(s, attempt);
                return;
            } catch (IOException e) {
                lastError = e;
                log(config.dashboardName() + " 探测 " + route.remoteAddress().getHostAddress()
                        + ":" + config.probePort() + " 第 " + attempt + " 次失败：" + e.getMessage());
                if (attempt < 4) {
                    sleepWhileActive(1_200);
                }
            }
        }
        throw lastError != null ? lastError : new SocketTimeoutException("探测仪表 10930 超时");
    }

    private void wakeProbeLoop(long deadlineNanos) throws IOException {
        int attempt = 0;
        IOException lastError = null;
        while (!waitForIdentityUntil(System.nanoTime()) && System.nanoTime() < deadlineNanos) {
            attempt++;
            long stepDeadline = Math.min(
                    deadlineNanos,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.wakeProbeIntervalMs()));
            int timeoutMs = (int) Math.max(100, Math.min(3_000, TimeUnit.NANOSECONDS.toMillis(stepDeadline - System.nanoTime())));
            try (Socket s = track(route.connectTcp(config.probePort(), timeoutMs, timeoutMs))) {
                exchangeProbe(s, attempt);
                return;
            } catch (IOException e) {
                if (waitForIdentityUntil(System.nanoTime())) {
                    return;
                }
                lastError = e;
                log(config.dashboardName() + " 唤醒探测 " + route.localAddress().getHostAddress()
                        + " → " + route.remoteAddress().getHostAddress() + ":" + config.probePort()
                        + " 第 " + attempt + " 次失败：" + e.getMessage());
                if (waitForIdentityUntil(stepDeadline)) {
                    return;
                }
            }
        }
        if (waitForIdentityUntil(System.nanoTime())) {
            return;
        }
        throw lastError != null ? lastError : new SocketTimeoutException("唤醒探测 10930 超时");
    }

    private boolean waitForIdentityUntil(long deadlineNanos) throws IOException {
        synchronized (stateLock) {
            while (huid == null && !closed && failure == null) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMs <= 0) {
                    break;
                }
                try {
                    stateLock.wait(Math.min(remainingMs, 50));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待仪表身份回应被中断", e);
                }
            }
            checkLocked();
            return huid != null;
        }
    }

    private void exchangeProbe(Socket s, int attempt) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("phoneType", config.phoneType());
        body.put("packageName", config.packageName());
        byte[] wire = PxcProtocol.encodeControlJson(PxcProtocol.CMD_PROBE, 0, body);
        synchronized (s) {
            OutputStream out = s.getOutputStream();
            out.write(wire);
            out.flush();
        }
        stage(Stage.PROBE_SENT, "已探测 " + route.remoteAddress().getHostAddress() + ":" + config.probePort()
                + "（第 " + attempt + " 次，package=" + config.packageName() + "）");

        PxcProtocol.ControlFrame reply = PxcProtocol.readControl(s.getInputStream());
        String text = new String(reply.payload(), StandardCharsets.UTF_8);
        log(String.format(Locale.ROOT, "%s 探测#%d ← 0x%08x %s",
                config.dashboardName(), attempt, reply.command(), text));
        Map<String, Object> parsed = PxcProtocol.parseJsonObject(reply.payload());
        if (reply.command() != PxcProtocol.CMD_PROBE_ACK || !PxcProtocol.booleanField(parsed, "status")) {
            throw new IOException("仪表拒绝投屏探测：" + text);
        }
        stage(Stage.PROBE_ACCEPTED, "仪表已接受 10930 探测，等待反连三端口");
    }

    // ------------------------------------------------------------ Reverse Connections

    private enum ChannelKind { CONTROL, MEDIA, VIDEO }

    private void acceptLoop(ServerSocket server, ChannelKind kind) {
        try {
            while (!isClosed()) {
                Socket accepted = track(server.accept());
                InetAddress remote = accepted.getInetAddress();
                if (!route.remoteAddress().equals(remote)) {
                    log(config.dashboardName() + " 忽略非目标来源回连：" + remote);
                    closeQuietly(accepted);
                    continue;
                }
                accepted.setTcpNoDelay(true);
                int localPort = server.getLocalPort();
                int remotePort = accepted.getPort();
                int controlSeq = 0;

                boolean reportReverse = false;
                if (kind == ChannelKind.VIDEO) {
                    synchronized (stateLock) {
                        if (videoSocket == null && !closed) {
                            videoSocket = accepted;
                            if (!reverseConnectedReported) {
                                reverseConnectedReported = true;
                                reportReverse = true;
                            }
                            stateLock.notifyAll();
                        } else {
                            closeQuietly(accepted);
                            continue;
                        }
                    }
                } else {
                    synchronized (stateLock) {
                        if (kind == ChannelKind.CONTROL) {
                            controlSeq = ++controlConnectionsAccepted;
                        }
                        if (!reverseConnectedReported) {
                            reverseConnectedReported = true;
                            reportReverse = true;
                        }
                    }
                }
                String channelTag = kind == ChannelKind.CONTROL
                        ? (localPort + "#" + controlSeq + "(:" + remotePort + ")")
                        : (localPort + "(:" + remotePort + ")");
                log(config.dashboardName() + " ★ 仪表回连 TCP " + channelTag + " ← "
                        + remote.getHostAddress() + "（" + kind + "）");
                if (reportReverse) {
                    stage(Stage.REVERSE_CONNECTED, "仪表已开始反连本机端口");
                }
                threads.execute(() -> serveSocket(accepted, kind, channelTag));
            }
        } catch (IOException e) {
            if (!isClosed()) {
                fail(e);
            }
        }
    }

    private void serveSocket(Socket socket, ChannelKind kind, String channelTag) {
        try {
            InputStream in = socket.getInputStream();
            if (kind == ChannelKind.CONTROL) {
                while (!isClosed()) {
                    PxcProtocol.ControlFrame frame = PxcProtocol.readControl(in);
                    handleControl(socket, channelTag, frame);
                }
            } else {
                while (!isClosed()) {
                    PxcProtocol.AuxiliaryFrame frame = PxcProtocol.readAuxiliary(in);
                    handleMedia(socket, kind, channelTag, frame);
                }
            }
        } catch (IOException e) {
            if (isClosed()) {
                return;
            }
            synchronized (stateLock) {
                if (c2pChannel == socket) {
                    c2pChannel = null;
                }
                if (p2cChannel == socket) {
                    p2cChannel = null;
                }
            }
            // Match iOS PxcConnection.swift: a clean EOF on non-video channels (or on video when
            // not in strict pull-every-frame mode) does not tear down the whole session.
            if (e instanceof EOFException
                    && (kind != ChannelKind.VIDEO || !config.respondToEveryPullWithEmptyFrame())) {
                log(config.dashboardName() + " " + kind + " " + channelTag + " 辅助连接正常结束");
                return;
            }
            log(config.dashboardName() + " " + kind + " " + channelTag + " 通道中断：" + e.getMessage());
            fail(e);
        }
    }

    // ------------------------------------------------------------ Control Channel (10922)

    private void handleControl(Socket socket, String channelTag, PxcProtocol.ControlFrame request) throws IOException {
        int cmd = request.command();
        int reqId = request.identifier();
        int len = request.payload().length;
        switch (cmd) {
            case PxcProtocol.CMD_CHANNEL_CONTROL -> {
                synchronized (stateLock) {
                    c2pChannel = socket;
                }
                replyControl(socket, request, null);
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (C2P控制通道, id=%d, %dB) → 0x%08x",
                        config.dashboardName(), channelTag, cmd, reqId, len, cmd + 1));
            }
            case PxcProtocol.CMD_CHANNEL_DATA -> {
                replyControl(socket, request, null);
                boolean sendNow = false;
                boolean dualReady;
                synchronized (stateLock) {
                    p2cChannel = socket;
                    dualReady = c2pChannel != null && c2pChannel != socket;
                    if (pendingSwitchFront) {
                        pendingSwitchFront = false;
                        sendNow = true;
                    }
                }
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (P2C推送通道, id=%d, %dB) → 0x%08x%s",
                        config.dashboardName(), channelTag, cmd, reqId, len, cmd + 1,
                        dualReady ? "（10922 双连接 C2P+P2C 均已就绪）" : ""));
                if (sendNow && config.sendSwitchFront()) {
                    sendSwitchFront(socket);
                }
            }
            case PxcProtocol.CMD_CLIENT_INFO -> handleClientInfo(socket, channelTag, request);
            case PxcProtocol.CMD_QUERY_SPEED -> {
                replyControl(socket, request, null);
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (QUERY_SPEED, id=%d, %dB) → 0x%08x",
                        config.dashboardName(), channelTag, cmd, reqId, len, cmd + 1));
            }
            case PxcProtocol.CMD_CHANNEL_AUTH -> {
                if (config.replyChannelAuth0x103b0()) {
                    replyControl(socket, request, null);
                    // Strictly redact payload (may contain hotspot password/credentials).
                    log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (CHANNEL_AUTH, id=%d, %dB 已脱敏) → 0x%08x",
                            config.dashboardName(), channelTag, cmd, reqId, len, cmd + 1));
                } else {
                    log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (CHANNEL_AUTH, id=%d, %dB 已脱敏，按配置忽略)",
                            config.dashboardName(), channelTag, cmd, reqId, len));
                }
            }
            case PxcProtocol.CMD_CHECK_SN -> handleCheckSn(socket, channelTag, request);
            case PxcProtocol.CMD_PHONE_CAPABILITIES -> {
                replyControl(socket, request, null);
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (PHONE_CAPABILITIES, id=%d, %dB) → 0x%08x",
                        config.dashboardName(), channelTag, cmd, reqId, len, cmd + 1));
            }
            case PxcProtocol.CMD_QUERY_TIME -> {
                Map<String, Object> timeJson = PxcProtocol.buildTimeSyncObject(
                        System.currentTimeMillis(), TimeZone.getDefault());
                replyControl(socket, request, PxcProtocol.toJsonBytes(timeJson));
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (QUERY_TIME, id=%d, %dB) → 0x%08x",
                        config.dashboardName(), channelTag, cmd, reqId, len, cmd + 1));
            }
            case PxcProtocol.CMD_HEARTBEAT -> {
                replyControl(socket, request, null);
                boolean logFirst;
                synchronized (stateLock) {
                    logFirst = !firstControlHeartbeatLogged;
                    firstControlHeartbeatLogged = true;
                }
                if (logFirst) {
                    log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (HEARTBEAT, id=%d) → 0x%08x（后续心跳静默应答）",
                            config.dashboardName(), channelTag, cmd, reqId, cmd + 1));
                }
            }
            case PxcProtocol.CMD_QUERY_STATUS, PxcProtocol.CMD_QUERY_WEATHER, PxcProtocol.CMD_UPDATE_NOTICE -> {
                replyControl(socket, request, null);
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (id=%d, %dB) → 0x%08x",
                        config.dashboardName(), channelTag, cmd, reqId, len, cmd + 1));
            }
            default -> {
                String preview = safePayloadPreview(request.payload());
                boolean ack = config.replyGenericEvenCommands() && PxcProtocol.needsGenericAck(cmd);
                if (ack) {
                    replyControl(socket, request, null);
                }
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (未命名控制命令, id=%d, %dB%s)%s",
                        config.dashboardName(), channelTag, cmd, reqId, len,
                        preview.isEmpty() ? "" : ", " + preview,
                        ack ? String.format(Locale.ROOT, " → 通用应答 0x%08x", cmd + 1) : "（不回包）"));
            }
        }
    }

    private void handleClientInfo(Socket socket, String channelTag, PxcProtocol.ControlFrame request) throws IOException {
        Map<String, Object> info;
        try {
            info = PxcProtocol.parseJsonObject(request.payload());
        } catch (IOException e) {
            log(String.format(Locale.ROOT, "%s [%s] ← 0x%08x (CLIENT_INFO, %dB) 载荷不是有效 JSON，忽略",
                    config.dashboardName(), channelTag, request.command(), request.payload().length));
            return;
        }
        String huName = PxcProtocol.stringField(info, "HUName", "huName");
        String peerHuid = PxcProtocol.stringField(info, "HUID", "huid");
        if (peerHuid == null || peerHuid.isEmpty()) {
            throw new IOException("仪表自报身份缺少 HUID");
        }
        int reportedSupportFunction = PxcProtocol.intField(info, "supportFunction", 0);

        PxcIdentity currentIdentity;
        synchronized (stateLock) {
            currentIdentity = this.identity;
        }
        if (currentIdentity == null) {
            throw new IOException("PXC 会话已关闭");
        }

        int repliedSupportFunction = config.echoSupportFunction() ? reportedSupportFunction : 0;
        byte[] signature = currentIdentity.signHuid(peerHuid);
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("pxcVersion", "1.0.2");
        reply.put("phoneUUID", currentIdentity.phoneId());
        reply.put("phoneBrand", phoneInfo.brand());
        reply.put("phoneModel", phoneInfo.model());
        reply.put("phoneOsVersion", phoneInfo.osVersion());
        reply.put("phoneOs", config.phoneOs());
        reply.put("package", config.packageName());
        reply.put("versionCode", config.versionCode());
        reply.put("token", 0);
        reply.put("pubkey", currentIdentity.publicKeyBase64());
        reply.put("encryptedHUID", Base64.getEncoder().encodeToString(signature));
        reply.put("bluetoothName", phoneInfo.bluetoothName());
        reply.put("supportH264IFrame", true);
        reply.put("supportFunction", repliedSupportFunction);
        reply.put("appVersionFingerPrint", config.appVersionFingerprint());
        if (config.includeSupportFunctionEx()) {
            reply.put("supportFunctionEx", 0);
        }

        replyControl(socket, request, PxcProtocol.toJsonBytes(reply));

        synchronized (stateLock) {
            this.huid = peerHuid;
            stateLock.notifyAll();
        }
        String label = huName == null ? "-" : huName;
        log(String.format(Locale.ROOT,
                "%s [%s] ← 0x%08x (CLIENT_INFO, id=%d) HUName=%s HUID=%s sf=%d → 0x%08x (RSA-%d, pkg=%s, sf=%d)",
                config.dashboardName(), channelTag, request.command(), request.identifier(),
                label, peerHuid, reportedSupportFunction, request.command() + 1,
                currentIdentity.keyBits(), config.packageName(), repliedSupportFunction));
        stage(Stage.IDENTITY_AUTHENTICATED, "RSA-" + currentIdentity.keyBits()
                + " 鉴权已回应（HUName=" + label + "，HUID=" + peerHuid + "）");
    }

    private void handleCheckSn(Socket socket, String channelTag, PxcProtocol.ControlFrame request) throws IOException {
        String sn = "";
        try {
            Map<String, Object> obj = PxcProtocol.parseJsonObject(request.payload());
            String parsedSn = PxcProtocol.stringField(obj, "sn");
            if (parsedSn != null) {
                sn = parsedSn;
            }
        } catch (IOException ignored) {
        }
        if (config.ackCheckSnRequest()) {
            replyControl(socket, request, null);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("isOk", true);
        result.put("errCode", 0);
        result.put("errMsg", "");
        result.put("id", sn);
        result.put("client_set", config.serialResultClientSet());
        writeSocket(socket, PxcProtocol.encodeControlJson(PxcProtocol.CMD_SERIAL_RESULT, 0, result));
        log(String.format(Locale.ROOT,
                "%s [%s] ← 0x%08x (CHECK_SN, id=%d, sn=%s) → %s0x%08x (isOk=true, client_set=%s)",
                config.dashboardName(), channelTag, request.command(), request.identifier(),
                sn.isEmpty() ? "-" : sn,
                config.ackCheckSnRequest() ? "0x000103e1 + " : "",
                PxcProtocol.CMD_SERIAL_RESULT, config.serialResultClientSet()));
    }

    private void replyControl(Socket socket, PxcProtocol.ControlFrame request, byte[] payload) throws IOException {
        int id = config.echoControlIdentifier() ? request.identifier() : 0;
        writeSocket(socket, PxcProtocol.encodeControl(request.command() + 1, id, payload));
    }

    private void sendSwitchFront(Socket socket) throws IOException {
        writeSocket(socket, PxcProtocol.encodeControl(PxcProtocol.CMD_SWITCH_FRONT, 0, null));
        log(config.dashboardName() + " [P2C] → 已发送 0x000201d0 (SWITCH_FRONT)");
    }

    private static String safePayloadPreview(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "";
        }
        int end = payload.length;
        while (end > 0 && payload[end - 1] == 0) {
            end--;
        }
        if (end == 0) {
            return "";
        }
        String text = new String(payload, 0, Math.min(end, 160), StandardCharsets.UTF_8).trim();
        if (!text.startsWith("{")) {
            return "";
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("password") || lower.contains("passwd") || lower.contains("secret") || lower.contains("token")) {
            return "<JSON 已脱敏>";
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') {
                return "";
            }
        }
        return end > 120 ? text.substring(0, 120) + "…" : text;
    }

    // ------------------------------------------------------------ Media (10921) & Video Pull (10920)

    private void handleMedia(Socket socket, ChannelKind kind, String channelTag, PxcProtocol.AuxiliaryFrame request) throws IOException {
        int cmd = request.command();
        int token = request.token();
        int len = request.payload().length;
        switch (cmd) {
            case PxcProtocol.AUX_CONFIG_CAPTURE -> {
                byte[] body = request.payload();
                PxcProtocol.CaptureConfiguration capture = PxcProtocol.parseCaptureConfiguration(body, config);
                PxcProtocol.MediaSize size = capture.size();
                int rawW = PxcProtocol.readU16LE(body, 0);
                int rawH = PxcProtocol.readU16LE(body, 2);
                int rawEnc = body.length >= 12 ? PxcProtocol.readS32LE(body, 8) : -1;
                byte[] replyPayload = capture.replyPayload();

                Socket p2cTarget = null;
                synchronized (stateLock) {
                    if (configured && (negotiated.width() != size.width() || negotiated.height() != size.height())) {
                        throw new IOException("仪表会话内媒体尺寸发生变化，请重新连接");
                    }
                    if (config.sendSwitchFront()) {
                        p2cTarget = p2cChannel;
                        if (p2cTarget == null) {
                            pendingSwitchFront = true;
                        }
                    }
                }

                writeSocket(socket, PxcProtocol.encodeAuxiliary(
                        PxcProtocol.AUX_CONFIG_CAPTURE + 1, token, replyPayload));

                log(String.format(Locale.ROOT,
                        "%s [%s] ← 0x%04x (CONFIG_CAPTURE, token=%d, %dB) 原始=%dx%d reportedFps=%s rawEnc=%d → 0x%04x 协商=%dx%d@%d enc=%d (%dB)",
                        config.dashboardName(), channelTag, cmd, token, len,
                        rawW, rawH, capture.reportedFps() == null ? "-" : capture.reportedFps().toString(), rawEnc,
                        cmd + 1, size.width(), size.height(), size.fps(), capture.encoder(), replyPayload.length));

                if (config.sendSwitchFront()) {
                    if (p2cTarget != null) {
                        sendSwitchFront(p2cTarget);
                    } else {
                        log(config.dashboardName() + " P2C 通道尚未就绪，SWITCH_FRONT 将在 0x00020000 到达后补发");
                    }
                }

                synchronized (stateLock) {
                    negotiated = size;
                    configured = true;
                    stateLock.notifyAll();
                }
                listener.onMediaNegotiated(size);
                stage(Stage.MEDIA_NEGOTIATED, "协商分辨率 " + size.width() + "×" + size.height()
                        + "@" + size.fps() + " FPS（encoder=" + capture.encoder() + "）");
            }
            case PxcProtocol.AUX_GET_VERSION -> {
                writeSocket(socket, PxcProtocol.encodeAuxiliary(
                        PxcProtocol.AUX_GET_VERSION + 1, token, PxcProtocol.versionReplyPayload()));
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%04x (GET_VERSION, token=%d, %dB) → 0x%04x (v3.1)",
                        config.dashboardName(), channelTag, cmd, token, len, cmd + 1));
            }
            case PxcProtocol.AUX_MEDIA_HEARTBEAT -> {
                writeSocket(socket, PxcProtocol.encodeAuxiliary(
                        PxcProtocol.AUX_MEDIA_HEARTBEAT + 1, token, null));
                boolean logFirst;
                synchronized (stateLock) {
                    logFirst = !firstMediaHeartbeatLogged;
                    firstMediaHeartbeatLogged = true;
                }
                if (logFirst) {
                    log(String.format(Locale.ROOT, "%s [%s] ← 0x%04x (MEDIA_HEARTBEAT, token=%d) → 0x%04x（后续心跳静默应答）",
                            config.dashboardName(), channelTag, cmd, token, cmd + 1));
                }
            }
            case PxcProtocol.AUX_CONFIG_EXTEND -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("state", 0);
                writeSocket(socket, PxcProtocol.encodeAuxiliary(
                        PxcProtocol.AUX_CONFIG_EXTEND + 1, token, PxcProtocol.toJsonBytes(body)));
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%04x (CONFIG_EXTEND, token=%d, %dB) → 0x%04x (state=0)",
                        config.dashboardName(), channelTag, cmd, token, len, cmd + 1));
            }
            case PxcProtocol.AUX_DATA_START -> {
                synchronized (stateLock) {
                    if (!configured) {
                        throw new IOException("仪表在媒体配置完成前请求开流（0x0070）");
                    }
                    mediaStarted = true;
                    stateLock.notifyAll();
                }
                writeSocket(socket, PxcProtocol.encodeAuxiliary(
                        PxcProtocol.AUX_DATA_START + 1, token, null));
                log(String.format(Locale.ROOT, "%s [%s] ← 0x%04x (DATA_START, token=%d, %dB) → 0x%04x",
                        config.dashboardName(), channelTag, cmd, token, len, cmd + 1));
                stage(Stage.STREAM_STARTED, "仪表请求开流 0x0070 → 已回 0x0071，等待 0x0072 拉流");
            }
            case PxcProtocol.AUX_DATA_NEXT -> {
                boolean firstPull = false;
                synchronized (stateLock) {
                    pullRequestsReceived++;
                    pendingFrameRequests = config.respondToEveryPullWithEmptyFrame()
                            ? (pendingFrameRequests + 1)
                            : 1;
                    if (!firstPullReported) {
                        firstPullReported = true;
                        firstPull = true;
                    }
                    stateLock.notifyAll();
                }
                if (firstPull) {
                    stage(Stage.FIRST_PULL_RECEIVED, "收到仪表首个 0x0072 拉帧请求（" + channelTag + "）");
                }
            }
            default -> log(String.format(Locale.ROOT, "%s [%s] ← 0x%04x (未命名%s命令, token=%d, %dB)",
                    config.dashboardName(), channelTag, cmd, kind, token, len));
        }
    }

    // ------------------------------------------------------------ Pull-Paced Video Output

    /** Blocks until the dashboard sends a {@code 0x72} pull request or times out. */
    public void waitForH264Request() throws IOException {
        waitForH264Request(config.pullRequestTimeoutMs());
    }

    public void waitForH264Request(long timeoutMs) throws IOException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        synchronized (stateLock) {
            while (!closed && failure == null && pendingFrameRequests == 0) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMs <= 0) {
                    throw new SocketTimeoutException(config.dashboardName() + " 等待仪表 0x72 逐帧拉取超时");
                }
                try {
                    stateLock.wait(Math.min(remainingMs, 100));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待 0x72 拉帧被中断", e);
                }
            }
            checkLocked();
            pendingFrameRequests--;
        }
    }

    /**
     * Writes one H.264 Annex-B access unit framed as {@code [4B LE len][Annex-B]} (no 8B prefix).
     * When {@code sendSwitchFront} is enabled, sends the second {@code 0x201d0} right after frame #1.
     */
    public void sendH264(byte[] annexB, boolean keyframe) throws IOException {
        byte[] packet = PxcProtocol.encodeH264Frame(annexB);
        writeVideoPacket(packet);
        int count;
        Socket p2cTarget = null;
        synchronized (stateLock) {
            framesSent++;
            count = framesSent;
            if (count == 1 && config.sendSwitchFront()) {
                p2cTarget = p2cChannel;
            }
        }
        if (count <= 3) {
            log(config.dashboardName() + " 已发送第 " + count + " 帧 H.264（" + annexB.length
                    + " 字节，关键帧=" + keyframe + "）");
        }
        if (p2cTarget != null) {
            sendSwitchFront(p2cTarget);
        }
    }

    /** Writes a 4-byte zero empty frame for dashboards expecting a reply to every {@code 0x72} pull. */
    public void sendEmptyFrame() throws IOException {
        writeVideoPacket(PxcProtocol.encodeEmptyFrame());
    }

    /**
     * Convenience pull responder: writes {@code annexB} when available, or writes a 4-byte zero
     * empty frame when {@code annexB == null} and {@link PxcConfig#respondToEveryPullWithEmptyFrame()}
     * is enabled. Returns {@code true} if a real H.264 frame was written.
     */
    public boolean respondToPull(byte[] annexB, boolean keyframe) throws IOException {
        if (annexB != null) {
            sendH264(annexB, keyframe);
            return true;
        }
        if (config.respondToEveryPullWithEmptyFrame()) {
            sendEmptyFrame();
        }
        return false;
    }

    private void writeVideoPacket(byte[] packet) throws IOException {
        Socket target;
        synchronized (stateLock) {
            checkLocked();
            target = videoSocket;
        }
        if (target == null) {
            throw new IOException("PXC 视频通道未连接");
        }
        try {
            writeSocket(target, packet);
        } catch (IOException e) {
            checkHealth();
            throw e;
        }
    }

    private static void writeSocket(Socket socket, byte[] bytes) throws IOException {
        synchronized (socket) {
            OutputStream out = socket.getOutputStream();
            out.write(bytes);
            out.flush();
        }
    }

    // ------------------------------------------------------------ Lifecycle & Helpers

    public void checkHealth() throws IOException {
        synchronized (stateLock) {
            checkLocked();
        }
    }

    private void checkLocked() throws IOException {
        if (failure != null) {
            throw failure;
        }
        if (closed) {
            throw new IOException("PXC 会话已关闭");
        }
    }

    private boolean isClosed() {
        synchronized (stateLock) {
            return closed;
        }
    }

    private <T extends Closeable> T track(T c) throws IOException {
        synchronized (stateLock) {
            if (closed) {
                closeQuietly(c);
                throw new IOException("PXC 会话已关闭");
            }
            resources.add(c);
            return c;
        }
    }

    private void fail(IOException error) {
        boolean notify = false;
        synchronized (stateLock) {
            if (!closed && failure == null) {
                failure = error;
                notify = true;
            }
            stateLock.notifyAll();
        }
        if (notify) {
            stage(Stage.FAILED, error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
            close();
        }
    }

    private void sleepWhileActive(long millis) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        synchronized (stateLock) {
            while (!closed && failure == null) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    break;
                }
                try {
                    stateLock.wait(Math.min(remainingMs, 50));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("PXC 等待被中断", e);
                }
            }
            checkLocked();
        }
    }

    private void stage(Stage stage, String detail) {
        log("[" + stage.name() + "] " + detail);
        listener.onStage(stage, detail);
    }

    private void log(String message) {
        listener.onLog(message);
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void close() {
        boolean wasClosed;
        synchronized (stateLock) {
            wasClosed = closed;
            closed = true;
            c2pChannel = null;
            p2cChannel = null;
            videoSocket = null;
            pendingSwitchFront = false;
            stateLock.notifyAll();
        }
        for (Closeable c : resources) {
            closeQuietly(c);
        }
        resources.clear();
        threads.shutdownNow();
        if (!wasClosed) {
            boolean hadFailure;
            synchronized (stateLock) {
                hadFailure = failure != null;
            }
            if (!hadFailure) {
                stage(Stage.CLOSED, "PXC 会话已关闭");
            }
        }
    }
}
