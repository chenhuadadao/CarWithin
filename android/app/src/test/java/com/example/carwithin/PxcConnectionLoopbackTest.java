package com.example.carwithin;

import static org.junit.Assert.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Full 127.0.0.1 loopback integration tests verifying the generic EasyConn PXC state machine:
 * 10930 probe -> reverse 3-port connect -> RSA-2048/1024 auth -> 0x103e0/0x10450/heartbeat ->
 * 0x10 media negotiation -> 0x201d0 SWITCH_FRONT -> 0x72 pull-paced H.264 & empty-frame output.
 */
public class PxcConnectionLoopbackTest {

    @Test
    public void fullNs125laFlowWithRsa2048SwitchFrontAndH264Pull() throws Exception {
        List<PxcConnection.Stage> stages = new CopyOnWriteArrayList<>();
        List<String> logs = new CopyOnWriteArrayList<>();
        AtomicReference<PxcProtocol.MediaSize> callbackSize = new AtomicReference<>();
        CountDownLatch listenersReady = new CountDownLatch(1);
        CountDownLatch dashDone = new CountDownLatch(1);
        AtomicReference<Throwable> dashFailure = new AtomicReference<>();

        try (ServerSocket probeServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int probePort = probeServer.getLocalPort();
            PxcConfig config = PxcConfig.sundiroNs125la().toBuilder()
                    .ports(probePort, 0, 0, 0)
                    .handshakeTimeoutMs(8_000)
                    .pullRequestTimeoutMs(5_000)
                    .allowLoopbackRemote(true)
                    .build();

            PxcConnection.PhoneInfo phone = new PxcConnection.PhoneInfo("Xiaomi", "24129PN74C", "36", "CarWithin");
            PxcIdentity identity = PxcIdentity.generate(2048);

            try (PxcConnection connection = new PxcConnection(
                    WifiLanRoute.loopback(),
                    config,
                    phone,
                    () -> identity,
                    new PxcConnection.Listener() {
                        @Override
                        public void onStage(PxcConnection.Stage stage, String detail) {
                            stages.add(stage);
                            if (stage == PxcConnection.Stage.LISTENING) {
                                listenersReady.countDown();
                            }
                        }

                        @Override
                        public void onLog(String message) {
                            logs.add(message);
                        }

                        @Override
                        public void onMediaNegotiated(PxcProtocol.MediaSize mediaSize) {
                            callbackSize.set(mediaSize);
                        }
                    })) {

                byte[] sampleFrame = {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e, 0, 0, 0, 1, 0x65, (byte) 0x88, 0x11, 0x22};
                ExecutorService pool = Executors.newFixedThreadPool(2);
                try {
                    Future<PxcProtocol.MediaSize> startFuture = pool.submit(connection::start);
                    assertTrue("Listeners must come up promptly", listenersReady.await(3, TimeUnit.SECONDS));

                    // Simulated dashboard thread
                    pool.execute(() -> {
                        try {
                            // 1. Accept 10930 probe and verify packageName
                            try (Socket probe = probeServer.accept()) {
                                probe.setSoTimeout(4_000);
                                PxcProtocol.ControlFrame req = PxcProtocol.readControl(probe.getInputStream());
                                assertEquals(PxcProtocol.CMD_PROBE, req.command());
                                Map<String, Object> reqJson = PxcProtocol.parseJsonObject(req.payload());
                                assertEquals("Android", PxcProtocol.stringField(reqJson, "phoneType"));
                                assertEquals("com.sundirohonda.app", PxcProtocol.stringField(reqJson, "packageName"));
                                writeAll(probe, PxcProtocol.encodeControlJson(
                                        PxcProtocol.CMD_PROBE_ACK, 0, Map.of("status", true)));
                            }

                            // 2. Reverse-connect primary control (10922), P2C control (10922), media (10921), video (10920)
                            try (Socket primaryCtrl = connectLoopback(connection.boundControlPort());
                                 Socket p2cCtrl = connectLoopback(connection.boundControlPort());
                                 Socket mediaSock = connectLoopback(connection.boundMediaPort());
                                 Socket videoSock = connectLoopback(connection.boundVideoPort())) {

                                // Primary control: 0x10000 -> 0x10001
                                PxcProtocol.ControlFrame chAck = exchangeControl(primaryCtrl, PxcProtocol.CMD_CHANNEL_CONTROL, 1, null);
                                assertEquals(PxcProtocol.CMD_CHANNEL_CONTROL + 1, chAck.command());

                                // P2C control: 0x20000 -> 0x20001
                                PxcProtocol.ControlFrame p2cAck = exchangeControl(p2cCtrl, PxcProtocol.CMD_CHANNEL_DATA, 2, null);
                                assertEquals(PxcProtocol.CMD_CHANNEL_DATA + 1, p2cAck.command());

                                // ClientInfo 0x10010 -> 0x10011 with RSA-2048 HUID signature verification
                                String testHuid = "NS125LA-LOOPBACK-HUID-01";
                                PxcProtocol.ControlFrame infoAck = exchangeControl(
                                        primaryCtrl,
                                        PxcProtocol.CMD_CLIENT_INFO,
                                        3,
                                        PxcProtocol.toJsonBytes(Map.of(
                                                "HUName", "DIRECT-LA-123456",
                                                "HUID", testHuid,
                                                "supportFunction", 128)));
                                assertEquals(PxcProtocol.CMD_CLIENT_INFO + 1, infoAck.command());
                                Map<String, Object> infoJson = PxcProtocol.parseJsonObject(infoAck.payload());
                                assertEquals("com.sundirohonda.app", PxcProtocol.stringField(infoJson, "package"));
                                assertEquals(128, PxcProtocol.intField(infoJson, "supportFunction", -1));
                                assertEquals(0, PxcProtocol.intField(infoJson, "supportFunctionEx", -1));

                                byte[] pubDer = Base64.getDecoder().decode(PxcProtocol.stringField(infoJson, "pubkey"));
                                byte[] sigBytes = Base64.getDecoder().decode(PxcProtocol.stringField(infoJson, "encryptedHUID"));
                                assertEquals(256, sigBytes.length);
                                PublicKey pubKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(pubDer));
                                Signature verifier = Signature.getInstance("NONEwithRSA");
                                verifier.initVerify(pubKey);
                                verifier.update(testHuid.getBytes(StandardCharsets.UTF_8));
                                assertTrue("Dashboard must verify phone RSA-2048 HUID signature", verifier.verify(sigBytes));

                                // 0x10040 phone capabilities
                                assertEquals(PxcProtocol.CMD_PHONE_CAPABILITIES + 1,
                                        exchangeControl(primaryCtrl, PxcProtocol.CMD_PHONE_CAPABILITIES, 4, PxcProtocol.toJsonBytes(Map.of())).command());

                                // 0x103e0 CheckSN -> 0x103e1 + 0x201c0 serialResult
                                writeAll(primaryCtrl, PxcProtocol.encodeControlJson(
                                        PxcProtocol.CMD_CHECK_SN, 5, Map.of("sn", "HONDA-SN-999")));
                                PxcProtocol.ControlFrame snAck = PxcProtocol.readControl(primaryCtrl.getInputStream());
                                assertEquals(PxcProtocol.CMD_CHECK_SN + 1, snAck.command());
                                PxcProtocol.ControlFrame snResult = PxcProtocol.readControl(primaryCtrl.getInputStream());
                                assertEquals(PxcProtocol.CMD_SERIAL_RESULT, snResult.command());
                                Map<String, Object> snJson = PxcProtocol.parseJsonObject(snResult.payload());
                                assertTrue(PxcProtocol.booleanField(snJson, "isOk"));
                                assertEquals("HONDA-SN-999", PxcProtocol.stringField(snJson, "id"));
                                assertEquals("easy_conn", PxcProtocol.stringField(snJson, "client_set"));

                                // 0x10450 Time Sync -> 0x10451
                                PxcProtocol.ControlFrame timeAck = exchangeControl(primaryCtrl, PxcProtocol.CMD_QUERY_TIME, 6, null);
                                assertEquals(PxcProtocol.CMD_QUERY_TIME + 1, timeAck.command());
                                Map<String, Object> timeJson = PxcProtocol.parseJsonObject(timeAck.payload());
                                assertNotNull(timeJson.get("time"));
                                assertNotNull(timeJson.get("currentTime"));
                                assertNotNull(timeJson.get("currentTimeZone"));
                                assertFalse(PxcProtocol.stringField(timeJson, "dateTime").isEmpty());

                                // Unnamed even command -> generic ack; one-way touch -> skipped; heartbeat -> ack
                                assertEquals(0x0001_0491, exchangeControl(primaryCtrl, 0x0001_0490, 7, null).command());
                                writeAll(primaryCtrl, PxcProtocol.encodeControl(0x0003_0040, 8, new byte[10]));
                                assertEquals(PxcProtocol.CMD_HEARTBEAT + 1,
                                        exchangeControl(primaryCtrl, PxcProtocol.CMD_HEARTBEAT, 9, null).command());

                                // Media 0x10 CONFIG_CAPTURE (800x480, fps=0, encoder=2) -> 0x11 + SWITCH_FRONT #1 on P2C
                                byte[] captureReq = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                                        .putShort((short) 800).putShort((short) 480).putInt(0).putInt(2).array();
                                PxcProtocol.AuxiliaryFrame cfgAck = exchangeAux(mediaSock, PxcProtocol.AUX_CONFIG_CAPTURE, 42, captureReq);
                                assertEquals(PxcProtocol.AUX_CONFIG_CAPTURE + 1, cfgAck.command());
                                assertEquals(42, cfgAck.token());
                                assertArrayEquals(new byte[] {3, 0, 0, 0, 0x20, 3, (byte) 0xe0, 1}, cfgAck.payload());

                                PxcProtocol.ControlFrame switchFront1 = PxcProtocol.readControl(p2cCtrl.getInputStream());
                                assertEquals(PxcProtocol.CMD_SWITCH_FRONT, switchFront1.command());

                                // Media version, heartbeat, extend, and DATA_START (0x70 -> 0x71)
                                PxcProtocol.AuxiliaryFrame verAck = exchangeAux(mediaSock, PxcProtocol.AUX_GET_VERSION, 43, null);
                                assertEquals(49, verAck.command());
                                assertEquals(3, PxcProtocol.readS32LE(verAck.payload(), 0));
                                assertEquals(65, exchangeAux(mediaSock, PxcProtocol.AUX_MEDIA_HEARTBEAT, 44, null).command());
                                assertEquals(97, exchangeAux(mediaSock, PxcProtocol.AUX_CONFIG_EXTEND, 45, null).command());
                                assertEquals(113, exchangeAux(mediaSock, PxcProtocol.AUX_DATA_START, 46, null).command());

                                // Video 0x72 pull -> receive [4B LE len][H.264 Annex-B] (NO 8B zero prefix) + SWITCH_FRONT #2
                                writeAll(videoSock, PxcProtocol.encodeAuxiliary(PxcProtocol.AUX_DATA_NEXT, 100, null));
                                InputStream videoIn = videoSock.getInputStream();
                                int len = PxcProtocol.readS32LE(PxcProtocol.readExactly(videoIn, 4), 0);
                                assertEquals(sampleFrame.length, len);
                                byte[] received = PxcProtocol.readExactly(videoIn, len);
                                assertArrayEquals(sampleFrame, received);

                                PxcProtocol.ControlFrame switchFront2 = PxcProtocol.readControl(p2cCtrl.getInputStream());
                                assertEquals(PxcProtocol.CMD_SWITCH_FRONT, switchFront2.command());
                            }
                        } catch (Throwable t) {
                            dashFailure.set(t);
                        } finally {
                            dashDone.countDown();
                        }
                    });

                    // Main side waits for handshake, then answers pull #1 with sampleFrame
                    PxcProtocol.MediaSize negotiated;
                    try {
                        negotiated = startFuture.get(8, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        if (dashFailure.get() != null) {
                            throw new AssertionError("Simulated NWG150 dashboard failed", dashFailure.get());
                        }
                        throw e;
                    }
                    assertEquals(new PxcProtocol.MediaSize(800, 480, 24), negotiated);
                    assertEquals(negotiated, callbackSize.get());

                    connection.waitForH264Request(4_000);
                    connection.sendH264(sampleFrame, true);

                    assertTrue("Simulated dashboard must finish cleanly", dashDone.await(5, TimeUnit.SECONDS));
                    if (dashFailure.get() != null) {
                        throw new AssertionError("Simulated dashboard failed", dashFailure.get());
                    }

                    assertTrue(stages.contains(PxcConnection.Stage.LISTENING));
                    assertTrue(stages.contains(PxcConnection.Stage.PROBE_SENT));
                    assertTrue(stages.contains(PxcConnection.Stage.PROBE_ACCEPTED));
                    assertTrue(stages.contains(PxcConnection.Stage.REVERSE_CONNECTED));
                    assertTrue(stages.contains(PxcConnection.Stage.IDENTITY_AUTHENTICATED));
                    assertTrue(stages.contains(PxcConnection.Stage.MEDIA_NEGOTIATED));
                    assertTrue(stages.contains(PxcConnection.Stage.STREAM_STARTED));
                    assertTrue(stages.contains(PxcConnection.Stage.FIRST_PULL_RECEIVED));
                    assertFalse(logs.isEmpty());
                } finally {
                    pool.shutdownNow();
                }
            }
        }
    }

    @Test
    public void wakeProbeRetryRsa1024RedactsAuthAndSendsEmptyFrameOnPull() throws Exception {
        List<String> logs = new CopyOnWriteArrayList<>();
        CountDownLatch listenersReady = new CountDownLatch(1);
        CountDownLatch dashDone = new CountDownLatch(1);
        AtomicReference<Throwable> dashFailure = new AtomicReference<>();

        try (ServerSocket probeServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int probePort = probeServer.getLocalPort();
            PxcConfig config = PxcConfig.sundiroNs150gx25().toBuilder()
                    .dashboardName("NWG150 实验模拟")
                    .rsaKeyBits(1024)
                    .useWakeProbe(true)
                    .wakeProbeIntervalMs(200)
                    .handshakeTimeoutMs(8_000)
                    .pullRequestTimeoutMs(5_000)
                    .ports(probePort, 0, 0, 0)
                    .allowLoopbackRemote(true)
                    .build();

            PxcIdentity identity1024 = PxcIdentity.generate(1024);
            PxcConnection.PhoneInfo phone = new PxcConnection.PhoneInfo("Xiaomi", "Mi15", "36", "CarWithin");

            try (PxcConnection connection = new PxcConnection(
                    WifiLanRoute.loopback(),
                    config,
                    phone,
                    () -> identity1024,
                    new PxcConnection.Listener() {
                        @Override
                        public void onStage(PxcConnection.Stage stage, String detail) {
                            if (stage == PxcConnection.Stage.LISTENING) {
                                listenersReady.countDown();
                            }
                        }

                        @Override
                        public void onLog(String message) {
                            logs.add(message);
                        }
                    })) {

                byte[] frame2 = {0, 0, 0, 1, 0x65, 0x10, 0x20, 0x30, 0x40};
                ExecutorService pool = Executors.newFixedThreadPool(2);
                try {
                    Future<PxcProtocol.MediaSize> startFuture = pool.submit(connection::start);
                    assertTrue(listenersReady.await(3, TimeUnit.SECONDS));

                    pool.execute(() -> {
                        try {
                            // Attempt #1: drop connection immediately to verify wake-probe retry
                            try (Socket dropped = probeServer.accept()) {
                                // close without replying
                            }
                            // Attempt #2: accept probe
                            try (Socket probe = probeServer.accept()) {
                                probe.setSoTimeout(4_000);
                                PxcProtocol.ControlFrame req = PxcProtocol.readControl(probe.getInputStream());
                                assertEquals(PxcProtocol.CMD_PROBE, req.command());
                                writeAll(probe, PxcProtocol.encodeControlJson(
                                        PxcProtocol.CMD_PROBE_ACK, 0, Map.of("status", true)));
                            }

                            try (Socket ctrl = connectLoopback(connection.boundControlPort());
                                 Socket media = connectLoopback(connection.boundMediaPort());
                                 Socket video = connectLoopback(connection.boundVideoPort())) {

                                // Echo control identifier verified (ns150gx25 switch)
                                PxcProtocol.ControlFrame chAck = exchangeControl(ctrl, PxcProtocol.CMD_CHANNEL_CONTROL, 77, null);
                                assertEquals(PxcProtocol.CMD_CHANNEL_CONTROL + 1, chAck.command());
                                assertEquals(77, chAck.identifier());

                                // RSA-1024 HUID signature (128 bytes)
                                PxcProtocol.ControlFrame infoAck = exchangeControl(
                                        ctrl,
                                        PxcProtocol.CMD_CLIENT_INFO,
                                        78,
                                        PxcProtocol.toJsonBytes(Map.of("HUName", "TEST-1024", "HUID", "HUID-1024")));
                                assertEquals(78, infoAck.identifier());
                                Map<String, Object> infoJson = PxcProtocol.parseJsonObject(infoAck.payload());
                                byte[] sig = Base64.getDecoder().decode(PxcProtocol.stringField(infoJson, "encryptedHUID"));
                                assertEquals(128, sig.length);
                                assertTrue(identity1024.verifyHuid(sig, "HUID-1024"));

                                // 0x103b0 hotspot/auth frame must be acked AND redacted from logs
                                PxcProtocol.ControlFrame authAck = exchangeControl(
                                        ctrl,
                                        PxcProtocol.CMD_CHANNEL_AUTH,
                                        79,
                                        PxcProtocol.toJsonBytes(Map.of("ssid", "DIRECT-TEST", "password", "SUPER-SECRET-PW")));
                                assertEquals(PxcProtocol.CMD_CHANNEL_AUTH + 1, authAck.command());
                                assertEquals(79, authAck.identifier());

                                // Odd height 1024x515 -> aligned 1024x516, 9-byte reply
                                byte[] cfgReq = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                                        .putShort((short) 1024).putShort((short) 515).putInt(0).putInt(2).array();
                                PxcProtocol.AuxiliaryFrame cfgAck = exchangeAux(media, PxcProtocol.AUX_CONFIG_CAPTURE, 51, cfgReq);
                                assertEquals(9, cfgAck.payload().length);
                                assertEquals(113, exchangeAux(media, PxcProtocol.AUX_DATA_START, 52, null).command());

                                // Pull #1 -> 4-byte zero empty frame
                                writeAll(video, PxcProtocol.encodeAuxiliary(PxcProtocol.AUX_DATA_NEXT, 200, null));
                                assertArrayEquals(new byte[] {0, 0, 0, 0}, PxcProtocol.readExactly(video.getInputStream(), 4));

                                // Pull #2 -> real H.264 frame
                                writeAll(video, PxcProtocol.encodeAuxiliary(PxcProtocol.AUX_DATA_NEXT, 201, null));
                                int len = PxcProtocol.readS32LE(PxcProtocol.readExactly(video.getInputStream(), 4), 0);
                                assertEquals(frame2.length, len);
                                assertArrayEquals(frame2, PxcProtocol.readExactly(video.getInputStream(), len));
                            }
                        } catch (Throwable t) {
                            dashFailure.set(t);
                        } finally {
                            dashDone.countDown();
                        }
                    });

                    PxcProtocol.MediaSize negotiated;
                    try {
                        negotiated = startFuture.get(8, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        if (dashFailure.get() != null) {
                            throw new AssertionError("Simulated NWG150 dashboard failed", dashFailure.get());
                        }
                        throw e;
                    }
                    assertEquals(new PxcProtocol.MediaSize(1024, 516, 30), negotiated);

                    // Respond to pull #1 with no frame -> 4-byte zero empty frame
                    connection.waitForH264Request(4_000);
                    assertFalse(connection.respondToPull(null, false));

                    // Respond to pull #2 with real frame
                    connection.waitForH264Request(4_000);
                    assertTrue(connection.respondToPull(frame2, true));

                    assertTrue(dashDone.await(5, TimeUnit.SECONDS));
                    if (dashFailure.get() != null) {
                        throw new AssertionError("Simulated dashboard failed", dashFailure.get());
                    }
                    for (String line : logs) {
                        assertFalse("Logs must never expose 0x103b0 credentials", line.contains("SUPER-SECRET-PW"));
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
        }
    }

    @Test
    public void wuyangNwg150P2pRouteDualControlChannelsAnd1024x608Negotiation() throws Exception {
        List<String> logs = new CopyOnWriteArrayList<>();
        CountDownLatch listenersReady = new CountDownLatch(1);
        CountDownLatch dashDone = new CountDownLatch(1);
        AtomicReference<Throwable> dashFailure = new AtomicReference<>();

        try (ServerSocket probeServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int probePort = probeServer.getLocalPort();
            PxcConfig config = PxcConfig.wuyangNwg150().toBuilder()
                    .ports(probePort, 0, 0, 0)
                    .handshakeTimeoutMs(8_000)
                    .pullRequestTimeoutMs(5_000)
                    .allowLoopbackRemote(true)
                    .build();

            Inet4Address loopback = (Inet4Address) InetAddress.getByName("127.0.0.1");
            P2pController.Route p2pRoute = new P2pController.Route(
                    new Target("NWG150-174FB3", "aa:bb:cc:11:22:33"),
                    "p2p0",
                    loopback,
                    loopback,
                    null);
            PxcIdentity identity = PxcIdentity.generate(2048);
            PxcConnection.PhoneInfo phone = new PxcConnection.PhoneInfo("Xiaomi", "24129PN74C", "36", "CarWithin");

            try (PxcConnection connection = new PxcConnection(
                    p2pRoute,
                    config,
                    phone,
                    () -> identity,
                    new PxcConnection.Listener() {
                        @Override
                        public void onStage(PxcConnection.Stage stage, String detail) {
                            if (stage == PxcConnection.Stage.LISTENING) {
                                listenersReady.countDown();
                            }
                        }

                        @Override
                        public void onLog(String message) {
                            logs.add(message);
                        }
                    })) {

                byte[] sampleFrame = {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1f, 0, 0, 0, 1, 0x65, (byte) 0x88, 0x33, 0x44};
                ExecutorService pool = Executors.newFixedThreadPool(2);
                try {
                    Future<PxcProtocol.MediaSize> startFuture = pool.submit(connection::start);
                    assertTrue(listenersReady.await(3, TimeUnit.SECONDS));

                    pool.execute(() -> {
                        try {
                            try (Socket probe = probeServer.accept()) {
                                probe.setSoTimeout(4_000);
                                PxcProtocol.ControlFrame req = PxcProtocol.readControl(probe.getInputStream());
                                assertEquals(PxcProtocol.CMD_PROBE, req.command());
                                Map<String, Object> reqJson = PxcProtocol.parseJsonObject(req.payload());
                                assertEquals("com.whmapp.wuyang.honda", PxcProtocol.stringField(reqJson, "packageName"));
                                writeAll(probe, PxcProtocol.encodeControlJson(
                                        PxcProtocol.CMD_PROBE_ACK, 0, Map.of("status", true)));
                            }

                            // Simultaneous dual 10922 connections (C2P + P2C) + 10921 + 10920
                            try (Socket c2pCtrl = connectLoopback(connection.boundControlPort());
                                 Socket p2cCtrl = connectLoopback(connection.boundControlPort());
                                 Socket mediaSock = connectLoopback(connection.boundMediaPort());
                                 Socket videoSock = connectLoopback(connection.boundVideoPort())) {

                                assertEquals(PxcProtocol.CMD_CHANNEL_CONTROL + 1,
                                        exchangeControl(c2pCtrl, PxcProtocol.CMD_CHANNEL_CONTROL, 1, null).command());
                                assertEquals(PxcProtocol.CMD_CHANNEL_DATA + 1,
                                        exchangeControl(p2cCtrl, PxcProtocol.CMD_CHANNEL_DATA, 2, null).command());

                                PxcProtocol.ControlFrame infoAck = exchangeControl(
                                        c2pCtrl,
                                        PxcProtocol.CMD_CLIENT_INFO,
                                        3,
                                        PxcProtocol.toJsonBytes(Map.of(
                                                "HUName", "NWG150-174FB3",
                                                "HUID", "NWG150-HUID-01",
                                                "supportFunction", 128)));
                                assertEquals(PxcProtocol.CMD_CLIENT_INFO + 1, infoAck.command());
                                Map<String, Object> infoJson = PxcProtocol.parseJsonObject(infoAck.payload());
                                assertEquals("com.whmapp.wuyang.honda", PxcProtocol.stringField(infoJson, "package"));
                                assertEquals("2.0.0", PxcProtocol.stringField(infoJson, "appVersionFingerPrint"));
                                assertEquals(200, PxcProtocol.intField(infoJson, "versionCode", -1));
                                assertEquals(128, PxcProtocol.intField(infoJson, "supportFunction", -1));
                                byte[] sig = Base64.getDecoder().decode(PxcProtocol.stringField(infoJson, "encryptedHUID"));
                                assertTrue(identity.verifyHuid(sig, "NWG150-HUID-01"));

                                // 0x103e0 CheckSN -> client_set="easy_conn"
                                writeAll(c2pCtrl, PxcProtocol.encodeControlJson(
                                        PxcProtocol.CMD_CHECK_SN, 4, Map.of("sn", "NWG150-SN-1")));
                                assertEquals(PxcProtocol.CMD_CHECK_SN + 1,
                                        PxcProtocol.readControl(c2pCtrl.getInputStream()).command());
                                PxcProtocol.ControlFrame snResult = PxcProtocol.readControl(c2pCtrl.getInputStream());
                                assertEquals(PxcProtocol.CMD_SERIAL_RESULT, snResult.command());
                                Map<String, Object> snJson = PxcProtocol.parseJsonObject(snResult.payload());
                                assertEquals("easy_conn", PxcProtocol.stringField(snJson, "client_set"));

                                // 0x10 media negotiation: official 1024x608 @ 36 FPS
                                byte[] captureReq = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                                        .putShort((short) 1024).putShort((short) 608).putInt(36).putInt(2).array();
                                PxcProtocol.AuxiliaryFrame cfgAck = exchangeAux(mediaSock, PxcProtocol.AUX_CONFIG_CAPTURE, 10, captureReq);
                                assertEquals(PxcProtocol.AUX_CONFIG_CAPTURE + 1, cfgAck.command());
                                assertEquals(2, PxcProtocol.readS32LE(cfgAck.payload(), 0));
                                assertEquals(1024, PxcProtocol.readU16LE(cfgAck.payload(), 4));
                                assertEquals(608, PxcProtocol.readU16LE(cfgAck.payload(), 6));

                                // SWITCH_FRONT #1 arrives on P2C while C2P remains alive and answers heartbeat
                                assertEquals(PxcProtocol.CMD_SWITCH_FRONT,
                                        PxcProtocol.readControl(p2cCtrl.getInputStream()).command());
                                assertEquals(PxcProtocol.CMD_HEARTBEAT + 1,
                                        exchangeControl(c2pCtrl, PxcProtocol.CMD_HEARTBEAT, 5, null).command());

                                assertEquals(PxcProtocol.AUX_DATA_START + 1,
                                        exchangeAux(mediaSock, PxcProtocol.AUX_DATA_START, 11, null).command());

                                // Video 0x72 pull -> H.264 frame + SWITCH_FRONT #2 on P2C
                                writeAll(videoSock, PxcProtocol.encodeAuxiliary(PxcProtocol.AUX_DATA_NEXT, 12, null));
                                InputStream videoIn = videoSock.getInputStream();
                                int len = PxcProtocol.readS32LE(PxcProtocol.readExactly(videoIn, 4), 0);
                                assertEquals(sampleFrame.length, len);
                                assertArrayEquals(sampleFrame, PxcProtocol.readExactly(videoIn, len));
                                assertEquals(PxcProtocol.CMD_SWITCH_FRONT,
                                        PxcProtocol.readControl(p2cCtrl.getInputStream()).command());
                            }
                        } catch (Throwable t) {
                            dashFailure.set(t);
                        } finally {
                            dashDone.countDown();
                        }
                    });

                    PxcProtocol.MediaSize negotiated;
                    try {
                        negotiated = startFuture.get(8, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        if (dashFailure.get() != null) {
                            throw new AssertionError("Simulated NWG150 dashboard failed", dashFailure.get());
                        }
                        throw e;
                    }
                    assertEquals(new PxcProtocol.MediaSize(1024, 608, 36), negotiated);
                    assertEquals(2, connection.controlConnectionsAccepted());
                    assertTrue(connection.hasDualControlChannels());

                    connection.waitForH264Request(4_000);
                    connection.sendH264(sampleFrame, true);

                    assertTrue("Simulated NWG150 dashboard must finish cleanly", dashDone.await(5, TimeUnit.SECONDS));
                    if (dashFailure.get() != null) {
                        throw new AssertionError("Simulated NWG150 dashboard failed", dashFailure.get());
                    }

                    String joinedLogs = String.join("\n", logs);
                    assertTrue("Expected hex log for 0x00010000", joinedLogs.contains("0x00010000"));
                    assertTrue("Expected hex log for 0x00020000", joinedLogs.contains("0x00020000"));
                    assertTrue("Expected hex log for 0x00010010", joinedLogs.contains("0x00010010"));
                    assertTrue("Expected hex log for 0x0010", joinedLogs.contains("0x0010"));
                    assertTrue("Expected hex log for 0x0070", joinedLogs.contains("0x0070"));
                } finally {
                    pool.shutdownNow();
                }
            }
        }
    }

    private static Socket connectLoopback(int port) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setTcpNoDelay(true);
        s.setSoTimeout(4_000);
        return s;
    }

    private static void writeAll(Socket s, byte[] data) throws IOException {
        OutputStream out = s.getOutputStream();
        out.write(data);
        out.flush();
    }

    private static PxcProtocol.ControlFrame exchangeControl(Socket s, int cmd, int id, byte[] payload) throws IOException {
        writeAll(s, PxcProtocol.encodeControl(cmd, id, payload));
        return PxcProtocol.readControl(s.getInputStream());
    }

    private static PxcProtocol.AuxiliaryFrame exchangeAux(Socket s, int cmd, int token, byte[] payload) throws IOException {
        writeAll(s, PxcProtocol.encodeAuxiliary(cmd, token, payload));
        return PxcProtocol.readAuxiliary(s.getInputStream());
    }
}
