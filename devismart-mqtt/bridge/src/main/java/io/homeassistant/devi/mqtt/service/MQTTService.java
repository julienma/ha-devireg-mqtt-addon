package io.homeassistant.devi.mqtt.service;

import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

public class MQTTService {

    private String broker;
    private String commandsTopic = "devi/command/#"; // Subscribing topic
    private String username;
    private String password;
    private Mediator inputCommandMediator;
    private MqttClient client;
    private String statePublishPrefix =  "devi/state/%s/";

    private MqttConnectOptions options;

    public MQTTService(String broker, String port, String username, String password) {
        this.broker = "tcp://" + broker + ":" + port;
        this.username = username;
        this.password = password;
    }

    private InputCommand getInputCommand(String topicFullPath, String payload) {
        String[] parts = topicFullPath.split("/");
        int length = parts.length;

        if (length != 4) { // devi/command/10159384/sensor_heating_state
            throw new IllegalArgumentException("Input string does not have enough parts");
        }

        InputCommand inputCommand = new InputCommand();

        inputCommand.deviceId = parts[length - 2];
        inputCommand.sensorName = parts[length - 1];
        inputCommand.topicFullPath = topicFullPath;
        inputCommand.payload = payload;

        return inputCommand;
    }

    public void registerMediator(Mediator inputCommandMediator) {
        this.inputCommandMediator = inputCommandMediator;
    }

    public void start() {
        try {
            client = new MqttClient(broker, MqttClient.generateClientId(), new MemoryPersistence());
            options = new MqttConnectOptions();
            options.setCleanSession(true);
            options.setUserName(username);
            options.setPassword(password.toCharArray());
            // Paho reconnects by itself after a connection loss (1 s to 2 min backoff);
            // the subscription is renewed in connectComplete() since the session is clean
            options.setAutomaticReconnect(true);
            // Thermostat threads publish concurrently, the default limit of 10 in-flight
            // QoS 1 messages makes publish() fail with "Too many publishes in progress"
            options.setMaxInflight(100);

            client.setCallback(new MqttCallbackWithCommand());

            // Initial connection (automatic reconnect only applies once connected)
            connect();

        } catch (MqttException e) {
            e.printStackTrace();
        }
    }

    public void SendSensorData(String sensorId, String sensorName, String sensorValue, boolean setRetain) {

        if (client.isConnected()) {
            String topic = String.format(statePublishPrefix, sensorId) + sensorName;
            try {
                MqttMessage message = new MqttMessage(sensorValue.getBytes());
                message.setQos(1);
				if (setRetain)
					message.setRetained(true);

                // Publish message
                client.publish(topic, message);
                System.out.println("Message published to topic " + topic + ": " + sensorValue);
            } catch (MqttException e) {
                System.out.println("Failed to publish to topic " + topic + ": " + e);
            }
        }
    }

    public void SendDiscoveryMessage(String topic, String payload) {

        if (client.isConnected()) {
            try {
                MqttMessage message = new MqttMessage(payload.getBytes());
                message.setQos(1);
                message.setRetained(true);

                // Publish message
                client.publish(topic, message);
            } catch (MqttException e) {
                System.out.println("Failed to publish to topic " + topic + ": " + e);
            }
        }
    }

    private void connect() {
        while (!client.isConnected()) {
            try {
                client.connect(options);
            } catch (MqttException e) {
                System.out.println("Connection to broker " + broker + " failed: " + e + ", retrying in 5 s");
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void subscribe() {
        // Not on the callback thread: a blocking call there would hold up message delivery
        new Thread(() -> {
            try {
                client.subscribe(commandsTopic);
                System.out.println("Subscribed to " + commandsTopic);
            } catch (MqttException e) {
                System.out.println("Failed to subscribe to " + commandsTopic + ": " + e);
            }
        }).start();
    }

    public class MqttCallbackWithCommand implements MqttCallbackExtended {
        @Override
        public void connectComplete(boolean reconnect, String serverURI) {
            System.out.println(reconnect ? "Reconnected to broker" : "Connected to broker");
            subscribe();
        }

        @Override
        public void connectionLost(Throwable cause) {
            System.out.println("Connection to broker lost (" + cause + "), reconnecting...");
        }

        @Override
        public void messageArrived(String topic, MqttMessage message) {
            String payload = new String(message.getPayload());

            try {
                // An exception thrown from messageArrived would make Paho drop the connection
                InputCommand inputCmd = getInputCommand(topic, payload);

                System.out.println(inputCmd.toString());

                if(inputCommandMediator != null)
                    inputCommandMediator.notify(this, inputCmd);
            } catch (Exception e) {
                e.printStackTrace();
            }

            //System.out.println("Message received on topic " + topic + ": " + payload);
        }

        @Override
        public void deliveryComplete(IMqttDeliveryToken token) {
            // No action needed for this example
        }
    }
}
