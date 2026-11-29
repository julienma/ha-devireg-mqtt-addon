package io.homeassistant.devi.mqtt.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HexFormat;
import java.util.Map;

import org.junit.jupiter.api.Test;

class ScheduleManagerTest {

    // Mon-Fri 06:00-08:00 and 16:00-22:00, Sat-Sun 07:00-22:00 (captured from a thermostat)
    private static final String FIRST_PART = "868890d6868890d6868890d6868890d6868890d687d6000087d60000";
    private static final String SECOND_PART = "00".repeat(42);

    private static byte[] hex(String s) {
        return HexFormat.of().parseHex(s);
    }

    @Test
    void scheduleIsCompleteOnlyWithBothParts() {
        ScheduleManager manager = new ScheduleManager();

        assertFalse(manager.putScheduleBytes(hex(FIRST_PART)));
        assertTrue(manager.putScheduleBytes(hex(SECOND_PART)));
    }

    @Test
    void rejectsPartsOfTheWrongLength() {
        assertThrows(IllegalArgumentException.class, () -> new ScheduleManager().putScheduleBytes(new byte[10]));
    }

    @Test
    void toJsonListsTheNonEmptyPeriods() {
        ScheduleManager manager = new ScheduleManager();
        manager.putScheduleBytes(hex(FIRST_PART));
        manager.putScheduleBytes(hex(SECOND_PART));

        String json = manager.toJson();

        assertTrue(json.contains("\"MON\":[\"8688\",\"90d6\"]"), json);
        assertTrue(json.contains("\"SUN\":[\"87d6\"]"), json);
    }

    @Test
    void jsonRoundTripGivesBackTheSameParts() {
        ScheduleManager read = new ScheduleManager();
        read.putScheduleBytes(hex(FIRST_PART));
        read.putScheduleBytes(hex(SECOND_PART));

        ScheduleManager write = new ScheduleManager();
        assertTrue(write.fromJson(read.toJson()));
        Map<String, byte[]> parts = write.splitScheduleToParts();

        assertArrayEquals(hex(FIRST_PART), parts.get("firstPart"));
        assertArrayEquals(hex(SECOND_PART), parts.get("secondPart"));
    }

    @Test
    void rejectsOverlappingPeriods() {
        String json = "{\"MON\":[\"8690\",\"8890\"],\"TUE\":[],\"WED\":[],\"THU\":[],\"FRI\":[],\"SAT\":[],\"SUN\":[]}";

        assertThrows(IllegalArgumentException.class, () -> new ScheduleManager().fromJson(json));
    }

    @Test
    void rejectsMoreThanFivePeriods() {
        String json = "{\"MON\":[\"8081\",\"8283\",\"8485\",\"8687\",\"8889\",\"8a8b\"],"
                + "\"TUE\":[],\"WED\":[],\"THU\":[],\"FRI\":[],\"SAT\":[],\"SUN\":[]}";

        assertThrows(IllegalArgumentException.class, () -> new ScheduleManager().fromJson(json));
    }

    @Test
    void rejectsAMissingDay() {
        assertThrows(IllegalArgumentException.class, () -> new ScheduleManager().fromJson("{\"MON\":[]}"));
    }

    @Test
    void invalidJsonReturnsFalse() {
        assertFalse(new ScheduleManager().fromJson("not json"));
    }
}
