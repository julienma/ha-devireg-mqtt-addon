package io.homeassistant.binding.danfoss.internal;

/** Connection status of a thermostat, published as "STATUS;DETAIL;description" in sensor_device_connected. */
public enum PeerStatus {
    UNKNOWN,
    ONLINE,
    OFFLINE;

    public enum Detail {
        NONE,
        COMMUNICATION_ERROR,
        CONFIGURATION_ERROR
    }
}
