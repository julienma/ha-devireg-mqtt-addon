package io.homeassistant.devi.mqtt.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MQTTService {

    /** Bridge availability: "online" while connected, "offline" (Last Will) once the bridge is gone. */
    public static final String STATUS_TOPIC = "devi/bridge/status";
    private static final String STATUS_ONLINE = "online";
    private static final String STATUS_OFFLINE = "offline";

    /** Home Assistant's birth message: "online" each time Home Assistant starts. */
    private static final String HA_STATUS_TOPIC = "homeassistant/status";

    // Home Assistant sets up discovered entities asynchronously: a non-retained state sent right
    // after the discovery message would reach the broker before the entity subscribed to it
    private static final long STATES_AFTER_DISCOVERY_DELAY_MS = 5_000;

    private static final long SUBSCRIBE_RETRY_MS = 5_000;

    private static final Logger logger = LoggerFactory.getLogger(MQTTService.class);

    private String broker;
    private String commandsTopic = "devi/command/#"; // Subscribing topic
    private String username;
    private String password;
    private volatile Mediator inputCommandMediator;
    private MqttClient client;
    private static final String STATE_TOPIC_FORMAT = "devi/state/%s/%s";

    private MqttConnectOptions options;

    private record Message(String payload, boolean retained) {
    }

    // Last message per topic, republished after a broker reconnection (non-retained states and
    // anything sent while disconnected would be lost otherwise) and when Home Assistant restarts.
    // Guarded by "this", like every publish, so a republish never overwrites a newer state
    private final Map<String, Message> discoveryMessages = new LinkedHashMap<>();
    private final Map<String, Message> stateMessages = new LinkedHashMap<>();

    // Subscribing and republishing block: they run here, not on Paho's callback thread
    private final ExecutorService connectionTasks = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "mqtt-connection-tasks");
        thread.setDaemon(true);
        return thread;
    });

    private final Thread shutdownHook = new Thread(this::stop, "mqtt-shutdown");

    // Set once "offline" is announced: a late onConnected() must not overwrite it with "online"
    // (guarded by "this")
    private boolean stopping;

    public MQTTService(String broker, String port, String username, String password) {
        this.broker = "tcp://" + broker + ":" + port;
        this.username = username;
        this.password = password;
    }

    /** Call before {@link #start()}, commands arrive as soon as the client is connected. */
    public void registerMediator(Mediator inputCommandMediator) {
        this.inputCommandMediator = inputCommandMediator;
    }

    public void start() {
        try {
            client = new MqttClient(broker, MqttClient.generateClientId(), new MemoryPersistence());
            // Publishes run under the lock of this object: never wait forever for a broker that
            // stopped answering (half-open connection, until the keepalive notices)
            client.setTimeToWait(10_000);
            options = new MqttConnectOptions();
            options.setCleanSession(true);
            // No credentials: anonymous connection rather than an empty user name
            if (username != null && !username.isEmpty()) {
                options.setUserName(username);
            }
            if (password != null && !password.isEmpty()) {
                options.setPassword(password.toCharArray());
            }
            // Paho reconnects by itself after a connection loss (1 s to 2 min backoff);
            // the subscription is renewed in connectComplete() since the session is clean
            options.setAutomaticReconnect(true);
            // Thermostat threads publish concurrently, the default limit of 10 in-flight
            // QoS 1 messages makes publish() fail with "Too many publishes in progress"
            options.setMaxInflight(100);
            // A connection the broker stopped answering is noticed after about two keepalives:
            // ~1 min instead of ~2 min with the default 60 s, while tolerating a busy host
            options.setKeepAliveInterval(30);
            // Same as the client's time to wait (10 s): a slower connect then fails cleanly instead of
            // the next attempt hitting "connect already in progress"
            options.setConnectionTimeout(10);
            // Published by the broker if the bridge disappears without disconnecting
            options.setWill(STATUS_TOPIC, STATUS_OFFLINE.getBytes(StandardCharsets.UTF_8), 1, true);

            client.setCallback(new MqttCallbackWithCommand());

            // Initial connection (automatic reconnect only applies once connected)
            connect();

            Runtime.getRuntime().addShutdownHook(shutdownHook);

        } catch (MqttException e) {
            // Let ConsoleRunner exit (and entrypoint.sh restart it) rather than run without MQTT
            throw new IllegalStateException("Failed to create the MQTT client for " + broker, e);
        }
    }

    public void SendSensorData(String sensorId, String sensorName, String sensorValue, boolean setRetain) {
        publish(stateMessages, stateTopic(sensorId, sensorName), sensorValue, setRetain);
    }

    /** Topic SendSensorData() publishes {@code sensorName} of {@code sensorId} to. */
    public static String stateTopic(String sensorId, String sensorName) {
        return String.format(STATE_TOPIC_FORMAT, sensorId, sensorName);
    }

    public void SendDiscoveryMessage(String topic, String payload) {
        publish(discoveryMessages, topic, payload, true);
    }

    private synchronized void publish(Map<String, Message> cache, String topic, String payload, boolean retained) {
        cache.put(topic, new Message(payload, retained));
        send(topic, payload, retained);
    }

    // Caller holds the lock of this object
    private void send(String topic, String payload, boolean retained) {
        if (client == null || !client.isConnected()) {
            return; // Republished from the cache once reconnected
        }
        try {
            MqttMessage message = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
            message.setQos(1);
            message.setRetained(retained);

            client.publish(topic, message);
            logger.debug("Message published to topic {}: {}", topic, payload);
        } catch (MqttException e) {
            logger.warn("Failed to publish to topic {}: {}", topic, e.toString());
        }
    }

    private synchronized List<String> topics(Map<String, Message> cache) {
        return new ArrayList<>(cache.keySet());
    }

    private synchronized void republish(Map<String, Message> cache, String topic) {
        Message message = cache.get(topic);
        if (message != null) {
            send(topic, message.payload(), message.retained());
        }
    }

    private void republishAll() {
        // Discovery first: Home Assistant drops states of entities it does not know yet
        List<String> discoveryTopics = topics(discoveryMessages);
        for (String topic : discoveryTopics) {
            republish(discoveryMessages, topic);
        }
        if (!discoveryTopics.isEmpty()) {
            try {
                Thread.sleep(STATES_AFTER_DISCOVERY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // close(): shutting down
                return;
            }
        }
        List<String> stateTopics = topics(stateMessages);
        for (String topic : stateTopics) {
            republish(stateMessages, topic);
        }
        if (!discoveryTopics.isEmpty() || !stateTopics.isEmpty()) {
            logger.info("Republished {} discovery and {} state messages", discoveryTopics.size(), stateTopics.size());
        }
    }

    private void connect() {
        while (!client.isConnected()) {
            try {
                client.connect(options);
            } catch (MqttException e) {
                int reason = e.getReasonCode();
                if (reason == MqttException.REASON_CODE_FAILED_AUTHENTICATION
                        || reason == MqttException.REASON_CODE_NOT_AUTHORIZED) {
                    // Exit instead: entrypoint.sh then fetches the credentials provided by Home
                    // Assistant again (they change when the Mosquitto add-on is reinstalled)
                    throw new IllegalStateException("Broker " + broker + " refused the credentials", e);
                }
                logger.warn("Connection to broker {} failed: {}, retrying in 5 s", broker, e.toString());
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void onConnected() {
        // Without the subscription the bridge would announce "online" but ignore every command
        while (!subscribe()) {
            synchronized (this) {
                if (stopping) {
                    return;
                }
            }
            if (!client.isConnected()) {
                return; // connectComplete() runs this again once reconnected
            }
            try {
                Thread.sleep(SUBSCRIBE_RETRY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // close(): shutting down
                return;
            }
        }
        synchronized (this) {
            if (stopping) {
                return;
            }
            send(STATUS_TOPIC, STATUS_ONLINE, true);
        }
        republishAll();
    }

    private boolean subscribe() {
        try {
            client.subscribe(new String[] { commandsTopic, HA_STATUS_TOPIC }, new int[] { 1, 1 });
            logger.info("Subscribed to {} and {}", commandsTopic, HA_STATUS_TOPIC);
            return true;
        } catch (MqttException e) {
            logger.warn("Failed to subscribe to {}: {}, retrying in {} s", commandsTopic, e.toString(),
                    SUBSCRIBE_RETRY_MS / 1000);
            return false;
        }
    }

    private void stop() {
        try {
            synchronized (this) {
                stopping = true;
                send(STATUS_TOPIC, STATUS_OFFLINE, true);
            }
            if (client != null && client.isConnected()) {
                client.disconnect(2000);
            }
        } catch (MqttException e) {
            logger.debug("Disconnect failed: {}", e.toString());
        }
    }

    /** Announces "offline", disconnects and releases the client (the add-on never calls it, tests do). */
    void close() throws MqttException {
        Runtime.getRuntime().removeShutdownHook(shutdownHook);
        stop();
        connectionTasks.shutdownNow();
        client.close(true);
    }

    public class MqttCallbackWithCommand implements MqttCallbackExtended {
        @Override
        public void connectComplete(boolean reconnect, String serverURI) {
            logger.info(reconnect ? "Reconnected to broker" : "Connected to broker");
            connectionTasks.execute(MQTTService.this::onConnected);
        }

        @Override
        public void connectionLost(Throwable cause) {
            logger.warn("Connection to broker lost ({}), reconnecting...", cause.toString());
        }

        @Override
        public void messageArrived(String topic, MqttMessage message) {
            String payload = new String(message.getPayload(), StandardCharsets.UTF_8);

            if (topic.equals(HA_STATUS_TOPIC)) {
                // A retained "online" comes with the subscription: onConnected() republishes anyway
                if (payload.equals("online") && !message.isRetained()) {
                    logger.info("Home Assistant started, republishing discovery and states");
                    connectionTasks.execute(MQTTService.this::republishAll);
                }
                return;
            }

            if (message.isRetained()) {
                // Would be replayed on every reconnection
                logger.warn("Ignoring retained command on {}: {}", topic, payload);
                return;
            }

            try {
                // An exception thrown from messageArrived would make Paho drop the connection
                InputCommand inputCmd = InputCommand.parse(topic, payload);

                logger.info(inputCmd.toString());

                Mediator mediator = inputCommandMediator;
                if (mediator != null)
                    mediator.notify(this, inputCmd);
            } catch (Exception e) {
                logger.warn("Failed to handle command on {}: {}", topic, payload, e);
            }
        }

        @Override
        public void deliveryComplete(IMqttDeliveryToken token) {
            // No action needed for this example
        }
    }
}
