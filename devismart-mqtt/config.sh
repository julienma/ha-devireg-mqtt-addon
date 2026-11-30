#!/bin/bash
# Pairing: run with "docker exec -it <container> /config.sh". Writes /config/devi_config.json, which
# the running add-on picks up by itself.

cd /config && exec java -cp /app/ha-devi-mqtt.jar io.homeassistant.devi.mqtt.service.DiscoveryService
