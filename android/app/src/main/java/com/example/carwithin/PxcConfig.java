package com.example.carwithin;

import java.util.Objects;

/**
 * Immutable configuration and feature switches for the generic EasyConn / CarbitLink PXC stack.
 *
 * <p>Covers all known iOS PXC protocol variants (standard CFMOTO/EasyConn, Sundiro Honda
 * NS125LA / NS150LA / NS150GX 2025, Cyclone RT150E) while allowing arbitrary experimentation for
 * unknown dashboards without hardcoding brand rules inside {@link PxcConnection}.
 */
public final class PxcConfig {
    public static final int DEFAULT_PROBE_PORT = 10930;
    public static final int DEFAULT_CONTROL_PORT = 10922;
    public static final int DEFAULT_MEDIA_PORT = 10921;
    public static final int DEFAULT_VIDEO_PORT = 10920;

    public enum EncoderReplyMode {
        /** Replies with the instrument's encoder field (substituting 2 when 0). Used by standard & NS150GX. */
        FOLLOW_INSTRUMENT,
        /** Forces encoder field = 3 (MediaCodec). Used by NS125LA, NS150LA, and RT150E. */
        FORCE_MEDIACODEC_3
    }

    public enum ExtensionFlagMode {
        /** Always appends the 9th extension byte from offset 29 (0 when short). Used by standard & NS150GX. */
        ALWAYS_ECHO,
        /** Never appends the 9th byte (8-byte reply). Used by NS150LA. */
        OMIT,
        /** Appends the 9th byte only when offset 29 is non-zero. Used by NS125LA & RT150E. */
        CONDITIONAL_NON_ZERO
    }

    private final String dashboardName;
    private final String packageName;
    private final String phoneType;
    private final String phoneOs;
    private final int versionCode;
    private final String appVersionFingerprint;
    private final int rsaKeyBits;
    private final boolean discoverEasyConnMdns;
    private final boolean useWakeProbe;
    private final long handshakeTimeoutMs;
    private final long wakeProbeIntervalMs;
    private final long pullRequestTimeoutMs;
    private final boolean echoControlIdentifier;
    private final boolean echoSupportFunction;
    private final boolean includeSupportFunctionEx;
    private final boolean ackCheckSnRequest;
    private final String serialResultClientSet;
    private final boolean sendSwitchFront;
    private final boolean replyGenericEvenCommands;
    private final boolean replyChannelAuth0x103b0;
    private final EncoderReplyMode encoderReplyMode;
    private final ExtensionFlagMode extensionFlagMode;
    private final int fallbackFps;
    private final int minimumInstrumentFps;
    private final boolean respondToEveryPullWithEmptyFrame;
    private final int probePort;
    private final int controlPort;
    private final int mediaPort;
    private final int videoPort;
    private final boolean allowLoopbackRemote;

    private PxcConfig(Builder b) {
        this.dashboardName = b.dashboardName;
        this.packageName = b.packageName;
        this.phoneType = b.phoneType;
        this.phoneOs = b.phoneOs;
        this.versionCode = b.versionCode;
        this.appVersionFingerprint = b.appVersionFingerprint;
        this.rsaKeyBits = b.rsaKeyBits;
        this.discoverEasyConnMdns = b.discoverEasyConnMdns;
        this.useWakeProbe = b.useWakeProbe;
        this.handshakeTimeoutMs = b.handshakeTimeoutMs;
        this.wakeProbeIntervalMs = b.wakeProbeIntervalMs;
        this.pullRequestTimeoutMs = b.pullRequestTimeoutMs;
        this.echoControlIdentifier = b.echoControlIdentifier;
        this.echoSupportFunction = b.echoSupportFunction;
        this.includeSupportFunctionEx = b.includeSupportFunctionEx;
        this.ackCheckSnRequest = b.ackCheckSnRequest;
        this.serialResultClientSet = b.serialResultClientSet;
        this.sendSwitchFront = b.sendSwitchFront;
        this.replyGenericEvenCommands = b.replyGenericEvenCommands;
        this.replyChannelAuth0x103b0 = b.replyChannelAuth0x103b0;
        this.encoderReplyMode = b.encoderReplyMode;
        this.extensionFlagMode = b.extensionFlagMode;
        this.fallbackFps = b.fallbackFps;
        this.minimumInstrumentFps = b.minimumInstrumentFps;
        this.respondToEveryPullWithEmptyFrame = b.respondToEveryPullWithEmptyFrame;
        this.probePort = b.probePort;
        this.controlPort = b.controlPort;
        this.mediaPort = b.mediaPort;
        this.videoPort = b.videoPort;
        this.allowLoopbackRemote = b.allowLoopbackRemote;
    }

    public String dashboardName() { return dashboardName; }
    public String packageName() { return packageName; }
    public String phoneType() { return phoneType; }
    public String phoneOs() { return phoneOs; }
    public int versionCode() { return versionCode; }
    public String appVersionFingerprint() { return appVersionFingerprint; }
    public int rsaKeyBits() { return rsaKeyBits; }
    public boolean discoverEasyConnMdns() { return discoverEasyConnMdns; }
    public boolean useWakeProbe() { return useWakeProbe; }
    public long handshakeTimeoutMs() { return handshakeTimeoutMs; }
    public long wakeProbeIntervalMs() { return wakeProbeIntervalMs; }
    public long pullRequestTimeoutMs() { return pullRequestTimeoutMs; }
    public boolean echoControlIdentifier() { return echoControlIdentifier; }
    public boolean echoSupportFunction() { return echoSupportFunction; }
    public boolean includeSupportFunctionEx() { return includeSupportFunctionEx; }
    public boolean ackCheckSnRequest() { return ackCheckSnRequest; }
    public String serialResultClientSet() { return serialResultClientSet; }
    public boolean sendSwitchFront() { return sendSwitchFront; }
    public boolean replyGenericEvenCommands() { return replyGenericEvenCommands; }
    public boolean replyChannelAuth0x103b0() { return replyChannelAuth0x103b0; }
    public EncoderReplyMode encoderReplyMode() { return encoderReplyMode; }
    public ExtensionFlagMode extensionFlagMode() { return extensionFlagMode; }
    public int fallbackFps() { return fallbackFps; }
    public int minimumInstrumentFps() { return minimumInstrumentFps; }
    public boolean respondToEveryPullWithEmptyFrame() { return respondToEveryPullWithEmptyFrame; }
    public int probePort() { return probePort; }
    public int controlPort() { return controlPort; }
    public int mediaPort() { return mediaPort; }
    public int videoPort() { return videoPort; }
    public boolean allowLoopbackRemote() { return allowLoopbackRemote; }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Wuyang-Honda NWG150 (2025) preset aligned with real-car bugreport evidence. */
    public static PxcConfig wuyangNwg150() {
        return builder()
                .dashboardName("五羊本田 NWG150")
                .packageName("com.whmapp.wuyang.honda")
                .versionCode(200)
                .appVersionFingerprint("2.0.0")
                .rsaKeyBits(2048)
                .discoverEasyConnMdns(true)
                .useWakeProbe(true)
                .echoControlIdentifier(false)
                .echoSupportFunction(true)
                .includeSupportFunctionEx(true)
                .ackCheckSnRequest(true)
                .serialResultClientSet("easy_conn")
                .sendSwitchFront(true)
                .replyGenericEvenCommands(true)
                .replyChannelAuth0x103b0(true)
                .encoderReplyMode(EncoderReplyMode.FOLLOW_INSTRUMENT)
                .extensionFlagMode(ExtensionFlagMode.CONDITIONAL_NON_ZERO)
                .fallbackFps(30)
                .minimumInstrumentFps(10)
                .respondToEveryPullWithEmptyFrame(false)
                .build();
    }

    /** Standard EasyConn / CFMOTO PXC preset (matches iOS {@code Variant.standard}). */
    public static PxcConfig standard(String packageName) {
        return builder()
                .dashboardName("亿连 PXC")
                .packageName(packageName)
                .rsaKeyBits(2048)
                .discoverEasyConnMdns(true)
                .useWakeProbe(false)
                .echoControlIdentifier(false)
                .echoSupportFunction(false)
                .includeSupportFunctionEx(false)
                .ackCheckSnRequest(true)
                .serialResultClientSet("easy_conn")
                .sendSwitchFront(false)
                .replyGenericEvenCommands(false)
                .replyChannelAuth0x103b0(false)
                .encoderReplyMode(EncoderReplyMode.FOLLOW_INSTRUMENT)
                .extensionFlagMode(ExtensionFlagMode.ALWAYS_ECHO)
                .fallbackFps(0) // 0 = auto (800x386 -> 25, else 30)
                .minimumInstrumentFps(1)
                .respondToEveryPullWithEmptyFrame(false)
                .build();
    }

    /** Sundiro Honda NS125LA ABS 5-inch TFT preset (matches iOS {@code Variant.ns125la}). */
    public static PxcConfig sundiroNs125la() {
        return builder()
                .dashboardName("本田 NS125LA")
                .packageName("com.sundirohonda.app")
                .versionCode(100)
                .appVersionFingerprint("1.0.0")
                .rsaKeyBits(2048)
                .discoverEasyConnMdns(true)
                .useWakeProbe(false)
                .echoControlIdentifier(false)
                .echoSupportFunction(true)
                .includeSupportFunctionEx(true)
                .ackCheckSnRequest(true)
                .serialResultClientSet("easy_conn")
                .sendSwitchFront(true)
                .replyGenericEvenCommands(true)
                .replyChannelAuth0x103b0(false)
                .encoderReplyMode(EncoderReplyMode.FORCE_MEDIACODEC_3)
                .extensionFlagMode(ExtensionFlagMode.CONDITIONAL_NON_ZERO)
                .fallbackFps(24)
                .minimumInstrumentFps(10)
                .respondToEveryPullWithEmptyFrame(false)
                .build();
    }

    /** Sundiro Honda NS150LA preset (matches iOS {@code Variant.ns150la}). */
    public static PxcConfig sundiroNs150la() {
        return builder()
                .dashboardName("本田 NS150LA")
                .packageName("com.sundirohonda.app")
                .rsaKeyBits(1024)
                .discoverEasyConnMdns(false)
                .useWakeProbe(true)
                .echoControlIdentifier(false)
                .echoSupportFunction(false)
                .includeSupportFunctionEx(true)
                .ackCheckSnRequest(false)
                .serialResultClientSet("")
                .sendSwitchFront(false)
                .replyGenericEvenCommands(false)
                .replyChannelAuth0x103b0(false)
                .encoderReplyMode(EncoderReplyMode.FORCE_MEDIACODEC_3)
                .extensionFlagMode(ExtensionFlagMode.OMIT)
                .fallbackFps(30)
                .minimumInstrumentFps(1)
                .respondToEveryPullWithEmptyFrame(true)
                .build();
    }

    /** Sundiro Honda NS150GX (2025) preset (matches iOS {@code Variant.ns150gx25}). */
    public static PxcConfig sundiroNs150gx25() {
        return builder()
                .dashboardName("本田 NS150GX（25 款）")
                .packageName("com.sundirohonda.app")
                .rsaKeyBits(2048)
                .discoverEasyConnMdns(false)
                .useWakeProbe(true)
                .echoControlIdentifier(true)
                .echoSupportFunction(false)
                .includeSupportFunctionEx(true)
                .ackCheckSnRequest(true)
                .serialResultClientSet("")
                .sendSwitchFront(false)
                .replyGenericEvenCommands(true)
                .replyChannelAuth0x103b0(true)
                .encoderReplyMode(EncoderReplyMode.FOLLOW_INSTRUMENT)
                .extensionFlagMode(ExtensionFlagMode.ALWAYS_ECHO)
                .fallbackFps(30)
                .minimumInstrumentFps(1)
                .respondToEveryPullWithEmptyFrame(true)
                .build();
    }

    public static final class Builder {
        private String dashboardName = "亿连 PXC";
        private String packageName = "com.xmz28.carwithin";
        private String phoneType = "Android";
        private String phoneOs = "Android";
        private int versionCode = 100;
        private String appVersionFingerprint = "1.0.0";
        private int rsaKeyBits = 2048;
        private boolean discoverEasyConnMdns = true;
        private boolean useWakeProbe = false;
        private long handshakeTimeoutMs = 20_000L;
        private long wakeProbeIntervalMs = 2_000L;
        private long pullRequestTimeoutMs = 10_000L;
        private boolean echoControlIdentifier = false;
        private boolean echoSupportFunction = false;
        private boolean includeSupportFunctionEx = true;
        private boolean ackCheckSnRequest = true;
        private String serialResultClientSet = "easy_conn";
        private boolean sendSwitchFront = false;
        private boolean replyGenericEvenCommands = true;
        private boolean replyChannelAuth0x103b0 = true;
        private EncoderReplyMode encoderReplyMode = EncoderReplyMode.FOLLOW_INSTRUMENT;
        private ExtensionFlagMode extensionFlagMode = ExtensionFlagMode.CONDITIONAL_NON_ZERO;
        private int fallbackFps = 0;
        private int minimumInstrumentFps = 1;
        private boolean respondToEveryPullWithEmptyFrame = false;
        private int probePort = DEFAULT_PROBE_PORT;
        private int controlPort = DEFAULT_CONTROL_PORT;
        private int mediaPort = DEFAULT_MEDIA_PORT;
        private int videoPort = DEFAULT_VIDEO_PORT;
        private boolean allowLoopbackRemote = false;

        private Builder() {}

        private Builder(PxcConfig src) {
            this.dashboardName = src.dashboardName;
            this.packageName = src.packageName;
            this.phoneType = src.phoneType;
            this.phoneOs = src.phoneOs;
            this.versionCode = src.versionCode;
            this.appVersionFingerprint = src.appVersionFingerprint;
            this.rsaKeyBits = src.rsaKeyBits;
            this.discoverEasyConnMdns = src.discoverEasyConnMdns;
            this.useWakeProbe = src.useWakeProbe;
            this.handshakeTimeoutMs = src.handshakeTimeoutMs;
            this.wakeProbeIntervalMs = src.wakeProbeIntervalMs;
            this.pullRequestTimeoutMs = src.pullRequestTimeoutMs;
            this.echoControlIdentifier = src.echoControlIdentifier;
            this.echoSupportFunction = src.echoSupportFunction;
            this.includeSupportFunctionEx = src.includeSupportFunctionEx;
            this.ackCheckSnRequest = src.ackCheckSnRequest;
            this.serialResultClientSet = src.serialResultClientSet;
            this.sendSwitchFront = src.sendSwitchFront;
            this.replyGenericEvenCommands = src.replyGenericEvenCommands;
            this.replyChannelAuth0x103b0 = src.replyChannelAuth0x103b0;
            this.encoderReplyMode = src.encoderReplyMode;
            this.extensionFlagMode = src.extensionFlagMode;
            this.fallbackFps = src.fallbackFps;
            this.minimumInstrumentFps = src.minimumInstrumentFps;
            this.respondToEveryPullWithEmptyFrame = src.respondToEveryPullWithEmptyFrame;
            this.probePort = src.probePort;
            this.controlPort = src.controlPort;
            this.mediaPort = src.mediaPort;
            this.videoPort = src.videoPort;
            this.allowLoopbackRemote = src.allowLoopbackRemote;
        }

        public Builder dashboardName(String v) { this.dashboardName = Objects.requireNonNull(v); return this; }
        public Builder packageName(String v) { this.packageName = Objects.requireNonNull(v); return this; }
        public Builder phoneType(String v) { this.phoneType = Objects.requireNonNull(v); return this; }
        public Builder phoneOs(String v) { this.phoneOs = Objects.requireNonNull(v); return this; }
        public Builder versionCode(int v) { this.versionCode = v; return this; }
        public Builder appVersionFingerprint(String v) { this.appVersionFingerprint = Objects.requireNonNull(v); return this; }
        public Builder rsaKeyBits(int bits) {
            if (bits != 1024 && bits != 2048) {
                throw new IllegalArgumentException("RSA 密钥长度仅支持 1024 或 2048 位，收到：" + bits);
            }
            this.rsaKeyBits = bits;
            return this;
        }
        public Builder discoverEasyConnMdns(boolean v) { this.discoverEasyConnMdns = v; return this; }
        public Builder useWakeProbe(boolean v) { this.useWakeProbe = v; return this; }
        public Builder handshakeTimeoutMs(long v) {
            if (v < 500) throw new IllegalArgumentException("握手超时不能小于 500 ms");
            this.handshakeTimeoutMs = v;
            return this;
        }
        public Builder wakeProbeIntervalMs(long v) {
            if (v < 100) throw new IllegalArgumentException("唤醒探测间隔不能小于 100 ms");
            this.wakeProbeIntervalMs = v;
            return this;
        }
        public Builder pullRequestTimeoutMs(long v) {
            if (v < 200) throw new IllegalArgumentException("拉帧超时不能小于 200 ms");
            this.pullRequestTimeoutMs = v;
            return this;
        }
        public Builder echoControlIdentifier(boolean v) { this.echoControlIdentifier = v; return this; }
        public Builder echoSupportFunction(boolean v) { this.echoSupportFunction = v; return this; }
        public Builder includeSupportFunctionEx(boolean v) { this.includeSupportFunctionEx = v; return this; }
        public Builder ackCheckSnRequest(boolean v) { this.ackCheckSnRequest = v; return this; }
        public Builder serialResultClientSet(String v) { this.serialResultClientSet = Objects.requireNonNull(v); return this; }
        public Builder sendSwitchFront(boolean v) { this.sendSwitchFront = v; return this; }
        public Builder replyGenericEvenCommands(boolean v) { this.replyGenericEvenCommands = v; return this; }
        public Builder replyChannelAuth0x103b0(boolean v) { this.replyChannelAuth0x103b0 = v; return this; }
        public Builder encoderReplyMode(EncoderReplyMode v) { this.encoderReplyMode = Objects.requireNonNull(v); return this; }
        public Builder extensionFlagMode(ExtensionFlagMode v) { this.extensionFlagMode = Objects.requireNonNull(v); return this; }
        public Builder fallbackFps(int v) {
            if (v != 0 && (v < 1 || v > 60)) throw new IllegalArgumentException("兜底帧率须为 0(自动) 或 1..60");
            this.fallbackFps = v;
            return this;
        }
        public Builder minimumInstrumentFps(int v) {
            if (v < 1 || v > 60) throw new IllegalArgumentException("最小帧率阈值须在 1..60");
            this.minimumInstrumentFps = v;
            return this;
        }
        public Builder respondToEveryPullWithEmptyFrame(boolean v) { this.respondToEveryPullWithEmptyFrame = v; return this; }
        public Builder ports(int probe, int control, int media, int video) {
            validatePort(probe, "probePort", false);
            validatePort(control, "controlPort", true);
            validatePort(media, "mediaPort", true);
            validatePort(video, "videoPort", true);
            this.probePort = probe;
            this.controlPort = control;
            this.mediaPort = media;
            this.videoPort = video;
            return this;
        }
        public Builder probePort(int port) { validatePort(port, "probePort", false); this.probePort = port; return this; }
        public Builder allowLoopbackRemote(boolean v) { this.allowLoopbackRemote = v; return this; }

        private static void validatePort(int port, String name, boolean allowEphemeralZero) {
            int min = allowEphemeralZero ? 0 : 1;
            if (port < min || port > 65535) {
                throw new IllegalArgumentException(name + " 超出有效端口范围：" + port);
            }
        }

        public PxcConfig build() {
            return new PxcConfig(this);
        }
    }
}
