ARG BUILD_ARCH
ARG BUILD_FROM=ghcr.io/home-assistant/${BUILD_ARCH}-base-debian:latest

FROM $BUILD_FROM AS build
ARG JAVA_VERSION=21

LABEL io.hass.arch="amd64 aarch64"

RUN apt-get update && \
    DEBIAN_FRONTEND=noninteractive apt-get install --no-install-recommends -y \
		maven \
        openjdk-${JAVA_VERSION}-jdk-headless \
        zip && \
    c_rehash && \
    apt-get clean && \
    rm -rf /var/lib/apt/lists/*

# Set the working directory inside the container
WORKDIR /app

# Patched bridge source is vendored in bridge/ (bob-tm/ha-devi-mqtt @ dc38368 + fixes),
# so the build no longer depends on a moving GitHub HEAD
COPY bridge/src ./src
COPY bridge/pom.xml ./pom.xml
COPY bridge/auto-discovery-templates ./auto-discovery-templates

# download dependencies
RUN mvn dependency:go-offline

# Build the project
RUN mvn clean package -DskipTests

# Stage 2: Create the final image to run the application
FROM $BUILD_FROM
ARG JAVA_VERSION=21

RUN apt-get update && \
    DEBIAN_FRONTEND=noninteractive apt-get install --no-install-recommends -y \
        locales \
        locales-all \
        openjdk-${JAVA_VERSION}-jre-headless \
        zip && \
    c_rehash && \
    apt-get clean && \
    rm -rf /var/lib/apt/lists/*
	
# ssh server 
RUN apt-get update && apt-get install -y python3


# Set the working directory inside the container
WORKDIR /app

# Create a directory for configuration files
RUN mkdir /app/auto-discovery-templates

# Copy the JAR file from the build stage
COPY --from=build /app/target/ha-devi-mqtt.jar ./ha-devi-mqtt.jar
COPY --from=build /app/auto-discovery-templates /app/auto-discovery-templates

# Expose volume with configuration and userdata dir
VOLUME /config

#config script
COPY config.sh /config.sh
RUN chmod +x /config.sh

# Set working directory and entrypoint
COPY entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh
ENTRYPOINT ["/entrypoint.sh"]
