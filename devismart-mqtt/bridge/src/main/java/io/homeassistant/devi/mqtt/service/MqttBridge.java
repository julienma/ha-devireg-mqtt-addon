package io.homeassistant.devi.mqtt.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The MQTT side of the bridge.
 *
 * Producers (the thermostats) only record the last value of each topic in the outbox and never
 * block: a single thread publishes it. Everything is retained, so Home Assistant gets the
 * discovery and the last states from the broker when it restarts; after a reconnection the whole
 * outbox is published again, including what changed while disconnected.
 *
 * Availability: "online" on {@value #STATUS_TOPIC} once connected and subscribed, "offline" as
 * the Last Will. A broker refusing the credentials ends the process (see {@link #start()}).
 */
public class MqttBridge {

    public static final String STATUS_TOPIC = "devi/bridge/status";
    private static final String STATUS_ONLINE = "online";
    private static final String STATUS_OFFLINE = "offline";
    private static final String COMMANDS_TOPIC = "devi/command/#";
    private static final String STATE_PREFIX = "devi/state/";

    private static final long RECONNECT_DELAY_MIN_MS = 1_000;
    private static final long RECONNECT_DELAY_MAX_MS = 30_000;
    private static final long SUBSCRIBE_RETRY_MS = 5_000;
    // Time for the broker to deliver the retained single-entity discovery configs to migrate
    static long legacyDiscoveryWaitMs = 2_000;

    private static final Logger logger = LoggerFactory.getLogger(MqttBridge.class);

    public static String stateTopic(String deviceSN, String channel) {
        return STATE_PREFIX + deviceSN + "/" + channel;
    }

    private final String broker;
    private final MqttConnectOptions options = new MqttConnectOptions();
    private final Consumer<InputCommand> commands;
    private final Runnable credentialsRefused;
    private MqttClient client;

    // Outbox: last payload per topic, and the topics to publish (each at most once in the queue)
    private final Map<String, String> discovery = new ConcurrentHashMap<>();
    private final Map<String, String> states = new ConcurrentHashMap<>();
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private final Map<String, DeviceDiscovery.Device> devices = new LinkedHashMap<>();
    // Opened once the first connection has migrated the legacy discovery
    private final CountDownLatch ready = new CountDownLatch(1);
    private boolean migrated = false;
    private volatile boolean stopping = false;

    // Not a daemon: keeps the JVM alive while the broker is unreachable, even without thermostats
    // (an exit with status 0 would be restarted by s6 at once, in a loop)
    private final ExecutorService connection = Executors
            .newSingleThreadExecutor(r -> new Thread(r, "mqtt-connection"));
    private final Thread publisher = new Thread(this::publishLoop, "mqtt-outbox");
    private final Thread shutdownHook = new Thread(this::stop, "mqtt-shutdown");

    /**
     * @param commands receives the commands from Home Assistant, on Paho's thread: must not block
     * @param credentialsRefused called when the broker refuses the credentials; the add-on exits
     *            so that its start script fetches them again
     */
    public MqttBridge(String host, String port, String username, String password, Consumer<InputCommand> commands,
            Runnable credentialsRefused) {
        this.broker = "tcp://" + host + ":" + port;
        this.commands = commands;
        this.credentialsRefused = credentialsRefused;

        options.setCleanSession(true);
        if (username != null && !username.isEmpty()) {
            // Otherwise anonymous: an empty user name would still be sent
            options.setUserName(username);
            if (password != null && !password.isEmpty()) {
                options.setPassword(password.toCharArray());
            }
        }
        // A broker that stopped answering is noticed after about two keepalives
        options.setKeepAliveInterval(30);
        options.setConnectionTimeout(10);
        options.setWill(STATUS_TOPIC, STATUS_OFFLINE.getBytes(StandardCharsets.UTF_8), 1, true);
        publisher.setDaemon(true);
    }

    /** Sets a thermostat's discovery, published (after migrating the legacy topics) once connected. */
    public synchronized void addDevice(DeviceDiscovery.Device device) {
        devices.put(device.topic(), device);
        discovery.put(device.topic(), device.payload());
        markPending(device.topic());
    }

    /** Records a state; never blocks. */
    public void publishState(String deviceSN, String channel, String value) {
        String topic = stateTopic(deviceSN, channel);
        states.put(topic, value);
        markPending(topic);
    }

    private void markPending(String topic) {
        if (pending.add(topic)) {
            queue.add(topic);
        }
    }

    /** Connects in the background; returns at once. */
    public void start() {
        try {
            client = new MqttClient(broker, MqttClient.generateClientId(), new MemoryPersistence());
        } catch (MqttException e) {
            throw new IllegalStateException("Failed to create the MQTT client for " + broker, e);
        }
        // Never wait forever for a broker that stopped answering (half-open connection)
        client.setTimeToWait(10_000);
        client.setCallback(new Callback());
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        publisher.start();
        connection.execute(this::connect);
    }

    // On the connection thread: until connected, with backoff
    private void connect() {
        long delay = RECONNECT_DELAY_MIN_MS;
        while (!stopping && !client.isConnected()) {
            try {
                client.connect(options);
            } catch (MqttException e) {
                int reason = e.getReasonCode();
                if (reason == MqttException.REASON_CODE_FAILED_AUTHENTICATION
                        || reason == MqttException.REASON_CODE_NOT_AUTHORIZED) {
                    logger.error("Broker {} refused the credentials", broker);
                    credentialsRefused.run();
                    return;
                }
                logger.warn("Connection to broker {} failed: {}, retrying in {} s", broker, e.toString(),
                        delay / 1000);
                if (!sleep(delay)) {
                    return;
                }
                delay = Math.min(delay * 2, RECONNECT_DELAY_MAX_MS);
            }
        }
        if (!stopping && client.isConnected()) {
            logger.info("Connected to broker {}", broker);
            connected();
        }
    }

    private void connected() {
        // Without the subscription the bridge would announce "online" but ignore every command
        while (!subscribe()) {
            if (stopping || !client.isConnected() || !sleep(SUBSCRIBE_RETRY_MS)) {
                return; // A reconnection runs this again
            }
        }
        if (!migrated) {
            migrateLegacyDiscovery();
            migrated = true;
        }
        try {
            publishNow(STATUS_TOPIC, STATUS_ONLINE);
        } catch (MqttException e) {
            logger.warn("Failed to publish the bridge status: {}", e.toString());
        }
        // Discovery first, then everything recorded so far, including while disconnected
        discovery.keySet().forEach(this::markPending);
        states.keySet().forEach(this::markPending);
        ready.countDown();
    }

    private boolean subscribe() {
        try {
            client.subscribe(COMMANDS_TOPIC, 1);
            logger.info("Subscribed to {}", COMMANDS_TOPIC);
            return true;
        } catch (MqttException e) {
            logger.warn("Failed to subscribe to {}: {}, retrying in {} s", COMMANDS_TOPIC, e.toString(),
                    SUBSCRIBE_RETRY_MS / 1000);
            return false;
        }
    }

    /**
     * Moves entities created by the single-entity discovery of older versions to the device
     * discovery, keeping their entity ids and history: "migrate_discovery" on each old topic, the
     * device discovery, then the old topics cleared. Entities removed since are deleted.
     */
    private void migrateLegacyDiscovery() {
        List<DeviceDiscovery.Device> all;
        synchronized (this) {
            all = new ArrayList<>(devices.values());
        }
        List<String> topics = new ArrayList<>();
        for (DeviceDiscovery.Device device : all) {
            topics.addAll(device.legacyTopics());
            topics.addAll(device.removedTopics());
        }
        if (topics.isEmpty()) {
            return;
        }
        Set<String> found = retainedTopics(topics);
        if (found.isEmpty()) {
            return;
        }
        logger.info("Migrating {} entities to device-based discovery", found.size());
        try {
            for (DeviceDiscovery.Device device : all) {
                for (String topic : device.legacyTopics()) {
                    if (found.contains(topic)) {
                        publishNow(topic, "{\"migrate_discovery\": true}");
                    }
                }
            }
            sleep(1000);
            for (DeviceDiscovery.Device device : all) {
                publishNow(device.topic(), device.payload());
            }
            sleep(1000);
            for (String topic : found) {
                publishNow(topic, ""); // Clears the migrated configs, deletes the removed entities
            }
        } catch (MqttException e) {
            logger.warn("Discovery migration failed: {}", e.toString());
        }
    }

    /** The topics among {@code topics} holding a non-empty retained message. */
    private Set<String> retainedTopics(Collection<String> topics) {
        Set<String> found = ConcurrentHashMap.newKeySet();
        String[] filters = topics.toArray(new String[0]);
        int[] qos = new int[filters.length];
        IMqttMessageListener[] listeners = new IMqttMessageListener[filters.length];
        for (int i = 0; i < filters.length; i++) {
            listeners[i] = (topic, message) -> {
                if (message.isRetained() && message.getPayload().length > 0) {
                    found.add(topic);
                }
            };
        }
        try {
            client.subscribe(filters, qos, listeners);
            sleep(legacyDiscoveryWaitMs);
            client.unsubscribe(filters);
        } catch (MqttException e) {
            logger.warn("Failed to look for legacy discovery configs: {}", e.toString());
        }
        return found;
    }

    private void publishNow(String topic, String payload) throws MqttException {
        MqttMessage message = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
        message.setQos(1);
        message.setRetained(true);
        client.publish(topic, message);
    }

    // The outbox thread
    private void publishLoop() {
        try {
            ready.await();
            while (!stopping) {
                String topic = queue.take();
                pending.remove(topic); // Before reading the value: a newer one queues it again
                if (!client.isConnected()) {
                    continue; // Everything is published again once reconnected
                }
                String payload = discovery.containsKey(topic) ? discovery.get(topic) : states.get(topic);
                try {
                    publishNow(topic, payload);
                    logger.debug("Message published to topic {}: {}", topic, payload);
                } catch (MqttException e) {
                    logger.warn("Failed to publish to topic {}: {}", topic, e.toString());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void stop() {
        stopping = true;
        try {
            if (client != null && client.isConnected()) {
                publishNow(STATUS_TOPIC, STATUS_OFFLINE);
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
        connection.shutdownNow();
        publisher.interrupt();
        if (client != null) {
            client.close(true);
        }
    }

    class Callback implements MqttCallback {
        @Override
        public void connectionLost(Throwable cause) {
            logger.warn("Connection to broker lost ({}), reconnecting...", cause.toString());
            if (!stopping) {
                connection.execute(MqttBridge.this::connect);
            }
        }

        @Override
        public void messageArrived(String topic, MqttMessage message) {
            String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
            if (message.isRetained()) {
                // Would be replayed on every reconnection
                logger.warn("Ignoring retained command on {}: {}", topic, payload);
                return;
            }
            try {
                // An exception thrown from messageArrived would make Paho drop the connection
                InputCommand command = InputCommand.parse(topic, payload);
                logger.info(command.toString());
                commands.accept(command);
            } catch (RuntimeException e) {
                logger.warn("Failed to handle command on {}: {}", topic, payload, e);
            }
        }

        @Override
        public void deliveryComplete(IMqttDeliveryToken token) {
        }
    }

    // For tests
    void awaitReady(long timeout, TimeUnit unit) throws InterruptedException {
        ready.await(timeout, unit);
    }
}
