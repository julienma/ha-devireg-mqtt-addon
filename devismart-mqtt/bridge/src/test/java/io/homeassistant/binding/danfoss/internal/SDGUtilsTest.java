package io.homeassistant.binding.danfoss.internal;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class SDGUtilsTest {

    @Test
    void parsesA32ByteKey() {
        assertEquals(32, SDGUtils.ParseKey("0123456789abcdefABCDEF0123456789abcdef0123456789abcdef0123456789").length);
    }

    @Test
    void rejectsInvalidKeys() {
        assertNull(SDGUtils.ParseKey(null));
        assertNull(SDGUtils.ParseKey("bad"));
        assertNull(SDGUtils.ParseKey("00"));
        assertNull(SDGUtils.ParseKey("zz23456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
    }
}
