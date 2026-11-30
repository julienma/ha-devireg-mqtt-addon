<!-- https://developers.home-assistant.io/docs/add-ons/presentation#keeping-a-changelog -->
## 0.6.0-patched
- Device-based MQTT discovery: one message per thermostat instead of one per entity (about 50).
  Entities created by older versions are migrated on the first start, keeping their entity ids
  and history. Custom templates keep working, grouped the same way
- "Sensor cloud connected" removed: its value did not reflect the connection (some thermostats
  send ON, OFF, OFF every ~7 s while their data keeps flowing). "Device connected" does
- All states are retained on the broker: Home Assistant gets them back by itself when it restarts
- MQTT publishing never holds up the thermostats: they record the last value of each topic, a
  single thread publishes them
- Commands sent while a thermostat is disconnected go out once it has reconnected and reported its
  mode, the mode first, instead of after a fixed delay. A target temperature goes to the setpoint
  of the mode it was sent in
- The add-on exits (and restarts with fresh credentials) when the broker refuses them, also after
  a reconnection
- Smaller and simpler image: a Java runtime reduced to the modules used (jlink), no package
  installed on top of the base image, the bridge runs as an s6 service (restarted after a crash)
  and the options are read with bashio
- The bridge core no longer emulates openHAB: 11 dependencies fewer, a jar half the size
- A malformed thermostat peer ID only affects that thermostat
- The image is tested against a real broker before being published
- Robustness, after an adversarial review:
  - Commands sent right after a reconnection are no longer held for up to 60 s; the mode is
    requested from the thermostat on each connection
  - A target temperature postponed while disconnected goes to the setpoint of the mode reported on
    reconnection (the schedule may have moved on meanwhile); postponed commands keep their order
  - A template Home Assistant would reject (no unique_id, unknown platform...) only loses its entity
    instead of the whole device; default_entity_id gets its domain (new installs were getting
    "unnamed_device" entity ids, also in 0.5.5)
  - The migration is all or nothing (retried until it succeeds; the discovery is only published
    then) and no longer relies on a fixed 2 s window
  - Thermostats removed from devi_config.json are removed from Home Assistant (only when the whole
    configuration could be read)
  - An unexpected error in the MQTT threads restarts the add-on instead of leaving it frozen; failed
    publishes are retried; the discovery is published again when Home Assistant restarts
  - Thermostats start 2 s apart; switches accept 1/0/true/false again
  - Requires Home Assistant 2025.10 or later
- Pairing tool:
  - The identity is saved as soon as the house configuration is received; the serial numbers are
    collected within 3 minutes; thermostats that do not answer can be added later with
    "/config.sh --verify" (no new OTP), which also checks the configuration
  - A short or empty OTP, a dropped grid connection, an unanswered pairing or a closed input no
    longer hang or crash it; at most 10 attempts
  - devi_config.json is written atomically, readable by root only, the previous one kept as .bak;
    the private key is no longer printed
  - Exit status 0 when complete, 3 when some thermostats did not answer, 1 on failure

## 0.5.5-patched
- Prebuilt images (ghcr.io/julienma/{arch}-addon-devismart-mqtt): installs and updates download the
  image instead of compiling the bridge on the Home Assistant host for 10 to 20 minutes
- Entities become unavailable when the bridge stops (MQTT Last Will on devi/bridge/status), and
  sensors also when their thermostat is disconnected, instead of showing stale values. Entities
  taking commands (climate, setpoints, mode, switches) stay available while the thermostat is
  disconnected, so they can still be set (see below). Applies to custom templates too
- Discovery and states are republished when Home Assistant restarts and after a broker reconnection:
  entities no longer stay unknown, and states produced while disconnected are no longer lost
- A command sent to a disconnected thermostat is sent when it reconnects, if it is younger than the
  new "command replay window" option (10 min by default, 0 to drop it as before). Useful with
  thermostats that are only reachable on and off
- MQTT broker and credentials are taken from Home Assistant when no MQTT user is set
- The bridge restarts by itself after a fatal error or running out of memory (256 MB heap), and a
  broken room or template is skipped instead of stopping everything
- New "log level" option; each published message is only logged at debug
- Smaller image: the unused locales, locales-all, zip and Python packages are no longer installed
- Waiting mode: no more web server on port 8000, the bridge starts once the thermostats are paired
- A target temperature that cannot be applied (thermostat mode not reported yet, or a mode without
  adjustable setpoint) is logged instead of being silently ignored
- MQTT keepalive 30 s instead of 60 s: a broker that stopped answering is noticed in about 1 min
- Retained commands are ignored (they were replayed on every reconnection)
- protobuf-java 3.25.9 (CVE-2024-7254), logback 1.5.38 (CVE-2024-12798, CVE-2024-12801,
  CVE-2025-11226 and others)
- Unit and integration tests, run by GitHub Actions with the image build

## 0.5.4-patched
- MQTT: a publish error or concurrent reconnect while the client was already connected sent the
  bridge into an endless "Client is connected (32100)" retry loop every 5 s, with a stack trace
  growing at each attempt. Reconnection is now handled by Paho (automatic reconnect, 1 s to 2 min)
- MQTT: the subscription to devi/command/# is renewed after every reconnection. The session is
  clean, so commands from Home Assistant were silently ignored after the first broker disconnect
- MQTT: up to 100 in-flight messages instead of 10, so concurrent publishes from the thermostats
  no longer fail with "Too many publishes in progress"
- MQTT: a command on a malformed topic is logged instead of dropping the broker connection
- "Sensor cloud connected" no longer flaps: some thermostats send ON, OFF, OFF every ~7 s while
  their data keeps flowing through the cloud. ON is reported at once, OFF only after 30 s without
  any ON, and the state is only published (retained) when it changes

## 0.5.3-patched
- The grid server list is now refreshed from DNS (mdg-danfoss.hosted.trifork.com, the hostname the
  thermostats resolve) on every connection to the grid, merged with the built-in list. Servers added
  by Danfoss are picked up without an update; if the lookup fails, the built-in list is used

## 0.5.2-patched
- MQTT commands received while a thermostat is not connected are now logged as a warning
  ("Command … dropped: thermostat … is not connected") instead of being silently discarded

## 0.5.1-patched
- Full Danfoss SecureDeviceGrid server list (8 servers instead of 4): thermostats registered on the
  servers missing from opensdg_java 1.0.0 were unreachable ("Connection refused by grid: 1")
- Dedicated ping thread for the grid keepalive (no longer shares the 5-thread "thingHandler" pool)
- A grid connection whose connect() failed is discarded instead of being reused in a broken state
- Exponential reconnection backoff with jitter (10 s to 5 min) instead of a fixed 10 s retry
- Unexpected exceptions while connecting now schedule a reconnect instead of silently stopping it
- Bridge source vendored in bridge/ (bob-tm/ha-devi-mqtt @ dc38368); no more git clone at build time

## 0.5
- Prebuild Images


## 0.4.2
- HA 2026 warnigns
- HVAC action idle / heating
- HVAC modes off / auto / heat

## 0.4.1
- Update temperature units to °C
  
## 0.4
- Java 21
- MQTT host updated

## 0.3 beta2
- Update kwh to kWh. It's required to manualy fix statistics for devi kwh sensors here http://homeassistant/developer-tools/statistics
  
## 0.3 beta
- Fixed Negative Power output for 3200 watt
- MQTT config moved to GUI
- experemental devi_config.json generation inside addon (not tested)

## 0.2.2
- Fixed Unavailable after HA Full Restart
  
## 0.2.1
- New availability sensors
- Added availability for climate entity
  
## 0.2.0

- new Climate entity logic, similar to Devi App
- auto-discovery-templates moved to addon config folder

## 0.1.0

- Initial release
