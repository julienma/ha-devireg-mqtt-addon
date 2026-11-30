package io.homeassistant.devi.mqtt.service;

public class InputCommand {
    public String deviceId;

    public String sensorName;

    public String payload;

    public String topicFullPath;

    /** Parses devi/command/&lt;deviceSN&gt;/&lt;sensorName&gt;; throws IllegalArgumentException otherwise. */
    public static InputCommand parse(String topicFullPath, String payload) {
        String[] parts = topicFullPath.split("/");

        if (parts.length != 4 || parts[2].isEmpty() || parts[3].isEmpty()) { // devi/command/10159384/sensor_heating_state
            throw new IllegalArgumentException("Unexpected command topic: " + topicFullPath);
        }

        InputCommand inputCommand = new InputCommand();

        inputCommand.deviceId = parts[2];
        inputCommand.sensorName = parts[3];
        inputCommand.topicFullPath = topicFullPath;
        inputCommand.payload = payload;

        return inputCommand;
    }

    public String toString() {
        return  String.format("InputCommand deviceId: %s, sensorName: %s, payload %s", deviceId, sensorName, payload);
    }
}
