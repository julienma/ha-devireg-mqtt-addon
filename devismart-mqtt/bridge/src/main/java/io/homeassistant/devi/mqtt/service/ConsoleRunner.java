package io.homeassistant.devi.mqtt.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.MalformedJsonException;
import io.homeassistant.binding.danfoss.internal.DanfossBindingConfig;
import io.homeassistant.binding.danfoss.internal.DeviRegHandler;
import org.apache.commons.text.StringSubstitutor;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.types.RefreshType;
import org.osgi.service.cm.ConfigurationAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static io.homeassistant.binding.danfoss.internal.DanfossBindingConstants.*;


public class ConsoleRunner {
    static class Template {
        String topic;
        Map<String, Object> template;
    }

    static {
        // We are in the process of development, so we want to see everything
        System.setProperty("org.slf4j.simplelogger.defaultlog", "info");
    }

    private final static Logger logger = LoggerFactory.getLogger(ConsoleRunner.class);

    private static CommandMediator commandMediator;

    public static void main(String[] args) {
        Thread.setDefaultUncaughtExceptionHandler(
                (thread, e) -> logger.error("Uncaught exception in thread {}", thread.getName(), e));
        try {
            Run(args);
        } catch (Throwable e) {
            // Exit so that entrypoint.sh restarts the bridge, instead of idling with the MQTT threads alive
            logger.error("Fatal error, exiting", e);
            System.exit(1);
        }
    }

    private static MQTTService mqttService;

    private static void Run(String[] args) throws Exception {
        // Parse the command-line arguments
        Map<String, String> params = parseParameters(args);

        // Check if the --help flag was present and print help if needed
        if (params.containsKey("help")) {
            printHelp();
            return;
        }

        logger.info("Starting exporter service");

        // Get file paths from the parsed parameters or use default values
        String autoDiscoveryTemplatesPath = params.getOrDefault("auto-discovery-templates", "auto-discovery-templates");
        String mqttConfigPath = params.getOrDefault("mqtt-config", "mqtt_config.json");
        String deviConfigPath = params.getOrDefault("devi-config", "devi_config.json");

        // Check if config files exist
        File mqttConfigFile = new File(mqttConfigPath);
        File deviConfigFile = new File(deviConfigPath);

        if (!mqttConfigFile.exists()) {
            logger.error("MQTT configuration file not found: " + mqttConfigPath);
            return;
        }

        if (!deviConfigFile.exists()) {
            logger.error("Devi configuration file not found: " + deviConfigPath);
            return;
        }

        Gson gson = new Gson();

        // Read MQTT configuration
        JsonObject mqttConfig = gson.fromJson(new JsonReader(new FileReader(mqttConfigFile)), JsonObject.class);
        String mqttHost = mqttConfig.get("host").getAsString();
        String mqttPort = mqttConfig.get("port").getAsString();
        // Optional in the add-on options: absent once unset in the Configuration tab
        String mqttUser = optionalString(mqttConfig, "user");
        String mqttPassword = optionalString(mqttConfig, "password");

        commandMediator = new CommandMediator(parseReplayMinutes(params.getOrDefault("command-replay-minutes", "10")));
        mqttService = new MQTTService(mqttHost, mqttPort, mqttUser, mqttPassword);
        mqttService.registerMediator(commandMediator);
        mqttService.start();

        // Read Devi configuration
        JsonObject deviConfig = gson.fromJson(new JsonReader(new FileReader(deviConfigFile)), JsonObject.class);
        String userName = deviConfig.get("userName").getAsString();
        String privateKey = deviConfig.get("privateKey").getAsString();

        int deviceNumber = 0;

        for (JsonElement room : deviConfig.getAsJsonArray("rooms")) {
            // A broken room entry must not take the other thermostats down
            try {
                String devicePeerID = room.getAsJsonObject().get("devicePeerID").getAsString();
                String deviceSN = room.getAsJsonObject().get("serialNumber").getAsString();

                Map<String, String> valuesMap = new HashMap<>();
                valuesMap.put("deviceSN", deviceSN);
                valuesMap.put("deviceNumber", String.valueOf(deviceNumber++));

                // Unreadable templates only lose the entities: the thermostat still takes commands
                try {
                    readAndProcessTemplates(autoDiscoveryTemplatesPath, valuesMap);
                } catch (IOException | UncheckedIOException e) {
                    logger.error("Failed to read the auto-discovery templates in {}: {}", autoDiscoveryTemplatesPath,
                            e.toString());
                }

                HandleThermostat(devicePeerID, userName, privateKey, deviceSN);
            } catch (RuntimeException e) {
                logger.error("Skipping room {} of {}: {}", room, deviConfigPath, e.toString());
            }
        }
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
            switch (args[i]) {
                case "--auto-discovery-templates":
                    if (i + 1 < args.length) {
                        params.put("auto-discovery-templates", args[++i]);
                    } else {
                        logger.error("Missing value for --auto-discovery-templates");
                        params.put("help", "true");
                    }
                    break;
                case "--mqtt-config":
                    if (i + 1 < args.length) {
                        params.put("mqtt-config", args[++i]);
                    } else {
                        logger.error("Missing value for --mqtt-config");
                        params.put("help", "true");
                    }
                    break;
                case "--devi-config":
                    if (i + 1 < args.length) {
                        params.put("devi-config", args[++i]);
                    } else {
                        logger.error("Missing value for --devi-config");
                        params.put("help", "true");
                    }
                    break;
                case "--command-replay-minutes":
                    if (i + 1 < args.length) {
                        params.put("command-replay-minutes", args[++i]);
                    } else {
                        logger.error("Missing value for --command-replay-minutes");
                        params.put("help", "true");
                    }
                    break;
                case "--help":
                    params.put("help", "true");
                    break;
                default:
                    logger.error("Unknown parameter: " + args[i]);
                    params.put("help", "true");
                    break;
            }
        }

        return params;
    }

    private static void printHelp() {
        System.out.println("Usage: java -jar YourApp.jar [options]");
        System.out.println("Options:");
        System.out.println("  --auto-discovery-templates <path>  Path to the auto-discovery templates. Default: auto-discovery-templates");
        System.out.println("  --mqtt-config <path>               Path to the MQTT configuration file. Default: mqtt_config.json");
        System.out.println("  --devi-config <path>               Path to the Devi configuration file. Default: devi_config.json");
        System.out.println("  --command-replay-minutes <minutes>  Max age of a command sent to a disconnected thermostat to be replayed on reconnection, 0 to drop it. Default: 10");
        System.out.println("  --help                             Display this help message.");
    }

    private static final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    public static void readAndProcessTemplates(String folderPath, Map<String, String> valuesMap) throws IOException {
        try (Stream<Path> paths = Files.walk(Paths.get(folderPath))) {

            paths.filter(Files::isRegularFile)
                    .filter(filePath -> filePath.toString().endsWith(".json"))
                    .forEach(filePath -> {
                try {

                    logger.info(filePath.toString());

                    String content = new String(Files.readAllBytes(filePath));
                    Template template = gson.fromJson(content, Template.class);

                    String topic = StringSubstitutor.replace(template.topic, valuesMap);
                    JsonObject config = JsonParser
                            .parseString(StringSubstitutor.replace(gson.toJson(template.template), valuesMap))
                            .getAsJsonObject();
                    addAvailability(config, valuesMap.get("deviceSN"));
                    String payload = gson.toJson(config);

                    mqttService.SendDiscoveryMessage(topic, payload);

                } catch (IOException | RuntimeException e) {
                    // A malformed (custom) template only loses its entity, not the whole bridge
                    logger.error("Skipping auto-discovery template {}: {}", filePath, e.toString());
                }
            });
        }
    }

    /**
     * Makes the entity unavailable while the bridge is offline and, except for the connection
     * sensors themselves, while the thermostat is disconnected. Templates defining their own
     * availability are left alone.
     */
    static void addAvailability(JsonObject config, String deviceSN) {
        String deviceConnectedTopic = MQTTService.stateTopic(deviceSN, CHANNEL_DEVICE_CONNECTED);
        if (config.has("availability_topic")
                && config.get("availability_topic").getAsString().equals(deviceConnectedTopic)) {
            // The climate template up to 0.5.4, possibly copied as a custom template: replaced by
            // the availability below, which also follows the bridge
            config.remove("availability_topic");
            config.remove("payload_available");
            config.remove("payload_not_available");
        }
        // Including the abbreviated keys of MQTT discovery: Home Assistant rejects a config that
        // has both availability and availability_topic
        if (config.has("availability") || config.has("availability_topic") || config.has("avty")
                || config.has("avty_t")) {
            return;
        }

        JsonArray availability = new JsonArray();

        JsonObject bridge = new JsonObject();
        bridge.addProperty("topic", MQTTService.STATUS_TOPIC);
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

    /**
     * Entities taking commands (climate, setpoints, mode, switches) stay available while their
     * thermostat is disconnected: Home Assistant does not send actions to unavailable entities, and
     * CommandMediator postpones commands for a disconnected thermostat until it reconnects.
     */
    private static boolean acceptsCommands(JsonObject config) {
        return config.keySet().stream().anyMatch(key -> key.endsWith("command_topic") || key.endsWith("cmd_t"));
    }

    private static void HandleThermostat(String devicePeerID, String userName, String privateKey, String deviceSN) {

        // Creating a configuration map
        Map<String, Object> configMap = new HashMap<>();
        configMap.put("privateKey", privateKey);
        configMap.put("peerId", devicePeerID);
        configMap.put("userName", userName);

        // Assuming ConfigurationAdmin instance is available
        ConfigurationAdmin configAdmin = new MockConfigurationAdmin();

        // Calling the update method
        DanfossBindingConfig.update(configMap, configAdmin);

        DeviRegHandler deviRegHandler = new DeviRegHandler(new MockThing(devicePeerID));

        commandMediator.addDeviRegHandler(deviceSN, deviRegHandler);

        MockThingCallback reportingCallback = new MockThingCallback((key, value) -> {
			// Fix HomeAssistant restart bug
			// Retain basic climate channels
			boolean setRetain = key.equals(CHANNEL_DEVICE_CONNECTED) || key.equals(CHANNEL_TARGET_TEMP) || key.equals(CHANNEL_CONTROL_MODE) || key.equals(CHANNEL_HEATING_STATE)
					// Only published on change (see DelayedOffSwitch)
					|| key.equals(CHANNEL_MDG_CONNECTED_TO_CLOUD);
            mqttService.SendSensorData(deviceSN, key, value, setRetain);
        });

        deviRegHandler.setCallback(reportingCallback);

        deviRegHandler.initialize();

        try {
            Thread.sleep(5000);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }

        /*
        ChannelUID comfort_temp_uid = new ChannelUID(new ThingUID("cmd", "danfoss","devismart"),  CHANNEL_SETPOINT_COMFORT);
        deviRegHandler.handleCommand(comfort_temp_uid, new DecimalType(13.5));

        ChannelUID manual_temp_uid = new ChannelUID(new ThingUID("cmd", "danfoss","devismart"),  CHANNEL_SETPOINT_MANUAL);
        deviRegHandler.handleCommand(manual_temp_uid, new DecimalType(6.0));

        ChannelUID economy_temp_uid = new ChannelUID(new ThingUID("cmd", "danfoss","devismart"),  CHANNEL_SETPOINT_ECONOMY);
        deviRegHandler.handleCommand(economy_temp_uid, new DecimalType(8.0));

        ChannelUID away_temp_uid = new ChannelUID(new ThingUID("cmd", "danfoss","devismart"),  CHANNEL_SETPOINT_AWAY);
        deviRegHandler.handleCommand(away_temp_uid, new DecimalType(10.0));
         */



        // Requesting refresh, thermostat will respond latest value
        ChannelUID refreshUptime = new ChannelUID(new ThingUID("cmd", "danfoss", "devismart"), CHANNEL_ON_TIME_TOTAL);
        deviRegHandler.handleCommand(refreshUptime, RefreshType.REFRESH);

        //ChannelUID brightness_uid = new ChannelUID(new ThingUID("cmd", "danfoss", "devismart"), CHANNEL_BRIGHTNESS);
        //deviRegHandler.handleCommand(brightness_uid, new PercentType(50));

    }
}




