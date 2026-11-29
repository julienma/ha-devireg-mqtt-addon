#!/bin/bash

if [ -d "/config/auto-discovery-templates" ]; then
    echo "Custom templates"
    config_templates="/config/auto-discovery-templates"
else
    echo "Built in templates"
    config_templates="/app/auto-discovery-templates"
fi

if [ -e "/config/mqtt_config.json" ]; then
    echo "Using /config/mqtt_config.json"
	echo "Addon config params are ignored!"
	config_mqtt="/config/mqtt_config.json"
else
    echo "Using GUI MQTT config"
	config_mqtt="/data/options.json"
fi


# Add-on option $1, or $2 when unset (or when options.json is unreadable)
option() {
    jq -r --arg key "$1" --arg default "$2" '.[$key] // $default' /data/options.json 2>/dev/null || echo "$2"
}

case "$(option log_level info)" in
    trace) log_level=TRACE ;;
    debug) log_level=DEBUG ;;
    warning) log_level=WARN ;;
    error|fatal) log_level=ERROR ;;
    *) log_level=INFO ;;
esac

if [ -e "/config/devi_config.json" ]; then
    echo "Config Exists!"

    # Stop the bridge with the add-on: bash does not forward signals to its children
    java_pid=""
    stop() {
        if [ -n "$java_pid" ]; then
            kill -TERM "$java_pid" 2>/dev/null
            wait "$java_pid"
        fi
        exit 0
    }
    trap stop TERM INT

    # Restart the bridge if it exits (fatal error, out of memory), without relying on the
    # Supervisor watchdog. Small fixed heap: the JVM default is a quarter of the host's RAM
    while true; do
        java -Xmx256m -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError -DLOG_LEVEL="$log_level" \
            -cp ha-devi-mqtt.jar io.homeassistant.devi.mqtt.service.ConsoleRunner \
            --auto-discovery-templates "$config_templates" --mqtt-config "$config_mqtt" \
            --devi-config "/config/devi_config.json" &
        java_pid=$!
        wait "$java_pid"
        status=$?
        java_pid=""
        echo "Bridge exited with status $status, restarting in 30 s"
        sleep 30 &
        wait $!
    done
else
    echo "devi_config.json not found"
	echo "Running in waiting mode"
	echo "Use Advanced SSH & Web Terminal to generate devi_config.json"
	echo "See Addon documentation for details"
	exec python3 -m http.server 8000
fi


