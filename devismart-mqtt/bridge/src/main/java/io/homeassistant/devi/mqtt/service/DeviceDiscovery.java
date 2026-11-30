package io.homeassistant.devi.mqtt.service;

import static io.homeassistant.binding.danfoss.internal.DanfossBindingConstants.CHANNEL_DEVICE_CONNECTED;
import static io.homeassistant.binding.danfoss.internal.DanfossBindingConstants.CHANNEL_DEVICE_CONNECTED_STATUS;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Home Assistant device-based discovery: one message per thermostat listing all its entities,
 * built from the per-entity templates (built in, or custom ones in the add-on configuration).
 *
 * Each template is {"topic": "homeassistant/&lt;platform&gt;/&lt;id&gt;/config", "template": {...}},
 * with ${deviceSN} and ${deviceNumber} substituted. Their topics are the legacy single-entity
 * discovery topics, migrated by {@link MqttBridge}.
 */
public class DeviceDiscovery {

    /** The thermostat's discovery message, and the single-entity topics it replaces. */
    public record Device(String topic, String payload, List<String> legacyTopics, List<String> removedTopics) {
    }

    // Entities removed since the single-entity templates (their retained config is deleted)
    private static final String[] REMOVED_ENTITY_TOPICS = {
            "homeassistant/binary_sensor/%s_binary_sensor_cloud_connected/config" };

    private static final Logger logger = LoggerFactory.getLogger(DeviceDiscovery.class);
    private static final Gson gson = new Gson();

    private final List<String> templates = new ArrayList<>();
    private final String version;

    /** Reads the templates, *.json files anywhere under {@code folder}. */
    public DeviceDiscovery(Path folder, String version) throws IOException {
        this.version = version;
        try (Stream<Path> paths = Files.walk(folder)) {
            for (Path path : paths.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".json"))
                    .sorted().toList()) {
                templates.add(Files.readString(path, StandardCharsets.UTF_8));
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        logger.info("Loaded {} auto-discovery templates from {}", templates.size(), folder);
    }

    public boolean isEmpty() {
        return templates.isEmpty();
    }

    public static String deviceTopic(String deviceSN) {
        return "homeassistant/device/devireg_" + deviceSN + "/config";
    }

    public Device device(String deviceSN, int deviceNumber) {
        JsonObject components = new JsonObject();
        JsonObject device = null;
        List<String> legacyTopics = new ArrayList<>();
        // Sorted for a stable payload
        Map<String, JsonObject> sorted = new TreeMap<>();

        for (String template : templates) {
            try {
                String text = template.replace("${deviceSN}", deviceSN).replace("${deviceNumber}",
                        String.valueOf(deviceNumber));
                JsonObject parsed = JsonParser.parseString(text).getAsJsonObject();
                String topic = parsed.get("topic").getAsString();
                JsonObject config = parsed.getAsJsonObject("template");

                // homeassistant/<platform>/<id>/config
                String[] parts = topic.split("/");
                if (parts.length != 4 || !parts[0].equals("homeassistant") || !parts[3].equals("config")) {
                    throw new IllegalArgumentException("unexpected topic " + topic);
                }

                JsonElement entityDevice = config.remove("device");
                if (device == null && entityDevice != null) {
                    device = entityDevice.getAsJsonObject();
                }
                addAvailability(config, deviceSN);
                config.addProperty("platform", parts[1]);
                sorted.put(parts[2], config);
                legacyTopics.add(topic);
            } catch (RuntimeException e) {
                // A broken (custom) template only loses its entity
                logger.error("Skipping an invalid auto-discovery template: {}", e.toString());
            }
        }
        sorted.forEach(components::add);

        JsonObject payload = new JsonObject();
        payload.add("device", device != null ? device : defaultDevice(deviceSN));
        JsonObject origin = new JsonObject();
        origin.addProperty("name", "Devismart MQTT (patched)");
        origin.addProperty("sw_version", version);
        origin.addProperty("support_url", "https://github.com/julienma/ha-devireg-mqtt-addon");
        payload.add("origin", origin);
        payload.add("components", components);
        payload.addProperty("qos", 1);

        List<String> removedTopics = new ArrayList<>();
        for (String removed : REMOVED_ENTITY_TOPICS) {
            removedTopics.add(String.format(removed, deviceSN));
        }
        return new Device(deviceTopic(deviceSN), gson.toJson(payload), legacyTopics, removedTopics);
    }

    private static JsonObject defaultDevice(String deviceSN) {
        JsonObject device = new JsonObject();
        JsonArray identifiers = new JsonArray();
        identifiers.add(deviceSN);
        device.add("identifiers", identifiers);
        device.addProperty("manufacturer", "Danfoss");
        device.addProperty("name", "DeviReg " + deviceSN);
        device.addProperty("model", "DeviReg Smart Thermostat");
        return device;
    }

    /**
     * Makes the entity unavailable while the bridge is offline and, for read-only entities, while
     * the thermostat is disconnected. Entities taking commands (climate, setpoints, mode, switches)
     * stay available while it is disconnected: Home Assistant does not send actions to unavailable
     * entities, and the bridge postpones commands until the thermostat reconnects. Templates
     * defining their own availability are left alone.
     */
    static void addAvailability(JsonObject config, String deviceSN) {
        String deviceConnectedTopic = MqttBridge.stateTopic(deviceSN, CHANNEL_DEVICE_CONNECTED);
        if (config.has("availability_topic")
                && config.get("availability_topic").getAsString().equals(deviceConnectedTopic)) {
            // The climate template up to 0.5.4, possibly copied as a custom template
            config.remove("availability_topic");
            config.remove("payload_available");
            config.remove("payload_not_available");
        }
        // Including the abbreviated keys: Home Assistant rejects a config that has both
        // availability and availability_topic
        if (config.has("availability") || config.has("availability_topic") || config.has("avty")
                || config.has("avty_t")) {
            return;
        }

        JsonArray availability = new JsonArray();

        JsonObject bridge = new JsonObject();
        bridge.addProperty("topic", MqttBridge.STATUS_TOPIC);
        availability.add(bridge);

        String stateTopic = config.has("state_topic") ? config.get("state_topic").getAsString()
                : config.has("stat_t") ? config.get("stat_t").getAsString() : "";
        boolean connectionSensor = stateTopic.endsWith("/" + CHANNEL_DEVICE_CONNECTED)
                || stateTopic.endsWith("/" + CHANNEL_DEVICE_CONNECTED_STATUS);
        if (!connectionSensor && !acceptsCommands(config)) {
            JsonObject thermostat = new JsonObject();
            thermostat.addProperty("topic", deviceConnectedTopic);
            thermostat.addProperty("payload_available", "ON");
            thermostat.addProperty("payload_not_available", "OFF");
            availability.add(thermostat);
            config.addProperty("availability_mode", "all");
        }

        config.add("availability", availability);
    }

    private static boolean acceptsCommands(JsonObject config) {
        return config.keySet().stream().anyMatch(key -> key.endsWith("command_topic") || key.endsWith("cmd_t"));
    }
}
