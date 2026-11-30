package io.homeassistant.devi.mqtt.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.moquette.broker.Server;
import io.moquette.broker.config.MemoryConfig;

/** MqttBridge against an in-process broker. */
@Timeout(60)
class MqttBridgeTest {

    private static final long TIMEOUT_S = 20;
    private static final String LEGACY_TOPIC = "homeassistant/sensor/123_temperature_room/config";
    private static final String REMOVED_TOPIC = "homeassistant/binary_sensor/123_binary_sensor_cloud_connected/config";
    private static final DeviceDiscovery.Device DEVICE = new DeviceDiscovery.Device(
            "homeassistant/device/devireg_123/config", "{\"components\":{}}", List.of(LEGACY_TOPIC),
            List.of(REMOVED_TOPIC));

    @TempDir
    Path brokerData;

    private int port;
    private Server broker;
    private final List<MqttClient> clients = new CopyOnWriteArrayList<>();
    private final List<MqttBridge> bridges = new CopyOnWriteArrayList<>();
    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private final List<InputCommand> commands = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void quickMigration() {
        MqttBridge.migrationStepMs = 100;
    }

    @BeforeEach
    void setUp() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        startBroker(true);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (MqttBridge bridge : bridges) {
            bridge.close();
        }
        for (MqttClient client : clients) {
            // Timeouts of 0 would wait forever
            client.disconnectForcibly(500, 500);
            client.close(true);
        }
        broker.stopServer();
    }

    private void startBroker(boolean anonymous) throws IOException {
        Properties properties = new Properties();
        if (!anonymous) {
            // Only "someone" with password "right" (SHA-256)
            Path passwords = brokerData.resolve("passwords");
            Files.writeString(passwords,
                    "someone:" + HexFormat.of().formatHex(sha256("right")) + "\n");
            properties.setProperty("password_file", passwords.toString());
        }
        properties.setProperty("host", "127.0.0.1");
        properties.setProperty("port", String.valueOf(port));
        properties.setProperty("allow_anonymous", String.valueOf(anonymous));
        properties.setProperty("persistence_enabled", "false");
        properties.setProperty("data_path", brokerData.toString());
        properties.setProperty("telemetry_enabled", "false");
        broker = new Server();
        broker.startServer(new MemoryConfig(properties));
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Records "topic=payload" for everything under {@code filter}, across broker restarts. */
    private MqttClient observe(String filter) throws Exception {
        MqttClient client = new MqttClient("tcp://127.0.0.1:" + port, MqttClient.generateClientId(),
                new MemoryPersistence());
        client.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                if (reconnect) {
                    // The restarted broker forgot the subscription
                    new Thread(() -> {
                        try {
                            client.subscribe(filter, 1);
                        } catch (MqttException e) {
                            throw new RuntimeException(e);
                        }
                    }).start();
                }
            }

            @Override
            public void connectionLost(Throwable cause) {
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                received.add(topic + "=" + message);
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
            }
        });
        MqttConnectOptions options = new MqttConnectOptions();
        options.setAutomaticReconnect(true);
        client.connect(options);
        client.subscribe(filter, 1);
        clients.add(client);
        return client;
    }

    private MqttBridge bridge(String user, String password, Runnable credentialsRefused) {
        MqttBridge bridge = new MqttBridge("127.0.0.1", String.valueOf(port), user, password, commands::add,
                credentialsRefused, () -> fail("fatal error"));
        bridges.add(bridge);
        return bridge;
    }

    private MqttBridge startBridge() throws Exception {
        MqttBridge bridge = bridge("", "", () -> fail("credentials refused"));
        bridge.addDevice(DEVICE);
        bridge.start();
        bridge.awaitReady(TIMEOUT_S, TimeUnit.SECONDS);
        return bridge;
    }

    private void expect(String message) throws InterruptedException {
        String next;
        do {
            next = received.poll(TIMEOUT_S, TimeUnit.SECONDS);
            assertNotNull(next, "timed out waiting for " + message);
        } while (!next.equals(message));
    }

    private void publish(String topic, String payload, boolean retained) throws Exception {
        MqttClient client = clients.isEmpty() ? observe("unused/#") : clients.get(0);
        MqttMessage message = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
        message.setQos(1);
        message.setRetained(retained);
        client.publish(topic, message);
    }

    private void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT_S * 1000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
    }

    @Test
    void announcesItselfOnlineAndPublishesTheDiscovery() throws Exception {
        observe("#");
        startBridge();

        expect("devi/bridge/status=online");
        expect(DEVICE.topic() + "=" + DEVICE.payload());
    }

    @Test
    void statesAreRetained() throws Exception {
        MqttBridge bridge = startBridge();
        bridge.publishState("123", "temperature_room", "21.5");
        Thread.sleep(500);

        observe("devi/state/#"); // Subscribed afterwards: gets the retained value

        expect("devi/state/123/temperature_room=21.5");
    }

    @Test
    void onlyTheLastValueOfATopicIsNeeded() throws Exception {
        observe("devi/state/#");
        MqttBridge bridge = startBridge();

        for (int i = 0; i < 100; i++) {
            bridge.publishState("123", "temperature_room", String.valueOf(i));
        }

        expect("devi/state/123/temperature_room=99");
    }

    @Test
    void sendsWhatChangedWhileTheBrokerWasDown() throws Exception {
        observe("devi/state/#");
        MqttBridge bridge = startBridge();

        broker.stopServer();
        Thread.sleep(500);
        bridge.publishState("123", "binary_sensor_device_connected", "OFF");
        startBroker(true);

        expect("devi/state/123/binary_sensor_device_connected=OFF");
    }

    @Test
    void migratesTheLegacyDiscovery() throws Exception {
        publish(LEGACY_TOPIC, "{\"name\":\"old\"}", true);
        publish(REMOVED_TOPIC, "{\"name\":\"removed\"}", true);
        Thread.sleep(300);
        observe("homeassistant/#");
        Thread.sleep(300);
        received.clear(); // The retained configs delivered on subscription

        startBridge();

        expect(LEGACY_TOPIC + "={\"migrate_discovery\": true}");
        expect(DEVICE.topic() + "=" + DEVICE.payload());
        String cleared = received.poll(TIMEOUT_S, TimeUnit.SECONDS) + " " + received.poll(TIMEOUT_S, TimeUnit.SECONDS);
        assertTrue(cleared.contains(LEGACY_TOPIC + "="), cleared);
        assertTrue(cleared.contains(REMOVED_TOPIC + "="), cleared);
        assertFalse(cleared.contains("migrate"), cleared);
    }

    @Test
    void forwardsCommands() throws Exception {
        observe("devi/bridge/#");
        startBridge();
        expect("devi/bridge/status=online");

        publish("devi/command/123/set_temperature_target", "21", false);

        waitFor(() -> !commands.isEmpty());
        assertEquals(1, commands.size());
        assertEquals("123", commands.get(0).deviceId);
        assertEquals("set_temperature_target", commands.get(0).sensorName);
        assertEquals("21", commands.get(0).payload);
    }

    @Test
    void ignoresRetainedCommands() throws Exception {
        // Moquette delivers retained messages without the retain flag, unlike Mosquitto (and the
        // MQTT spec): call the callback directly
        MqttBridge bridge = bridge("", "", () -> {
        });
        MqttMessage retained = new MqttMessage("5".getBytes(StandardCharsets.UTF_8));
        retained.setRetained(true);
        MqttMessage live = new MqttMessage("21".getBytes(StandardCharsets.UTF_8));

        bridge.new Callback().messageArrived("devi/command/123/set_temperature_target", retained);
        bridge.new Callback().messageArrived("devi/command/123/set_temperature_target", live);

        assertEquals(1, commands.size());
        assertEquals("21", commands.get(0).payload);
    }

    @Test
    void reportsRefusedCredentials() throws Exception {
        broker.stopServer();
        startBroker(false);
        CountDownLatch refused = new CountDownLatch(1);

        bridge("someone", "wrong", refused::countDown).start();

        assertTrue(refused.await(TIMEOUT_S, TimeUnit.SECONDS));
    }

    @Test
    void removesThermostatsNoLongerConfigured() throws Exception {
        DeviceDiscovery.Device gone = new DeviceDiscovery.Device("homeassistant/device/devireg_999/config", "{}",
                List.of("homeassistant/sensor/999_temperature_room/config"), List.of());
        publish(gone.topic(), "{\"components\":{}}", true);
        publish(gone.legacyTopics().get(0), "{\"name\":\"old\"}", true);
        publish("devi/state/999/binary_sensor_device_connected", "ON", true);
        publish("devi/state/999/temperature_room", "20.5", true);
        publish("devi/state/123/binary_sensor_device_connected", "ON", true);
        Thread.sleep(300);
        observe("#");
        Thread.sleep(300);
        received.clear();

        MqttBridge bridge = bridge("", "", () -> fail("credentials refused"));
        bridge.addDevice(DEVICE);
        bridge.removeOtherThermostats(java.util.Set.of("123"), sn -> gone);
        bridge.start();
        bridge.awaitReady(TIMEOUT_S, TimeUnit.SECONDS);

        List<String> cleared = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String next;
            do {
                next = received.poll(TIMEOUT_S, TimeUnit.SECONDS);
                assertNotNull(next, "cleared so far: " + cleared);
            } while (!next.endsWith("="));
            cleared.add(next);
        }
        assertTrue(cleared.containsAll(List.of(gone.topic() + "=", gone.legacyTopics().get(0) + "=",
                "devi/state/999/binary_sensor_device_connected=", "devi/state/999/temperature_room=")), cleared.toString());
        assertTrue(bridge.isHousekept());
    }

    @Test
    void republishesTheDiscoveryWhenHomeAssistantStarts() throws Exception {
        observe("homeassistant/device/#");
        startBridge();
        expect(DEVICE.topic() + "=" + DEVICE.payload());

        publish("homeassistant/status", "online", false);

        expect(DEVICE.topic() + "=" + DEVICE.payload());
    }
}
