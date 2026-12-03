package com.example.carwithin;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.TreeMap;

/**
 * Pure Java wire codec for the generic EasyConn / CarbitLink PXC protocol, strictly matching iOS
 * {@code App/TailingProtocol.swift} and {@code App/PxcConnection.swift}.
 *
 * <p>Zero {@code android.*} dependencies (including no stubbed {@code org.json}) so every codec,
 * JSON round-trip, and negotiation rule runs directly under JVM JUnit tests and Android runtime.
 */
public final class PxcProtocol {
    public static final int MAX_CONTROL_PACKET_SIZE = 65_536;
    public static final int MAX_AUXILIARY_PAYLOAD_SIZE = 8_192;
    public static final int MAX_VIDEO_FRAME_SIZE = 8 * 1024 * 1024;

    // Control channel commands (TCP 10922 & 10930)
    public static final int CMD_CHANNEL_CONTROL = 0x0001_0000;
    public static final int CMD_CHANNEL_DATA = 0x0002_0000;
    public static final int CMD_CLIENT_INFO = 0x0001_0010;
    public static final int CMD_PHONE_CAPABILITIES = 0x0001_0040;
    public static final int CMD_CHANNEL_AUTH = 0x0001_03b0;
    public static final int CMD_CHECK_SN = 0x0001_03e0;
    public static final int CMD_QUERY_STATUS = 0x0001_0430;
    public static final int CMD_QUERY_TIME = 0x0001_0450;
    public static final int CMD_UPDATE_NOTICE = 0x0001_04a0;
    public static final int CMD_QUERY_WEATHER = 0x0001_0630;
    public static final int CMD_QUERY_SPEED = 0x0001_0690;
    public static final int CMD_SERIAL_RESULT = 0x0002_01c0;
    public static final int CMD_SWITCH_FRONT = 0x0002_01d0;
    public static final int CMD_HEARTBEAT = 0x7000_0000;
    public static final int CMD_PROBE = 0x7000_0010;
    public static final int CMD_PROBE_ACK = 0x7000_0011;

    // Media & video auxiliary commands (TCP 10921 & 10920)
    public static final int AUX_CONFIG_CAPTURE = 16;   // 0x0010
    public static final int AUX_GET_VERSION = 48;      // 0x0030
    public static final int AUX_MEDIA_HEARTBEAT = 64;  // 0x0040
    public static final int AUX_CONFIG_EXTEND = 96;    // 0x0060
    public static final int AUX_DATA_START = 112;      // 0x0070
    public static final int AUX_DATA_NEXT = 114;       // 0x0072

    private static final byte[] EMPTY = new byte[0];

    private PxcProtocol() {}

    public record ControlFrame(int command, int identifier, byte[] payload) {
        public ControlFrame {
            payload = payload == null ? EMPTY : payload;
        }
    }

    public record AuxiliaryFrame(int command, int token, byte[] payload) {
        public AuxiliaryFrame {
            payload = payload == null ? EMPTY : payload;
        }
    }

    public record MediaSize(int width, int height, int fps) {}

    public record CaptureConfiguration(
            MediaSize size,
            Long reportedFps,
            int encoder,
            Byte extensionFlag) {

        /** Encodes the {@code 0x11} (17) CONFIG_CAPTURE reply payload (8 or 9 bytes LE). */
        public byte[] replyPayload() {
            int len = extensionFlag == null ? 8 : 9;
            ByteBuffer buf = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(encoder);
            buf.putShort((short) size.width());
            buf.putShort((short) size.height());
            if (extensionFlag != null) {
                buf.put(extensionFlag);
            }
            return buf.array();
        }
    }

    // ------------------------------------------------------------ 16B Control Framing

    /** Encodes a 16-byte LE XOR-checked control frame: [cmd][size][cmd^size][identifier][payload]. */
    public static byte[] encodeControl(int command, int identifier, byte[] payload) {
        byte[] body = payload == null ? EMPTY : payload;
        int totalSize = 16 + body.length;
        if (totalSize > MAX_CONTROL_PACKET_SIZE) {
            throw new IllegalArgumentException("PXC 控制帧过长：" + totalSize);
        }
        ByteBuffer buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(command);
        buf.putInt(totalSize);
        buf.putInt(command ^ totalSize);
        buf.putInt(identifier);
        if (body.length > 0) {
            buf.put(body);
        }
        return buf.array();
    }

    public static byte[] encodeControlJson(int command, int identifier, Map<String, Object> object) {
        return encodeControl(command, identifier, toJsonBytes(object));
    }

    public static ControlFrame readControl(InputStream in) throws IOException {
        byte[] head = readExactly(in, 16);
        ByteBuffer b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        int command = b.getInt();
        int totalSize = b.getInt();
        int check = b.getInt();
        int identifier = b.getInt();
        if (totalSize < 16 || totalSize > MAX_CONTROL_PACKET_SIZE || check != (command ^ totalSize)) {
            throw new IOException(String.format(
                    Locale.ROOT,
                    "PXC 控制帧长度或异或校验错误：cmd=0x%08x size=%d check=0x%08x",
                    command, totalSize, check));
        }
        byte[] payload = totalSize == 16 ? EMPTY : readExactly(in, totalSize - 16);
        return new ControlFrame(command, identifier, payload);
    }

    // ------------------------------------------------------------ 8B Auxiliary Framing

    /** Encodes an 8-byte LE auxiliary frame: [u16 cmd][u16 len][u32 token][payload]. */
    public static byte[] encodeAuxiliary(int command, int token, byte[] payload) {
        if (command < 0 || command > 0xFFFF) {
            throw new IllegalArgumentException("媒体辅助命令超出 u16 范围：" + command);
        }
        byte[] body = payload == null ? EMPTY : payload;
        if (body.length > MAX_AUXILIARY_PAYLOAD_SIZE) {
            throw new IllegalArgumentException("媒体控制帧载荷过长：" + body.length);
        }
        ByteBuffer buf = ByteBuffer.allocate(8 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) command);
        buf.putShort((short) body.length);
        buf.putInt(token);
        if (body.length > 0) {
            buf.put(body);
        }
        return buf.array();
    }

    public static AuxiliaryFrame readAuxiliary(InputStream in) throws IOException {
        byte[] head = readExactly(in, 8);
        ByteBuffer b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        int command = b.getShort() & 0xFFFF;
        int length = b.getShort() & 0xFFFF;
        int token = b.getInt();
        if (length > MAX_AUXILIARY_PAYLOAD_SIZE) {
            throw new IOException("媒体控制帧载荷超限：" + length);
        }
        byte[] payload = length == 0 ? EMPTY : readExactly(in, length);
        return new AuxiliaryFrame(command, token, payload);
    }

    // ------------------------------------------------------------ Media Capture Config (0x10 -> 0x11)

    /**
     * Parses {@code AUX_CONFIG_CAPTURE} ({@code 0x10}) payload and produces the reply parameters,
     * matching iOS {@code PxcConnection.captureConfiguration(_:variant:)}.
     */
    public static CaptureConfiguration parseCaptureConfiguration(byte[] body, PxcConfig config) throws IOException {
        Objects.requireNonNull(config, "config");
        if (body == null || body.length < 4) {
            throw new IOException("仪表媒体配置缺少完整尺寸");
        }
        int rawWidth = readU16LE(body, 0);
        int rawHeight = readU16LE(body, 2);
        if (rawWidth < 240 || rawWidth > 1920 || rawHeight < 240 || rawHeight > 1080) {
            throw new IOException("仪表媒体尺寸超出安全范围：" + rawWidth + "×" + rawHeight);
        }
        int alignedWidth = rawWidth & ~1;
        int alignedHeight = (rawHeight % 2 == 0) ? rawHeight : (rawHeight + 1);

        Long reportedFps = body.length >= 8 ? Integer.toUnsignedLong(readS32LE(body, 4)) : null;
        int defaultFallback = (rawWidth == 800 && rawHeight == 386) ? 25 : 30;
        int fallbackFps = config.fallbackFps() > 0 ? config.fallbackFps() : defaultFallback;
        int minFps = config.minimumInstrumentFps();
        int effectiveFps = (reportedFps != null && reportedFps >= minFps && reportedFps <= 60)
                ? reportedFps.intValue()
                : fallbackFps;

        int rawEncoder = body.length >= 12 ? readS32LE(body, 8) : 2;
        int replyEncoder = switch (config.encoderReplyMode()) {
            case FORCE_MEDIACODEC_3 -> 3;
            case FOLLOW_INSTRUMENT -> rawEncoder == 0 ? 2 : rawEncoder;
        };

        byte requestedExtension = body.length >= 30 ? body[29] : 0;
        Byte extensionFlag = switch (config.extensionFlagMode()) {
            case ALWAYS_ECHO -> requestedExtension;
            case OMIT -> null;
            case CONDITIONAL_NON_ZERO -> requestedExtension == 0 ? null : requestedExtension;
        };

        return new CaptureConfiguration(
                new MediaSize(alignedWidth, alignedHeight, effectiveFps),
                reportedFps,
                replyEncoder,
                extensionFlag);
    }

    // ------------------------------------------------------------ Video Framing (TCP 10920)

    /**
     * Encodes one H.264 Annex-B access unit for generic EasyConn PXC: {@code [4B LE len][Annex-B]}
     * with NO 8-byte leading zero prefix.
     */
    public static byte[] encodeH264Frame(byte[] annexB) throws IOException {
        if (annexB == null || annexB.length <= 4 || annexB.length > MAX_VIDEO_FRAME_SIZE
                || annexB[0] != 0 || annexB[1] != 0 || annexB[2] != 0 || annexB[3] != 1) {
            throw new IOException("H.264 Annex-B 帧无效或过长");
        }
        byte[] packet = new byte[4 + annexB.length];
        writeLE32(packet, 0, annexB.length);
        System.arraycopy(annexB, 0, packet, 4, annexB.length);
        return packet;
    }

    /** Encodes a 4-byte zero empty-frame reply for pull-paced dashboards when no new frame is ready. */
    public static byte[] encodeEmptyFrame() {
        return new byte[] {0, 0, 0, 0};
    }

    /** Encodes the 8-byte payload for {@code AUX_GET_VERSION} (48 -> 49): [u32 LE 3][u32 LE 1]. */
    public static byte[] versionReplyPayload() {
        byte[] payload = new byte[8];
        writeLE32(payload, 0, 3);
        writeLE32(payload, 4, 1);
        return payload;
    }

    // ------------------------------------------------------------ Generic Ack & Time Sync

    /**
     * Matches iOS {@code PxcConnection.needsGenericAck(_:)}: unnamed even commands receive an empty
     * {@code cmd + 1} ack except odd replies, {@code 0x80}/{@code 0x60} high-byte classes, and five
     * fixed one-way exceptions.
     */
    public static boolean needsGenericAck(int command) {
        if (command == 0 || (command & 1) == 1) {
            return false;
        }
        int high = command & 0xFF00_0000;
        if (high == 0x8000_0000 || high == 0x6000_0000) {
            return false;
        }
        return switch (command) {
            case 0x0004_0010, 0x0003_0020, 0x0003_0030, 0x0003_0040, 0x0001_02b0 -> false;
            default -> true;
        };
    }

    /** Builds the {@code 0x10451} time-sync JSON object matching iOS {@code queryTimeReply} / {@code timePayload}. */
    public static Map<String, Object> buildTimeSyncObject(long utcMillis, TimeZone timeZone) {
        TimeZone tz = timeZone == null ? TimeZone.getDefault() : timeZone;
        long localMillis = utcMillis + tz.getOffset(utcMillis);
        SimpleDateFormat fmt = new SimpleDateFormat("dd.MM.yyyy HH:mm:ss:SSS", Locale.US);
        fmt.setTimeZone(tz);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("time", utcMillis);
        map.put("currentTime", localMillis);
        map.put("currentTimeZone", tz.getID());
        map.put("dateTime", fmt.format(new Date(utcMillis)));
        return map;
    }

    public static byte[] readExactly(InputStream in, int count) throws IOException {
        if (count < 0) {
            throw new IOException("读取长度不能为负：" + count);
        }
        if (count == 0) {
            return EMPTY;
        }
        byte[] buf = new byte[count];
        int offset = 0;
        while (offset < count) {
            int n = in.read(buf, offset, count - offset);
            if (n < 0) {
                throw new EOFException("PXC TCP 连接已关闭（已读 " + offset + "/" + count + " 字节）");
            }
            offset += n;
        }
        return buf;
    }

    public static int readU16LE(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    public static int readS32LE(byte[] data, int offset) {
        return (data[offset] & 0xFF)
                | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16)
                | ((data[offset + 3] & 0xFF) << 24);
    }

    public static void writeLE32(byte[] out, int offset, int value) {
        out[offset] = (byte) (value & 0xFF);
        out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    // ------------------------------------------------------------ Minimal Dependency-Free JSON

    public static byte[] toJsonBytes(Map<String, Object> object) {
        return toJsonString(object).getBytes(StandardCharsets.UTF_8);
    }

    public static String toJsonString(Map<String, Object> object) {
        StringBuilder sb = new StringBuilder();
        writeJsonValue(sb, object);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeJsonValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (value instanceof Number n) {
            sb.append(n.toString());
        } else if (value instanceof String s) {
            writeJsonString(sb, s);
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            boolean first = true;
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeJsonString(sb, entry.getKey());
                sb.append(':');
                writeJsonValue(sb, entry.getValue());
            }
            sb.append('}');
        } else if (value instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                writeJsonValue(sb, list.get(i));
            }
            sb.append(']');
        } else {
            writeJsonString(sb, String.valueOf(value));
        }
    }

    private static void writeJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /**
     * Parses a UTF-8 JSON object payload, stripping trailing NUL bytes (matching iOS
     * {@code TailingProtocol.object}).
     */
    public static Map<String, Object> parseJsonObject(byte[] payload) throws IOException {
        if (payload == null) {
            throw new IOException("控制 JSON 为空");
        }
        int end = payload.length;
        while (end > 0 && payload[end - 1] == 0) {
            end--;
        }
        String text = new String(payload, 0, end, StandardCharsets.UTF_8);
        JsonParser parser = new JsonParser(text);
        Object parsed = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.eof() || !(parsed instanceof Map<?, ?>)) {
            throw new IOException("控制载荷不是有效 JSON 对象");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) parsed;
        return result;
    }

    public static String stringField(Map<String, Object> obj, String... keys) {
        if (obj == null) return null;
        for (String key : keys) {
            Object v = obj.get(key);
            if (v != null) {
                return String.valueOf(v);
            }
        }
        return null;
    }

    public static boolean booleanField(Map<String, Object> obj, String key) {
        if (obj == null) return false;
        Object v = obj.get(key);
        return v instanceof Boolean b && b;
    }

    public static int intField(Map<String, Object> obj, String key, int fallback) {
        if (obj == null) return fallback;
        Object v = obj.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        return fallback;
    }

    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) {
            this.s = s;
        }

        boolean eof() {
            return pos >= s.length();
        }

        void skipWhitespace() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue() throws IOException {
            skipWhitespace();
            if (eof()) {
                throw new IOException("JSON 提前结束");
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw new IOException("JSON 非法字符：" + c);
                }
            };
        }

        private Map<String, Object> parseObject() throws IOException {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (!eof() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (eof() || s.charAt(pos) != '"') {
                    throw new IOException("JSON 对象键缺失");
                }
                String key = parseString();
                skipWhitespace();
                if (eof() || s.charAt(pos) != ':') {
                    throw new IOException("JSON 对象缺少冒号");
                }
                pos++;
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                if (eof()) {
                    throw new IOException("JSON 对象未闭合");
                }
                char sep = s.charAt(pos++);
                if (sep == '}') {
                    return map;
                }
                if (sep != ',') {
                    throw new IOException("JSON 对象分隔符非法：" + sep);
                }
            }
        }

        private List<Object> parseArray() throws IOException {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (!eof() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (eof()) {
                    throw new IOException("JSON 数组未闭合");
                }
                char sep = s.charAt(pos++);
                if (sep == ']') {
                    return list;
                }
                if (sep != ',') {
                    throw new IOException("JSON 数组分隔符非法：" + sep);
                }
            }
        }

        private String parseString() throws IOException {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (!eof()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (eof()) throw new IOException("JSON 转义不完整");
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) throw new IOException("JSON Unicode 转义不完整");
                            int code = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            sb.append((char) code);
                            pos += 4;
                        }
                        default -> throw new IOException("JSON 未知转义：\\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IOException("JSON 字符串未闭合");
        }

        private Object parseLiteral(String literal, Object value) throws IOException {
            if (!s.startsWith(literal, pos)) {
                throw new IOException("JSON 字面量非法");
            }
            pos += literal.length();
            return value;
        }

        private Number parseNumber() throws IOException {
            int start = pos;
            if (s.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (!eof()) {
                char c = s.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            String num = s.substring(start, pos);
            try {
                if (isFloat) {
                    return Double.parseDouble(num);
                }
                return Long.parseLong(num);
            } catch (NumberFormatException e) {
                throw new IOException("JSON 数字非法：" + num, e);
            }
        }
    }
}
