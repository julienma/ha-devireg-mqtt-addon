package io.homeassistant.devi.mqtt.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

import static io.homeassistant.binding.danfoss.internal.DanfossBindingConstants.CHANNEL_CONTROL_MODE;
import static io.homeassistant.binding.danfoss.internal.DanfossBindingConstants.CHANNEL_THERMOSTAT_PRESET;

/**
 * Commands received while their thermostat was disconnected, to replay once it is back: only the
 * last one per setting, and only while younger than the maximum age, so a setpoint is never
 * applied hours after it stopped making sense.
 */
public class PendingCommands {

    private record Pending(InputCommand command, long receivedAtMs) {
    }

    private final long maxAgeMs;
    private final LongSupplier clockMs;
    // deviceId -> settingKey(sensorName) -> command, in arrival order
    private final Map<String, LinkedHashMap<String, Pending>> byDevice = new HashMap<>();

    /** A maximum age of 0 disables the replay. */
    public PendingCommands(long maxAgeMs, LongSupplier clockMs) {
        this.maxAgeMs = maxAgeMs;
        this.clockMs = clockMs;
    }

    public boolean isEnabled() {
        return maxAgeMs > 0;
    }

    public long maxAgeMs() {
        return maxAgeMs;
    }

    /** The setting {@code sensorName} changes: commands for the same setting supersede each other. */
    public static String settingKey(String sensorName) {
        // Both select the control mode (see DeviRegHandler.handleCommand)
        return CHANNEL_THERMOSTAT_PRESET.equals(sensorName) ? CHANNEL_CONTROL_MODE : sensorName;
    }

    /** Keeps {@code command}, replacing an older one for the same setting. */
    public synchronized void add(InputCommand command) {
        if (!isEnabled()) {
            return;
        }
        LinkedHashMap<String, Pending> pending = byDevice.computeIfAbsent(command.deviceId, id -> new LinkedHashMap<>());
        String key = settingKey(command.sensorName);
        pending.remove(key); // Re-inserted last: replayed in arrival order
        pending.put(key, new Pending(command, clockMs.getAsLong()));
    }

    /** Forgets the pending command for this setting, superseded by a live one. */
    public synchronized void remove(String deviceId, String sensorName) {
        Map<String, Pending> pending = byDevice.get(deviceId);
        if (pending != null) {
            pending.remove(settingKey(sensorName));
        }
    }

    /**
     * Removes the commands pending for {@code deviceId}: returns those still young enough, in
     * arrival order, and adds the others to {@code expired}.
     */
    public synchronized List<InputCommand> take(String deviceId, List<InputCommand> expired) {
        List<InputCommand> replay = new ArrayList<>();
        Map<String, Pending> pending = byDevice.remove(deviceId);
        if (pending != null) {
            long now = clockMs.getAsLong();
            for (Pending p : pending.values()) {
                (now - p.receivedAtMs() <= maxAgeMs ? replay : expired).add(p.command());
            }
        }
        return replay;
    }
}
