/**
 * Copyright (c) 2010-2019 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package io.homeassistant.binding.danfoss.internal;

import static io.homeassistant.binding.danfoss.internal.DanfossBindingConstants.*;
import static io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.MsgClass.*;
import static io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.MsgCode.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import io.homeassistant.binding.danfoss.internal.protocol.DeviSmart;
import io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.ControlMode;
import io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.ControlState;
import io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.WizardInfo;
import io.homeassistant.binding.danfoss.internal.protocol.Dominion;
import io.homeassistant.devi.mqtt.service.ScheduleManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One DeviReg Smart thermostat: decodes its packets into channel values, and turns commands into
 * packets.
 *
 * Everything runs on a single thread per thermostat (the "actor"): packets received, commands
 * (live or postponed) and timers. No locks are needed and commands keep their order.
 *
 * Commands received while the thermostat is disconnected are kept as the desired value of each
 * setting, and sent once it is back and has reported its mode, if younger than the replay window.
 *
 * @author Pavel Fedin - Initial contribution (DeviRegHandler)
 */
public class Thermostat implements ISDGPeerHandler {

    /** Receives every channel value; called on the thermostat's thread, must not block. */
    public interface Listener {
        void report(String channel, String value);
    }

    /** The connection to the thermostat. */
    public interface Link {
        boolean isConnected();

        void send(byte[] data);
    }

    // If the thermostat never reports its mode after connecting, postponed commands go out anyway
    static final long SYNC_TIMEOUT_S = 60;

    // A target temperature sent after a pending mode change whose setpoint is not known in advance
    // (SCHEDULE: comfort or economy): sent once the thermostat reports the new mode
    private static final String TARGET_AFTER_MODE = CHANNEL_SET_TARGET_TEMP + "@mode";

    private static final String[] SETPOINT_CHANNELS_BY_MODE = { CONTROL_MODE_MANUAL, CHANNEL_SETPOINT_MANUAL,
            CONTROL_MODE_OVERRIDE, CHANNEL_SETPOINT_TEMPORARY, CONTROL_MODE_VACATION, CHANNEL_SETPOINT_AWAY,
            CONTROL_MODE_PAUSE, CHANNEL_SETPOINT_ANTIFREEZE };

    private final Logger logger = LoggerFactory.getLogger(Thermostat.class);

    private final String name;
    private final ScheduledExecutorService actor;
    private final Listener listener;
    private final long replayMaxAgeNanos;
    private final LongSupplier clockNanos;
    private final SDGPeerConnector connector; // null in tests
    private final Link link;
    private final String peerId;

    // All the fields below are only used on the actor thread
    private byte currentMode = -1;
    private String currentModeName = ""; // As published in select_control_mode
    private String currentSetpointCh = "";
    private double currentTargetTemp = 0;
    private byte currentRegulationType = 1; // floor
    private Dominion.Version firmwareVer;
    private int firmwareBuild = -1;
    private int readOutputPower = 0;
    private final ScheduleManager scheduleManager = new ScheduleManager();
    private final Map<String, String> properties = new HashMap<>();

    // sensorName is the setting: set_temperature_target is stored as the explicit setpoint it was
    // meant for, unless that is still unknown
    private record Desired(String sensorName, String payload, long receivedAtNanos) {
    }

    // Setting -> desired value, in arrival order
    private final LinkedHashMap<String, Desired> desired = new LinkedHashMap<>();
    // The mode sent by the last replay: TARGET_AFTER_MODE waits for the thermostat to report it,
    // not just any mode (a report already on its way can still carry the previous one)
    private String replayedMode;
    // Connected and the mode reported since: commands can be applied right away
    private boolean synced = false;
    private ScheduledFuture<?> syncTimeout;

    /**
     * @param serialNumber used in logs
     * @param replayMaxAgeMinutes commands for a disconnected thermostat older than this are dropped;
     *            0 drops them right away
     */
    public Thermostat(String serialNumber, String peerId, long replayMaxAgeMinutes, Listener listener) {
        this.name = serialNumber;
        this.actor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "thermostat-" + serialNumber));
        this.listener = listener;
        this.replayMaxAgeNanos = TimeUnit.MINUTES.toNanos(replayMaxAgeMinutes);
        this.clockNanos = System::nanoTime;
        this.connector = new SDGPeerConnector(this, actor);
        this.link = connector;
        this.peerId = peerId;
    }

    // Tests: no grid connection
    Thermostat(String name, ScheduledExecutorService actor, Link link, long replayMaxAgeMinutes, LongSupplier clockNanos,
            Listener listener) {
        this.name = name;
        this.actor = actor;
        this.listener = listener;
        this.replayMaxAgeNanos = TimeUnit.MINUTES.toNanos(replayMaxAgeMinutes);
        this.clockNanos = clockNanos;
        this.connector = null;
        this.link = link;
        this.peerId = null;
    }

    /** Starts connecting to the thermostat through the grid. */
    public void start() {
        connector.initialize(peerId);
    }

    public void stop() {
        connector.dispose();
        actor.shutdown();
    }

    /** Queues a command from Home Assistant; never blocks. */
    public void submit(String sensorName, String payload) {
        onActor(() -> {
            try {
                command(sensorName, payload);
            } catch (RuntimeException e) {
                logger.warn("Command {}={} for thermostat {} failed: {}", sensorName, payload, name, e.toString());
            }
        });
    }

    // ---- ISDGPeerHandler, called from the connector's and opensdg's threads

    @Override
    public void reportStatus(PeerStatus status, PeerStatus.Detail detail, String description) {
        onActor(() -> statusChanged(status, detail, description));
    }

    @Override
    public void handlePacket(Dominion.Packet pkt) {
        onActor(() -> packet(pkt));
    }

    // Exceptions are logged: the executor would swallow them. After stop() the connection is closed
    // asynchronously: late packets and statuses are dropped instead of throwing on opensdg's threads
    private void onActor(Runnable task) {
        try {
            actor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    logger.error("Thermostat {}: unexpected error", name, e);
                }
            });
        } catch (RejectedExecutionException e) {
            logger.trace("Thermostat {} stopped, event dropped", name);
        }
    }

    @Override
    public void ping() {
        // Called by the connector's watchdog when the communication seems to have stalled. Just
        // request anything.
        sendPacket(new Dominion.Packet(DOMINION_HEATING, HEATING_TEMPERATURE_FLOOR));
    }

    // ---- Connection status and postponed commands (actor thread)

    void statusChanged(PeerStatus status, PeerStatus.Detail detail, String description) {
        report(CHANNEL_DEVICE_CONNECTED, status == PeerStatus.ONLINE ? "ON" : "OFF");
        report(CHANNEL_DEVICE_CONNECTED_STATUS, String.format("%s;%s;%s", status, detail, description));

        if (status == PeerStatus.ONLINE) {
            // The thermostat sends its whole state on connection, possibly handled before this
            // status (synced is then already set: kept). Its mode is requested anyway, so that it is
            // reported after this point; the relay counters are only sent on request
            sendRefresh(DOMINION_SCHEDULER, SCHEDULER_CONTROL_INFO);
            sendRefresh(DOMINION_SYSTEM, SYSTEM_RUNTIME_INFO_RELAY_ON_TIME);
            if (!synced) {
                cancelSyncTimeout();
                syncTimeout = actor.schedule(this::syncTimedOut, SYNC_TIMEOUT_S, TimeUnit.SECONDS);
            }
        } else {
            synced = false;
            cancelSyncTimeout();
        }
    }

    void syncTimedOut() {
        if (!synced && link.isConnected()) {
            logger.warn("Thermostat {} has not reported its mode {} s after connecting", name, SYNC_TIMEOUT_S);
            synced = true;
            replay();
        }
    }

    private void cancelSyncTimeout() {
        if (syncTimeout != null) {
            syncTimeout.cancel(false);
            syncTimeout = null;
        }
    }

    /** The thermostat reported its mode: postponed commands can go out. */
    private void modeReported() {
        if (link.isConnected()) {
            synced = true;
            cancelSyncTimeout();
            replay();
        }
    }

    void command(String sensorName, String payload) {
        if (CHANNEL_THERMOSTAT_PRESET.equals(sensorName)) {
            // Both select the control mode
            sensorName = CHANNEL_CONTROL_MODE;
            payload = payload.equals("SET OVERRIDE") ? CONTROL_MODE_OVERRIDE : payload;
        }

        boolean replayEnabled = replayMaxAgeNanos > 0;
        // Connected checked even when synced: the link can drop before its status reaches the actor
        if (link.isConnected() && (synced || !replayEnabled)) {
            desired.remove(setting(sensorName, payload)); // Superseded
            if (CHANNEL_SET_TARGET_TEMP.equals(sensorName)) {
                // Targets still waiting for a mode
                desired.remove(CHANNEL_SET_TARGET_TEMP);
                desired.remove(TARGET_AFTER_MODE);
            }
            apply(sensorName, payload);
            return;
        }
        if (!replayEnabled) {
            logger.warn("Command {}={} dropped: thermostat {} is not connected", sensorName, payload, name);
            return;
        }

        String setting = setting(sensorName, payload);
        if (setting == null) {
            logger.warn("Command {}={} ignored: the mode it applies to has no adjustable setpoint", sensorName,
                    payload);
            return;
        }
        purgeExpired();
        desired.remove(setting); // Re-inserted last: replayed in arrival order
        desired.put(setting, new Desired(setting, payload, clockNanos.getAsLong()));
        if (!link.isConnected()) {
            logger.warn("Command {}={} postponed: thermostat {} is not connected, it will be sent on reconnection "
                    + "within {} min", sensorName, payload, name, TimeUnit.NANOSECONDS.toMinutes(replayMaxAgeNanos));
        } else {
            logger.info("Command {}={} queued until thermostat {} reports its mode", sensorName, payload, name);
        }
    }

    /**
     * The setting a command changes: its sensor name, except set_temperature_target, which changes
     * the setpoint of the mode the thermostat is in:
     * - after a pending mode change, the setpoint of that mode, or TARGET_AFTER_MODE if it depends
     * on the schedule; null for OFF;
     * - otherwise, if the mode is fresh (synced), the current setpoint;
     * - otherwise set_temperature_target, resolved with the mode the thermostat reports when it is
     * replayed (the mode may have changed while it was disconnected).
     */
    private String setting(String sensorName, String payload) {
        if (!CHANNEL_SET_TARGET_TEMP.equals(sensorName)) {
            return sensorName;
        }
        Desired mode = desired.get(CHANNEL_CONTROL_MODE);
        if (mode != null) {
            if (CONTROL_MODE_OFF.equals(mode.payload())) {
                return null;
            }
            String setpoint = setpointOfMode(mode.payload());
            return setpoint != null ? setpoint : TARGET_AFTER_MODE;
        }
        if (synced && Arrays.asList(TEMP_SETPOINTS).contains(currentSetpointCh)) {
            return currentSetpointCh;
        }
        return CHANNEL_SET_TARGET_TEMP;
    }

    private static String setpointOfMode(String mode) {
        for (int i = 0; i < SETPOINT_CHANNELS_BY_MODE.length; i += 2) {
            if (SETPOINT_CHANNELS_BY_MODE[i].equals(mode)) {
                return SETPOINT_CHANNELS_BY_MODE[i + 1];
            }
        }
        return null;
    }

    private void purgeExpired() {
        long now = clockNanos.getAsLong();
        Iterator<Desired> it = desired.values().iterator();
        while (it.hasNext()) {
            Desired d = it.next();
            if (now - d.receivedAtNanos() > replayMaxAgeNanos) {
                logger.warn("Command {}={} dropped: thermostat {} did not reconnect within {} min", d.sensorName(),
                        d.payload(), name, TimeUnit.NANOSECONDS.toMinutes(replayMaxAgeNanos));
                it.remove();
            }
        }
    }

    /**
     * Sends the postponed commands in arrival order. A target temperature sent before a mode change
     * goes to the setpoint of the mode reported now; one sent after a mode change that depends on
     * the schedule waits for the thermostat to report the new mode.
     */
    private void replay() {
        purgeExpired();
        if (desired.isEmpty()) {
            replayedMode = null;
            return;
        }
        Desired mode = desired.get(CHANNEL_CONTROL_MODE);
        if (mode != null) {
            replayedMode = mode.payload();
        }
        // Already in the requested mode: the thermostat has no new mode to report
        boolean modeChanging = replayedMode != null && !replayedMode.equals(currentModeName);
        List<String> settings = new ArrayList<>(desired.keySet());
        List<Desired> commands = new ArrayList<>();
        for (int i = 0; i < settings.size(); i++) {
            String setting = settings.get(i);
            Desired d = desired.get(setting);
            if (TARGET_AFTER_MODE.equals(setting)) {
                if (modeChanging) {
                    continue; // Kept until the thermostat reports the new mode (modeReported)
                }
                d = new Desired(CHANNEL_SET_TARGET_TEMP, d.payload(), d.receivedAtNanos());
            } else if (CHANNEL_SET_TARGET_TEMP.equals(setting)
                    && settings.subList(i + 1, settings.size()).contains(currentSetpointCh)) {
                desired.remove(setting); // That setpoint is set explicitly afterwards
                continue;
            }
            desired.remove(setting);
            commands.add(d);
        }
        if (!desired.containsKey(TARGET_AFTER_MODE)) {
            replayedMode = null;
        }
        for (Desired d : commands) {
            logger.info("Sending command {}={} postponed while thermostat {} was disconnected", d.sensorName(),
                    d.payload(), name);
            try {
                apply(d.sensorName(), d.payload());
            } catch (RuntimeException e) {
                logger.warn("Postponed command {}={} for thermostat {} failed: {}", d.sensorName(), d.payload(), name,
                        e.toString());
            }
        }
    }

    // ---- Commands to packets (actor thread)

    private void apply(String sensorName, String payload) {
        switch (sensorName) {
            case CHANNEL_CONTROL_MODE:
                setMode(payload);
                break;
            case CHANNEL_SET_TARGET_TEMP:
                if (Arrays.asList(TEMP_SETPOINTS).contains(currentSetpointCh)) {
                    apply(currentSetpointCh, payload);
                } else if (currentSetpointCh.isEmpty()) {
                    // The target temperature goes to the setpoint of the current mode, still unknown
                    logger.warn("Command {}={} ignored: thermostat {} has not reported its mode yet", sensorName,
                            payload, name);
                } else {
                    logger.warn("Command {}={} ignored: the current mode of thermostat {} has no adjustable "
                            + "setpoint ({})", sensorName, payload, name, currentSetpointCh);
                }
                break;
            case CHANNEL_WEEK_SCHEDULE:
                ScheduleManager writeScheduleManager = new ScheduleManager();
                writeScheduleManager.fromJson(payload);
                Map<String, byte[]> parts = writeScheduleManager.splitScheduleToParts();
                // Clean up the schedule first
                sendSchedule(ScheduleManager.getZeroScheduleWeek1(), ScheduleManager.getZeroScheduleWeek2());
                sendSchedule(parts.get("firstPart"), parts.get("secondPart"));
                break;
            case CHANNEL_SETPOINT_WARNING:
                setTemperature(DOMINION_HEATING, HEATING_LOW_TEMPERATURE_WARNING, payload);
                break;
            case CHANNEL_SETPOINT_COMFORT:
                setTemperature(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_COMFORT, payload);
                break;
            case CHANNEL_SETPOINT_ECONOMY:
                setTemperature(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_ECONOMY, payload);
                break;
            case CHANNEL_SETPOINT_MANUAL:
                setTemperature(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_MANUAL, payload);
                break;
            case CHANNEL_SETPOINT_TEMPORARY:
                setTemperature(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_TEMPORARY, payload);
                break;
            case CHANNEL_SETPOINT_AWAY:
                setTemperature(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_AWAY, payload);
                break;
            case CHANNEL_SETPOINT_ANTIFREEZE:
                setTemperature(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_FROST_PROTECTION, payload);
                break;
            case CHANNEL_SETPOINT_MIN_FLOOR:
                setTemperature(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_FLOOR_COMFORT, payload);
                break;
            case CHANNEL_SETPOINT_MAX_FLOOR:
                setTemperature(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_MAX_FLOOR, payload);
                break;
            case CHANNEL_BRIGHTNESS:
                sendPacket(new Dominion.Packet(DOMINION_SYSTEM, SYSTEM_UI_BRIGTHNESS,
                        new BigDecimal(payload.trim()).byteValue()));
                break;
            case CHANNEL_SETPOINT_MIN_FLOOR_ENABLE:
                setSwitch(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_FLOOR_COMFORT_ENABLED, payload);
                break;
            case CHANNEL_WINDOW_DETECTION:
                setSwitch(DOMINION_SYSTEM, SYSTEM_WINDOW_OPEN, payload);
                break;
            case CHANNEL_FORECAST:
                setSwitch(DOMINION_SYSTEM, SYSTEM_INFO_FORECAST_ENABLED, payload);
                break;
            case CHANNEL_SCREEN_LOCK:
                setSwitch(DOMINION_SYSTEM, SYSTEM_UI_SAFETY_LOCK, payload);
                break;
            // Read-only channels: any command requests a refresh
            case CHANNEL_TEMPERATURE_FLOOR:
                sendRefresh(DOMINION_HEATING, HEATING_TEMPERATURE_FLOOR);
                break;
            case CHANNEL_TEMPERATURE_ROOM:
                sendRefresh(DOMINION_HEATING, HEATING_TEMPERATURE_ROOM);
                break;
            case CHANNEL_CONTROL_STATE:
                sendRefresh(DOMINION_SCHEDULER, SCHEDULER_CONTROL_INFO);
                break;
            case CHANNEL_WINDOW_OPEN:
                sendRefresh(DOMINION_SYSTEM, SYSTEM_INFO_WINDOW_OPEN_DETECTION);
                break;
            case CHANNEL_HEATING_STATE:
                sendRefresh(DOMINION_SYSTEM, SYSTEM_HEATING_INFO);
                break;
            case CHANNEL_ON_TIME_7_DAYS:
                sendRefresh(DOMINION_LOGS, LOG_ENERGY_CONSUMPTION_7DAYS);
                break;
            case CHANNEL_ON_TIME_30_DAYS:
                sendRefresh(DOMINION_LOGS, LOG_ENERGY_CONSUMPTION_30DAYS);
                break;
            case CHANNEL_ON_TIME_TOTAL:
                sendRefresh(DOMINION_SYSTEM, SYSTEM_RUNTIME_INFO_RELAY_ON_TIME);
                break;
            case CHANNEL_DISCONNECTED:
            case CHANNEL_SHORTED:
            case CHANNEL_OVERHEAT:
            case CHANNEL_UNRECOVERABLE:
                sendRefresh(DOMINION_SYSTEM, SYSTEM_ALARM_INFO);
                break;
            default:
                logger.info("Command for unknown sensorName: {}", sensorName);
                break;
        }
    }

    private void send(byte[] data) {
        link.send(data);
    }

    private void sendPacket(Dominion.Packet pkt) {
        send(pkt.getBuffer());
    }

    private void sendRefresh(int msgClass, int msgCode) {
        sendPacket(new Dominion.Packet(msgClass, msgCode));
    }

    private void setTemperature(int msgClass, int msgCode, String payload) {
        sendPacket(new Dominion.Packet(msgClass, msgCode, new BigDecimal(payload.trim()).doubleValue()));
    }

    private void setSwitch(int msgClass, int msgCode, String payload) {
        switch (payload.trim().toUpperCase()) {
            case "ON", "1", "TRUE" -> sendPacket(new Dominion.Packet(msgClass, msgCode, true));
            case "OFF", "0", "FALSE" -> sendPacket(new Dominion.Packet(msgClass, msgCode, false));
            default -> throw new IllegalArgumentException("ON or OFF expected");
        }
    }

    private void sendSchedule(byte[] week, byte[] week2) {
        sendPacket(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_WEEK, week));
        sendPacket(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_WEEK_2, week2));
    }

    private void setMode(String mode) {
        try {
            // We are going to send more than one packet, let's collect them and send together
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();

            // In "special" modes (Off, Pause, Vacation) the thermostat ignores other mode
            // commands; we first need to cancel this mode. We also check if the same mode is
            // requested and just bail out in such a case.
            switch (currentMode) {
                case ControlState.Configuring:
                case ControlState.Fatal:
                    return; // I think we cannot do much here

                case ControlState.Vacation:
                    if (mode.equals(CONTROL_MODE_VACATION)) {
                        return;
                    }
                    // Original app resets both scheduled period and PLANNED flag, we do the same.
                    buffer.write(new DeviSmart.AwayPacket(null, null).getBuffer());
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_AWAY_ISPLANNED, false).getBuffer());
                    break;

                case ControlState.Pause:
                    if (mode.equals(CONTROL_MODE_PAUSE)) {
                        return;
                    }
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_MODE,
                            ControlMode.FROST_PROTECTION_OFF).getBuffer());
                    break;

                case ControlState.Off:
                    if (mode.equals(CONTROL_MODE_OFF)) {
                        return;
                    }
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_MODE,
                            ControlMode.OFF_STATE_OFF).getBuffer());
                    break;

                case ControlState.AtHomeOverride:
                    if (mode.equals(CONTROL_MODE_OVERRIDE)) {
                        return;
                    }
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_MODE,
                            ControlMode.TEMPORARY_HOME_OFF).getBuffer());
                    break;
            }

            switch (mode) {
                case CONTROL_MODE_MANUAL:
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_MODE,
                            ControlMode.WEEKLY_SCHEDULE_OFF).getBuffer());
                    break;
                case CONTROL_MODE_OVERRIDE:
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_MODE,
                            ControlMode.TEMPORARY_HOME_ON).getBuffer());
                    break;
                case CONTROL_MODE_SCHEDULE:
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_MODE,
                            ControlMode.WEEKLY_SCHEDULE_ON).getBuffer());
                    break;
                case CONTROL_MODE_VACATION:
                    // In order to enter vacation mode immediately we need to reset scheduled time
                    // period and set PLANNED to true.
                    buffer.write(new DeviSmart.AwayPacket(null, null).getBuffer());
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_AWAY_ISPLANNED, true).getBuffer());
                    break;
                case CONTROL_MODE_PAUSE:
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_MODE,
                            ControlMode.FROST_PROTECTION_ON).getBuffer());
                    break;
                case CONTROL_MODE_OFF:
                    buffer.write(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_MODE,
                            ControlMode.OFF_STATE_ON).getBuffer());
                    break;
            }

            send(buffer.toByteArray());
        } catch (IOException e) {
            // We should never get here
            logger.warn("Error building control mode packet(s): {}", e.toString());
        }
    }

    // ---- Packets to channel values (actor thread)

    private void report(String channel, String value) {
        listener.report(channel, value);
    }

    // Formatted like openHAB's DecimalType, as published before
    private static String decimal(double value) {
        return BigDecimal.valueOf(value).toPlainString();
    }

    /** Only reported when it changes. */
    private void reportProperty(String name, String value) {
        if (value != null && !value.equals(properties.put(name, value))) {
            report(name, value);
        }
    }

    private void reportTemperature(String ch, double temp) {
        logger.trace("Received {} = {}", ch, temp);

        // Target temperature of the climate entity
        if (ch.equals(currentSetpointCh) && currentTargetTemp != temp) {
            currentTargetTemp = temp;
            report(CHANNEL_TARGET_TEMP, decimal(currentTargetTemp));
        }

        report(ch, decimal(temp));

        // Regulation type: room = 0, floor = 1, room + floor = 2
        if (currentRegulationType == 0 || currentRegulationType == 2) {
            if (ch.equals(CHANNEL_TEMPERATURE_ROOM)) {
                report(CHANNEL_CURRENT_TEMP, decimal(temp));
            }
        } else if (ch.equals(CHANNEL_TEMPERATURE_FLOOR)) {
            report(CHANNEL_CURRENT_TEMP, decimal(temp));
        }
    }

    private void reportSwitch(String ch, boolean on) {
        logger.trace("Received {} = {}", ch, on);
        report(ch, on ? "ON" : "OFF");
    }

    private static String selectSetpointChannelByModeAndState(String mode, String state) {
        switch (mode) {
            case CONTROL_MODE_MANUAL:
                return CHANNEL_SETPOINT_MANUAL;
            case CONTROL_MODE_SCHEDULE:
                switch (state) {
                    case "OVERRIDE":
                        return CHANNEL_SETPOINT_TEMPORARY;
                    case "HOME":
                        return CHANNEL_SETPOINT_COMFORT;
                    default: // AWAY
                        return CHANNEL_SETPOINT_ECONOMY;
                }
            case CONTROL_MODE_VACATION:
                return CHANNEL_SETPOINT_AWAY;
            case CONTROL_MODE_PAUSE:
                return CHANNEL_SETPOINT_ANTIFREEZE;
            case CONTROL_MODE_OVERRIDE:
                return CHANNEL_SETPOINT_TEMPORARY;
            case CONTROL_MODE_OFF:
                return "OFF";
            default:
                return "UNKNOWN";
        }
    }

    private void reportControlInfo(byte info) {
        // Modes corresponding to states below
        final String[] CONTROL_MODES = { "", CONTROL_MODE_MANUAL, CONTROL_MODE_SCHEDULE, CONTROL_MODE_SCHEDULE,
                CONTROL_MODE_VACATION, "", CONTROL_MODE_PAUSE, CONTROL_MODE_OFF, CONTROL_MODE_OVERRIDE };
        final String[] CONTROL_STATES = { "CONFIGURING", "MANUAL", "HOME", "AWAY", "VACATION", "FATAL", "PAUSE", "OFF",
                "OVERRIDE" };
        String mode, state;

        currentMode = info;

        if (info >= ControlState.Configuring && info <= ControlState.AtHomeOverride) {
            mode = CONTROL_MODES[info];
            state = CONTROL_STATES[info];

            currentSetpointCh = selectSetpointChannelByModeAndState(mode, state);
            reportProperty(CHANNEL_ACTIVE_SETPOINT, currentSetpointCh);

            if (Arrays.asList(TEMP_SETPOINTS).contains(currentSetpointCh)) {
                // The thermostat answers with the current value of this setpoint
                sendRefresh(DOMINION_SCHEDULER, setpointMsgCode(currentSetpointCh));
            } else {
                // OFF or UNKNOWN
                currentTargetTemp = 0;
                report(CHANNEL_TARGET_TEMP, "0");
            }
        } else {
            mode = "";
            state = "";
            currentSetpointCh = "";
        }

        logger.trace("Received {} = {}", CHANNEL_CONTROL_STATE, state);

        currentModeName = mode;
        report(CHANNEL_CONTROL_MODE, mode);
        report(CHANNEL_CONTROL_STATE, state);

        modeReported();
    }

    private static int setpointMsgCode(String channel) {
        switch (channel) {
            case CHANNEL_SETPOINT_COMFORT:
                return SCHEDULER_SETPOINT_COMFORT;
            case CHANNEL_SETPOINT_ECONOMY:
                return SCHEDULER_SETPOINT_ECONOMY;
            case CHANNEL_SETPOINT_MANUAL:
                return SCHEDULER_SETPOINT_MANUAL;
            case CHANNEL_SETPOINT_TEMPORARY:
                return SCHEDULER_SETPOINT_TEMPORARY;
            case CHANNEL_SETPOINT_AWAY:
                return SCHEDULER_SETPOINT_AWAY;
            default: // CHANNEL_SETPOINT_ANTIFREEZE
                return SCHEDULER_SETPOINT_FROST_PROTECTION;
        }
    }

    private void reportFirmware() {
        if (firmwareVer != null && firmwareBuild != -1) {
            reportProperty("sys_firmware_version", firmwareVer + "." + firmwareBuild);
        }
    }

    void packet(Dominion.Packet pkt) {
        switch (pkt.getMsgCode()) {
            case HEATING_TEMPERATURE_FLOOR:
                reportTemperature(CHANNEL_TEMPERATURE_FLOOR, pkt.getDecimal());
                break;
            case HEATING_TEMPERATURE_ROOM:
                reportTemperature(CHANNEL_TEMPERATURE_ROOM, pkt.getDecimal());
                break;
            case HEATING_LOW_TEMPERATURE_WARNING:
                reportTemperature(CHANNEL_SETPOINT_WARNING, pkt.getDecimal());
                break;
            case SCHEDULER_SETPOINT_COMFORT:
                reportTemperature(CHANNEL_SETPOINT_COMFORT, pkt.getDecimal());
                break;
            case SCHEDULER_SETPOINT_ECONOMY:
                reportTemperature(CHANNEL_SETPOINT_ECONOMY, pkt.getDecimal());
                break;
            case SCHEDULER_SETPOINT_MANUAL:
                reportTemperature(CHANNEL_SETPOINT_MANUAL, pkt.getDecimal());
                break;
            case SCHEDULER_SETPOINT_TEMPORARY:
                reportTemperature(CHANNEL_SETPOINT_TEMPORARY, pkt.getDecimal());
                break;
            case SCHEDULER_SETPOINT_AWAY:
                reportTemperature(CHANNEL_SETPOINT_AWAY, pkt.getDecimal());
                break;
            case SCHEDULER_SETPOINT_FROST_PROTECTION:
                reportTemperature(CHANNEL_SETPOINT_ANTIFREEZE, pkt.getDecimal());
                break;
            case SCHEDULER_SETPOINT_FLOOR_COMFORT:
                reportTemperature(CHANNEL_SETPOINT_MIN_FLOOR, pkt.getDecimal());
                break;
            case SCHEDULER_SETPOINT_MAX_FLOOR:
                reportTemperature(CHANNEL_SETPOINT_MAX_FLOOR, pkt.getDecimal());
                break;
            case SCHEDULER_WEEK:
            case SCHEDULER_WEEK_2:
                if (scheduleManager.putScheduleBytes(pkt.getArray())) {
                    reportProperty(CHANNEL_WEEK_SCHEDULE, scheduleManager.toJson());
                }
                break;
            case SYSTEM_HEATING_INFO:
                reportSwitch(CHANNEL_HEATING_STATE, pkt.getBoolean());
                break;
            case SCHEDULER_SETPOINT_FLOOR_COMFORT_ENABLED:
                reportSwitch(CHANNEL_SETPOINT_MIN_FLOOR_ENABLE, pkt.getBoolean());
                break;
            case SYSTEM_WINDOW_OPEN:
                reportSwitch(CHANNEL_WINDOW_DETECTION, pkt.getBoolean());
                break;
            case SYSTEM_INFO_WINDOW_OPEN_DETECTION:
                reportSwitch(CHANNEL_WINDOW_OPEN, pkt.getBoolean());
                break;
            case SYSTEM_INFO_FORECAST_ENABLED:
                reportSwitch(CHANNEL_FORECAST, pkt.getBoolean());
                break;
            case SYSTEM_UI_SAFETY_LOCK:
                reportSwitch(CHANNEL_SCREEN_LOCK, pkt.getBoolean());
                break;
            case SYSTEM_UI_BRIGTHNESS:
                report(CHANNEL_BRIGHTNESS, String.valueOf(pkt.getByte()));
                break;
            case SCHEDULER_CONTROL_INFO:
                reportControlInfo(pkt.getByte());
                break;
            case LOG_ENERGY_CONSUMPTION_7DAYS:
                reportOnTime(CHANNEL_ON_TIME_7_DAYS, CHANNEL_ON_TIME_7_DAYS_KWH, pkt.getInt());
                break;
            case LOG_ENERGY_CONSUMPTION_30DAYS:
                reportOnTime(CHANNEL_ON_TIME_30_DAYS, CHANNEL_ON_TIME_30_DAYS_KWH, pkt.getInt());
                break;
            case SYSTEM_RUNTIME_INFO_RELAY_ON_TIME:
                reportOnTime(CHANNEL_ON_TIME_TOTAL, CHANNEL_ON_TIME_TOTAL_KWH, pkt.getInt());
                break;
            case SYSTEM_ALARM_INFO:
                byte alarms = pkt.getByte();
                for (int i = 0; i < ALARM_CHANNELS.length; i++) {
                    reportSwitch(ALARM_CHANNELS[i], (alarms & (1 << i)) != 0);
                }
                break;
            case GLOBAL_HARDWAREREVISION:
                reportProperty("sys_hardware_version", pkt.getVersion().toString());
                break;
            case GLOBAL_SOFTWAREREVISION:
                firmwareVer = pkt.getVersion();
                reportFirmware();
                break;
            case GLOBAL_SOFTWAREBUILDREVISION:
                firmwareBuild = Short.toUnsignedInt(pkt.getShort());
                reportFirmware();
                break;
            case GLOBAL_SERIALNUMBER:
                reportProperty("sys_serial_number", String.valueOf(pkt.getInt()));
                break;
            case GLOBAL_PRODUCTIONDATE:
                reportProperty("sys_production_date", DateFormat.getDateTimeInstance().format(pkt.getDate(0)));
                break;
            case MDG_CONNECTION_COUNT:
                reportProperty("sys_connection_count", String.valueOf(pkt.getByte()));
                break;
            case WIFI_CONNECTED_STRENGTH:
                reportProperty("sys_wifi_strength", String.valueOf(pkt.getShort()));
                break;
            case WIFI_CONNECT_SSID:
                reportProperty("sys_wifi_connect_ssid", pkt.getString());
                break;
            case SYSTEM_HOUSE_NAME:
                reportProperty("sys_house_name", pkt.getString());
                break;
            case SYSTEM_ROOM_NAME:
                reportProperty("sys_room_name", pkt.getString());
                break;
            case SYSTEM_RUNTIME_INFO_RELAY_COUNT:
                reportProperty("sys_relay_on_count", String.valueOf(pkt.getInt()));
                break;
            case SYSTEM_RUNTIME_INFO_SYSTEM_RUNTIME:
                reportProperty("sys_run_time", formatDuration(pkt.getInt()));
                break;
            case SYSTEM_INFO_BREAKOUT:
                reportProperty(CHANNEL_BREAKOUT, pkt.getBoolean() ? "ON" : "OFF");
                break;
            case SYSTEM_WIZARD_INFO:
                WizardInfo config = pkt.getWizardInfo();
                currentRegulationType = config.regulationType;
                reportProperty("sys_info_sensor_type", numToString(SENSOR_TYPES, config.sensorType));
                reportProperty("sys_info_regulation_type", numToString(REGULATION_TYPES, config.regulationType));
                reportProperty("sys_info_floor_type", numToString(FLOOR_TYPES, config.flooringType));
                reportProperty("sys_info_room_type", numToString(ROOM_TYPES, config.roomType));
                reportProperty("sys_info_output_power",
                        config.outputPower == WizardInfo.EXTERNAL_RELAY ? "External relay"
                                : String.valueOf(config.outputPower));
                if (config.outputPower != WizardInfo.EXTERNAL_RELAY) {
                    readOutputPower = config.outputPower;
                }
                break;
            default:
                // MDG_CONNECTED_TO_SERVER among others: not reported. Its value does not reflect
                // the connection (some thermostats send ON, OFF, OFF every ~7 s while their data
                // keeps flowing); binary_sensor_device_connected does
                break;
        }
    }

    private void reportOnTime(String channel, String kwhChannel, int seconds) {
        logger.trace("Received {} = {}", channel, seconds);
        report(channel, String.valueOf(seconds));
        if (readOutputPower > 0) {
            reportProperty(kwhChannel, secondsToKWh(seconds, readOutputPower));
        }
    }

    // Convert duration in seconds to (years, days, hours, minutes), just like the original
    // application.
    private static String formatDuration(int seconds) {
        long d = Integer.toUnsignedLong(seconds);
        long years = d / 31536000;
        long d2 = d % 31536000;
        long days = d2 / 86400;
        long d3 = d2 % 86400;
        long hours = d3 / 3600;
        long minutes = (d3 % 3600) / 60;

        return years + " y " + days + " d " + hours + " h " + minutes + " m";
    }

    private static String secondsToKWh(int seconds, double outputPower) {
        return String.format("%.2f", seconds / 3600.0 * outputPower / 1000.0);
    }

    private static String numToString(String[] table, int value) {
        return value < 0 || value >= table.length ? "Unknown (" + value + ")" : table[value];
    }

    private static final String[] SENSOR_TYPES = { "Aube 10K", "Devi 15K", "Eberle 33K", "Ensto 47K", "Fenix 10K",
            "OJ 12K", "Raychem 10K", "Teplolux 6.8K", "WarmUp 12K" };
    private static final String[] REGULATION_TYPES = { "Room", "Floor", "Room + floor" };
    private static final String[] FLOOR_TYPES = { "Tiles", "Hardwood", "Laminate", "Carpet" };
    private static final String[] ROOM_TYPES = { "Bathroom", "Kitchen", "Living room", "Bedroom" };
}
