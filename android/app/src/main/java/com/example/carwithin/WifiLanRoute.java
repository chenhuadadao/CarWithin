package com.example.carwithin;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Ordinary Wi-Fi LAN route (SoftAP / router / app-scoped {@link WifiNetworkSpecifier}) independent
 * of Android Wi-Fi Direct ({@link P2pController}).
 *
 * <p>Explicitly binds sockets to the active or app-requested {@link NetworkCapabilities#TRANSPORT_WIFI}
 * {@link Network} even when the dashboard hotspot has no Internet access, preventing Android from
 * routing traffic over cellular data.
 */
public final class WifiLanRoute implements AutoCloseable {
    public static final long DEFAULT_SPECIFIER_TIMEOUT_MS = 15_000L;
    public static final int P2P_IPV4_RETRY_ATTEMPTS = 10;
    public static final long P2P_IPV4_RETRY_DELAY_MS = 200L;
    private static final long LINK_PROPERTIES_WAIT_MS = 5_000L;

    /** Parameters for app-scoped {@link WifiNetworkSpecifier} direct hotspot connection. */
    public record HotspotConfig(String ssid, String passphrase, boolean hiddenSsid) {
        public HotspotConfig {
            ssid = ssid == null ? "" : ssid.trim();
            passphrase = passphrase == null ? "" : passphrase;
        }

        public boolean hasSsid() {
            return !ssid.isEmpty();
        }

        public boolean isOpenNetwork() {
            return passphrase.isEmpty();
        }

        public void validate() throws IOException {
            if (ssid.isEmpty()) {
                throw new IOException("热点名称 (SSID) 不能为空");
            }
            if (ssid.getBytes(StandardCharsets.UTF_8).length > 32) {
                throw new IOException("热点名称 (SSID) 长度不能超过 32 字节：" + ssid);
            }
            if (!passphrase.isEmpty()) {
                if (passphrase.length() < 8 || passphrase.length() > 63) {
                    throw new IOException("WPA2 热点密码长度须为 8～63 位（无密码请留空）");
                }
                for (int i = 0; i < passphrase.length(); i++) {
                    char c = passphrase.charAt(i);
                    if (c < 32 || c > 126) {
                        throw new IOException("WPA2 热点密码仅支持可见 ASCII 字符");
                    }
                }
            }
        }
    }

    /** Pure JVM-testable blueprint used to construct {@link WifiNetworkSpecifier} and {@link NetworkRequest}. */
    public record SpecifierPlan(
            String ssid,
            String wpa2Passphrase,
            boolean hiddenSsid,
            boolean openNetwork,
            boolean requiresWifiTransport,
            boolean removesInternetCapability) {}

    /** Progress callbacks emitted while requesting an app-scoped Wi-Fi hotspot. */
    public interface ConnectListener {
        default void onLog(String message) {}
        default void onStatus(String status) {}
    }

    /** Resolved target IPv4 paired with whether it was explicitly entered by the user. */
    public record TargetSelection(Inet4Address address, boolean manual) {}

    private static final class NetworkLease {
        private final AtomicBoolean released = new AtomicBoolean(false);
        private final Runnable releaseAction;

        NetworkLease(Runnable releaseAction) {
            this.releaseAction = releaseAction;
        }

        boolean isManaged() {
            return releaseAction != null;
        }

        void release() {
            if (releaseAction != null && released.compareAndSet(false, true)) {
                try {
                    releaseAction.run();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private final Inet4Address localAddress;
    private final Inet4Address remoteAddress;
    private final Network network;
    private final String interfaceName;
    private final boolean manualTarget;
    private final NetworkLease lease;
    private final boolean p2pRoute;

    public WifiLanRoute(
            Inet4Address localAddress,
            Inet4Address remoteAddress,
            Network network,
            String interfaceName,
            boolean manualTarget) {
        this(localAddress, remoteAddress, network, interfaceName, manualTarget, (NetworkLease) null, false);
    }

    WifiLanRoute(
            Inet4Address localAddress,
            Inet4Address remoteAddress,
            Network network,
            String interfaceName,
            boolean manualTarget,
            Runnable releaseAction) {
        this(localAddress, remoteAddress, network, interfaceName, manualTarget,
                releaseAction == null ? null : new NetworkLease(releaseAction), false);
    }

    private WifiLanRoute(
            Inet4Address localAddress,
            Inet4Address remoteAddress,
            Network network,
            String interfaceName,
            boolean manualTarget,
            NetworkLease lease,
            boolean p2pRoute) {
        this.localAddress = Objects.requireNonNull(localAddress, "localAddress");
        this.remoteAddress = Objects.requireNonNull(remoteAddress, "remoteAddress");
        this.network = network;
        this.interfaceName = interfaceName == null ? "" : interfaceName;
        this.manualTarget = manualTarget;
        this.lease = lease;
        this.p2pRoute = p2pRoute;
    }

    public Inet4Address localAddress() {
        return localAddress;
    }

    public Inet4Address remoteAddress() {
        return remoteAddress;
    }

    public Network network() {
        return network;
    }

    public String interfaceName() {
        return interfaceName;
    }

    public boolean isManualTarget() {
        return manualTarget;
    }

    /** Returns {@code true} if this route wraps a Wi-Fi Direct {@link P2pController.Route}. */
    public boolean isP2pRoute() {
        return p2pRoute;
    }

    /** Returns {@code true} if this route owns an app-scoped {@link ConnectivityManager.NetworkCallback}. */
    public boolean isAppManagedNetwork() {
        return lease != null && lease.isManaged();
    }

    /** Releases any app-scoped {@code ConnectivityManager.NetworkCallback} (idempotent). */
    public void release() {
        if (lease != null) {
            lease.release();
        }
    }

    @Override
    public void close() {
        release();
    }

    public WifiLanRoute withRemoteAddress(Inet4Address nextRemote, boolean manual) {
        return new WifiLanRoute(localAddress, nextRemote, network, interfaceName, manual, lease, p2pRoute);
    }

    /**
     * Null-safe single-shot reader for a usable non-loopback, non-link-local IPv4 address assigned
     * to {@code interfaceName} (e.g. {@code p2p0} getting {@code 192.168.49.x} from GO DHCP).
     */
    public static Inet4Address resolveInterfaceIpv4(String interfaceName) {
        if (interfaceName == null) {
            return null;
        }
        String trimmed = interfaceName.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            NetworkInterface ni = NetworkInterface.getByName(trimmed);
            if (ni == null) {
                return null;
            }
            Enumeration<InetAddress> addresses = ni.getInetAddresses();
            if (addresses == null) {
                return null;
            }
            for (InetAddress addr : Collections.list(addresses)) {
                if (!(addr instanceof Inet4Address ipv4)) {
                    continue;
                }
                if (ipv4.isLoopbackAddress() || ipv4.isLinkLocalAddress() || ipv4.isAnyLocalAddress()) {
                    continue;
                }
                return ipv4;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Retries reading a usable IPv4 address from {@code interfaceName} for a short window to handle
     * {@code p2p0} coming UP slightly before DHCP assigns {@code 192.168.49.x}.
     */
    public static Inet4Address waitForInterfaceIpv4(String interfaceName, int maxAttempts, long retryDelayMs) {
        return waitForInterfaceIpv4(() -> resolveInterfaceIpv4(interfaceName), maxAttempts, retryDelayMs);
    }

    /** Pure JVM-testable retry loop for waiting on delayed interface DHCP IPv4 assignment. */
    static Inet4Address waitForInterfaceIpv4(Supplier<Inet4Address> probe, int maxAttempts, long retryDelayMs) {
        if (probe == null) {
            return null;
        }
        int attempts = Math.max(1, maxAttempts);
        long delayMs = Math.max(0L, retryDelayMs);
        for (int i = 0; i < attempts; i++) {
            try {
                Inet4Address found = probe.get();
                if (found != null) {
                    return found;
                }
            } catch (Throwable ignored) {
            }
            if (i + 1 < attempts && delayMs > 0L) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Adapts a verified Wi-Fi Direct {@link P2pController.Route} ({@code p2p0}, phone local IPv4,
     * dashboard GO {@code 192.168.49.1}, optional {@link Network}) for {@link PxcConnection}.
     *
     * <p>Guards against null {@code local} by briefly retrying {@code p2p0} DHCP IPv4 resolution,
     * and does not own a {@link WifiNetworkSpecifier} lease so {@link #close()} is a safe no-op.
     */
    public static WifiLanRoute fromP2pRoute(P2pController.Route route) {
        if (route == null) {
            throw new IllegalArgumentException("P2P 路由为空");
        }
        Inet4Address remote = route.remote();
        if (remote == null) {
            throw new IllegalStateException("P2P 路由缺少仪表 GO IPv4 地址");
        }
        Inet4Address local = route.local();
        String iface = route.iface() == null ? "" : route.iface().trim();
        if (local == null && !iface.isEmpty()) {
            local = waitForInterfaceIpv4(iface, P2P_IPV4_RETRY_ATTEMPTS, P2P_IPV4_RETRY_DELAY_MS);
        }
        if (local == null) {
            throw new IllegalStateException("P2P 接口 " + (iface.isEmpty() ? "(未知)" : iface)
                    + " 尚未分配有效本机 IPv4（DHCP 未就绪）");
        }
        return new WifiLanRoute(
                local,
                remote,
                route.network(),
                iface,
                false,
                null,
                true);
    }

    /** Creates a loopback route strictly for local unit / simulation tests. */
    public static WifiLanRoute loopback() {
        try {
            Inet4Address lo = (Inet4Address) InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            return new WifiLanRoute(lo, lo, null, "lo", true);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Resolves the currently active Wi-Fi {@link Network} via {@link ConnectivityManager} without
     * requiring Internet capability, extracts the phone's IPv4 address, and selects either the
     * manually specified target IPv4 or the Wi-Fi gateway (falling back to {@code .1}).
     */
    public static WifiLanRoute resolveActiveWifi(Context context, String manualTargetIp) throws IOException {
        Objects.requireNonNull(context, "context");
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            throw new IOException("系统网络服务不可用");
        }
        Network bestNetwork = null;
        LinkProperties bestLinks = null;
        Inet4Address bestLocal = null;
        Inet4Address bestGateway = null;

        Network[] allNetworks = cm.getAllNetworks();
        if (allNetworks != null) {
            for (Network candidate : allNetworks) {
                if (candidate == null) {
                    continue;
                }
                NetworkCapabilities caps = cm.getNetworkCapabilities(candidate);
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    continue;
                }
                LinkProperties props = cm.getLinkProperties(candidate);
                if (props == null) {
                    continue;
                }
                Inet4Address local = firstUsableIpv4(props);
                if (local == null) {
                    continue;
                }
                Inet4Address gateway = defaultIpv4Gateway(props, local);
                boolean better = bestNetwork == null || (bestGateway == null && gateway != null);
                if (better) {
                    bestNetwork = candidate;
                    bestLinks = props;
                    bestLocal = local;
                    bestGateway = gateway;
                }
            }
        }

        if (bestNetwork == null || bestLocal == null) {
            throw new IOException("未检测到已连接的 Wi-Fi 网络或本机 IPv4，请先加入仪表热点");
        }

        TargetSelection selected = resolveTargetIpv4(bestLocal, bestGateway, manualTargetIp);
        return new WifiLanRoute(bestLocal, selected.address(), bestNetwork, bestLinks.getInterfaceName(), selected.manual());
    }

    /**
     * Resolves a Wi-Fi LAN route: when {@code hotspot} carries a non-empty SSID, connects directly
     * via Android {@link WifiNetworkSpecifier} and returns an app-managed route (caller must call
     * {@link #close()} / {@link #release()} when done); otherwise falls back untouched to
     * {@link #resolveActiveWifi(Context, String)}.
     */
    public static WifiLanRoute resolveRoute(
            Context context,
            HotspotConfig hotspot,
            String manualTargetIp,
            long timeoutMs,
            ConnectListener listener) throws IOException {
        if (hotspot == null || !hotspot.hasSsid()) {
            if (listener != null) {
                listener.onLog("未填写热点 SSID，复用当前系统已连接的普通 Wi-Fi");
            }
            return resolveActiveWifi(context, manualTargetIp);
        }
        return connectWifiHotspot(context, hotspot, manualTargetIp, timeoutMs, listener);
    }

    /** Validates {@code hotspot} and returns the pure JVM-testable specifier/request plan. */
    public static SpecifierPlan planWifiNetworkRequest(HotspotConfig hotspot) throws IOException {
        Objects.requireNonNull(hotspot, "hotspot");
        hotspot.validate();
        return new SpecifierPlan(
                hotspot.ssid(),
                hotspot.isOpenNetwork() ? null : hotspot.passphrase(),
                hotspot.hiddenSsid(),
                hotspot.isOpenNetwork(),
                true,
                true);
    }

    /** Builds an Android 10+ {@link WifiNetworkSpecifier} from validated {@link HotspotConfig}. */
    public static WifiNetworkSpecifier buildWifiNetworkSpecifier(HotspotConfig hotspot) throws IOException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw new IOException("当前 Android 版本低于 Android 10 (API 29)，不支持应用直连热点，请留空 SSID 并在系统 Wi-Fi 中手动连接");
        }
        SpecifierPlan plan = planWifiNetworkRequest(hotspot);
        WifiNetworkSpecifier.Builder builder = new WifiNetworkSpecifier.Builder()
                .setSsid(plan.ssid())
                .setIsHiddenSsid(plan.hiddenSsid());
        if (!plan.openNetwork() && plan.wpa2Passphrase() != null) {
            builder.setWpa2Passphrase(plan.wpa2Passphrase());
        }
        return builder.build();
    }

    /** Builds a local-only Wi-Fi {@link NetworkRequest} explicitly removing {@code NET_CAPABILITY_INTERNET}. */
    public static NetworkRequest buildWifiNetworkRequest(WifiNetworkSpecifier specifier) {
        Objects.requireNonNull(specifier, "specifier");
        return new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build();
    }

    /**
     * Requests an app-scoped exclusive Wi-Fi connection to a hidden or restricted dashboard hotspot
     * using {@link WifiNetworkSpecifier} + {@link ConnectivityManager#requestNetwork}.
     *
     * <p>The returned {@link WifiLanRoute} owns the {@link ConnectivityManager.NetworkCallback}
     * lease and process network binding; callers MUST invoke {@link #close()} or {@link #release()}
     * when stopping the session.
     */
    public static WifiLanRoute connectWifiHotspot(
            Context context,
            HotspotConfig hotspot,
            String manualTargetIp,
            long timeoutMs,
            ConnectListener listener) throws IOException {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(hotspot, "hotspot");
        long effectiveTimeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_SPECIFIER_TIMEOUT_MS;
        hotspot.validate();
        String trimmedManual = manualTargetIp == null ? "" : manualTargetIp.trim();
        if (!trimmedManual.isEmpty()) {
            validateTargetIpv4(trimmedManual, null);
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw new IOException("当前 Android 版本低于 Android 10 (API 29)，不支持 WifiNetworkSpecifier 热点直连，请留空 SSID 并手动连接仪表 Wi-Fi");
        }

        ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            throw new IOException("系统网络服务不可用");
        }

        WifiNetworkSpecifier specifier = buildWifiNetworkSpecifier(hotspot);
        NetworkRequest request = buildWifiNetworkRequest(specifier);

        emitStatus(listener, "正在向系统请求连接热点 " + hotspot.ssid() + "…");
        emitLog(listener, "正在向系统请求连接热点 " + hotspot.ssid()
                + "（隐藏网络=" + hotspot.hiddenSsid()
                + "，加密=" + (hotspot.isOpenNetwork() ? "开放无密码" : "WPA2")
                + "，超时 " + (effectiveTimeoutMs / 1000L) + "s）…");

        CountDownLatch availableLatch = new CountDownLatch(1);
        CountDownLatch readyLatch = new CountDownLatch(1);
        AtomicReference<Network> connectedNetwork = new AtomicReference<>();
        AtomicReference<LinkProperties> connectedProps = new AtomicReference<>();
        AtomicReference<Inet4Address> connectedLocal = new AtomicReference<>();
        AtomicReference<String> errorReason = new AtomicReference<>();
        AtomicBoolean released = new AtomicBoolean(false);

        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                connectedNetwork.set(network);
                emitStatus(listener, "系统已授权连接 " + hotspot.ssid() + "，正在获取 IP…");
                emitLog(listener, "★ 系统已授权连接热点 " + hotspot.ssid() + "，正在解析独占 Network 的本机/网关 IPv4…");
                LinkProperties lp = cm.getLinkProperties(network);
                if (lp != null) {
                    Inet4Address local = firstUsableIpv4(lp);
                    if (local != null) {
                        connectedProps.set(lp);
                        connectedLocal.set(local);
                        readyLatch.countDown();
                    }
                }
                availableLatch.countDown();
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                if (connectedLocal.get() == null && linkProperties != null) {
                    Inet4Address local = firstUsableIpv4(linkProperties);
                    if (local != null) {
                        connectedNetwork.compareAndSet(null, network);
                        connectedProps.set(linkProperties);
                        connectedLocal.set(local);
                        availableLatch.countDown();
                        readyLatch.countDown();
                    }
                }
            }

            @Override
            public void onUnavailable() {
                errorReason.compareAndSet(null,
                        "系统未能连接到热点 " + hotspot.ssid()
                                + "（可能用户取消、热点未开启、隐藏网络开关不匹配、密码错误或 "
                                + (effectiveTimeoutMs / 1000L) + " 秒超时）");
                availableLatch.countDown();
                readyLatch.countDown();
            }

            @Override
            public void onLost(Network network) {
                if (readyLatch.getCount() > 0) {
                    errorReason.compareAndSet(null, "热点 " + hotspot.ssid() + " 在完成 IP 分配前断开");
                    availableLatch.countDown();
                    readyLatch.countDown();
                } else {
                    emitLog(listener, "热点 " + hotspot.ssid() + " 独占网络连接已断开 (onLost)");
                    try {
                        Network bound = cm.getBoundNetworkForProcess();
                        if (bound != null && bound.equals(network)) {
                            cm.bindProcessToNetwork(null);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        };

        Runnable releaseAction = () -> {
            if (released.compareAndSet(false, true)) {
                try {
                    Network bound = cm.getBoundNetworkForProcess();
                    Network owned = connectedNetwork.get();
                    if (bound != null && (owned == null || bound.equals(owned))) {
                        cm.bindProcessToNetwork(null);
                    }
                } catch (Exception ignored) {
                }
                try {
                    cm.unregisterNetworkCallback(callback);
                    emitLog(listener, "已释放热点直连系统请求（unregisterNetworkCallback）");
                } catch (Exception ignored) {
                }
            }
        };

        try {
            cm.requestNetwork(request, callback, (int) Math.min(effectiveTimeoutMs, Integer.MAX_VALUE));

            boolean availableDone = availableLatch.await(effectiveTimeoutMs + 2_000L, TimeUnit.MILLISECONDS);
            String failed = errorReason.get();
            if (failed != null) {
                throw new IOException(failed);
            }
            Network net = connectedNetwork.get();
            if (!availableDone || net == null) {
                throw new IOException("等待系统连接热点 " + hotspot.ssid() + " 超时（"
                        + (effectiveTimeoutMs / 1000L) + " 秒），请确认仪表热点已开启并在弹窗点击连接");
            }

            if (connectedLocal.get() == null) {
                readyLatch.await(LINK_PROPERTIES_WAIT_MS, TimeUnit.MILLISECONDS);
            }
            String afterWaitFailed = errorReason.get();
            if (afterWaitFailed != null) {
                throw new IOException(afterWaitFailed);
            }

            LinkProperties props = connectedProps.get();
            Inet4Address local = connectedLocal.get();
            if (local == null) {
                props = cm.getLinkProperties(net);
                if (props != null) {
                    local = firstUsableIpv4(props);
                }
            }
            if (local == null) {
                throw new IOException("已连上热点 " + hotspot.ssid() + "，但未获取到有效本机 IPv4（DHCP 超时）");
            }

            Inet4Address gateway = props != null ? defaultIpv4Gateway(props, local) : null;
            TargetSelection selected = resolveTargetIpv4(local, gateway, trimmedManual);
            String iface = props != null && props.getInterfaceName() != null ? props.getInterfaceName() : "";

            try {
                cm.bindProcessToNetwork(net);
            } catch (Exception ignored) {
            }

            String derivedGw = deriveGateway(local.getHostAddress());
            emitLog(listener, "★ 已获取独占热点路由：本机 " + local.getHostAddress()
                    + (iface.isEmpty() ? "" : "（" + iface + "）")
                    + "，网关=" + (gateway != null ? gateway.getHostAddress() : (derivedGw == null ? "-" : derivedGw))
                    + "，目标=" + selected.address().getHostAddress()
                    + (selected.manual() ? "（手动 IP）" : "（自动网关 .1）"));

            return new WifiLanRoute(local, selected.address(), net, iface, selected.manual(), new NetworkLease(releaseAction), false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            releaseAction.run();
            throw new IOException("连接热点 " + hotspot.ssid() + " 已被取消", e);
        } catch (IOException e) {
            releaseAction.run();
            throw e;
        } catch (SecurityException e) {
            releaseAction.run();
            throw new IOException("系统拒绝发起热点连接请求（缺少网络权限或策略限制）：" + e.getMessage(), e);
        } catch (RuntimeException e) {
            releaseAction.run();
            throw new IOException("发起热点连接请求失败：" + e.getMessage(), e);
        }
    }

    /** Pure JVM-testable target IPv4 selector shared by both active Wi-Fi and specifier routes. */
    public static TargetSelection resolveTargetIpv4(
            Inet4Address localAddress,
            Inet4Address dhcpGateway,
            String manualTargetIp) throws IOException {
        Objects.requireNonNull(localAddress, "localAddress");
        String trimmedManual = manualTargetIp == null ? "" : manualTargetIp.trim();
        if (!trimmedManual.isEmpty()) {
            return new TargetSelection(validateTargetIpv4(trimmedManual, localAddress), true);
        }
        if (dhcpGateway != null && !dhcpGateway.equals(localAddress)) {
            return new TargetSelection(dhcpGateway, false);
        }
        Inet4Address derived = deriveGateway(localAddress);
        if (derived == null || derived.equals(localAddress)) {
            throw new IOException("无法从本机地址 " + localAddress.getHostAddress() + " 推算仪表默认网关，请手动填写仪表 IP");
        }
        return new TargetSelection(derived, false);
    }

    private static void emitLog(ConnectListener listener, String message) {
        if (listener != null) {
            listener.onLog(message);
        }
    }

    private static void emitStatus(ConnectListener listener, String status) {
        if (listener != null) {
            listener.onStatus(status);
        }
    }

    /** Creates a TCP client socket bound to the Wi-Fi {@link Network} and local IPv4 address. */
    public Socket connectTcp(int remotePort, int connectTimeoutMs, int soTimeoutMs) throws IOException {
        Socket socket = new Socket();
        try {
            if (network != null) {
                network.bindSocket(socket);
            }
            socket.bind(new InetSocketAddress(localAddress, 0));
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(remoteAddress, remotePort), connectTimeoutMs);
            if (soTimeoutMs >= 0) {
                socket.setSoTimeout(soTimeoutMs);
            }
            return socket;
        } catch (IOException e) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    /** Creates a TCP listening socket bound strictly to this route's local IPv4 address. */
    public ServerSocket listenTcp(int localPort) throws IOException {
        ServerSocket server = new ServerSocket();
        try {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(localAddress, localPort));
            return server;
        } catch (IOException e) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    /**
     * Derives the default {@code x.y.z.1} gateway address from a local IPv4 address, matching
     * iOS {@code PxcConnection.gateway(for:)}.
     */
    public static Inet4Address deriveGateway(Inet4Address local) {
        if (local == null) {
            return null;
        }
        byte[] raw = local.getAddress();
        if (raw.length != 4) {
            return null;
        }
        byte[] gw = new byte[] {raw[0], raw[1], raw[2], 1};
        try {
            return (Inet4Address) InetAddress.getByAddress(gw);
        } catch (Exception e) {
            return null;
        }
    }

    public static String deriveGateway(String localIp) {
        Inet4Address parsed = parseIpv4Strict(localIp);
        if (parsed == null) {
            return null;
        }
        Inet4Address gw = deriveGateway(parsed);
        return gw == null ? null : gw.getHostAddress();
    }

    /**
     * Validates that a manual target IPv4 address is a usable unicast remote address distinct from
     * {@code localAddress}, matching iOS {@code ReceiverConfiguration.validate}.
     */
    public static Inet4Address validateTargetIpv4(String ipText, Inet4Address localAddress) throws IOException {
        Inet4Address parsed = parseIpv4Strict(ipText);
        if (parsed == null) {
            throw new IOException("仪表 IPv4 地址格式无效：" + ipText);
        }
        byte[] b = parsed.getAddress();
        int first = b[0] & 0xFF;
        int second = b[1] & 0xFF;
        int last = b[3] & 0xFF;
        if (first == 127 || first == 0 || (first == 169 && second == 254) || first >= 224 || last == 0 || last == 255) {
            throw new IOException("仪表 IPv4 地址无效（不可为回环/链路本地/广播/组播地址）：" + ipText);
        }
        if (localAddress != null && parsed.equals(localAddress)) {
            throw new IOException("仪表 IPv4 地址不能与本机地址相同：" + ipText);
        }
        return parsed;
    }

    /**
     * Matches iOS {@code PxcConnection.ns150laRetryAddress(initial:current:)}: accepts a refreshed
     * local Wi-Fi IPv4 only when it stays on the same {@code /24} gateway and is not the gateway itself.
     */
    public static String sameSubnetRetryAddress(String initialLocalIp, String currentLocalIp) {
        if (initialLocalIp == null || currentLocalIp == null) {
            return null;
        }
        String expectedGateway = deriveGateway(initialLocalIp);
        String currentGateway = deriveGateway(currentLocalIp);
        if (expectedGateway == null || !expectedGateway.equals(currentGateway) || expectedGateway.equals(currentLocalIp.trim())) {
            return null;
        }
        return currentLocalIp.trim();
    }

    /** Strictly parses a dotted-quad IPv4 string without DNS resolution. */
    public static Inet4Address parseIpv4Strict(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] octets = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return null;
            }
            octets[i] = (byte) value;
        }
        try {
            return (Inet4Address) InetAddress.getByAddress(octets);
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns true when {@code addr} is in RFC1918 private space and not a network (.0) or broadcast (.255) address. */
    public static boolean isPrivateHostIpv4(Inet4Address addr) {
        if (addr == null) {
            return false;
        }
        byte[] b = addr.getAddress();
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b3 = b[3] & 0xFF;
        boolean isPrivate = b0 == 10 || (b0 == 172 && b1 >= 16 && b1 <= 31) || (b0 == 192 && b1 == 168);
        return isPrivate && b3 != 0 && b3 != 255;
    }

    private static Inet4Address firstUsableIpv4(LinkProperties props) {
        for (LinkAddress linkAddress : props.getLinkAddresses()) {
            InetAddress addr = linkAddress.getAddress();
            if (!(addr instanceof Inet4Address ipv4)) {
                continue;
            }
            if (ipv4.isLoopbackAddress() || ipv4.isLinkLocalAddress() || ipv4.isAnyLocalAddress()) {
                continue;
            }
            return ipv4;
        }
        return null;
    }

    private static Inet4Address defaultIpv4Gateway(LinkProperties props, Inet4Address local) {
        for (RouteInfo route : props.getRoutes()) {
            InetAddress gw = route.getGateway();
            if (!(gw instanceof Inet4Address ipv4)) {
                continue;
            }
            if (ipv4.isAnyLocalAddress() || ipv4.isLoopbackAddress() || ipv4.equals(local)) {
                continue;
            }
            if (isPrivateHostIpv4(ipv4)) {
                return ipv4;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        String mode = p2pRoute
                ? (network != null ? " (P2P Network)" : " (P2P LocalBind)")
                : (network != null ? " (WiFi Network)" : " (Direct)");
        return "WifiLanRoute{"
                + (interfaceName.isEmpty() ? "" : interfaceName + " ")
                + localAddress.getHostAddress()
                + " -> "
                + remoteAddress.getHostAddress()
                + mode
                + "}";
    }
}
