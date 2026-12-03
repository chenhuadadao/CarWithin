package com.example.carwithin;

import java.util.Locale;

/** Name families suggest a protocol; the P2P controller still verifies the full selected identity. */
public final class DeviceCatalog {
    public static final String DEFAULT_NWG150_PREFIX = "NWG150-";

    private DeviceCatalog() {}
    public static boolean ninebotCandidate(String name) {
        return name!=null && name.matches("DIRECT-9c4h[A-Za-z0-9]{4,16}");
    }
    public static boolean zeehoCandidate(String name) {
        return name!=null && name.matches("ZEEHO-[A-Fa-f0-9]{6}");
    }
    public static boolean tailingCandidate(String name) {
        return name!=null && name.matches("TL-DASH-[A-Fa-f0-9]{6}");
    }

    public static boolean nwg150Candidate(String name) {
        return nwg150Candidate(name, DEFAULT_NWG150_PREFIX);
    }

    /**
     * Matches Wuyang-Honda NWG150 Wi-Fi Direct peer names (e.g. {@code NWG150-174FB3}) or GO group
     * SSIDs ({@code DIRECT-go-NWG150-174FB3}) against a configurable prefix or exact device name.
     */
    public static boolean nwg150Candidate(String name, String prefixOrName) {
        if (name == null) {
            return false;
        }
        String candidate = name.trim();
        if (candidate.isEmpty()) {
            return false;
        }
        String rawFilter = prefixOrName == null ? "" : prefixOrName.trim();
        String filter = rawFilter.isEmpty() ? DEFAULT_NWG150_PREFIX : rawFilter;
        String upperCandidate = candidate.toUpperCase(Locale.ROOT);
        String upperFilter = filter.toUpperCase(Locale.ROOT);
        if (upperCandidate.startsWith(upperFilter)) {
            return true;
        }
        if (upperCandidate.length() > 10
                && upperCandidate.startsWith("DIRECT-")
                && upperCandidate.charAt(9) == '-') {
            return upperCandidate.substring(10).startsWith(upperFilter);
        }
        return false;
    }
}
