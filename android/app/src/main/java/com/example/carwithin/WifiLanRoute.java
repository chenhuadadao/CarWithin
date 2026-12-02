package com.example.carwithin;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;

/**
 * Ordinary Wi-Fi LAN route (SoftAP / router) independent of Android Wi-Fi Direct ({@link P2pController}).
 *
 * <p>Explicitly binds sockets to the active {@link NetworkCapabilities#TRANSPORT_WIFI} {@link Network}
 * even when the dashboard hotspot has no Internet access, preventing Android from routing traffic
 * over cellular data.
 */
public final class WifiLanRoute {
    private final Inet4Address localAddress;
    private final Inet4Address remoteAddress;
    private final Network network;
    private final String interfaceName;
    private final boolean manualTarget;

    public WifiLanRoute(
            Inet4Address localAddress,
            Inet4Address remoteAddress,
            Network network,
            String interfaceName,
            boolean manualTarget) {
        this.localAddress = Objects.requireNonNull(localAddress, "localAddress");
        this.remoteAddress = Objects.requireNonNull(remoteAddress, "remoteAddress");
        this.network = network;
        this.interfaceName = interfaceName == null ? "" : interfaceName;
        this.manualTarget = manualTarget;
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

    public WifiLanRoute withRemoteAddress(Inet4Address nextRemote, boolean manual) {
        return new WifiLanRoute(localAddress, nextRemote, network, interfaceName, manual);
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

        for (Network candidate : cm.getAllNetworks()) {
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

        if (bestNetwork == null || bestLocal == null) {
            throw new IOException("未检测到已连接的 Wi-Fi 网络或本机 IPv4，请先加入仪表热点");
        }

        String trimmedManual = manualTargetIp == null ? "" : manualTargetIp.trim();
        Inet4Address target;
        boolean manual;
        if (!trimmedManual.isEmpty()) {
            target = validateTargetIpv4(trimmedManual, bestLocal);
            manual = true;
        } else if (bestGateway != null) {
            target = bestGateway;
            manual = false;
        } else {
            target = deriveGateway(bestLocal);
            if (target == null || target.equals(bestLocal)) {
                throw new IOException("无法从本机地址 " + bestLocal.getHostAddress() + " 推算仪表默认网关，请手动填写仪表 IP");
            }
            manual = false;
        }

        return new WifiLanRoute(bestLocal, target, bestNetwork, bestLinks.getInterfaceName(), manual);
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
        return "WifiLanRoute{"
                + (interfaceName.isEmpty() ? "" : interfaceName + " ")
                + localAddress.getHostAddress()
                + " -> "
                + remoteAddress.getHostAddress()
                + (network != null ? " (WiFi Network)" : " (Direct)")
                + "}";
    }
}
