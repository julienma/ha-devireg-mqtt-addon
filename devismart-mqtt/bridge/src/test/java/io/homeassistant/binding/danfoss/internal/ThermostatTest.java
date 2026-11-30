package io.homeassistant.binding.danfoss.internal;

import static io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.MsgClass.*;
import static io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.MsgCode.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.ControlMode;
import io.homeassistant.binding.danfoss.internal.protocol.DeviSmart.ControlState;
import io.homeassistant.binding.danfoss.internal.protocol.Dominion;

class ThermostatTest {

    private static final long REPLAY_MINUTES = 10;

    private final ScheduledExecutorService actor = Executors.newSingleThreadScheduledExecutor();
    private final AtomicLong now = new AtomicLong(0);
    private final FakeLink link = new FakeLink();
    private final Map<String, String> reported = new LinkedHashMap<>();
    private final Thermostat thermostat = new Thermostat("123", actor, link, REPLAY_MINUTES, now::get,
            (channel, value) -> reported.put(channel, value));

    /** Records the packets written, not the data requests (refreshes). */
    private static class FakeLink implements Thermostat.Link {
        volatile boolean connected = false;
        final List<Dominion.Packet> sent = new CopyOnWriteArrayList<>();

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public void send(byte[] data) {
            // Each outgoing packet is prefixed with one byte: 0 to write, 1 to request data
            int offset = 0;
            while (offset < data.length) {
                boolean write = data[offset] == 0;
                Dominion.Packet pkt = new Dominion.Packet(data, offset + 1);
                if (write) {
                    sent.add(pkt);
                }
                offset += 1 + pkt.getLength();
            }
        }

        List<Integer> codes() {
            List<Integer> codes = new ArrayList<>();
            sent.forEach(p -> codes.add(p.getMsgCode()));
            return codes;
        }
    }

    @AfterEach
    void tearDown() {
        actor.shutdownNow();
    }

    private void flush() throws Exception {
        actor.submit(() -> {
        }).get(5, TimeUnit.SECONDS);
    }

    private void online() throws Exception {
        link.connected = true;
        thermostat.reportStatus(PeerStatus.ONLINE, PeerStatus.Detail.NONE, null);
        flush();
        link.sent.clear(); // The relay counter refresh
    }

    private void offline() throws Exception {
        link.connected = false;
        thermostat.reportStatus(PeerStatus.OFFLINE, PeerStatus.Detail.COMMUNICATION_ERROR, "Peer not connected");
        flush();
    }

    private void controlInfo(byte state) throws Exception {
        thermostat.handlePacket(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_INFO, state));
        flush();
    }

    private void command(String sensorName, String payload) throws Exception {
        thermostat.submit(sensorName, payload);
        flush();
    }

    private Dominion.Packet sent(int msgCode) {
        return link.sent.stream().filter(p -> p.getMsgCode() == msgCode).findFirst().orElseThrow();
    }

    @Test
    void reportsTheConnectionStatus() throws Exception {
        online();
        assertEquals("ON", reported.get("binary_sensor_device_connected"));
        assertEquals("ONLINE;NONE;null", reported.get("sensor_device_connected"));

        offline();
        assertEquals("OFF", reported.get("binary_sensor_device_connected"));
        assertEquals("OFFLINE;COMMUNICATION_ERROR;Peer not connected", reported.get("sensor_device_connected"));
    }

    @Test
    void reportsValuesFormattedAsBefore() throws Exception {
        online();
        controlInfo(ControlState.Manual);
        thermostat.handlePacket(new Dominion.Packet(DOMINION_HEATING, HEATING_TEMPERATURE_FLOOR, 19.5));
        thermostat.handlePacket(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_SETPOINT_MANUAL, 21.0));
        thermostat.handlePacket(new Dominion.Packet(DOMINION_SYSTEM, SYSTEM_HEATING_INFO, true));
        flush();

        assertEquals("MANUAL", reported.get("select_control_mode"));
        assertEquals("MANUAL", reported.get("sensor_control_state"));
        assertEquals("setpoint_manual", reported.get("sensor_active_setpoint"));
        assertEquals("19.5", reported.get("temperature_floor"));
        assertEquals("19.5", reported.get("temperature_current")); // Floor regulation by default
        assertEquals("21.0", reported.get("setpoint_manual"));
        assertEquals("21.0", reported.get("temperature_target"));
        assertEquals("ON", reported.get("binary_sensor_heating_state"));
    }

    @Test
    void appliesCommandsOnceTheModeIsKnown() throws Exception {
        online();
        controlInfo(ControlState.AtHome);
        link.sent.clear();

        command("set_temperature_target", "22.5");

        assertEquals(22.5, sent(SCHEDULER_SETPOINT_COMFORT).getDecimal());
    }

    @Test
    void presetSelectsTheMode() throws Exception {
        online();
        controlInfo(ControlState.AtHome);
        link.sent.clear();

        command("thermostat_preset", "SET OVERRIDE");

        assertEquals(ControlMode.TEMPORARY_HOME_ON, sent(SCHEDULER_CONTROL_MODE).getByte());
    }

    @Test
    void commandsForADisconnectedThermostatAreSentOnceItReportsItsMode() throws Exception {
        online();
        controlInfo(ControlState.Manual);
        offline();

        command("switch_screen_lock", "ON");
        command("setpoint_comfort", "20");
        assertTrue(link.sent.isEmpty());

        online();
        assertTrue(link.sent.isEmpty()); // Not before the mode is reported
        controlInfo(ControlState.Manual);

        assertTrue(sent(SYSTEM_UI_SAFETY_LOCK).getBoolean());
        assertEquals(20.0, sent(SCHEDULER_SETPOINT_COMFORT).getDecimal());
    }

    @Test
    void theLastValueOfASettingWins() throws Exception {
        command("setpoint_comfort", "20");
        command("setpoint_comfort", "21");
        online();
        controlInfo(ControlState.AtHome);

        assertEquals(1, link.codes().stream().filter(c -> c == SCHEDULER_SETPOINT_COMFORT).count());
        assertEquals(21.0, sent(SCHEDULER_SETPOINT_COMFORT).getDecimal());
    }

    @Test
    void postponedCommandsKeepTheirOrder() throws Exception {
        online();
        controlInfo(ControlState.AtHome);
        offline();

        command("setpoint_comfort", "20");
        command("select_control_mode", "MANUAL");
        command("setpoint_economy", "17");
        online();
        controlInfo(ControlState.AtHome);

        assertEquals(List.of(SCHEDULER_SETPOINT_COMFORT, SCHEDULER_CONTROL_MODE, SCHEDULER_SETPOINT_ECONOMY),
                link.codes());
    }

    @Test
    void aPostponedTargetGoesToTheModeReportedOnReconnection() throws Exception {
        online();
        controlInfo(ControlState.AtHome); // Comfort
        offline();

        command("set_temperature_target", "18");
        online();
        controlInfo(ControlState.Away); // The schedule moved on while disconnected

        assertEquals(List.of(SCHEDULER_SETPOINT_ECONOMY), link.codes());
        assertEquals(18.0, sent(SCHEDULER_SETPOINT_ECONOMY).getDecimal());
    }

    @Test
    void theModeReportedBeforeTheOnlineStatusCounts() throws Exception {
        // The thermostat's first data can be handled before its ONLINE status
        link.connected = true;
        thermostat.handlePacket(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_INFO, ControlState.AtHome));
        thermostat.reportStatus(PeerStatus.ONLINE, PeerStatus.Detail.NONE, null);
        flush();

        command("set_temperature_target", "21");

        assertEquals(21.0, sent(SCHEDULER_SETPOINT_COMFORT).getDecimal());
    }

    @Test
    void switchesAcceptTheUsualPayloads() throws Exception {
        online();
        controlInfo(ControlState.AtHome);
        link.sent.clear();

        command("switch_screen_lock", "1");
        command("switch_forecast", "false");

        assertTrue(sent(SYSTEM_UI_SAFETY_LOCK).getBoolean());
        assertFalse(sent(SYSTEM_INFO_FORECAST_ENABLED).getBoolean());
    }

    @Test
    void aTargetTemperatureGoesToTheSetpointOfTheModeItWasSentIn() throws Exception {
        online();
        controlInfo(ControlState.AtHome); // Comfort setpoint
        offline();

        command("set_temperature_target", "19"); // Comfort
        command("select_control_mode", "MANUAL");
        command("set_temperature_target", "22"); // Manual
        online();
        controlInfo(ControlState.AtHome);

        assertEquals(19.0, sent(SCHEDULER_SETPOINT_COMFORT).getDecimal());
        assertEquals(22.0, sent(SCHEDULER_SETPOINT_MANUAL).getDecimal());
    }

    @Test
    void aTargetTemperatureForTheScheduleWaitsForItsState() throws Exception {
        online();
        controlInfo(ControlState.Manual);
        offline();

        command("select_control_mode", "SCHEDULE");
        command("set_temperature_target", "18"); // Comfort or economy: unknown yet
        online();
        controlInfo(ControlState.Manual);
        assertEquals(List.of(SCHEDULER_CONTROL_MODE), link.codes());

        controlInfo(ControlState.Away); // The thermostat applied the schedule

        assertEquals(18.0, sent(SCHEDULER_SETPOINT_ECONOMY).getDecimal());
    }

    @Test
    void aTargetTemperatureForTheScheduleIgnoresAStaleModeReport() throws Exception {
        online();
        controlInfo(ControlState.Manual);
        offline();

        command("select_control_mode", "SCHEDULE");
        command("set_temperature_target", "18");
        online();
        controlInfo(ControlState.Manual);
        controlInfo(ControlState.Manual); // Answer to a request sent before the mode change
        assertEquals(List.of(SCHEDULER_CONTROL_MODE), link.codes());

        controlInfo(ControlState.AtHome);

        assertEquals(18.0, sent(SCHEDULER_SETPOINT_COMFORT).getDecimal());
        assertFalse(link.codes().contains(SCHEDULER_SETPOINT_MANUAL));
    }

    @Test
    void aTargetTemperatureForTheCurrentScheduleGoesOutAtOnce() throws Exception {
        online();
        controlInfo(ControlState.Away);
        offline();

        command("select_control_mode", "SCHEDULE"); // Already the mode: no new state will come
        command("set_temperature_target", "18");
        online();
        controlInfo(ControlState.Away);

        assertEquals(18.0, sent(SCHEDULER_SETPOINT_ECONOMY).getDecimal());
    }

    @Test
    void aCommandRacingADisconnectionIsPostponed() throws Exception {
        online();
        controlInfo(ControlState.AtHome);
        link.connected = false; // Dropped, the status not reported yet
        link.sent.clear();

        command("setpoint_comfort", "20");
        assertTrue(link.sent.isEmpty());

        offline();
        online();
        controlInfo(ControlState.AtHome);

        assertEquals(20.0, sent(SCHEDULER_SETPOINT_COMFORT).getDecimal());
    }

    @Test
    void commandsOlderThanTheReplayWindowAreDropped() throws Exception {
        command("setpoint_comfort", "20");
        now.addAndGet(TimeUnit.MINUTES.toNanos(REPLAY_MINUTES) + 1);
        command("setpoint_economy", "17");
        online();
        controlInfo(ControlState.AtHome);

        assertEquals(List.of(SCHEDULER_SETPOINT_ECONOMY), link.codes());
    }

    @Test
    void aLaterExplicitSetpointSupersedesAPendingTarget() throws Exception {
        online();
        controlInfo(ControlState.AtHome);
        offline();
        command("set_temperature_target", "19");
        online();

        command("setpoint_comfort", "22"); // Live, but the mode is not reported yet: queued too
        controlInfo(ControlState.AtHome);

        assertEquals(1, link.codes().stream().filter(c -> c == SCHEDULER_SETPOINT_COMFORT).count());
        assertEquals(22.0, sent(SCHEDULER_SETPOINT_COMFORT).getDecimal());
    }

    @Test
    void postponedCommandsGoOutIfTheModeIsNeverReported() throws Exception {
        command("switch_screen_lock", "ON");
        online();

        actor.submit(thermostat::syncTimedOut).get(5, TimeUnit.SECONDS);

        assertTrue(sent(SYSTEM_UI_SAFETY_LOCK).getBoolean());
    }

    @Test
    void withoutReplayCommandsForADisconnectedThermostatAreDropped() throws Exception {
        Thermostat noReplay = new Thermostat("123", actor, link, 0, now::get, (channel, value) -> {
        });
        noReplay.submit("setpoint_comfort", "20");
        flush();
        link.connected = true;
        noReplay.reportStatus(PeerStatus.ONLINE, PeerStatus.Detail.NONE, null);
        noReplay.handlePacket(new Dominion.Packet(DOMINION_SCHEDULER, SCHEDULER_CONTROL_INFO, ControlState.AtHome));
        flush();

        assertFalse(link.codes().contains(SCHEDULER_SETPOINT_COMFORT));
    }

    @Test
    void anInvalidCommandIsOnlyLogged() throws Exception {
        online();
        controlInfo(ControlState.AtHome);
        link.sent.clear();

        command("switch_screen_lock", "maybe");
        command("setpoint_comfort", "20");

        assertEquals(List.of(SCHEDULER_SETPOINT_COMFORT), link.codes());
    }
}
