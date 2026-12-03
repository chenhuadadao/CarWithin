package com.example.carwithin;

import android.content.Context;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Optional mDNS {@code _EasyConn._tcp.} discovery helper ported from iOS
 * {@code App/EasyConnDiscovery.swift}.
 *
 * <p>Discovery is strictly best-effort: on timeout or error it returns {@code null} so the caller
 * falls back cleanly to the gateway {@code .1} or a manually entered dashboard IP.
 */
public final class EasyConnDiscovery {
    public static final String SERVICE_TYPE = "_EasyConn._tcp.";
    public static final long DEFAULT_TIMEOUT_MS = 4_000L;

    public record Endpoint(String address, int port, String packageName) {
        public Endpoint {
            Objects.requireNonNull(address, "address");
            Objects.requireNonNull(packageName, "packageName");
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("端口超出有效范围：" + port);
            }
            if (packageName.isEmpty()) {
                throw new IllegalArgumentException("EasyConn TXT packagename 不能为空");
            }
        }
    }

    private EasyConnDiscovery() {}

    /**
     * Pure JVM-testable endpoint filter matching iOS {@code EasyConnDiscovery.netServiceDidResolveAddress}:
     * requires a non-empty {@code packagename} TXT record, a non-loopback IPv4 host address,
     * port in {@code 1..65535}, and optional exact match against {@code expectedIp}.
     */
    public static Endpoint parseEndpoint(
            List<InetAddress> hostAddresses,
            int port,
            Map<String, byte[]> txtAttributes,
            String expectedIp) {
        if (port < 1 || port > 65535 || hostAddresses == null || txtAttributes == null) {
            return null;
        }
        byte[] pkgBytes = txtAttributes.get("packagename");
        if (pkgBytes == null || pkgBytes.length == 0) {
            return null;
        }
        String pkg = new String(pkgBytes, StandardCharsets.UTF_8).trim();
        if (pkg.isEmpty()) {
            return null;
        }
        String wanted = (expectedIp == null || expectedIp.trim().isEmpty()) ? null : expectedIp.trim();
        for (InetAddress address : hostAddresses) {
            if (!(address instanceof Inet4Address ipv4)) {
                continue;
            }
            String ip = ipv4.getHostAddress();
            if (ip == null || ip.startsWith("127.")) {
                continue;
            }
            if (wanted != null && !wanted.equals(ip)) {
                continue;
            }
            return new Endpoint(ip, port, pkg);
        }
        return null;
    }

    public record ResolvedTarget(WifiLanRoute route, PxcConfig config, Endpoint discovered) {}

    /**
     * Applies an optional mDNS discovery result onto the base LAN route & config.
     * When {@code discovered == null}, falls back untouched to the gateway / manual route.
     */
    public static ResolvedTarget applyDiscovery(
            WifiLanRoute baseRoute,
            PxcConfig baseConfig,
            Endpoint discovered,
            boolean keepConfiguredPackage) {
        Objects.requireNonNull(baseRoute, "baseRoute");
        Objects.requireNonNull(baseConfig, "baseConfig");
        if (discovered == null) {
            return new ResolvedTarget(baseRoute, baseConfig, null);
        }
        Inet4Address discoveredIp = WifiLanRoute.parseIpv4Strict(discovered.address());
        if (discoveredIp == null) {
            return new ResolvedTarget(baseRoute, baseConfig, null);
        }
        WifiLanRoute nextRoute = baseRoute.withRemoteAddress(discoveredIp, baseRoute.isManualTarget());
        PxcConfig.Builder builder = baseConfig.toBuilder().probePort(discovered.port());
        if (!keepConfiguredPackage && !discovered.packageName().isEmpty()) {
            builder.packageName(discovered.packageName());
        }
        return new ResolvedTarget(nextRoute, builder.build(), discovered);
    }

    /**
     * Searches the local network for {@code _EasyConn._tcp.} for up to {@code timeoutMs}.
     * Must be called off the main thread. Returns {@code null} when nothing matches or on failure.
     */
    public static Endpoint find(Context context, String expectedIp, long timeoutMs) {
        return find(context, null, expectedIp, timeoutMs);
    }

    /**
     * Searches the specified Wi-Fi {@link Network} (on API 33+, falling back to system default)
     * for {@code _EasyConn._tcp.} for up to {@code timeoutMs}, acquiring a {@link WifiManager.MulticastLock}
     * best-effort so OEM Wi-Fi filters do not drop mDNS responses.
     */
    public static Endpoint find(Context context, Network network, String expectedIp, long timeoutMs) {
        if (context == null || timeoutMs <= 0) {
            return null;
        }
        Context appContext = context.getApplicationContext();
        NsdManager nsd = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) {
            return null;
        }

        WifiManager.MulticastLock multicastLock = null;
        try {
            WifiManager wifi = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("CarWithin-EasyConn-mDNS");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
            multicastLock = null;
        }

        CountDownLatch found = new CountDownLatch(1);
        AtomicReference<Endpoint> result = new AtomicReference<>();
        ExecutorService callbackExecutor = Executors.newSingleThreadExecutor();
        List<NsdManager.ServiceInfoCallback> activeCallbacks = new ArrayList<>();

        NsdManager.DiscoveryListener discoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                found.countDown();
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

            @Override
            public void onDiscoveryStarted(String serviceType) {}

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (result.get() != null) {
                    return;
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    NsdManager.ServiceInfoCallback callback = new NsdManager.ServiceInfoCallback() {
                        @Override
                        public void onServiceInfoCallbackRegistrationFailed(int errorCode) {}

                        @Override
                        public void onServiceUpdated(NsdServiceInfo resolved) {
                            Endpoint ep = parseEndpoint(
                                    resolved.getHostAddresses(),
                                    resolved.getPort(),
                                    resolved.getAttributes(),
                                    expectedIp);
                            if (ep != null && result.compareAndSet(null, ep)) {
                                found.countDown();
                            }
                        }

                        @Override
                        public void onServiceLost() {}

                        @Override
                        public void onServiceInfoCallbackUnregistered() {}
                    };
                    synchronized (activeCallbacks) {
                        activeCallbacks.add(callback);
                    }
                    try {
                        nsd.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback);
                    } catch (Exception ignored) {
                    }
                } else {
                    resolveLegacy(nsd, serviceInfo, expectedIp, result, found);
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        boolean discoveryStarted = false;
        try {
            if (Build.VERSION.SDK_INT >= 33 && network != null) {
                try {
                    nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, network, callbackExecutor, discoveryListener);
                    discoveryStarted = true;
                } catch (Exception ignored) {
                    nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
                    discoveryStarted = true;
                }
            } else {
                nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
                discoveryStarted = true;
            }
            found.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        } finally {
            if (discoveryStarted) {
                try {
                    nsd.stopServiceDiscovery(discoveryListener);
                } catch (Exception ignored) {
                }
            }
            if (Build.VERSION.SDK_INT >= 34) {
                synchronized (activeCallbacks) {
                    for (NsdManager.ServiceInfoCallback cb : activeCallbacks) {
                        try {
                            nsd.unregisterServiceInfoCallback(cb);
                        } catch (Exception ignored) {
                        }
                    }
                    activeCallbacks.clear();
                }
            }
            callbackExecutor.shutdownNow();
            if (multicastLock != null) {
                try {
                    if (multicastLock.isHeld()) {
                        multicastLock.release();
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return result.get();
    }

    @SuppressWarnings("deprecation")
    private static void resolveLegacy(
            NsdManager nsd,
            NsdServiceInfo serviceInfo,
            String expectedIp,
            AtomicReference<Endpoint> result,
            CountDownLatch found) {
        try {
            nsd.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {}

                @Override
                public void onServiceResolved(NsdServiceInfo resolved) {
                    InetAddress host = resolved.getHost();
                    List<InetAddress> hosts = host == null ? List.of() : List.of(host);
                    Endpoint ep = parseEndpoint(hosts, resolved.getPort(), resolved.getAttributes(), expectedIp);
                    if (ep != null && result.compareAndSet(null, ep)) {
                        found.countDown();
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }
}
