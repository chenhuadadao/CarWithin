package com.example.carwithin;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.util.Arrays;
import java.util.Map;
import java.util.TimeZone;
import org.junit.Test;

public class PxcProtocolTest {

    @Test
    public void controlFrameEncodesExactXorHeaderAndPreservesIdentifier() throws Exception {
        byte[] capturedHeartbeat = {0, 0, 0, 112, 16, 0, 0, 0, 16, 0, 0, 112, 0, 0, 0, 0};
        assertArrayEquals(capturedHeartbeat, PxcProtocol.encodeControl(PxcProtocol.CMD_HEARTBEAT, 0, null));

        byte[] payload = "{\"status\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] framed = PxcProtocol.encodeControl(PxcProtocol.CMD_PROBE_ACK, 42, payload);
        InputStream oneByteAtATime = new ByteArrayInputStream(framed) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(1, len));
            }
        };
        PxcProtocol.ControlFrame decoded = PxcProtocol.readControl(oneByteAtATime);
        assertEquals(PxcProtocol.CMD_PROBE_ACK, decoded.command());
        assertEquals(42, decoded.identifier());
        assertArrayEquals(payload, decoded.payload());
    }

    @Test
    public void controlFrameRejectsBadXorCheckAndTruncatedHeader() throws Exception {
        byte[] corrupted = PxcProtocol.encodeControl(PxcProtocol.CMD_CHANNEL_CONTROL, 7, null);
        corrupted[8] ^= 0x01; // flip XOR check bit
        try {
            PxcProtocol.readControl(new ByteArrayInputStream(corrupted));
            fail("Expected IOException for bad XOR check");
        } catch (IOException expected) {
            // expected
        }

        try {
            PxcProtocol.readControl(new ByteArrayInputStream(new byte[10]));
            fail("Expected EOFException for truncated header");
        } catch (EOFException expected) {
            // expected
        }
    }

    @Test
    public void auxiliaryFrameRoundTripsUnderFragmentation() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(PxcProtocol.encodeAuxiliary(PxcProtocol.AUX_CONFIG_CAPTURE, 99, new byte[32]));
        out.write(PxcProtocol.encodeAuxiliary(PxcProtocol.AUX_DATA_START, 100, null));
        out.write(PxcProtocol.encodeAuxiliary(PxcProtocol.AUX_DATA_NEXT, 101, null));

        InputStream fragmented = new ByteArrayInputStream(out.toByteArray()) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(3, len));
            }
        };
        PxcProtocol.AuxiliaryFrame f1 = PxcProtocol.readAuxiliary(fragmented);
        assertEquals(16, f1.command());
        assertEquals(99, f1.token());
        assertEquals(32, f1.payload().length);

        PxcProtocol.AuxiliaryFrame f2 = PxcProtocol.readAuxiliary(fragmented);
        assertEquals(112, f2.command());
        assertEquals(100, f2.token());
        assertEquals(0, f2.payload().length);

        PxcProtocol.AuxiliaryFrame f3 = PxcProtocol.readAuxiliary(fragmented);
        assertEquals(114, f3.command());
        assertEquals(101, f3.token());
        assertEquals(-1, fragmented.read());
    }

    @Test
    public void captureConfigurationMatchesAllIosVariants() throws Exception {
        PxcConfig standard = PxcConfig.standard("com.xmz28.carwithin");
        // Standard 800x386 with fps=0 -> fallback 25
        PxcProtocol.CaptureConfiguration cf5 = PxcProtocol.parseCaptureConfiguration(captureBody(800, 386, 0, 2), standard);
        assertEquals(new PxcProtocol.MediaSize(800, 386, 25), cf5.size());
        assertEquals(2, cf5.encoder());
        assertEquals(9, cf5.replyPayload().length);

        // Odd height 1024x515 -> aligned even-up 1024x516
        PxcProtocol.CaptureConfiguration cf6 = PxcProtocol.parseCaptureConfiguration(captureBody(1024, 515, 30, 1), standard);
        assertEquals(new PxcProtocol.MediaSize(1024, 516, 30), cf6.size());
        assertEquals(1, cf6.encoder());

        // NS150LA: 448x384, encoder=3, 8-byte reply (extension omitted even when byte 29 == 1)
        byte[] ns150laBody = new byte[30];
        System.arraycopy(captureBody(448, 384, 0, 2), 0, ns150laBody, 0, 12);
        ns150laBody[29] = 1;
        PxcProtocol.CaptureConfiguration ns150la = PxcProtocol.parseCaptureConfiguration(ns150laBody, PxcConfig.sundiroNs150la());
        assertEquals(new PxcProtocol.MediaSize(448, 384, 30), ns150la.size());
        assertArrayEquals(new byte[] {3, 0, 0, 0, (byte) 0xc0, 1, (byte) 0x80, 1}, ns150la.replyPayload());

        // NS125LA: 800x480, fps=0 -> 24, encoder=3, conditional extension flag
        byte[] ns125Short = captureBody(800, 480, 0, 2);
        PxcProtocol.CaptureConfiguration ns125 = PxcProtocol.parseCaptureConfiguration(ns125Short, PxcConfig.sundiroNs125la());
        assertEquals(new PxcProtocol.MediaSize(800, 480, 24), ns125.size());
        assertArrayEquals(new byte[] {3, 0, 0, 0, 0x20, 3, (byte) 0xe0, 1}, ns125.replyPayload());

        byte[] ns125Ext = new byte[30];
        System.arraycopy(ns125Short, 0, ns125Ext, 0, 12);
        ns125Ext[29] = 1;
        PxcProtocol.CaptureConfiguration ns125WithExt = PxcProtocol.parseCaptureConfiguration(ns125Ext, PxcConfig.sundiroNs125la());
        assertArrayEquals(new byte[] {3, 0, 0, 0, 0x20, 3, (byte) 0xe0, 1, 1}, ns125WithExt.replyPayload());

        // NS150GX (2025): 800x350, fps=0 -> 30, encoder=2, 9-byte reply
        PxcProtocol.CaptureConfiguration ns150gx = PxcProtocol.parseCaptureConfiguration(captureBody(800, 350, 0, 2), PxcConfig.sundiroNs150gx25());
        assertEquals(new PxcProtocol.MediaSize(800, 350, 30), ns150gx.size());
        assertArrayEquals(new byte[] {2, 0, 0, 0, 0x20, 3, 0x5e, 1, 0}, ns150gx.replyPayload());

        // Invalid dimensions rejected
        for (byte[] bad : new byte[][] {new byte[0], new byte[3], captureBody(0, 480, 30, 2), captureBody(2000, 480, 30, 2), captureBody(800, 100, 30, 2)}) {
            try {
                PxcProtocol.parseCaptureConfiguration(bad, standard);
                fail("Should reject invalid capture configuration");
            } catch (IOException expected) {
                // expected
            }
        }
    }

    @Test
    public void genericAckRulesMatchIos() {
        assertFalse(PxcProtocol.needsGenericAck(0x0001_0011)); // odd
        assertFalse(PxcProtocol.needsGenericAck(0x8000_0010)); // 0x80 class
        assertFalse(PxcProtocol.needsGenericAck(0x6000_0010)); // 0x60 class
        assertFalse(PxcProtocol.needsGenericAck(0x0003_0040)); // touch one-way
        assertFalse(PxcProtocol.needsGenericAck(0x0004_0010));
        assertTrue(PxcProtocol.needsGenericAck(0x0001_0490));  // unnamed even command
    }

    @Test
    public void h264FrameHas4ByteLeLengthWithoutLeading8ByteZeroPrefix() throws Exception {
        byte[] annexB = {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e, 0, 0, 0, 1, 0x65, (byte) 0x88};
        byte[] wire = PxcProtocol.encodeH264Frame(annexB);
        assertEquals(4 + annexB.length, wire.length);
        assertEquals(annexB.length, PxcProtocol.readS32LE(wire, 0));
        assertArrayEquals(annexB, Arrays.copyOfRange(wire, 4, wire.length));

        assertArrayEquals(new byte[] {0, 0, 0, 0}, PxcProtocol.encodeEmptyFrame());

        try {
            PxcProtocol.encodeH264Frame(new byte[] {1, 2, 3, 4, 5});
            fail("Non Annex-B must be rejected");
        } catch (IOException expected) {
            // expected
        }
    }

    @Test
    public void rsa1024AndRsa2048SignRawPkcs1v15MatchesNoneWithRsa() throws Exception {
        for (int bits : new int[] {1024, 2048}) {
            PxcIdentity id = PxcIdentity.generate(bits);
            String huid = "WH-NWG150-TEST-HUID-" + bits;
            byte[] sig = id.signHuid(huid);
            assertEquals(bits / 8, sig.length);
            assertTrue(id.verifyHuid(sig, huid));
            assertFalse(id.verifyHuid(sig, huid + "x"));

            // Verify strict byte-level parity with PKCS#1 v1.5 block type 1 raw signature (iOS .rsaSignatureDigestPKCS1v15Raw)
            Signature rawVerifier = Signature.getInstance("NONEwithRSA");
            rawVerifier.initVerify(id.publicKey());
            rawVerifier.update(huid.getBytes(StandardCharsets.UTF_8));
            assertTrue("Signature must be valid PKCS#1 v1.5 type-1 raw signature", rawVerifier.verify(sig));
            assertEquals(16, id.publicKeyFingerprintHex().length());
        }
    }

    @Test
    public void jsonStripsTrailingNulAndFormatsTimeSync() throws Exception {
        byte[] withNul = "{\"HUName\":\"SDH\",\"status\":true}\0\0".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> parsed = PxcProtocol.parseJsonObject(withNul);
        assertEquals("SDH", PxcProtocol.stringField(parsed, "HUName"));
        assertTrue(PxcProtocol.booleanField(parsed, "status"));

        Map<String, Object> timeObj = PxcProtocol.buildTimeSyncObject(1_700_000_000_000L, TimeZone.getTimeZone("GMT+08:00"));
        assertEquals(1_700_000_000_000L, ((Number) timeObj.get("time")).longValue());
        assertEquals(1_700_000_000_000L + 8 * 3_600_000L, ((Number) timeObj.get("currentTime")).longValue());
        assertEquals("15.11.2023 06:13:20:000", timeObj.get("dateTime"));
    }

    private static byte[] captureBody(int width, int height, int fps, int encoder) {
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) width)
                .putShort((short) height)
                .putInt(fps)
                .putInt(encoder)
                .array();
    }
}
