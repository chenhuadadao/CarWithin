package com.example.carwithin;

import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Pure Java port of iOS {@code EasyConnInstrumentQR} ({@code App/EasyConnDiscovery.swift}).
 *
 * <p>Parses offline EasyConn / CarbitLink dashboard QR payloads (standard {@code WIFI:},
 * MotoFun {@code Wifi=SSID#PWD}, and URL/query forms including {@code _ylqx} / {@code _sdk})
 * while rejecting EYLink/Erya {@code port1}/{@code port2} pairs and non-private target IPs.
 */
public final class EasyConnInstrumentQR {
    private final String ssid;
    private final String password;
    private final String address;
    private final boolean usesWiFiDirect;

    private EasyConnInstrumentQR(String ssid, String password, String address, boolean usesWiFiDirect) {
        this.ssid = ssid;
        this.password = password;
        this.address = address;
        this.usesWiFiDirect = usesWiFiDirect;
    }

    public String ssid() {
        return ssid;
    }

    /** Returns {@code ""} for explicit open networks, {@code null} when password is absent. */
    public String password() {
        return password;
    }

    /** Optional private IPv4 address carried in the QR payload, or {@code null}. */
    public String address() {
        return address;
    }

    public boolean usesWiFiDirect() {
        return usesWiFiDirect;
    }

    public static EasyConnInstrumentQR parse(String text) {
        if (text == null) {
            return null;
        }
        String raw = text.trim();
        if (raw.isEmpty() || raw.getBytes(StandardCharsets.UTF_8).length > 4096) {
            return null;
        }

        Map<String, String> fields;
        if (raw.length() >= 5 && raw.substring(0, 5).equalsIgnoreCase("WIFI:")) {
            fields = parseWifiFields(raw.substring(5));
        } else {
            int wifiMarker = indexOfIgnoreCase(raw, "Wifi=");
            int separator = wifiMarker >= 0 ? raw.indexOf('#', wifiMarker + 5) : -1;
            if (wifiMarker >= 0 && separator >= 0) {
                String encodedName = raw.substring(wifiMarker + 5, separator);
                int amp = raw.indexOf('&', separator + 1);
                String encodedPassword = amp >= 0 ? raw.substring(separator + 1, amp) : raw.substring(separator + 1);
                String decodedName = percentDecode(encodedName);
                String decodedPassword = percentDecode(encodedPassword);
                if (decodedName == null || decodedPassword == null) {
                    return null;
                }
                fields = new HashMap<>();
                fields.put("ssid", decodedName);
                fields.put("pwd", decodedPassword);
            } else {
                int qIndex = raw.indexOf('?');
                String query = qIndex >= 0 ? raw.substring(qIndex + 1) : raw;
                int hashIndex = query.indexOf('#');
                if (hashIndex >= 0) {
                    query = query.substring(0, hashIndex);
                }
                fields = new HashMap<>();
                for (String field : query.split("&")) {
                    if (field.isEmpty()) {
                        continue;
                    }
                    int eq = field.indexOf('=');
                    if (eq < 0) {
                        continue;
                    }
                    String key = percentDecode(field.substring(0, eq));
                    String value = percentDecode(field.substring(eq + 1));
                    if (key == null || value == null) {
                        return null;
                    }
                    fields.put(key.toLowerCase(Locale.ROOT), value);
                }
            }
        }

        boolean isRide = indexOfIgnoreCase(raw, "_ylqx") >= 0;
        boolean allowsDeviceName = isRide || indexOfIgnoreCase(raw, "_sdk") >= 0;
        if (fields.containsKey("port1") || fields.containsKey("port2")) {
            return null;
        }

        String ssid = fields.get("ssid");
        if (ssid == null && allowsDeviceName) {
            ssid = fields.get("name");
            if (ssid == null) {
                ssid = fields.get("device");
            }
        }
        if (ssid == null || ssid.isEmpty()
                || ssid.getBytes(StandardCharsets.UTF_8).length > 32
                || containsControlChar(ssid)) {
            return null;
        }

        String security = fields.getOrDefault("auth", "").toLowerCase(Locale.ROOT);
        String password = fields.get("pwd");
        if (password == null) {
            password = fields.get("password");
        }
        if (password == null) {
            password = fields.get("pass");
        }
        if (password != null
                && (password.getBytes(StandardCharsets.UTF_8).length > 63 || containsControlChar(password))) {
            return null;
        }

        String address = fields.get("ip");
        if (address == null || address.isEmpty()) {
            address = fields.get("host");
        }
        if (address != null && address.isEmpty()) {
            address = null;
        }
        if (address != null) {
            Inet4Address parsedIp = WifiLanRoute.parseIpv4Strict(address);
            if (!WifiLanRoute.isPrivateHostIpv4(parsedIp)) {
                return null;
            }
        }

        int action = 0;
        String actionText = fields.get("action");
        if (actionText != null) {
            try {
                action = Integer.parseInt(actionText);
            } catch (NumberFormatException ignored) {
                action = 0;
            }
        }

        String resolvedPassword = ("nopass".equals(security) || "open".equals(security)) ? "" : password;
        boolean usesWiFiDirect = ssid.toUpperCase(Locale.ROOT).startsWith("DIRECT-")
                || ((action & 8) != 0 && (action & 3) == 0)
                || (isRide && action == 0);

        return new EasyConnInstrumentQR(ssid, resolvedPassword, address, usesWiFiDirect);
    }

    private static Map<String, String> parseWifiFields(String payload) {
        Map<String, String> fields = new HashMap<>();
        StringBuilder field = new StringBuilder();
        boolean escaped = false;
        for (int i = 0; i < payload.length(); i++) {
            char ch = payload.charAt(i);
            if (escaped) {
                field.append(ch);
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == ';') {
                int colon = field.indexOf(":");
                if (colon >= 0) {
                    String tag = field.substring(0, colon).toUpperCase(Locale.ROOT);
                    String val = field.substring(colon + 1);
                    if ("S".equals(tag)) {
                        fields.put("ssid", val);
                    } else if ("P".equals(tag)) {
                        fields.put("pwd", val);
                    } else if ("T".equals(tag)) {
                        fields.put("auth", val);
                    }
                }
                field.setLength(0);
            } else {
                field.append(ch);
            }
        }
        return fields;
    }

    /** RFC 3986 percent-decoding that preserves literal {@code '+'} characters (matching Swift). */
    static String percentDecode(String input) {
        if (input == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '%') {
                if (i + 2 >= input.length()) {
                    return null;
                }
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int indexOfIgnoreCase(String haystack, String needle) {
        return haystack.toLowerCase(Locale.ROOT).indexOf(needle.toLowerCase(Locale.ROOT));
    }

    private static boolean containsControlChar(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.getType(cp) == Character.CONTROL) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof EasyConnInstrumentQR other)) return false;
        return usesWiFiDirect == other.usesWiFiDirect
                && Objects.equals(ssid, other.ssid)
                && Objects.equals(password, other.password)
                && Objects.equals(address, other.address);
    }

    @Override
    public int hashCode() {
        return Objects.hash(ssid, password, address, usesWiFiDirect);
    }

    @Override
    public String toString() {
        return "EasyConnInstrumentQR{ssid='" + ssid + "', address='" + address
                + "', usesWiFiDirect=" + usesWiFiDirect + "}";
    }
}
