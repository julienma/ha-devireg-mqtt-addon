#!/bin/bash

# Stop with the add-on: bash does not forward signals to its children. Set first: as PID 1,
# bash ignores TERM until a trap is installed
java_pid=""
stop() {
    if [ -n "$java_pid" ]; then
        kill -TERM "$java_pid" 2>/dev/null
        wait "$java_pid"
    fi
    exit 0
}
trap stop TERM INT

# Add-on option $1, or $2 when unset (or when options.json is unreadable)
option() {
    jq -r --arg key "$1" --arg default "$2" '.[$key] // $default' /data/options.json 2>/dev/null || echo "$2"
}

if [ -d "/config/auto-discovery-templates" ]; then
    echo "Custom templates"
    config_templates="/config/auto-discovery-templates"
else
    echo "Built in templates"
    config_templates="/app/auto-discovery-templates"
fi

# Sets config_mqtt; called before each start of the bridge, so that credentials provided by Home
# Assistant are fetched again if the Mosquitto add-on was reinstalled meanwhile
resolve_mqtt_config() {
    if [ -e "/config/mqtt_config.json" ]; then
        echo "Using /config/mqtt_config.json"
        echo "Addon config params are ignored!"
        config_mqtt="/config/mqtt_config.json"
    elif [ -n "$(option user '')" ] || [ "$(option host core-mosquitto)" != "core-mosquitto" ]; then
        echo "Using GUI MQTT config"
        config_mqtt="/data/options.json"
    elif mqtt_service=$(curl -fsS --max-time 10 -H "Authorization: Bearer ${SUPERVISOR_TOKEN}" http://supervisor/services/mqtt 2>/dev/null) \
            && echo "$mqtt_service" | jq -e '.data.host' >/dev/null 2>&1; then
        # Default host and no MQTT user: the broker and credentials Home Assistant provides
        # (services: mqtt:need)
        echo "Using the MQTT broker provided by Home Assistant"
        config_mqtt="/tmp/mqtt_config.json"
        (umask 077 && echo "$mqtt_service" | jq '.data | {host, port, user: .username, password}' > "$config_mqtt")
    else
        echo "No MQTT user set and no broker provided by Home Assistant, using GUI MQTT config"
        config_mqtt="/data/options.json"
    fi
}

case "$(option log_level info)" in
    trace) log_level=TRACE ;;
    debug) log_level=DEBUG ;;
    warning) log_level=WARN ;;
    error|fatal) log_level=ERROR ;;
    *) log_level=INFO ;;
esac

command_replay_minutes="$(option command_replay_minutes 10)"

if [ ! -e "/config/devi_config.json" ]; then
    echo "devi_config.json not found"
	echo "Running in waiting mode: the bridge starts once the thermostats are paired"
	echo "Use Advanced SSH & Web Terminal to generate devi_config.json"
	echo "See Addon documentation for details"
    while [ ! -e "/config/devi_config.json" ]; do
        sleep 5 &
        wait $!
    done
    # Let the pairing finish writing the file
    sleep 5 &
    wait $!
fi

echo "Config Exists!"

# Restart the bridge if it exits (fatal error, out of memory), without relying on the
# Supervisor watchdog. Small fixed heap: the JVM default is a quarter of the host's RAM
while true; do
    resolve_mqtt_config
    java -Xmx256m -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError -DLOG_LEVEL="$log_level" \
        -cp ha-devi-mqtt.jar io.homeassistant.devi.mqtt.service.ConsoleRunner \
        --auto-discovery-templates "$config_templates" --mqtt-config "$config_mqtt" \
        --devi-config "/config/devi_config.json" --command-replay-minutes "$command_replay_minutes" &
    java_pid=$!
    wait "$java_pid"
    status=$?
    java_pid=""
    echo "Bridge exited with status $status, restarting in 30 s"
    sleep 30 &
    wait $!
done
