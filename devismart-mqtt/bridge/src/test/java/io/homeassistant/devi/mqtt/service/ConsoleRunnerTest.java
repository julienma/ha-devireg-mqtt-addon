package io.homeassistant.devi.mqtt.service;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class ConsoleRunnerTest {

    private static JsonObject config(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void entitiesDependOnTheBridgeAndTheThermostat() {
        JsonObject config = config("{\"state_topic\":\"devi/state/123/temperature_room\"}");

        ConsoleRunner.addAvailability(config, "123");

        JsonArray availability = config.getAsJsonArray("availability");
        assertEquals(2, availability.size());
        assertEquals("devi/bridge/status", availability.get(0).getAsJsonObject().get("topic").getAsString());
        JsonObject thermostat = availability.get(1).getAsJsonObject();
        assertEquals("devi/state/123/binary_sensor_device_connected", thermostat.get("topic").getAsString());
        assertEquals("ON", thermostat.get("payload_available").getAsString());
        assertEquals("OFF", thermostat.get("payload_not_available").getAsString());
        assertEquals("all", config.get("availability_mode").getAsString());
    }

    @Test
    void readOnlyEntityWithoutStateTopicAlsoDependsOnTheThermostat() {
        JsonObject config = config("{\"current_temperature_topic\":\"devi/state/123/temperature_current\"}");

        ConsoleRunner.addAvailability(config, "123");

        assertEquals(2, config.getAsJsonArray("availability").size());
    }

    @Test
    void connectionSensorsOnlyDependOnTheBridge() {
        for (String sensor : new String[] { "binary_sensor_device_connected", "sensor_device_connected" }) {
            JsonObject config = config("{\"state_topic\":\"devi/state/123/" + sensor + "\"}");

            ConsoleRunner.addAvailability(config, "123");

            assertEquals(1, config.getAsJsonArray("availability").size(), sensor);
            assertFalse(config.has("availability_mode"), sensor);
        }
    }

    @Test
    void oldClimateAvailabilityIsReplaced() {
        JsonObject config = config("{\"current_temperature_topic\":\"devi/state/123/temperature_current\","
                + "\"temperature_command_topic\":\"devi/command/123/set_temperature_target\","
                + "\"availability_topic\":\"devi/state/123/binary_sensor_device_connected\","
                + "\"payload_available\":\"ON\",\"payload_not_available\":\"OFF\"}");

        ConsoleRunner.addAvailability(config, "123");

        assertFalse(config.has("availability_topic"));
        assertFalse(config.has("payload_available"));
        // Bridge only: the climate entity takes commands
        assertEquals(1, config.getAsJsonArray("availability").size());
    }

    @Test
    void entitiesTakingCommandsOnlyDependOnTheBridge() {
        for (String json : new String[] {
                "{\"state_topic\":\"devi/state/123/setpoint_comfort\",\"command_topic\":\"devi/command/123/setpoint_comfort\"}",
                "{\"current_temperature_topic\":\"devi/state/123/temperature_current\","
                        + "\"temperature_command_topic\":\"devi/command/123/set_temperature_target\"}",
                "{\"stat_t\":\"devi/state/123/switch_screen_lock\",\"cmd_t\":\"devi/command/123/switch_screen_lock\"}" }) {
            JsonObject config = config(json);

            ConsoleRunner.addAvailability(config, "123");

            assertEquals(1, config.getAsJsonArray("availability").size(), json);
            assertEquals("devi/bridge/status",
                    config.getAsJsonArray("availability").get(0).getAsJsonObject().get("topic").getAsString(), json);
            assertFalse(config.has("availability_mode"), json);
        }
    }

    @Test
    void customAvailabilityIsKept() {
        JsonObject config = config("{\"state_topic\":\"devi/state/123/temperature_room\",\"availability_topic\":\"x\"}");

        ConsoleRunner.addAvailability(config, "123");

        assertFalse(config.has("availability"));
    }

    @Test
    void abbreviatedCustomAvailabilityIsKept() {
        JsonObject config = config("{\"stat_t\":\"devi/state/123/temperature_room\",\"avty_t\":\"x\"}");

        ConsoleRunner.addAvailability(config, "123");

        assertFalse(config.has("availability"));
    }

    @Test
    void abbreviatedConnectionSensorOnlyFollowsTheBridge() {
        JsonObject config = config("{\"stat_t\":\"devi/state/123/binary_sensor_device_connected\"}");

        ConsoleRunner.addAvailability(config, "123");

        assertEquals(1, config.getAsJsonArray("availability").size());
    }
}
