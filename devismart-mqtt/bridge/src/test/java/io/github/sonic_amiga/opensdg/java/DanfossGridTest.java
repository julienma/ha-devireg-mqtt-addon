package io.github.sonic_amiga.opensdg.java;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

class DanfossGridTest {

    private static InetAddress ip(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal); // literal addresses: no DNS lookup
    }

    @Test
    void addsOnlyMissingIPv4Servers() throws UnknownHostException {
        Set<String> hosts = new LinkedHashSet<>(DanfossGrid.KNOWN_SERVERS);
        int known = hosts.size();

        List<String> added = DanfossGrid.addIPv4(hosts,
                new InetAddress[] { ip("77.66.11.90"), ip("5.179.92.200"), ip("2001:db8::1") });

        assertEquals(List.of("5.179.92.200"), added);
        assertEquals(known + 1, hosts.size());
        assertFalse(hosts.contains("2001:db8:0:0:0:0:0:1"));
    }

    @Test
    void knownServersComeFirst() throws UnknownHostException {
        Set<String> hosts = new LinkedHashSet<>(DanfossGrid.KNOWN_SERVERS);
        DanfossGrid.addIPv4(hosts, new InetAddress[] { ip("5.179.92.200") });

        assertEquals(DanfossGrid.KNOWN_SERVERS.get(0), hosts.iterator().next());
    }
}
