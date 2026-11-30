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
import java.util.Set;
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
            "homeassistant/binary_sensor/%s_binary_sensor_cloud_connected/config",
            // Its last state, retained since 0.5.4
            "devi/state/%s/binary_sensor_cloud_connected" };

    // Home Assistant rejects the whole device if one component has an unknown platform
    private static final Set<String> PLATFORMS = Set.of("binary_sensor", "button", "climate", "number", "select",
            "sensor", "switch", "text");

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

        List<String> removedTopics = new ArrayList<>();
        for (String removed : REMOVED_ENTITY_TOPICS) {
            removedTopics.add(String.format(removed, deviceSN));
        }

        for (String template : templates) {
            try {
                String text = template.replace("${deviceSN}", deviceSN).replace("${deviceNumber}",
                        String.valueOf(deviceNumber));
                JsonObject parsed = JsonParser.parseString(text).getAsJsonObject();
                String topic = parsed.get("topic").getAsString();
                JsonObject config = parsed.getAsJsonObject("template");

                // homeassistant/<platform>/<id>/config
                String[] parts = topic.split("/");
                if (parts.length != 4 || !parts[0].equals("homeassistant") || !parts[3].equals("config")
                        || parts[2].isEmpty() || parts[2].contains("+") || parts[2].contains("#")) {
                    throw new IllegalArgumentException("unexpected topic " + topic);
                }
                if (removedTopics.contains(topic)) {
                    continue; // Removed entity, still in an old custom template
                }
                if (!PLATFORMS.contains(parts[1])) {
                    throw new IllegalArgumentException("unsupported platform " + parts[1]);
                }
                JsonElement uniqueId = config.get("unique_id");
                if (uniqueId == null || !uniqueId.isJsonPrimitive() || uniqueId.getAsString().isEmpty()) {
                    // Required by Home Assistant in a device discovery
                    throw new IllegalArgumentException("no unique_id");
                }
                if (sorted.containsKey(parts[2])) {
                    throw new IllegalArgumentException("duplicate id " + parts[2]);
                }

                JsonElement entityDevice = config.remove("device");
                if (entityDevice != null && !entityDevice.isJsonObject()) {
                    throw new IllegalArgumentException("device is not an object");
                }
                if (device == null && entityDevice != null) {
                    device = entityDevice.getAsJsonObject();
                }
                // Home Assistant expects <domain>.<object id>; without the domain it falls back to
                // "unnamed_device"
                JsonElement defaultEntityId = config.get("default_entity_id");
                if (defaultEntityId != null && defaultEntityId.isJsonPrimitive()
                        && !defaultEntityId.getAsString().contains(".")) {
                    config.addProperty("default_entity_id", parts[1] + "." + defaultEntityId.getAsString());
                }
                addAvailability(config, deviceSN);
                config.addProperty("platform", parts[1]);
                sorted.put(parts[2], config);
                legacyTopics.add(topic);
            } catch (RuntimeException e) {
                // An invalid (custom) template only loses its entity: Home Assistant would reject the
                // whole device. Its single-entity config, if any, is left alone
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
