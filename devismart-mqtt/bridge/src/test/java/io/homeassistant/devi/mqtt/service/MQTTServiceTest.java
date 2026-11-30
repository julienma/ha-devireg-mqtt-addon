package io.homeassistant.devi.mqtt.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.moquette.broker.Server;
import io.moquette.broker.config.MemoryConfig;

/** MQTTService against an in-process broker. */
@Timeout(60)
class MQTTServiceTest {

    private static final long TIMEOUT_S = 20;

    @TempDir
    Path brokerData;

    private int port;
    private Server broker;
    private MqttClient observer;
    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private final List<InputCommand> commands = new CopyOnWriteArrayList<>();
    private final List<MQTTService> services = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        startBroker();
    }

    @AfterEach
    void tearDown() throws Exception {
        for (MQTTService service : services) {
            service.close();
        }
        if (observer != null) {
            // Timeouts of 0 would wait forever
            observer.disconnectForcibly(500, 500);
            observer.close(true);
        }
        broker.stopServer();
    }

    private void startBroker() throws IOException {
        Properties properties = new Properties();
        properties.setProperty("host", "127.0.0.1");
        properties.setProperty("port", String.valueOf(port));
        properties.setProperty("allow_anonymous", "true");
        properties.setProperty("persistence_enabled", "false");
        properties.setProperty("data_path", brokerData.toString());
        properties.setProperty("telemetry_enabled", "false");
        broker = new Server();
        broker.startServer(new MemoryConfig(properties));
    }

    /** Records "topic=payload" for everything published under devi/, across broker restarts. */
    private void observe() throws Exception {
        observer = new MqttClient("tcp://127.0.0.1:" + port, "observer", new MemoryPersistence());
        observer.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                if (reconnect) {
                    // The restarted broker forgot the subscription
                    new Thread(() -> {
                        try {
                            observer.subscribe("devi/#", 1);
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
        observer.connect(options);
        observer.subscribe("devi/#", 1);
    }

    private MQTTService startService() {
        MQTTService service = new MQTTService("127.0.0.1", String.valueOf(port), "", "");
        service.registerMediator((sender, command) -> commands.add(command));
        service.start();
        services.add(service);
        return service;
    }

    private void expect(String message) throws InterruptedException {
        String next;
        do {
            next = received.poll(TIMEOUT_S, TimeUnit.SECONDS);
            assertNotNull(next, "timed out waiting for " + message);
        } while (!next.equals(message));
    }

    private void publish(String topic, String payload, boolean retained) throws Exception {
        MqttMessage message = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
        message.setQos(1);
        message.setRetained(retained);
        observer.publish(topic, message);
    }

    @Test
    void announcesItselfOnline() throws Exception {
        observe();
        startService();

        expect("devi/bridge/status=online");
    }

    @Test
    void publishesStates() throws Exception {
        observe();
        MQTTService service = startService();
        expect("devi/bridge/status=online");

        service.SendSensorData("123", "temperature_room", "21.5", false);

        expect("devi/state/123/temperature_room=21.5");
    }

    @Test
    void republishesWhenHomeAssistantStarts() throws Exception {
        observe();
        MQTTService service = startService();
        expect("devi/bridge/status=online");
        service.SendSensorData("123", "temperature_room", "21.5", false);
        expect("devi/state/123/temperature_room=21.5");

        publish("homeassistant/status", "online", false);

        expect("devi/state/123/temperature_room=21.5");
    }

    @Test
    void sendsWhatWasPublishedWhileTheBrokerWasDown() throws Exception {
        observe();
        MQTTService service = startService();
        expect("devi/bridge/status=online");

        broker.stopServer();
        Thread.sleep(500);
        service.SendSensorData("123", "binary_sensor_cloud_connected", "OFF", true);
        startBroker();

        expect("devi/state/123/binary_sensor_cloud_connected=OFF");
    }

    @Test
    void forwardsCommands() throws Exception {
        observe();
        startService();
        expect("devi/bridge/status=online");

        publish("devi/command/123/set_temperature_target", "21", false);

        long deadline = System.currentTimeMillis() + TIMEOUT_S * 1000;
        while (commands.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(1, commands.size());
        assertEquals("123", commands.get(0).deviceId);
        assertEquals("set_temperature_target", commands.get(0).sensorName);
        assertEquals("21", commands.get(0).payload);
    }

    @Test
    void ignoresRetainedCommands() throws Exception {
        // Moquette delivers retained messages without the retain flag, unlike Mosquitto (and the
        // MQTT spec): call the callback directly
        MQTTService service = new MQTTService("127.0.0.1", String.valueOf(port), "", "");
        service.registerMediator((sender, command) -> commands.add(command));
        MqttMessage retained = new MqttMessage("5".getBytes(StandardCharsets.UTF_8));
        retained.setRetained(true);
        MqttMessage live = new MqttMessage("21".getBytes(StandardCharsets.UTF_8));

        service.new MqttCallbackWithCommand().messageArrived("devi/command/123/set_temperature_target", retained);
        service.new MqttCallbackWithCommand().messageArrived("devi/command/123/set_temperature_target", live);

        assertEquals(1, commands.size());
        assertEquals("21", commands.get(0).payload);
    }
}
