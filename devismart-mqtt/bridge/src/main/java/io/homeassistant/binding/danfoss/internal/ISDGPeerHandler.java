package io.homeassistant.binding.danfoss.internal;

import io.homeassistant.binding.danfoss.internal.protocol.Dominion;

/** Called by {@link SDGPeerConnector}, from opensdg's I/O threads as well as its own. */
public interface ISDGPeerHandler {

    void reportStatus(PeerStatus status, PeerStatus.Detail detail, String description);

    void handlePacket(Dominion.Packet pkt);

    void ping();
}
