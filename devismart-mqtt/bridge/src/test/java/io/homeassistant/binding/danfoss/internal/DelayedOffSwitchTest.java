package io.homeassistant.binding.danfoss.internal;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class DelayedOffSwitchTest {

    private static final long DELAY_MS = 200;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final List<Boolean> published = new CopyOnWriteArrayList<>();
    private final DelayedOffSwitch sw = new DelayedOffSwitch(scheduler, DELAY_MS, TimeUnit.MILLISECONDS,
            published::add);

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
    }

    @Test
    void onIsReportedAtOnceAndOnlyOnce() {
        sw.update(true);
        sw.update(true);

        assertEquals(List.of(true), published);
    }

    @Test
    void offIsReportedAfterTheDelay() throws InterruptedException {
        sw.update(true);
        sw.update(false);
        sw.update(false);
        assertEquals(List.of(true), published);

        Thread.sleep(DELAY_MS * 3);
        assertEquals(List.of(true, false), published);

        sw.update(false);
        Thread.sleep(DELAY_MS * 3);
        assertEquals(List.of(true, false), published);
    }

    @Test
    void onWithinTheDelayCancelsOff() throws InterruptedException {
        sw.update(true);
        // The thermostats' pattern: ON, OFF, OFF, repeated faster than the delay
        for (int i = 0; i < 5; i++) {
            sw.update(false);
            sw.update(false);
            // Short pause, so a slow CI runner still sends ON well before the delay
            Thread.sleep(DELAY_MS / 20);
            sw.update(true);
        }
        Thread.sleep(DELAY_MS * 3);

        assertEquals(List.of(true), published);
    }

    @Test
    void cancelDropsPendingOff() throws InterruptedException {
        sw.update(true);
        sw.update(false);
        sw.cancel();
        Thread.sleep(DELAY_MS * 3);

        assertEquals(List.of(true), published);
    }

    @Test
    void initialOffIsAlsoDelayed() throws InterruptedException {
        sw.update(false);
        assertEquals(List.of(), published);

        Thread.sleep(DELAY_MS * 3);
        assertEquals(List.of(false), published);
    }
}
