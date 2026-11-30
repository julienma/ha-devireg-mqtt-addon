package io.homeassistant.devi.mqtt.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.homeassistant.binding.danfoss.internal.protocol.DominionConfiguration;

/** The parts of the pairing tool that do not need the cloud, kept apart to be tested. */
final class PairingSupport {

    private static final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    private PairingSupport() {
    }

    /**
     * The OTP's digits (opensdg drops anything else, e.g. the dashes the app shows), or null if
     * too short: opensdg fails on fewer than 4 digits.
     */
    static String otpDigits(String input) {
        if (input == null) {
            return null;
        }
        String digits = input.replaceAll("[^0-9]", "");
        return digits.length() >= 4 ? digits : null;
    }

    /**
     * Reassembles the house configuration sent by the phone app. In chunked mode the first chunk
     * starts with 0 and the total size (little-endian int); otherwise the first chunk is the whole
     * message.
     */
    static final class Reassembler {
        private ByteArrayOutputStream data;
        private int size = -1;

        /** Adds a chunk; true once the message is complete. */
        boolean add(byte[] chunk) throws IOException {
            if (chunk == null) {
                throw new IOException("connection closed before the configuration was complete");
            }
            if (data == null) {
                data = new ByteArrayOutputStream();
                ByteBuffer header = ByteBuffer.wrap(chunk).order(ByteOrder.BIG_ENDIAN);
                if (chunk.length > 8 && header.getInt(0) == 0) {
                    size = Integer.reverseBytes(header.getInt(4));
                    if (size <= 0 || size > 1_000_000) {
                        throw new IOException("invalid configuration size " + size);
                    }
                    data.write(chunk, 8, chunk.length - 8);
                } else {
                    size = chunk.length;
                    data.write(chunk);
                }
            } else {
                data.write(chunk);
            }
            if (data.size() > size) {
                throw new IOException("received " + data.size() + " bytes, " + size + " expected");
            }
            return data.size() == size;
        }

        String text() {
            return data.toString(StandardCharsets.UTF_8);
        }
    }

    static DominionConfiguration.Response parseHouse(String json) throws IOException {
        DominionConfiguration.Response house = gson.fromJson(json, DominionConfiguration.Response.class);
        if (house == null) {
            throw new IOException("empty configuration");
        }
        return house;
    }

    /**
     * The add-on configuration, as read by ConsoleRunner. A room without a serial number (its
     * thermostat did not answer) has none; "--verify" fills it in later.
     */
    static JsonObject buildConfig(String privateKey, String peerId, String userName,
            DominionConfiguration.Response house, Map<String, String> serialsByPeerId) {
        JsonObject config = new JsonObject();
        config.addProperty("privateKey", privateKey);
        config.addProperty("peerId", peerId);
        config.addProperty("userName", userName);
        config.addProperty("houseName", house.houseName);
        config.addProperty("homePeerId", house.housePeerId);
        JsonArray rooms = new JsonArray();
        if (house.rooms != null) {
            for (DominionConfiguration.Room room : house.rooms) {
                JsonObject entry = new JsonObject();
                entry.addProperty("name", room.roomName);
                entry.addProperty("devicePeerID", room.peerId);
                String serial = serialsByPeerId.get(room.peerId);
                if (serial != null) {
                    entry.addProperty("serialNumber", serial);
                }
                rooms.add(entry);
            }
        }
        config.add("rooms", rooms);
        return config;
    }

    /**
     * Writes {@code config} to {@code target} readable by its owner only (it holds the private
     * key), atomically, keeping the previous file as target.bak.
     */
    static void write(Path target, JsonObject config) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        Path tmp = Files.createTempFile(dir, target.getFileName().toString(), ".tmp");
        try {
            restrict(tmp);
            Files.writeString(tmp, gson.toJson(config), StandardCharsets.UTF_8);
            if (Files.exists(target)) {
                Path backup = dir.resolve(target.getFileName() + ".bak");
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
                restrict(backup);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void restrict(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // Not a POSIX file system
        }
    }
}
