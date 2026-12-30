package com.mehdreaming.spotipure;

import java.util.LinkedHashMap;
import java.util.Map;

public class HookLogicTest {
    public static void main(String[] args) {
        Map<String, String> orig = new LinkedHashMap<>();
        orig.put("ads", "1");
        orig.put("type", "free");
        orig.put("country", "IN");
        orig.put("streaming-rules", "shuffle-mode");

        byte[] wire = HookEntry.encodeStringMapField1(orig);
        Map<String, String> decoded = HookEntry.decodeStringMapField1(wire);
        if (!"1".equals(decoded.get("ads")) || !"free".equals(decoded.get("type"))
                || !"IN".equals(decoded.get("country"))
                || !"shuffle-mode".equals(decoded.get("streaming-rules"))) {
            throw new AssertionError("Roundtrip mismatch: " + decoded);
        }

        // Verify round-trip preserves empty values and UTF-8
        orig.put("empty", "");
        orig.put("label", "Test-\u2713");
        byte[] wire2 = HookEntry.encodeStringMapField1(orig);
        Map<String, String> decoded2 = HookEntry.decodeStringMapField1(wire2);
        if (!"".equals(decoded2.get("empty")) || !"Test-\u2713".equals(decoded2.get("label"))) {
            throw new AssertionError("UTF-8/empty mismatch: " + decoded2);
        }

        // Verify ProductState overrides block ads & streaming-rules while keeping tier keys intact
        HookEntry.applyProductStateOverrides(orig);
        if (!"0".equals(orig.get("ads")) || !"0".equals(orig.get("audio-ads"))
                || !"0".equals(orig.get("video-ads")) || !"0".equals(orig.get("ad-formats-preroll-video"))
                || !"0".equals(orig.get("ab-ad-player-targeting")) || !"0".equals(orig.get("ad-session-persistence"))
                || !"".equals(orig.get("streaming-rules"))
                || !"1".equals(orig.get("on-demand")) || !"0".equals(orig.get("pick-and-shuffle"))
                || !"free".equals(orig.get("type"))) {
            throw new AssertionError("ProductState override mismatch: " + orig);
        }

        // Verify SeekTo / SkipNext proto3 payloads encode CommandOptions(override_restrictions=1, system_initiated=1)
        byte[] skipBytes = HookEntry.buildSkipNextBytes();
        if (skipBytes.length != 6 || skipBytes[0] != 0x0a || skipBytes[2] != 0x08 || skipBytes[3] != 0x01) {
            throw new AssertionError("SkipNextRequest encoding mismatch");
        }
        byte[] seekBytes = HookEntry.buildSeekToBytes(30000L);
        if (seekBytes.length < 10 || seekBytes[0] != 0x0a || seekBytes[6] != 0x18) {
            throw new AssertionError("SeekToRequest encoding mismatch");
        }

        System.out.println("PASS: HookLogicTest (" + decoded2.size() + " keys verified)");
    }
}
