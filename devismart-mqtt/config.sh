#!/bin/bash
# Pairing: run with "docker exec -it <container> /config.sh". Writes /config/devi_config.json, which
# the running add-on picks up by itself.
#   /config.sh --verify      checks devi_config.json and adds missing thermostat serial numbers
#   /config.sh --self-check  offline check of the pairing tool

cd /config && exec java -cp /app/ha-devi-mqtt.jar io.homeassistant.devi.mqtt.service.DiscoveryService "$@"
