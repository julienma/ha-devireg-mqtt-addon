package io.homeassistant.devi.mqtt.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

import io.homeassistant.binding.danfoss.internal.DanfossBindingConstants;

/**
 * The MQTT side of the bridge.
 *
 * Producers (the thermostats) only record the last value of each topic in the outbox and never
 * block: a single thread publishes it. Everything is retained, so Home Assistant gets the
 * discovery and the last states from the broker when it restarts; after a reconnection the whole
 * outbox is published again, including what changed while disconnected.
 *
 * On the first connection, housekeeping runs before any discovery is published: the single-entity
 * discovery of older versions is migrated to the device discovery, and thermostats no longer
 * configured are removed. Until it succeeds (it is retried), states flow but no discovery is
 * published, so that Home Assistant never sees a half-migrated configuration.
 *
 * Availability: "online" on {@value #STATUS_TOPIC} once connected and subscribed, "offline" as
 * the Last Will. A broker refusing the credentials, or an unexpected error in the MQTT threads,
 * ends the process: s6 restarts it.
 */
public class MqttBridge {

    public static final String STATUS_TOPIC = "devi/bridge/status";
    private static final String STATUS_ONLINE = "online";
    private static final String STATUS_OFFLINE = "offline";
    private static final String COMMANDS_TOPIC = "devi/command/#";
    private static final String HA_STATUS_TOPIC = "homeassistant/status";
    private static final String STATE_PREFIX = "devi/state/";
    private static final Pattern DEVICE_CONNECTED_TOPIC = Pattern
            .compile("devi/state/([^/]+)/" + DanfossBindingConstants.CHANNEL_DEVICE_CONNECTED);

    private static final long RECONNECT_DELAY_MIN_MS = 1_000;
    private static final long RECONNECT_DELAY_MAX_MS = 30_000;
    private static final long SUBSCRIBE_RETRY_MS = 5_000;
    private static final long HOUSEKEEPING_RETRY_S = 60;
    private static final long PUBLISH_RETRY_MS = 1_000;
    // Time for the broker to deliver the retained messages of a subscription, ended early by a marker
    private static final long RETAINED_TIMEOUT_S = 10;
    // Time for Home Assistant to process each migration step
    static long migrationStepMs = 1_000;

    private static final Logger logger = LoggerFactory.getLogger(MqttBridge.class);

    public static String stateTopic(String deviceSN, String channel) {
        return STATE_PREFIX + deviceSN + "/" + channel;
    }

    private final String broker;
    private final MqttConnectOptions options = new MqttConnectOptions();
    private final Consumer<InputCommand> commands;
    private final Runnable credentialsRefused;
    private final Runnable fatal;
    private MqttClient client;

    // Outbox: last payload per topic, and the topics to publish (each at most once in the queue)
    private final Map<String, String> discovery = new ConcurrentHashMap<>();
    private final Map<String, String> states = new ConcurrentHashMap<>();
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private final Map<String, DeviceDiscovery.Device> devices = new LinkedHashMap<>();
    // Orphan cleanup: the configured thermostats, and the discovery of any serial number
    private Set<String> configured;
    private Function<String, DeviceDiscovery.Device> deviceOf;

    // Opened once connected the first time
    private final CountDownLatch ready = new CountDownLatch(1);
    // Discovery is only published once housekeeping succeeded (connection thread writes)
    private volatile boolean housekept = false;
    private volatile boolean stopping = false;
    // Orders the "online" and "offline" announcements
    private final Object statusLock = new Object();
    // At most one pending housekeeping retry, whatever the number of reconnections (connection thread)
    private ScheduledFuture<?> housekeepingRetry;

    // Not a daemon: keeps the JVM alive while the broker is unreachable, even without thermostats
    // (an exit with status 0 would be restarted by s6 at once, in a loop)
    private final ScheduledExecutorService connection = Executors
            .newSingleThreadScheduledExecutor(r -> new Thread(r, "mqtt-connection"));
    private final Thread publisher = new Thread(this::publishLoop, "mqtt-outbox");
    private final Thread shutdownHook = new Thread(this::stop, "mqtt-shutdown");

    /**
     * @param commands receives the commands from Home Assistant, on Paho's thread: must not block
     * @param credentialsRefused called when the broker refuses the credentials; the add-on exits
     *            so that its start script fetches them again
     * @param fatal called on an unexpected error in the MQTT threads; the add-on exits
     */
    public MqttBridge(String host, String port, String username, String password, Consumer<InputCommand> commands,
            Runnable credentialsRefused, Runnable fatal) {
        this.broker = "tcp://" + host + ":" + port;
        this.commands = commands;
        this.credentialsRefused = credentialsRefused;
        this.fatal = fatal;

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
        options.setMaxInflight(100);
        options.setWill(STATUS_TOPIC, STATUS_OFFLINE.getBytes(StandardCharsets.UTF_8), 1, true);
        publisher.setDaemon(true);
    }

    /** Sets a thermostat's discovery, published once connected (after the housekeeping). */
    public synchronized void addDevice(DeviceDiscovery.Device device) {
        devices.put(device.topic(), device);
        discovery.put(device.topic(), device.payload());
        markPending(device.topic());
    }

    /**
     * Removes on the first connection the thermostats that are no longer configured: their
     * discovery (built with {@code deviceOf}) and retained states. Only call it when every
     * configured thermostat was loaded, otherwise a thermostat would be removed by mistake.
     */
    public synchronized void removeOtherThermostats(Set<String> configured,
            Function<String, DeviceDiscovery.Device> deviceOf) {
        this.configured = Set.copyOf(configured);
        this.deviceOf = deviceOf;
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
        onConnectionThread(this::connect);
    }

    // The connection thread runs the connection logic; an unexpected error there would leave the
    // bridge connected or not, but frozen: the process exits instead
    private void onConnectionThread(Runnable task) {
        connection.execute(() -> guarded(task));
    }

    private void guarded(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            logger.error("Unexpected error in the MQTT connection, exiting", e);
            fatal.run();
        }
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
        if (!housekept) {
            housekeeping();
        }
        // Never after stop() announced "offline": a clean disconnect does not send the Last Will,
        // "online" would stay retained once the bridge is gone
        synchronized (statusLock) {
            if (stopping) {
                return;
            }
            try {
                publishNow(STATUS_TOPIC, STATUS_ONLINE);
            } catch (MqttException e) {
                logger.warn("Failed to publish the bridge status: {}", e.toString());
            }
        }
        // Everything recorded so far, including while disconnected
        if (housekept) {
            discovery.keySet().forEach(this::markPending);
        }
        states.keySet().forEach(this::markPending);
        ready.countDown();
    }

    private boolean subscribe() {
        try {
            client.subscribe(new String[] { COMMANDS_TOPIC, HA_STATUS_TOPIC }, new int[] { 1, 1 });
            logger.info("Subscribed to {}", COMMANDS_TOPIC);
            return true;
        } catch (MqttException e) {
            logger.warn("Failed to subscribe to {}: {}, retrying in {} s", COMMANDS_TOPIC, e.toString(),
                    SUBSCRIBE_RETRY_MS / 1000);
            return false;
        }
    }

    // Migration and orphan cleanup, all or nothing: retried later on failure (connection thread)
    private void housekeeping() {
        try {
            migrateLegacyDiscovery();
            removeOrphans();
            housekept = true;
        } catch (MqttException | HousekeepingException e) {
            logger.warn("Discovery housekeeping failed ({}), discovery not published yet, retrying in {} s",
                    e.toString(), HOUSEKEEPING_RETRY_S);
            if (housekeepingRetry == null || housekeepingRetry.isDone()) {
                housekeepingRetry = connection.schedule(() -> guarded(this::retryHousekeeping), HOUSEKEEPING_RETRY_S,
                        TimeUnit.SECONDS);
            }
        }
    }

    private void retryHousekeeping() {
        housekeepingRetry = null; // This run: a failure schedules the next one
        if (housekept || stopping || !client.isConnected()) {
            return; // Done, or run again by the next connection
        }
        housekeeping();
        if (housekept) {
            discovery.keySet().forEach(this::markPending);
        }
    }

    private static class HousekeepingException extends Exception {
        HousekeepingException(String message) {
            super(message);
        }
    }

    /**
     * Moves entities created by the single-entity discovery of older versions to the device
     * discovery, keeping their entity ids and history: "migrate_discovery" on each old topic, the
     * device discovery, then the old topics cleared. Entities removed since are deleted. Safe to
     * run again after a partial run: what is left is found and finished.
     */
    private void migrateLegacyDiscovery() throws MqttException, HousekeepingException {
        List<DeviceDiscovery.Device> all;
        synchronized (this) {
            all = new ArrayList<>(devices.values());
        }
        List<String> topics = new ArrayList<>();
        for (DeviceDiscovery.Device device : all) {
            topics.addAll(device.legacyTopics());
            topics.addAll(device.removedTopics());
        }
        Set<String> found = retained(topics).keySet();
        if (found.isEmpty()) {
            return;
        }
        logger.info("Migrating {} entities to device-based discovery", found.size());
        for (DeviceDiscovery.Device device : all) {
            for (String topic : device.legacyTopics()) {
                if (found.contains(topic)) {
                    publishNow(topic, "{\"migrate_discovery\": true}");
                }
            }
        }
        sleep(migrationStepMs);
        for (DeviceDiscovery.Device device : all) {
            publishNow(device.topic(), device.payload());
        }
        sleep(migrationStepMs);
        for (String topic : found) {
            publishNow(topic, ""); // Clears the migrated configs, deletes the removed entities
        }
    }

    /**
     * Removes the thermostats that are no longer configured: found by their retained
     * binary_sensor_device_connected, they keep showing frozen values otherwise.
     */
    private void removeOrphans() throws MqttException, HousekeepingException {
        Set<String> keep;
        Function<String, DeviceDiscovery.Device> deviceOf;
        synchronized (this) {
            keep = configured;
            deviceOf = this.deviceOf;
        }
        if (keep == null) {
            return;
        }
        Set<String> orphans = new TreeSet<>();
        for (String topic : retained(List.of(stateTopic("+", DanfossBindingConstants.CHANNEL_DEVICE_CONNECTED)))
                .keySet()) {
            Matcher m = DEVICE_CONNECTED_TOPIC.matcher(topic);
            if (m.matches() && !keep.contains(m.group(1))) {
                orphans.add(m.group(1));
            }
        }
        for (String deviceSN : orphans) {
            logger.info("Removing thermostat {}: no longer in devi_config.json", deviceSN);
            DeviceDiscovery.Device device = deviceOf.apply(deviceSN);
            List<String> topics = new ArrayList<>(List.of(device.topic()));
            topics.addAll(device.legacyTopics());
            topics.addAll(device.removedTopics());
            topics.addAll(retained(List.of(STATE_PREFIX + deviceSN + "/#")).keySet());
            for (String topic : topics) {
                publishNow(topic, "");
            }
        }
    }

    /**
     * The non-empty retained messages on {@code filters}. A marker published after subscribing
     * comes back after them, which ends the wait.
     */
    private Map<String, String> retained(List<String> filters) throws MqttException, HousekeepingException {
        Map<String, String> found = new ConcurrentHashMap<>();
        if (filters.isEmpty()) {
            return found;
        }
        CountDownLatch marker = new CountDownLatch(1);
        String markerTopic = "devi/bridge/marker/" + client.getClientId();
        String[] all = new String[filters.size() + 1];
        int[] qos = new int[all.length];
        IMqttMessageListener[] listeners = new IMqttMessageListener[all.length];
        for (int i = 0; i < filters.size(); i++) {
            all[i] = filters.get(i);
            qos[i] = 1;
            listeners[i] = (topic, message) -> {
                // Not relying on the retain flag: some brokers do not set it on subscription
                if (message.getPayload().length > 0) {
                    found.put(topic, new String(message.getPayload(), StandardCharsets.UTF_8));
                }
            };
        }
        all[filters.size()] = markerTopic;
        qos[filters.size()] = 1;
        listeners[filters.size()] = (topic, message) -> marker.countDown();

        client.subscribe(all, qos, listeners);
        try {
            MqttMessage message = new MqttMessage(new byte[] { 1 });
            message.setQos(1);
            client.publish(markerTopic, message);
            if (!marker.await(RETAINED_TIMEOUT_S, TimeUnit.SECONDS)) {
                throw new HousekeepingException("no answer from the broker");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HousekeepingException("interrupted");
        } finally {
            if (client.isConnected()) {
                client.unsubscribe(all);
            }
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
                try {
                    publishPending(topic);
                } catch (RuntimeException e) {
                    // The thread must not die: nothing would be published any more
                    logger.error("Failed to publish to topic {}", topic, e);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void publishPending(String topic) {
        pending.remove(topic); // Before reading the value: a newer one queues it again
        if (!client.isConnected()) {
            return; // Everything is published again once reconnected
        }
        boolean isDiscovery = discovery.containsKey(topic);
        if (isDiscovery && !housekept) {
            return; // Published once the housekeeping is done
        }
        String payload = isDiscovery ? discovery.get(topic) : states.get(topic);
        if (payload == null) {
            return;
        }
        try {
            publishNow(topic, payload);
            logger.debug("Message published to topic {}: {}", topic, payload);
        } catch (MqttException e) {
            logger.warn("Failed to publish to topic {}: {}, retrying", topic, e.toString());
            // Still connected (e.g. a timeout): try again; otherwise the reconnection republishes
            if (client.isConnected() && !stopping) {
                connection.schedule(() -> markPending(topic), PUBLISH_RETRY_MS, TimeUnit.MILLISECONDS);
            }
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
        try {
            synchronized (statusLock) {
                stopping = true;
                if (client != null && client.isConnected()) {
                    publishNow(STATUS_TOPIC, STATUS_OFFLINE);
                }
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
                onConnectionThread(MqttBridge.this::connect);
            }
        }

        @Override
        public void messageArrived(String topic, MqttMessage message) {
            String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
            if (topic.equals(HA_STATUS_TOPIC)) {
                // Home Assistant restarted: its discovery configs come back from the broker, but a
                // device config cleared meanwhile (e.g. by deleting an entity) would not
                if (STATUS_ONLINE.equals(payload) && !message.isRetained() && housekept) {
                    discovery.keySet().forEach(MqttBridge.this::markPending);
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

    boolean isHousekept() {
        return housekept;
    }
}
