package io.homeassistant.devi.mqtt.service;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class DeviceDiscoveryTest {

    private static JsonObject config(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void entitiesDependOnTheBridgeAndTheThermostat() {
        JsonObject config = config("{\"state_topic\":\"devi/state/123/temperature_room\"}");

        DeviceDiscovery.addAvailability(config, "123");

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

        DeviceDiscovery.addAvailability(config, "123");

        assertEquals(2, config.getAsJsonArray("availability").size());
    }

    @Test
    void connectionSensorsOnlyDependOnTheBridge() {
        for (String sensor : new String[] { "binary_sensor_device_connected", "sensor_device_connected" }) {
            JsonObject config = config("{\"state_topic\":\"devi/state/123/" + sensor + "\"}");

            DeviceDiscovery.addAvailability(config, "123");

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

        DeviceDiscovery.addAvailability(config, "123");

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

            DeviceDiscovery.addAvailability(config, "123");

            assertEquals(1, config.getAsJsonArray("availability").size(), json);
            assertEquals("devi/bridge/status",
                    config.getAsJsonArray("availability").get(0).getAsJsonObject().get("topic").getAsString(), json);
            assertFalse(config.has("availability_mode"), json);
        }
    }

    @Test
    void customAvailabilityIsKept() {
        JsonObject config = config("{\"state_topic\":\"devi/state/123/temperature_room\",\"availability_topic\":\"x\"}");

        DeviceDiscovery.addAvailability(config, "123");

        assertFalse(config.has("availability"));
    }

    @Test
    void abbreviatedCustomAvailabilityIsKept() {
        JsonObject config = config("{\"stat_t\":\"devi/state/123/temperature_room\",\"avty_t\":\"x\"}");

        DeviceDiscovery.addAvailability(config, "123");

        assertFalse(config.has("availability"));
    }

    @Test
    void abbreviatedConnectionSensorOnlyFollowsTheBridge() {
        JsonObject config = config("{\"stat_t\":\"devi/state/123/binary_sensor_device_connected\"}");

        DeviceDiscovery.addAvailability(config, "123");

        assertEquals(1, config.getAsJsonArray("availability").size());
    }

    @Test
    void oneMessagePerThermostatFromTheBuiltInTemplates() throws Exception {
        DeviceDiscovery discovery = new DeviceDiscovery(Path.of("auto-discovery-templates"), "1.2.3");
        long templates;
        try (var files = Files.walk(Path.of("auto-discovery-templates"))) {
            templates = files.filter(f -> f.toString().endsWith(".json")).count();
        }

        DeviceDiscovery.Device device = discovery.device("123", 0);

        assertEquals("homeassistant/device/devireg_123/config", device.topic());
        JsonObject payload = config(device.payload());
        assertEquals("DeviReg 123", payload.getAsJsonObject("device").get("name").getAsString());
        assertEquals("1.2.3", payload.getAsJsonObject("origin").get("sw_version").getAsString());
        JsonObject components = payload.getAsJsonObject("components");
        assertEquals(templates, components.size());
        assertEquals(templates, device.legacyTopics().size());
        assertTrue(device.legacyTopics().contains("homeassistant/climate/123_devi_thermostat/config"));
        assertEquals(List.of("homeassistant/binary_sensor/123_binary_sensor_cloud_connected/config",
                "devi/state/123/binary_sensor_cloud_connected"), device.removedTopics());

        JsonObject climate = components.getAsJsonObject("123_devi_thermostat");
        assertEquals("climate", climate.get("platform").getAsString());
        assertFalse(climate.has("device"));
        assertEquals("id_123_devi_thermostat", climate.get("unique_id").getAsString());
        assertEquals(1, climate.getAsJsonArray("availability").size());

        JsonObject room = components.getAsJsonObject("123_temperature_room");
        assertEquals("sensor", room.get("platform").getAsString());
        assertEquals("devi/state/123/temperature_room", room.get("state_topic").getAsString());
        assertEquals(2, room.getAsJsonArray("availability").size());
    }

    @Test
    void anInvalidTemplateOnlyLosesItsEntity(@TempDir Path folder) throws Exception {
        Files.writeString(folder.resolve("broken.json"), "{ not json");
        Files.writeString(folder.resolve("room.json"), "{\"topic\": \"homeassistant/sensor/${deviceSN}_room/config\","
                + "\"template\": {\"unique_id\": \"id_room\", \"state_topic\": \"devi/state/${deviceSN}/temperature_room\"}}");

        DeviceDiscovery.Device device = new DeviceDiscovery(folder, "1").device("123", 0);

        JsonObject components = config(device.payload()).getAsJsonObject("components");
        assertEquals(1, components.size());
        assertTrue(components.has("123_room"));
        // No template defines the device: a default one
        assertEquals("DeviReg 123", config(device.payload()).getAsJsonObject("device").get("name").getAsString());
    }

    @Test
    void templatesHomeAssistantWouldRejectAreSkipped(@TempDir Path folder) throws Exception {
        String good = "{\"topic\": \"homeassistant/sensor/${deviceSN}_room/config\","
                + "\"template\": {\"unique_id\": \"id_room\", \"default_entity_id\": \"devireg_room\"}}";
        Files.writeString(folder.resolve("good.json"), good);
        Files.writeString(folder.resolve("duplicate.json"), good);
        Files.writeString(folder.resolve("no_id.json"), "{\"topic\": \"homeassistant/sensor/${deviceSN}_x/config\","
                + "\"template\": {}}");
        Files.writeString(folder.resolve("platform.json"), "{\"topic\": \"homeassistant/lamp/${deviceSN}_y/config\","
                + "\"template\": {\"unique_id\": \"id_y\"}}");
        Files.writeString(folder.resolve("wildcard.json"), "{\"topic\": \"homeassistant/sensor/+/config\","
                + "\"template\": {\"unique_id\": \"id_z\"}}");
        Files.writeString(folder.resolve("cloud.json"),
                "{\"topic\": \"homeassistant/binary_sensor/${deviceSN}_binary_sensor_cloud_connected/config\","
                        + "\"template\": {\"unique_id\": \"id_cloud\"}}");

        DeviceDiscovery.Device device = new DeviceDiscovery(folder, "1").device("123", 0);

        JsonObject components = config(device.payload()).getAsJsonObject("components");
        assertEquals(List.of("123_room"), List.copyOf(components.keySet()));
        assertEquals(List.of("homeassistant/sensor/123_room/config"), device.legacyTopics());
        // Home Assistant expects <domain>.<object id>
        assertEquals("sensor.devireg_room", components.getAsJsonObject("123_room").get("default_entity_id").getAsString());
    }
}
