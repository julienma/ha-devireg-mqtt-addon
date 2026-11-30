package io.homeassistant.devi.mqtt.service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import io.homeassistant.binding.danfoss.internal.DeviRegHandler;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.homeassistant.binding.danfoss.internal.DanfossBindingConstants.CHANNEL_CONTROL_MODE;
import static io.homeassistant.binding.danfoss.internal.DanfossBindingConstants.CHANNEL_SET_TARGET_TEMP;

public class CommandMediator implements Mediator {
    private static final Logger logger = LoggerFactory.getLogger(CommandMediator.class);

    // Lets the thermostat report its state first: commands such as set_temperature_target
    // depend on the current mode
    private static final long REPLAY_DELAY_S = 10;

    private Map<String, DeviRegHandler> deviRegHandlers = new ConcurrentHashMap<>();
    private final PendingCommands pendingCommands;
    private final ScheduledExecutorService replayScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "command-replay");
        thread.setDaemon(true);
        return thread;
    });
    // One per thermostat, held while replay() takes and sends postponed commands, and while a live
    // command supersedes them: a replayed command is never sent after a newer live one for the
    // same setting, and live and replayed commands never interleave (e.g. the two schedule
    // packets of sensor_week_schedule). Per thermostat: a slow send to one never holds up the others
    private final Map<String, Object> deviceLocks = new ConcurrentHashMap<>();

    /** Commands for a disconnected thermostat are replayed on reconnection if younger than this (0: never). */
    public CommandMediator(long replayMaxAgeMinutes) {
        // Monotonic: the wall clock may jump (NTP sync after boot on hosts without an RTC)
        pendingCommands = new PendingCommands(TimeUnit.MINUTES.toMillis(replayMaxAgeMinutes),
                () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }

    public void addDeviRegHandler(String handlerId, DeviRegHandler deviRegHandler) {
        deviRegHandlers.put(handlerId, deviRegHandler);
        deviRegHandler.setOnlineListener(
                () -> replayScheduler.schedule(() -> replay(handlerId), REPLAY_DELAY_S, TimeUnit.SECONDS));
    }

    @Override
    public void notify(Object sender, InputCommand event) {
        if (sender instanceof MqttCallback) {
            handleMQTTMessage(event);
        } else if (sender instanceof DeviRegHandler) {
            // Handle events from DeviRegHandler if needed
        }
    }

    private void handleMQTTMessage(InputCommand inputCommand) {
        DeviRegHandler handler = deviRegHandlers.get(inputCommand.deviceId);
        if (handler != null) {
            if (!handler.isConnected()) {
                // The bridge cannot deliver it: SDGPeerConnector.Send() would discard it silently
                if (pendingCommands.isEnabled()) {
                    pendingCommands.add(inputCommand);
                    logger.warn("Command {}={} postponed: thermostat {} is not connected, it will be sent on "
                            + "reconnection within {} min", inputCommand.sensorName, inputCommand.payload,
                            inputCommand.deviceId, TimeUnit.MILLISECONDS.toMinutes(pendingCommands.maxAgeMs()));
                } else {
                    logger.warn("Command {}={} dropped: thermostat {} is not connected", inputCommand.sensorName,
                            inputCommand.payload, inputCommand.deviceId);
                }
                return;
            }
            // A postponed command for the same setting must not overwrite this one later, including
            // one replay() has already taken: wait for it to be sent first
            synchronized (lockFor(inputCommand.deviceId)) {
                pendingCommands.remove(inputCommand.deviceId, inputCommand.sensorName);
                handler.handleCommand(inputCommand.sensorName, inputCommand.payload);
            }
        } else {
            // Unknown serial number, or a thermostat not started yet (they start 5 s apart)
            logger.warn("Command {}={} dropped: no thermostat {}", inputCommand.sensorName, inputCommand.payload,
                    inputCommand.deviceId);
        }
    }

    private void replay(String deviceId) {
        DeviRegHandler handler = deviRegHandlers.get(deviceId);
        if (handler == null || !handler.isConnected()) {
            return; // Disconnected again: kept for the next reconnection
        }
        List<InputCommand> expired = new ArrayList<>();
        // set_temperature_target applies to the setpoint of the current mode: sent after a mode
        // change, it stays pending until the next replay, once the thermostat has reported the new
        // mode (a live command still supersedes it meanwhile). Sent before the mode change, it goes
        // out first, to the setpoint of the mode it was meant for
        synchronized (lockFor(deviceId)) {
            // take() tests the commands in arrival order
            boolean[] modeChangeSeen = { false };
            List<InputCommand> commands = pendingCommands.take(deviceId, expired, command -> {
                if (CHANNEL_CONTROL_MODE.equals(PendingCommands.settingKey(command.sensorName))) {
                    modeChangeSeen[0] = true;
                    return false;
                }
                return modeChangeSeen[0] && CHANNEL_SET_TARGET_TEMP.equals(command.sensorName);
            });
            if (modeChangeSeen[0] && pendingCommands.has(deviceId, CHANNEL_SET_TARGET_TEMP)) {
                replayScheduler.schedule(() -> replay(deviceId), REPLAY_DELAY_S, TimeUnit.SECONDS);
            }
            for (InputCommand command : commands) {
                logger.info("Sending command {}={} postponed while thermostat {} was disconnected",
                        command.sensorName, command.payload, deviceId);
                try {
                    handler.handleCommand(command.sensorName, command.payload);
                } catch (RuntimeException e) {
                    logger.warn("Postponed command {}={} for thermostat {} failed: {}", command.sensorName,
                            command.payload, deviceId, e.toString());
                }
            }
        }
        for (InputCommand command : expired) {
            logger.warn("Command {}={} dropped: thermostat {} reconnected more than {} min after it was sent",
                    command.sensorName, command.payload, deviceId,
                    TimeUnit.MILLISECONDS.toMinutes(pendingCommands.maxAgeMs()));
        }
    }

    private Object lockFor(String deviceId) {
        return deviceLocks.computeIfAbsent(deviceId, id -> new Object());
    }
}
