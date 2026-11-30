package io.homeassistant.devi.mqtt.service;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class InputCommandTest {

    @Test
    void parsesDeviceAndSensor() {
        InputCommand cmd = InputCommand.parse("devi/command/10252436/set_temperature_target", "21.5");

        assertEquals("10252436", cmd.deviceId);
        assertEquals("set_temperature_target", cmd.sensorName);
        assertEquals("21.5", cmd.payload);
        assertEquals("devi/command/10252436/set_temperature_target", cmd.topicFullPath);
    }

    @Test
    void rejectsMalformedTopics() {
        assertThrows(IllegalArgumentException.class, () -> InputCommand.parse("devi/command/10252436", "x"));
        assertThrows(IllegalArgumentException.class, () -> InputCommand.parse("devi/command/1/a/b", "x"));
        assertThrows(IllegalArgumentException.class, () -> InputCommand.parse("devi/command//a", "x"));
    }
}
