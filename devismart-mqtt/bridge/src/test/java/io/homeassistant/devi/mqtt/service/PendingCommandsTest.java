package io.homeassistant.devi.mqtt.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class PendingCommandsTest {

    private static final long MAX_AGE_MS = TimeUnit.MINUTES.toMillis(10);

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final PendingCommands pending = new PendingCommands(MAX_AGE_MS, now::get);
    private final List<InputCommand> expired = new ArrayList<>();

    private static InputCommand command(String deviceId, String sensorName, String payload) {
        return InputCommand.parse("devi/command/" + deviceId + "/" + sensorName, payload);
    }

    private static List<String> payloads(List<InputCommand> commands) {
        return commands.stream().map(c -> c.sensorName + "=" + c.payload).toList();
    }

    @Test
    void replaysInArrivalOrderKeepingTheLastValuePerSetting() {
        pending.add(command("1", "set_temperature_target", "20"));
        pending.add(command("1", "select_control_mode", "MANUAL"));
        pending.add(command("1", "set_temperature_target", "22"));

        List<InputCommand> replay = pending.take("1", expired);

        assertEquals(List.of("select_control_mode=MANUAL", "set_temperature_target=22"), payloads(replay));
        assertTrue(expired.isEmpty());
    }

    @Test
    void commandsOlderThanTheMaxAgeExpire() {
        pending.add(command("1", "set_temperature_target", "20"));
        now.addAndGet(MAX_AGE_MS - 1000);
        pending.add(command("1", "select_control_mode", "MANUAL"));
        now.addAndGet(2000);

        List<InputCommand> replay = pending.take("1", expired);

        assertEquals(List.of("select_control_mode=MANUAL"), payloads(replay));
        assertEquals(List.of("set_temperature_target=20"), payloads(expired));
    }

    @Test
    void takeEmptiesTheDeviceOnly() {
        pending.add(command("1", "set_temperature_target", "20"));
        pending.add(command("2", "set_temperature_target", "21"));

        pending.take("1", expired);

        assertTrue(pending.take("1", expired).isEmpty());
        assertEquals(List.of("set_temperature_target=21"), payloads(pending.take("2", expired)));
    }

    @Test
    void aLiveCommandSupersedesThePendingOne() {
        pending.add(command("1", "set_temperature_target", "20"));
        pending.add(command("1", "select_control_mode", "MANUAL"));

        pending.remove("1", "set_temperature_target");

        assertEquals(List.of("select_control_mode=MANUAL"), payloads(pending.take("1", expired)));
    }

    @Test
    void presetAndControlModeAreTheSameSetting() {
        pending.add(command("1", "thermostat_preset", "AWAY"));
        pending.remove("1", "select_control_mode");
        assertTrue(pending.take("1", expired).isEmpty());

        pending.add(command("1", "select_control_mode", "MANUAL"));
        pending.add(command("1", "thermostat_preset", "AWAY"));
        assertEquals(List.of("thermostat_preset=AWAY"), payloads(pending.take("1", expired)));
    }

    @Test
    void keptCommandsStayPendingWithTheirAge() {
        pending.add(command("1", "select_control_mode", "MANUAL"));
        pending.add(command("1", "set_temperature_target", "22"));

        List<InputCommand> replay = pending.take("1", expired, c -> c.sensorName.equals("set_temperature_target"));

        assertEquals(List.of("select_control_mode=MANUAL"), payloads(replay));
        assertTrue(pending.has("1", "set_temperature_target"));
        assertFalse(pending.has("1", "select_control_mode"));

        now.addAndGet(MAX_AGE_MS + 1);
        assertTrue(pending.take("1", expired).isEmpty());
        assertEquals(List.of("set_temperature_target=22"), payloads(expired));
    }

    @Test
    void aLiveCommandSupersedesAKeptOne() {
        pending.add(command("1", "select_control_mode", "MANUAL"));
        pending.add(command("1", "set_temperature_target", "19"));
        pending.take("1", expired, c -> c.sensorName.equals("set_temperature_target"));

        pending.remove("1", "set_temperature_target"); // set_temperature_target=22 sent live

        assertTrue(pending.take("1", expired).isEmpty());
        assertTrue(expired.isEmpty());
    }

    @Test
    void anExpiredCommandIsNotPending() {
        pending.add(command("1", "select_control_mode", "MANUAL"));
        now.addAndGet(MAX_AGE_MS + 1);

        assertFalse(pending.has("1", "select_control_mode"));
    }

    @Test
    void maxAgeZeroDisablesTheReplay() {
        PendingCommands disabled = new PendingCommands(0, now::get);
        disabled.add(command("1", "set_temperature_target", "20"));

        assertFalse(disabled.isEnabled());
        assertTrue(disabled.take("1", expired).isEmpty());
    }
}
