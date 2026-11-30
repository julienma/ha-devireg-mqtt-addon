package io.homeassistant.devi.mqtt.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.homeassistant.binding.danfoss.internal.GridConnectionKeeper;
import io.homeassistant.binding.danfoss.internal.Thermostat;

/** The bridge: thermostats from devi_config.json, published to MQTT. */
public class ConsoleRunner {

    // Exit statuses, see the s6 finish script
    static final int EXIT_FATAL = 1;
    static final int EXIT_CREDENTIALS_REFUSED = 2;

    private static final Logger logger = LoggerFactory.getLogger(ConsoleRunner.class);

    public static void main(String[] args) {
        Thread.setDefaultUncaughtExceptionHandler(
                (thread, e) -> logger.error("Uncaught exception in thread {}", thread.getName(), e));
        try {
            run(args);
        } catch (Throwable e) {
            // Exit so that s6 restarts the bridge, instead of idling with the MQTT threads alive
            logger.error("Fatal error, exiting", e);
            System.exit(EXIT_FATAL);
        }
    }

    private static void run(String[] args) throws IOException {
        Map<String, String> params = parseParameters(args);
        if (params.containsKey("help")) {
            printHelp();
            return;
        }

        String version = System.getenv().getOrDefault("DEVISMART_VERSION", "dev");
        logger.info("Starting Devismart MQTT {}", version);

        Path templates = Path.of(params.getOrDefault("auto-discovery-templates", "auto-discovery-templates"));
        JsonObject mqttConfig = readJson(Path.of(params.getOrDefault("mqtt-config", "mqtt_config.json")));
        JsonObject deviConfig = readJson(Path.of(params.getOrDefault("devi-config", "devi_config.json")));
        long replayMinutes = parseReplayMinutes(params.getOrDefault("command-replay-minutes", "10"));

        GridConnectionKeeper.UpdatePrivateKey(deviConfig.get("privateKey").getAsString());

        Map<String, Thermostat> thermostats = new HashMap<>();
        MqttBridge mqtt = new MqttBridge(mqttConfig.get("host").getAsString(), mqttConfig.get("port").getAsString(),
                // Optional in the add-on options: absent once unset in the Configuration tab
                optionalString(mqttConfig, "user"), optionalString(mqttConfig, "password"), command -> {
                    Thermostat thermostat = thermostats.get(command.deviceId);
                    if (thermostat != null) {
                        thermostat.submit(command.sensorName, command.payload);
                    } else {
                        logger.warn("Command {}={} dropped: no thermostat {}", command.sensorName, command.payload,
                                command.deviceId);
                    }
                }, () -> System.exit(EXIT_CREDENTIALS_REFUSED));

        // Without templates, no discovery at all: a device without components would delete the
        // entities of each thermostat. The thermostats still run, and the discovery retained on the
        // broker stays
        DeviceDiscovery discovery = null;
        try {
            discovery = new DeviceDiscovery(templates, version);
            if (discovery.isEmpty()) {
                logger.error("No auto-discovery template in {}, the discovery is not published", templates);
                discovery = null;
            }
        } catch (IOException e) {
            logger.error("Failed to read the auto-discovery templates in {}, the discovery is not published: {}",
                    templates, e.toString());
        }
        int deviceNumber = 0;
        for (JsonElement room : deviConfig.getAsJsonArray("rooms")) {
            // A broken room entry must not take the other thermostats down
            try {
                String peerId = room.getAsJsonObject().get("devicePeerID").getAsString();
                String deviceSN = room.getAsJsonObject().get("serialNumber").getAsString();
                if (discovery != null) {
                    mqtt.addDevice(discovery.device(deviceSN, deviceNumber));
                }
                deviceNumber++;
                thermostats.put(deviceSN, new Thermostat(deviceSN, peerId, replayMinutes,
                        (channel, value) -> mqtt.publishState(deviceSN, channel, value)));
            } catch (RuntimeException e) {
                logger.error("Skipping room {}: {}", room, e.toString());
            }
        }

        // All thermostats are registered before commands can arrive
        mqtt.start();
        thermostats.forEach((deviceSN, thermostat) -> {
            try {
                thermostat.start();
            } catch (RuntimeException e) {
                logger.error("Failed to start thermostat {}: {}", deviceSN, e.toString());
            }
        });
    }

    private static JsonObject readJson(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    static String optionalString(JsonObject config, String key) {
        JsonElement value = config.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    static long parseReplayMinutes(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            logger.error("Invalid --command-replay-minutes {}, using 10", value);
            return 10;
        }
    }

    private static Map<String, String> parseParameters(String[] args) {
        Map<String, String> params = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--auto-discovery-templates":
                case "--mqtt-config":
                case "--devi-config":
                case "--command-replay-minutes":
                    if (i + 1 < args.length) {
                        params.put(arg.substring(2), args[++i]);
                    } else {
                        logger.error("Missing value for {}", arg);
                        params.put("help", "true");
                    }
                    break;
                case "--help":
                    params.put("help", "true");
                    break;
                default:
                    logger.error("Unknown parameter: {}", arg);
                    params.put("help", "true");
                    break;
            }
        }
        return params;
    }

    private static void printHelp() {
        System.out.println("Usage: java -jar ha-devi-mqtt.jar [options]");
        System.out.println("Options:");
        System.out.println("  --auto-discovery-templates <path>  Folder of the auto-discovery templates. Default: auto-discovery-templates");
        System.out.println("  --mqtt-config <path>               MQTT configuration file. Default: mqtt_config.json");
        System.out.println("  --devi-config <path>               Devi configuration file. Default: devi_config.json");
        System.out.println("  --command-replay-minutes <minutes> Max age of a command sent to a disconnected thermostat to be sent on reconnection, 0 to drop it. Default: 10");
        System.out.println("  --help                             Display this help message.");
    }
}
