package com.example.carwithin

import android.content.pm.ServiceInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.Inet4Address
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PxcTestPatternSessionTest {

    @Test
    fun nwg150PresetIsIsolatedFromExistingFiveDashboards() {
        val nwg = InstrumentModel.NWG150_PXC
        assertEquals("五羊本田 NWG150 (亿连实验)", nwg.title)
        assertTrue(nwg.usesWifiLanPxc)
        assertFalse(nwg.supportsVehicleBle)
        assertTrue(nwg.matches("NWG150-174FB3"))
        assertTrue(nwg.matches("DIRECT-go-NWG150-174FB3"))
        assertTrue(nwg.matches("nwg150-abcdef"))
        assertTrue(nwg.matches("NWG150-174FB3", "NWG150-174FB3"))
        assertTrue(nwg.matches("DIRECT-go-NWG150-174FB3", "NWG150-174FB3"))
        assertTrue(nwg.matches("NWG150-174FB3", "   "))
        assertFalse(nwg.matches("NWG150-ABCDEF", "NWG150-174FB3"))
        assertFalse(nwg.matches("DIRECT-9c4hTest"))
        assertFalse(nwg.matches("TL-DASH-A1B2C3"))
        assertFalse(nwg.matches("ZEEHO-12AB34"))
        assertFalse(nwg.matches(""))
        assertFalse(nwg.matches(null))

        val legacyModels = listOf(
            InstrumentModel.NINEBOT_JPEG,
            InstrumentModel.NINEBOT_FIVE,
            InstrumentModel.NINEBOT_SEVEN,
            InstrumentModel.TAILING,
            InstrumentModel.ZEEHO,
        )
        legacyModels.forEach { model ->
            assertFalse("${model.name} should not use Wi-Fi LAN PXC", model.usesWifiLanPxc)
            assertFalse("${model.name} should not match NWG150 peer", model.matches("NWG150-174FB3"))
        }
        assertTrue(InstrumentModel.NINEBOT_FIVE.matches("DIRECT-9c4hTest"))
        assertTrue(InstrumentModel.TAILING.matches("TL-DASH-A1B2C3"))
        assertTrue(InstrumentModel.ZEEHO.matches("ZEEHO-12AB34"))

        val profile = StreamProfile.nwg150Pxc()
        assertEquals(1024, profile.width())
        assertEquals(608, profile.height())
        assertEquals(30, profile.fps())
        assertEquals(4_000_000, profile.bitrate())
        assertEquals(StreamProfile.Transport.WIFI_LAN_PXC, profile.transport())
        assertEquals(StreamProfile.Codec.H264, profile.codec())
        assertTrue(profile.isAvailable())
        assertEquals(profile, StreamProfile.decode(profile.encode()))
    }

    @Test
    fun targetMatchesOwnerSupportsDirectGoSsidForNwg150() {
        val target = Target("NWG150-174FB3", "AA:BB:CC:11:22:33")
        assertTrue(target.matchesOwner("NWG150-174FB3", "DIRECT-go-NWG150-174FB3", "aa:bb:cc:11:22:33"))
        assertTrue(target.matchesOwner("", "DIRECT-go-NWG150-174FB3", "aa:bb:cc:11:22:33"))
        assertTrue(target.matchesOwner(null, "DIRECT-go-NWG150-174FB3", "AA:BB:CC:11:22:33"))
        assertFalse(target.matchesOwner("NWG150-174FB3", "DIRECT-go-NWG150-174FB3", "aa:bb:cc:11:22:99"))
        assertFalse(target.matchesOwner("NWG150-000000", "DIRECT-go-NWG150-000000", "aa:bb:cc:11:22:33"))
    }

    @Test
    fun allFivePxcPresetsBuildExpectedConfigurations() {
        val wuyang = PxcTestPatternSession.buildConfig(PxcTestPatternSession.Preset.WUYANG_NWG150, null)
        assertEquals(2048, wuyang.rsaKeyBits())
        assertEquals("com.whmapp.wuyang.honda", wuyang.packageName())
        assertEquals(200, wuyang.versionCode())
        assertEquals("2.0.0", wuyang.appVersionFingerprint())
        assertEquals("easy_conn", wuyang.serialResultClientSet())
        assertTrue(wuyang.useWakeProbe())
        assertTrue(wuyang.sendSwitchFront())
        assertTrue(wuyang.replyChannelAuth0x103b0())
        assertFalse(wuyang.respondToEveryPullWithEmptyFrame())
        assertEquals(30, wuyang.fallbackFps())
        assertEquals(PxcConfig.EncoderReplyMode.FOLLOW_INSTRUMENT, wuyang.encoderReplyMode())

        val standard = PxcTestPatternSession.buildConfig(PxcTestPatternSession.Preset.STANDARD, null)
        assertEquals(2048, standard.rsaKeyBits())
        assertEquals("com.xmz28.carwithin", standard.packageName())
        assertFalse(standard.useWakeProbe())
        assertFalse(standard.respondToEveryPullWithEmptyFrame())
        assertEquals(PxcConfig.EncoderReplyMode.FOLLOW_INSTRUMENT, standard.encoderReplyMode())

        val ns125 = PxcTestPatternSession.buildConfig(PxcTestPatternSession.Preset.NS125LA, "")
        assertEquals(2048, ns125.rsaKeyBits())
        assertEquals("com.sundirohonda.app", ns125.packageName())
        assertTrue(ns125.sendSwitchFront())
        assertEquals(PxcConfig.EncoderReplyMode.FORCE_MEDIACODEC_3, ns125.encoderReplyMode())
        assertEquals(PxcConfig.ExtensionFlagMode.CONDITIONAL_NON_ZERO, ns125.extensionFlagMode())

        val ns150gx = PxcTestPatternSession.buildConfig(PxcTestPatternSession.Preset.NS150GX, "   ")
        assertEquals(2048, ns150gx.rsaKeyBits())
        assertEquals("com.sundirohonda.app", ns150gx.packageName())
        assertTrue(ns150gx.useWakeProbe())
        assertTrue(ns150gx.echoControlIdentifier())
        assertTrue(ns150gx.replyChannelAuth0x103b0())
        assertTrue(ns150gx.respondToEveryPullWithEmptyFrame())

        val ns150la = PxcTestPatternSession.buildConfig(PxcTestPatternSession.Preset.NS150LA, null)
        assertEquals(1024, ns150la.rsaKeyBits())
        assertEquals("com.sundirohonda.app", ns150la.packageName())
        assertTrue(ns150la.useWakeProbe())
        assertTrue(ns150la.respondToEveryPullWithEmptyFrame())
        assertEquals(PxcConfig.EncoderReplyMode.FORCE_MEDIACODEC_3, ns150la.encoderReplyMode())
        assertEquals(PxcConfig.ExtensionFlagMode.OMIT, ns150la.extensionFlagMode())
    }

    @Test
    fun packageOverrideInteractsCleanlyWithMdnsDiscovery() {
        val local = WifiLanRoute.parseIpv4Strict("192.168.43.10") as Inet4Address
        val gw = WifiLanRoute.parseIpv4Strict("192.168.43.1") as Inet4Address
        val baseRoute = WifiLanRoute(local, gw, null, "wlan0", false)
        val discovered = EasyConnDiscovery.Endpoint("192.168.43.1", 10935, "com.wuyanghonda.smart")

        // Preset default untouched -> adopts mDNS discovered packagename and port
        val defaultPkg = PxcTestPatternSession.Preset.NS150GX.defaultPackageName()
        assertFalse(PxcTestPatternSession.isCustomPackageOverride(PxcTestPatternSession.Preset.NS150GX, defaultPkg))
        val autoTarget = EasyConnDiscovery.applyDiscovery(
            baseRoute,
            PxcTestPatternSession.buildConfig(PxcTestPatternSession.Preset.NS150GX, defaultPkg),
            discovered,
            false,
        )
        assertEquals("com.wuyanghonda.smart", autoTarget.config().packageName())
        assertEquals(10935, autoTarget.config().probePort())

        // Explicit user override -> keeps manual packagename while still adopting discovered port
        val manualPkg = "com.custom.nwg150"
        assertTrue(PxcTestPatternSession.isCustomPackageOverride(PxcTestPatternSession.Preset.NS150GX, manualPkg))
        val manualTarget = EasyConnDiscovery.applyDiscovery(
            baseRoute,
            PxcTestPatternSession.buildConfig(PxcTestPatternSession.Preset.NS150GX, manualPkg),
            discovered,
            true,
        )
        assertEquals(manualPkg, manualTarget.config().packageName())
        assertEquals(10935, manualTarget.config().probePort())
    }

    @Test
    fun dynamicEncoderParametersAdaptToNegotiatedDimensionsAndFps() {
        // Odd height 515 -> aligned 516 via PxcProtocol
        val oddPayload = ByteArray(12).apply {
            this[0] = (1024 and 0xFF).toByte()
            this[1] = (1024 ushr 8).toByte()
            this[2] = (515 and 0xFF).toByte()
            this[3] = (515 ushr 8).toByte()
            PxcProtocol.writeLE32(this, 4, 30)
            PxcProtocol.writeLE32(this, 8, 2)
        }
        val capture = PxcProtocol.parseCaptureConfiguration(oddPayload, PxcConfig.sundiroNs150gx25())
        assertEquals(1024, capture.size().width())
        assertEquals(516, capture.size().height())
        assertEquals(30, capture.size().fps())
        assertEquals(31, PxcTestPatternSession.chooseAvcLevel(capture.size().width(), capture.size().height(), capture.size().fps()))
        assertEquals(3_200_000, PxcTestPatternSession.chooseBitrate(capture.size().width(), capture.size().height(), capture.size().fps()))

        assertEquals(30, PxcTestPatternSession.chooseAvcLevel(448, 384, 24))
        assertEquals(1_500_000, PxcTestPatternSession.chooseBitrate(448, 384, 24))

        assertEquals(30, PxcTestPatternSession.chooseAvcLevel(800, 350, 24))
        assertEquals(1_500_000, PxcTestPatternSession.chooseBitrate(800, 350, 24))

        assertEquals(31, PxcTestPatternSession.chooseAvcLevel(800, 480, 30))
        assertEquals(2_300_000, PxcTestPatternSession.chooseBitrate(800, 480, 30))

        assertEquals(31, PxcTestPatternSession.chooseAvcLevel(1280, 720, 30))
        assertEquals(5_500_000, PxcTestPatternSession.chooseBitrate(1280, 720, 30))

        assertEquals(32, PxcTestPatternSession.chooseAvcLevel(1280, 720, 60))
        assertEquals(6_000_000, PxcTestPatternSession.chooseBitrate(1280, 720, 60))

        assertEquals(40, PxcTestPatternSession.chooseAvcLevel(1920, 1080, 30))
        assertEquals(6_000_000, PxcTestPatternSession.chooseBitrate(1920, 1080, 30))

        assertEquals(41, PxcTestPatternSession.chooseAvcLevel(1920, 1080, 60))

        // Official NWG150 defaults & negotiated override behavior
        val fallback = PxcTestPatternSession.resolveEncodingParams(null)
        assertEquals(1024, fallback.width())
        assertEquals(608, fallback.height())
        assertEquals(30, fallback.fps())
        assertEquals(4_000_000, fallback.bitrate())
        assertEquals(31, fallback.avcLevel())

        val nwg30 = PxcTestPatternSession.resolveEncodingParams(PxcProtocol.MediaSize(1024, 608, 30))
        assertEquals(4_000_000, nwg30.bitrate())
        assertEquals(31, nwg30.avcLevel())

        val nwg36 = PxcTestPatternSession.resolveEncodingParams(PxcProtocol.MediaSize(1024, 608, 36))
        assertEquals(36, nwg36.fps())
        assertEquals(4_500_000, nwg36.bitrate())
        assertEquals(31, nwg36.avcLevel())

        val negotiated800 = PxcTestPatternSession.resolveEncodingParams(PxcProtocol.MediaSize(800, 480, 30))
        assertEquals(800, negotiated800.width())
        assertEquals(480, negotiated800.height())
        assertEquals(2_300_000, negotiated800.bitrate())
    }

    @Test
    fun normalizeAnnexBConvertsThreeByteStartCodesAndAvccToFourByteAnnexB() {
        val threeByte = byteArrayOf(0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        val normalized3 = PxcTestPatternSession.normalizeAnnexB(threeByte)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte()), normalized3)
        val wire3 = PxcProtocol.encodeH264Frame(normalized3)
        assertEquals(4 + normalized3.size, wire3.size)
        assertEquals(normalized3.size, PxcProtocol.readS32LE(wire3, 0))

        val fourByte = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x22)
        val normalized4 = PxcTestPatternSession.normalizeAnnexB(fourByte)
        assertArrayEquals(fourByte, normalized4)
        assertEquals(4 + fourByte.size, PxcProtocol.encodeH264Frame(normalized4).size)

        val avcc = byteArrayOf(0, 0, 0, 3, 0x65, 0x88.toByte(), 0x84.toByte())
        val normalizedAvcc = PxcTestPatternSession.normalizeAnnexB(avcc)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte()), normalizedAvcc)
        assertEquals(4 + normalizedAvcc.size, PxcProtocol.encodeH264Frame(normalizedAvcc).size)
    }

    @Test
    fun closingThreeListenersAllowsImmediateRebindWithoutAddressInUse() {
        val route = WifiLanRoute.loopback()
        val s1 = route.listenTcp(0)
        val s2 = route.listenTcp(0)
        val s3 = route.listenTcp(0)
        val p1 = s1.localPort
        val p2 = s2.localPort
        val p3 = s3.localPort
        s1.close()
        s2.close()
        s3.close()

        // Immediately rebind the exact same three ports (simulating rapid stop -> restart)
        var r1: ServerSocket? = null
        var r2: ServerSocket? = null
        var r3: ServerSocket? = null
        try {
            r1 = route.listenTcp(p1)
            r2 = route.listenTcp(p2)
            r3 = route.listenTcp(p3)
            assertEquals(p1, r1.localPort)
            assertEquals(p2, r2.localPort)
            assertEquals(p3, r3.localPort)
        } finally {
            r1?.close()
            r2?.close()
            r3?.close()
        }
    }

    @Test
    fun wifiSpecifierPlanSupportsOpenHiddenNwg150AndWpa2Hotspots() {
        val openHidden = WifiLanRoute.HotspotConfig(" NWG150-174FB3 ", "", true)
        assertTrue(openHidden.hasSsid())
        assertTrue(openHidden.isOpenNetwork())
        val openPlan = WifiLanRoute.planWifiNetworkRequest(openHidden)
        assertEquals("NWG150-174FB3", openPlan.ssid())
        assertNull(openPlan.wpa2Passphrase())
        assertTrue(openPlan.hiddenSsid())
        assertTrue(openPlan.openNetwork())
        assertTrue(openPlan.requiresWifiTransport())
        assertTrue(openPlan.removesInternetCapability())

        val wpa2Visible = WifiLanRoute.HotspotConfig("NWG150-174FB3", "12345678", false)
        assertTrue(wpa2Visible.hasSsid())
        assertFalse(wpa2Visible.isOpenNetwork())
        val wpa2Plan = WifiLanRoute.planWifiNetworkRequest(wpa2Visible)
        assertEquals("NWG150-174FB3", wpa2Plan.ssid())
        assertEquals("12345678", wpa2Plan.wpa2Passphrase())
        assertFalse(wpa2Plan.hiddenSsid())
        assertFalse(wpa2Plan.openNetwork())
        assertTrue(wpa2Plan.requiresWifiTransport())
        assertTrue(wpa2Plan.removesInternetCapability())

        assertFalse(WifiLanRoute.HotspotConfig("   ", "", true).hasSsid())
    }

    @Test
    fun wifiSpecifierValidationRejectsInvalidSsidAndPassphrase() {
        assertThrows(IOException::class.java) {
            WifiLanRoute.planWifiNetworkRequest(WifiLanRoute.HotspotConfig("", "", true))
        }
        assertThrows(IOException::class.java) {
            WifiLanRoute.planWifiNetworkRequest(WifiLanRoute.HotspotConfig("A".repeat(33), "", true))
        }
        assertThrows(IOException::class.java) {
            WifiLanRoute.planWifiNetworkRequest(WifiLanRoute.HotspotConfig("NWG150-174FB3", "1234567", true))
        }
        assertThrows(IOException::class.java) {
            WifiLanRoute.planWifiNetworkRequest(WifiLanRoute.HotspotConfig("NWG150-174FB3", "a".repeat(64), true))
        }
        assertThrows(IOException::class.java) {
            WifiLanRoute.planWifiNetworkRequest(WifiLanRoute.HotspotConfig("NWG150-174FB3", "密码123456", true))
        }
    }

    @Test
    fun resolveTargetIpv4PrefersManualThenDhcpGatewayThenDotOneFallback() {
        val local = WifiLanRoute.parseIpv4Strict("192.168.18.23") as Inet4Address
        val dhcpGw = WifiLanRoute.parseIpv4Strict("192.168.18.254") as Inet4Address

        val manual = WifiLanRoute.resolveTargetIpv4(local, dhcpGw, "192.168.18.100")
        assertTrue(manual.manual())
        assertEquals("192.168.18.100", manual.address().hostAddress)

        val gateway = WifiLanRoute.resolveTargetIpv4(local, dhcpGw, "")
        assertFalse(gateway.manual())
        assertEquals("192.168.18.254", gateway.address().hostAddress)

        val fallback = WifiLanRoute.resolveTargetIpv4(local, null, "   ")
        assertFalse(fallback.manual())
        assertEquals("192.168.18.1", fallback.address().hostAddress)

        assertThrows(IOException::class.java) {
            WifiLanRoute.resolveTargetIpv4(local, null, "192.168.18.23")
        }
        assertThrows(IOException::class.java) {
            WifiLanRoute.resolveTargetIpv4(local, null, "127.0.0.1")
        }
    }

    @Test
    fun appManagedWifiRouteReleaseIsIdempotentAndSharedAcrossWithRemoteAddress() {
        val local = WifiLanRoute.parseIpv4Strict("192.168.43.10") as Inet4Address
        val gw = WifiLanRoute.parseIpv4Strict("192.168.43.1") as Inet4Address
        val alt = WifiLanRoute.parseIpv4Strict("192.168.43.2") as Inet4Address

        val unmanaged = WifiLanRoute(local, gw, null, "wlan0", false)
        assertFalse(unmanaged.isAppManagedNetwork())
        unmanaged.close()

        val releaseCount = AtomicInteger(0)
        val managed = WifiLanRoute(local, gw, null, "wlan0", false, Runnable { releaseCount.incrementAndGet() })
        assertTrue(managed.isAppManagedNetwork())

        val derived = managed.withRemoteAddress(alt, false)
        assertTrue(derived.isAppManagedNetwork())
        assertEquals("192.168.43.2", derived.remoteAddress().hostAddress)

        derived.close()
        assertEquals(1, releaseCount.get())
        managed.close()
        managed.release()
        assertEquals(1, releaseCount.get())
    }

    @Test
    fun wifiLanRouteFromP2pRoutePreservesP2p0AddressesAndNoOpClose() {
        val local = WifiLanRoute.parseIpv4Strict("192.168.49.128") as Inet4Address
        val remote = WifiLanRoute.parseIpv4Strict("192.168.49.1") as Inet4Address
        val p2p = P2pController.Route(Target("NWG150-174FB3", "aa:bb:cc:11:22:33"), "p2p0", local, remote, null)

        val route = WifiLanRoute.fromP2pRoute(p2p)
        assertTrue(route.isP2pRoute())
        assertFalse(route.isAppManagedNetwork())
        assertFalse(route.isManualTarget())
        assertEquals("p2p0", route.interfaceName())
        assertEquals("192.168.49.128", route.localAddress().hostAddress)
        assertEquals("192.168.49.1", route.remoteAddress().hostAddress)
        assertNull(route.network())
        route.close()
    }

    @Test
    fun p2pControllerDiagnosticsExposeRealReasonCodesAndSpecificSwitchStates() {
        assertEquals("reason=0(ERROR 系统内部错误)", P2pController.describeFailureReason(0))
        assertEquals("reason=1(P2P_UNSUPPORTED 不支持直连)", P2pController.describeFailureReason(1))
        assertEquals("reason=2(BUSY 通道正忙)", P2pController.describeFailureReason(2))
        assertEquals("reason=3(NO_SERVICE_REQUESTS 无服务请求)", P2pController.describeFailureReason(3))
        assertEquals("reason=99(UNKNOWN 未知错误)", P2pController.describeFailureReason(99))
        assertEquals(500L, P2pController.BUSY_RETRY_DELAY_MS)

        assertEquals("", P2pController.formatSwitchHint(true, true))
        assertTrue(P2pController.formatSwitchHint(false, true).contains("Wi-Fi"))
        assertTrue(P2pController.formatSwitchHint(true, false).contains("定位服务"))
        val bothOff = P2pController.formatSwitchHint(false, false)
        assertTrue(bothOff.contains("Wi-Fi") && bothOff.contains("定位服务"))

        val okPreflight = P2pController.formatPreflightLog(true, true, true, true, 37)
        assertTrue(okPreflight.contains("前置检查通过"))
        assertTrue(okPreflight.contains("API=37"))

        val missingLocPreflight = P2pController.formatPreflightLog(true, false, true, true, 37)
        assertTrue(missingLocPreflight.contains("前置检查异常"))
        assertTrue(missingLocPreflight.contains("定位服务"))

        val missingFinePreflight = P2pController.formatPreflightLog(true, true, true, false, 37)
        assertTrue(missingFinePreflight.contains("ACCESS_FINE_LOCATION"))

        val cleanFailure = P2pController.formatFailureMessage("discoverPeers 扫描", 2, true, true)
        assertEquals("discoverPeers 扫描失败：reason=2(BUSY 通道正忙)", cleanFailure)

        val wifiOffFailure = P2pController.formatFailureMessage("discoverPeers 扫描", 0, false, true)
        assertTrue(wifiOffFailure.contains("reason=0(ERROR 系统内部错误)"))
        assertTrue(wifiOffFailure.contains("Wi-Fi 开关未开启"))
    }

    @Test
    fun foregroundServiceTypeUsesConnectedDeviceWithoutMediaProjectionToken() {
        assertEquals(0, ProjectionService.resolveForegroundServiceType(28, false))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            ProjectionService.resolveForegroundServiceType(29, false),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            ProjectionService.resolveForegroundServiceType(37, false),
        )
        assertEquals(
            0,
            ProjectionService.resolveForegroundServiceType(37, false) and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            ProjectionService.resolveForegroundServiceType(37, true),
        )
    }

    @Test
    fun startButtonDebounceWindowIs600Ms() {
        assertEquals(600L, ProjectionService.NWG_START_DEBOUNCE_MS)
        assertFalse(ProjectionService.shouldDebounce(0L, 1_000L))
        assertTrue(ProjectionService.shouldDebounce(1_000L, 1_000L))
        assertTrue(ProjectionService.shouldDebounce(1_000L, 1_599L))
        assertFalse(ProjectionService.shouldDebounce(1_000L, 1_600L))
        assertFalse(ProjectionService.shouldDebounce(1_000L, 2_500L))
    }

    @Test
    fun easyConnCleanupGuardsSuppressDuplicateReleaseAndThrowables() {
        val flag = AtomicBoolean(false)
        val count = AtomicInteger(0)
        assertTrue(EasyConnDiscovery.safeRunOnce(flag) {
            count.incrementAndGet()
            throw IllegalArgumentException("listener not registered")
        })
        assertFalse(EasyConnDiscovery.safeRunOnce(flag) {
            count.incrementAndGet()
        })
        assertEquals(1, count.get())

        // Suppresses Error / RuntimeException such as MulticastLock under-locked
        EasyConnDiscovery.safeIgnore { throw RuntimeException("MulticastLock under-locked") }
        EasyConnDiscovery.safeIgnore { throw AssertionError("unexpected native error") }
    }

    @Test
    fun p2pInterfaceIpv4ResolutionHandlesNullsAndDelayedDhcpRetries() {
        assertNull(WifiLanRoute.resolveInterfaceIpv4(null))
        assertNull(WifiLanRoute.resolveInterfaceIpv4("   "))
        assertNull(WifiLanRoute.resolveInterfaceIpv4("nonexistent_p2p99"))

        val expected = WifiLanRoute.parseIpv4Strict("192.168.49.128") as Inet4Address
        val attempts = AtomicInteger(0)
        val resolved = WifiLanRoute.waitForInterfaceIpv4({
            when (attempts.incrementAndGet()) {
                1 -> null
                2 -> throw RuntimeException("p2p0 link up without dhcp")
                else -> expected
            }
        }, 5, 1L)
        assertEquals(expected, resolved)
        assertEquals(3, attempts.get())

        val remote = WifiLanRoute.parseIpv4Strict("192.168.49.1") as Inet4Address
        assertThrows(IllegalArgumentException::class.java) {
            WifiLanRoute.fromP2pRoute(null)
        }
        assertThrows(IllegalStateException::class.java) {
            WifiLanRoute.fromP2pRoute(P2pController.Route(Target("NWG150-174FB3", "aa:bb:cc:11:22:33"), "", null, remote, null))
        }
    }

    @Test
    fun crashStoreFormatsTruncatesTo4000CharsAndChainsPreviousHandler() {
        val boom = IllegalStateException("Test fatal crash", RuntimeException("root cause"))
        val report = CrashStore.formatCrashReport("2026-12-04 10:00:00.000", "main", boom)
        assertTrue(report.startsWith(CrashStore.CRASH_HEADER))
        assertTrue(report.contains("线程：main"))
        assertTrue(report.contains("IllegalStateException: Test fatal crash"))
        assertTrue(report.length <= CrashStore.MAX_STACK_TRACE_CHARS)
        val lines = CrashStore.toDisplayLines(report)
        assertEquals(CrashStore.CRASH_HEADER, lines.first())

        val giant = RuntimeException("X".repeat(6_000))
        val truncated = CrashStore.formatCrashReport("2026-12-04 10:00:00.000", "CarWithin-PXC", giant)
        assertTrue(truncated.length <= CrashStore.MAX_STACK_TRACE_CHARS)
        assertTrue(truncated.contains("已截断"))

        val written = AtomicReference<String>()
        val previousCalled = AtomicBoolean(false)
        val handler = CrashStore.createChainedHandler(
            { text -> written.set(text) },
            Thread.UncaughtExceptionHandler { _, _ -> previousCalled.set(true) },
        )
        handler.uncaughtException(Thread.currentThread(), boom)
        assertTrue(written.get().contains("Test fatal crash"))
        assertTrue(previousCalled.get())

        // Even if persistence throws, previous handler MUST still be invoked.
        val previousCalledOnWriterError = AtomicBoolean(false)
        val resilientHandler = CrashStore.createChainedHandler(
            { _ -> throw AssertionError("disk full") },
            Thread.UncaughtExceptionHandler { _, _ -> previousCalledOnWriterError.set(true) },
        )
        resilientHandler.uncaughtException(Thread.currentThread(), boom)
        assertTrue(previousCalledOnWriterError.get())
    }

    @Test
    fun defaultProjectionStateUsesWuyangNwg150P2pDefaultsAndKeepsHotspotBackup() {
        val state = ProjectionState()
        assertEquals("NWG150-", state.nwgP2pPrefix)
        assertEquals(PxcTestPatternSession.Preset.WUYANG_NWG150, state.nwgPreset)
        assertEquals("com.whmapp.wuyang.honda", state.nwgPackageName)
        assertEquals("NWG150-174FB3", state.nwgWifiSsid)
        assertEquals("", state.nwgWifiPassword)
        assertTrue(state.nwgWifiHidden)
    }
}
