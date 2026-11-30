package io.github.sonic_amiga.opensdg.java;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Danfoss SecureDeviceGrid servers.
 *
 * opensdg_java 1.0.0 only knows 4 of them ({@link GridConnection#Danfoss}). The thermostats resolve
 * {@value #GRID_HOSTNAME}, which returned 8 servers on 2026-11-29; a client limited to the old
 * list fails to reach thermostats registered on the other servers ("Connection refused by grid: 1").
 *
 * {@link #servers()} merges the hardcoded list (fallback when DNS fails) with the current DNS
 * answer, so servers added by Danfoss are picked up without updating this file.
 *
 * This class lives in opensdg's package on purpose: {@link GridConnection.Endpoint}'s constructor
 * is package-private, while {@link GridConnection#connect(GridConnection.Endpoint[])} accepts any list.
 */
public final class DanfossGrid {
    public static final String GRID_HOSTNAME = "mdg-danfoss.hosted.trifork.com";
    private static final int GRID_PORT = 443;

    /** Known servers, captured from the thermostats' traffic and DNS answers (2026-09 / 2026-11). */
    static final List<String> KNOWN_SERVERS = List.of("77.66.11.90", "77.66.11.92", "77.66.7.41", "77.66.7.42",
            "5.179.92.171", "5.179.92.172", "5.179.92.180", "5.179.92.182");

    private static final Logger logger = LoggerFactory.getLogger(DanfossGrid.class);
    private static boolean lastResolveFailed = false;

    private DanfossGrid() {
    }

    /**
     * Known servers plus whatever {@value #GRID_HOSTNAME} currently resolves to. Never fails:
     * if the DNS lookup does, the known servers alone are returned.
     */
    public static synchronized GridConnection.Endpoint[] servers() {
        Set<String> hosts = new LinkedHashSet<>(KNOWN_SERVERS);

        try {
            List<String> added = addIPv4(hosts, InetAddress.getAllByName(GRID_HOSTNAME));
            if (lastResolveFailed) {
                logger.info("DNS lookup of {} works again", GRID_HOSTNAME);
                lastResolveFailed = false;
            }
            if (!added.isEmpty()) {
                logger.info("{} returned servers missing from the built-in list: {}", GRID_HOSTNAME, added);
            }
        } catch (UnknownHostException | SecurityException e) {
            if (!lastResolveFailed) {
                logger.warn("DNS lookup of {} failed ({}); using the built-in server list", GRID_HOSTNAME,
                        e.toString());
                lastResolveFailed = true;
            }
        }

        return hosts.stream().map(host -> new GridConnection.Endpoint(host, GRID_PORT))
                .toArray(GridConnection.Endpoint[]::new);
    }

    /** Adds the IPv4 addresses of {@code answer} to {@code hosts}; returns those that were missing. */
    static List<String> addIPv4(Set<String> hosts, InetAddress[] answer) {
        List<String> added = new ArrayList<>();
        for (InetAddress address : answer) {
            // The grid is IPv4-only; skip AAAA answers the host may not be able to route
            if (address instanceof Inet4Address && hosts.add(address.getHostAddress())) {
                added.add(address.getHostAddress());
            }
        }
        return added;
    }
}
