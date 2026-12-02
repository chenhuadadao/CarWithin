package com.example.carwithin;

import static org.junit.Assert.*;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class EasyConnQrAndRouteTest {

    @Test
    public void parsesRideUrlPreservingLiteralPlus() {
        EasyConnInstrumentQR qr = EasyConnInstrumentQR.parse(
                "https://example.invalid/_ylqx?SSID=QJ%20Dash&PWD=demo+password&ip=192.168.0.1&action=0");
        assertNotNull(qr);
        assertEquals("QJ Dash", qr.ssid());
        assertEquals("demo+password", qr.password());
        assertEquals("192.168.0.1", qr.address());
        assertTrue(qr.usesWiFiDirect());
    }

    @Test
    public void parsesStandardWifiQrWithEscapedSeparators() {
        EasyConnInstrumentQR qr = EasyConnInstrumentQR.parse("WIFI:T:WPA;S:My\\;Dash;P:example\\:pass;;");
        assertNotNull(qr);
        assertEquals("My;Dash", qr.ssid());
        assertEquals("example:pass", qr.password());
        assertNull(qr.address());
        assertFalse(qr.usesWiFiDirect());
    }

    @Test
    public void parsesOpenNetworkAndMissingPasswordSeparately() {
        EasyConnInstrumentQR open = EasyConnInstrumentQR.parse("WIFI:T:nopass;S:OpenDash;;");
        assertNotNull(open);
        assertEquals("OpenDash", open.ssid());
        assertEquals("", open.password());

        EasyConnInstrumentQR directUnknown = EasyConnInstrumentQR.parse("ssid=DIRECT-Dash&action=8");
        assertNotNull(directUnknown);
        assertEquals("DIRECT-Dash", directUnknown.ssid());
        assertNull(directUnknown.password());
        assertTrue(directUnknown.usesWiFiDirect());
    }

    @Test
    public void parsesMotoFunWifiHashFormatAndSdkNameFallback() {
        EasyConnInstrumentQR moto = EasyConnInstrumentQR.parse("Wifi=Moto%20Dash#demo%23pass");
        assertNotNull(moto);
        assertEquals("Moto Dash", moto.ssid());
        assertEquals("demo#pass", moto.password());

        EasyConnInstrumentQR sdk = EasyConnInstrumentQR.parse("https://example.invalid/_sdk?name=DIRECT-LA-123456&pass=12345678&ip=192.168.13.1");
        assertNotNull(sdk);
        assertEquals("DIRECT-LA-123456", sdk.ssid());
        assertEquals("12345678", sdk.password());
        assertEquals("192.168.13.1", sdk.address());
        assertTrue(sdk.usesWiFiDirect());
    }

    @Test
    public void rejectsEylinkPortsNonPrivateIpAndUnrelatedUrls() {
        assertNull(EasyConnInstrumentQR.parse("ssid=Dash&port1=8200&port2=11113"));
        assertNull(EasyConnInstrumentQR.parse("ssid=Dash&ip=8.8.8.8"));
        assertNull(EasyConnInstrumentQR.parse("ssid=Dash&ip=192.168.1.0"));
        assertNull(EasyConnInstrumentQR.parse("ssid=Dash&ip=192.168.1.255"));
        assertNull(EasyConnInstrumentQR.parse("https://example.invalid/download?name=App"));
        assertNull(EasyConnInstrumentQR.parse(""));
        assertNull(EasyConnInstrumentQR.parse(null));
    }

    @Test
    public void derivesGatewayAndValidatesManualTargetIpv4() throws Exception {
        assertEquals("192.168.13.1", WifiLanRoute.deriveGateway("192.168.13.42"));
        assertEquals("192.168.49.1", WifiLanRoute.deriveGateway("192.168.49.18"));
        assertNull(WifiLanRoute.deriveGateway("not-an-ip"));

        Inet4Address local = WifiLanRoute.parseIpv4Strict("192.168.13.42");
        assertEquals("192.168.13.1", WifiLanRoute.validateTargetIpv4("192.168.13.1", local).getHostAddress());

        for (String bad : new String[] {"127.0.0.1", "0.0.0.1", "169.254.1.2", "224.0.0.1", "192.168.13.0", "192.168.13.255", "192.168.13.42", "999.1.1.1"}) {
            try {
                WifiLanRoute.validateTargetIpv4(bad, local);
                fail("Should reject invalid target IP: " + bad);
            } catch (IOException expected) {
                // expected
            }
        }
    }

    @Test
    public void checksSameSubnetRetryAddressMatchingIos() {
        assertEquals("192.0.2.3", WifiLanRoute.sameSubnetRetryAddress("192.0.2.2", "192.0.2.3"));
        assertNull(WifiLanRoute.sameSubnetRetryAddress("192.0.2.2", null));
        assertNull(WifiLanRoute.sameSubnetRetryAddress("192.0.2.2", "198.51.100.2"));
        assertNull(WifiLanRoute.sameSubnetRetryAddress("192.0.2.2", "192.0.2.1"));
    }

    @Test
    public void parsesMdnsEndpointAndFallsBackWhenAbsent() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        InetAddress dash = InetAddress.getByAddress(new byte[] {(byte) 192, (byte) 168, 13, 1});
        Map<String, byte[]> txt = Map.of("packagename", "com.sundirohonda.app".getBytes(StandardCharsets.UTF_8));

        EasyConnDiscovery.Endpoint ep = EasyConnDiscovery.parseEndpoint(List.of(loopback, dash), 10930, txt, null);
        assertNotNull(ep);
        assertEquals("192.168.13.1", ep.address());
        assertEquals(10930, ep.port());
        assertEquals("com.sundirohonda.app", ep.packageName());

        // Expected IP mismatch returns null
        assertNull(EasyConnDiscovery.parseEndpoint(List.of(dash), 10930, txt, "192.168.49.1"));
        // Missing packagename TXT returns null
        assertNull(EasyConnDiscovery.parseEndpoint(List.of(dash), 10930, Map.of(), null));

        // applyDiscovery fallback keeps gateway route untouched
        WifiLanRoute baseRoute = new WifiLanRoute(
                WifiLanRoute.parseIpv4Strict("192.168.49.20"),
                WifiLanRoute.parseIpv4Strict("192.168.49.1"),
                null, "wlan0", false);
        PxcConfig baseConfig = PxcConfig.standard("com.xmz28.carwithin");

        EasyConnDiscovery.ResolvedTarget fallback = EasyConnDiscovery.applyDiscovery(baseRoute, baseConfig, null, false);
        assertEquals("192.168.49.1", fallback.route().remoteAddress().getHostAddress());
        assertEquals("com.xmz28.carwithin", fallback.config().packageName());
        assertNull(fallback.discovered());

        EasyConnDiscovery.ResolvedTarget discovered = EasyConnDiscovery.applyDiscovery(baseRoute, baseConfig, ep, false);
        assertEquals("192.168.13.1", discovered.route().remoteAddress().getHostAddress());
        assertEquals("com.sundirohonda.app", discovered.config().packageName());
    }
}
