package io.homeassistant.binding.danfoss.internal;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.homeassistant.binding.danfoss.internal.protocol.Dominion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.sonic_amiga.opensdg.java.Connection;
import io.github.sonic_amiga.opensdg.java.GridConnection;
import io.github.sonic_amiga.opensdg.java.SDG;

/** The link to one thermostat through the Danfoss grid, reconnecting with backoff. */
public class SDGPeerConnector implements Thermostat.Link {

    // Reconnection backoff: 10 s, doubled after each failure up to 5 min, reset once connected.
    // A fixed 10 s retry on every thermostat hammered the grid from a single public IP.
    private static final long RECONNECT_DELAY_MIN_MS = 10_000;
    private static final long RECONNECT_DELAY_MAX_MS = 300_000;

    private final ExecutorService singleThread = Executors.newSingleThreadExecutor();
    private long reconnectDelayMs = RECONNECT_DELAY_MIN_MS;
    private ISDGPeerHandler thingHandler;
    private ScheduledExecutorService scheduler;
    private Logger logger = LoggerFactory.getLogger(SDGPeerConnector.class);
    private byte[] peerId;
    private DeviSmartConnection connection;
    private Future<?> reconnectReq;
    private Future<?> watchdog;
    // Written by opensdg's I/O thread, read by the watchdog
    private volatile long lastPacket = 0;

    SDGPeerConnector(ISDGPeerHandler handler, ScheduledExecutorService scheduler) {
        this.thingHandler = handler;
        this.scheduler = scheduler;
    }

    public void initialize(String peerIdStr) {
        logger.trace("initialize()");

        GridConnectionKeeper.AddUser();

        peerId = SDGUtils.ParseKey(peerIdStr);
        if (peerId == null) {
            thingHandler.reportStatus(PeerStatus.OFFLINE, PeerStatus.Detail.CONFIGURATION_ERROR,
                    "Peer ID is not set");
            return;
        }

        // set the thing status to UNKNOWN temporarily and let the background task decide for the real status.
        // the framework is then able to reuse the resources from the thing handler initialization.
        // we set this upfront to reliably check status updates in unit tests.
        reportStatus(PeerStatus.UNKNOWN);

        connection = new DeviSmartConnection(this);

        // An exception would cancel every later run silently: the watchdog must never throw
        watchdog = scheduler.scheduleAtFixedRate(() -> {
            try {
                watch();
            } catch (RuntimeException e) {
                logger.error("Watchdog of peer {} failed", SDG.bin2hex(peerId), e);
            }
        }, 10, 10, TimeUnit.SECONDS);

        connect();
    }

    private void watch() {
        if (connection == null || connection.getState() != Connection.State.CONNECTED) {
            return;
        }
        if (System.currentTimeMillis() - lastPacket > 30000) {
            logger.warn("Device is inactive during 30 seconds, reconnecting");
            thingHandler.reportStatus(PeerStatus.OFFLINE, PeerStatus.Detail.COMMUNICATION_ERROR,
                    "Communication timeout");
            singleThread.execute(() -> {
                if (connection == null) {
                    return; // We are being disposed
                }
                connection.close();
                scheduleReconnect();
            });
        } else if (System.currentTimeMillis() - lastPacket > 15000) {
            logger.warn("Device is inactive during 15 seconds, sending PING");
            thingHandler.ping();
        }
    }

    public void dispose() {
        logger.trace("dispose()");

        singleThread.execute(() -> {
            DeviSmartConnection conn = connection;
            connection = null; // This signals we are being disposed

            Future<?> reconnect = reconnectReq;
            if (reconnect != null) {
                reconnect.cancel(false);
                reconnectReq = null;
            }

            Future<?> wd = watchdog;
            if (wd != null) {
                wd.cancel(false);
                watchdog = null;
            }

            if (conn != null) {
                conn.close();
            }
        });

        GridConnectionKeeper.RemoveUser();
    }

    private void connect() {
        // In order not to mess up our connection state we need to make sure
        // that any two calls are never running concurrently. We use
        // singleThreadExecutorService for this purpose
        singleThread.execute(() -> {
            if (connection == null) {
                return; // Stale Reconnect request from deleted/disabled Thing
            }
            if (connection.getState() != Connection.State.CLOSED) {
                return; // Duplicate reconnect request; another one already succeeded
            }

            try {
                GridConnection grid = GridConnectionKeeper.getConnection();

                logger.info("Connecting to peer {}", SDG.bin2hex(peerId));
                connection.connectToRemote(grid, peerId, Dominion.ProtocolName);
            } catch (IOException | InterruptedException | ExecutionException | TimeoutException e) {
                setOfflineStatus(e);
                return;
            } catch (RuntimeException e) {
                // Previously these escaped the executor silently: no reconnect was ever scheduled
                // and the thermostat stayed offline until the add-on was restarted.
                logger.warn("Unexpected error while connecting to peer {}", SDG.bin2hex(peerId), e);
                connection.close();
                setOfflineStatus(e);
                return;
            }

            synchronized (this) {
                reconnectDelayMs = RECONNECT_DELAY_MIN_MS;
            }
            // Otherwise the watchdog measures inactivity from before the connection (0 at first)
            // and drops it at its next tick if no packet has arrived yet
            lastPacket = System.currentTimeMillis();
            connection.asyncReceive();
            setOnlineStatus();
        });
    }

    public void setOnlineStatus() {
        logger.info("Connection established");

        if (connection != null) {
            reportStatus(PeerStatus.ONLINE);
        }
    }

    public void setOfflineStatus(Throwable t) {
        String reason = t.getMessage();

        if (reason == null) {
            // Some Throwables might not have a reason
            if (t instanceof ClosedChannelException) {
                reason = "Peer not connected";
            } else if (t instanceof TimeoutException) {
                reason = "Communication timeout";
            } else {
                reason = t.toString();
            }
        }

        logger.warn("Device went offline: {}", reason);

        if (connection != null) {
            thingHandler.reportStatus(PeerStatus.OFFLINE, PeerStatus.Detail.COMMUNICATION_ERROR, reason);
            scheduleReconnect();
        }
    }

    // Synchronized: called both from singleThread and from opensdg's I/O thread (onError)
    private synchronized void scheduleReconnect() {
        Future<?> pending = reconnectReq;
        if (pending != null && !pending.isDone()) {
            return; // A reconnect is already pending; don't stack another one
        }
        // Up to 20% jitter so the thermostats don't all retry in lockstep
        long delay = reconnectDelayMs + (long) (reconnectDelayMs * 0.2 * Math.random());
        logger.info("Reconnecting to peer {} in {} s", SDG.bin2hex(peerId), delay / 1000);
        reconnectReq = scheduler.schedule(() -> {
            connect();
        }, delay, TimeUnit.MILLISECONDS);
        reconnectDelayMs = Math.min(reconnectDelayMs * 2, RECONNECT_DELAY_MAX_MS);
    }

    @Override
    public boolean isConnected() {
        DeviSmartConnection conn = connection;
        return conn != null && conn.getState() == Connection.State.CONNECTED;
    }

    @Override
    public void send(byte[] data) {
        // Cache "connection" in order to avoid possible race condition
        // with dispose() zeroing it between test and usage
        DeviSmartConnection conn = connection;

        if (conn == null || conn.getState() != Connection.State.CONNECTED) {
            // Not connected: Thermostat only sends while connected, so this is a race with a
            // disconnection; nothing to do
            return;
        }

        try {
            conn.sendData(data);
        } catch (IOException | InterruptedException | ExecutionException | TimeoutException e) {
            logger.warn("Failed to send data: {}", e.toString());
        }
    }

    public void handlePacket(Dominion.Packet pkt) {
        lastPacket = System.currentTimeMillis();
        thingHandler.handlePacket(pkt);
    }

    private void reportStatus(PeerStatus status) {
        thingHandler.reportStatus(status, PeerStatus.Detail.NONE, null);
    }
}
