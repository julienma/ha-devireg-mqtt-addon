package io.homeassistant.binding.danfoss.internal;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * A boolean state that reports ON at once and OFF only once it has lasted {@code offDelay}, and only
 * reports changes. Used for MDG_CONNECTED_TO_SERVER, which some thermostats send as ON, OFF, OFF
 * every ~7 s while their data keeps flowing through the cloud.
 */
@NonNullByDefault
public class DelayedOffSwitch {

    private final ScheduledExecutorService scheduler;
    private final long offDelayMs;
    private final Consumer<Boolean> publisher;

    private @Nullable Boolean state;
    private @Nullable ScheduledFuture<?> pendingOff;

    /** {@code publisher} is called with the lock of this object held, so reports are never reordered. */
    public DelayedOffSwitch(ScheduledExecutorService scheduler, long offDelay, TimeUnit unit,
            Consumer<Boolean> publisher) {
        this.scheduler = scheduler;
        this.offDelayMs = unit.toMillis(offDelay);
        this.publisher = publisher;
    }

    public synchronized void update(boolean on) {
        if (on) {
            cancel();
            if (!Boolean.TRUE.equals(state)) {
                state = true;
                publisher.accept(true);
            }
        } else if (!Boolean.FALSE.equals(state) && pendingOff == null) {
            pendingOff = scheduler.schedule(this::reportOff, offDelayMs, TimeUnit.MILLISECONDS);
        }
    }

    /** Drops a pending OFF report. */
    public synchronized void cancel() {
        ScheduledFuture<?> pending = pendingOff;
        if (pending != null) {
            pending.cancel(false);
            pendingOff = null;
        }
    }

    private synchronized void reportOff() {
        ScheduledFuture<?> pending = pendingOff;
        // cancel(false) does not stop a run already waiting for the lock: bail out if this run was
        // cancelled (field cleared) or superseded by a newer report that is not due yet
        if (pending == null || pending.getDelay(TimeUnit.NANOSECONDS) > 0) {
            return;
        }
        pendingOff = null;
        state = false;
        publisher.accept(false);
    }
}
