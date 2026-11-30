package io.homeassistant.binding.danfoss.internal;

import io.github.sonic_amiga.opensdg.java.SDG;

public class SDGUtils {
    /** A 32-byte key from 64 hex digits; null if invalid. */
    public static byte[] ParseKey(String keyStr) {
        if (keyStr == null || !keyStr.matches("[0-9a-fA-F]{64}")) {
            return null;
        }

        byte[] key = SDG.hex2bin(keyStr);
        return key.length == 32 ? key : null;
    }
}
