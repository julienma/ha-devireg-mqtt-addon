ARG BUILD_ARCH=amd64
ARG BUILD_FROM=ghcr.io/home-assistant/${BUILD_ARCH}-base-debian:latest

# Build stage: the bridge, and a Java runtime reduced to the modules it uses (~40 MB instead of a
# full JRE)
FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /app
COPY bridge/pom.xml ./pom.xml
RUN mvn -B -q dependency:go-offline
COPY bridge/src ./src
RUN mvn -B -q package -DskipTests
RUN jlink --add-modules "$(jdeps --ignore-missing-deps --multi-release 21 --print-module-deps target/ha-devi-mqtt.jar)" \
        --strip-debug --no-man-pages --no-header-files --compress=zip-6 --output /opt/java

# Home Assistant base image: s6-overlay runs the bridge (rootfs/etc/s6-overlay), bashio reads the
# add-on options
FROM $BUILD_FROM
ARG BUILD_VERSION=dev
ENV DEVISMART_VERSION=${BUILD_VERSION} \
    PATH="/opt/java/bin:${PATH}"

COPY --from=build /opt/java /opt/java
COPY --from=build /app/target/ha-devi-mqtt.jar /app/ha-devi-mqtt.jar
COPY bridge/auto-discovery-templates /app/auto-discovery-templates
COPY rootfs /
COPY config.sh /config.sh

WORKDIR /app
