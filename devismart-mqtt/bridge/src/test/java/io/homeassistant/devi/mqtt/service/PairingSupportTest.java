package io.homeassistant.devi.mqtt.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.homeassistant.binding.danfoss.internal.protocol.DominionConfiguration;

class PairingSupportTest {

    private static final String HOUSE = "{\"houseName\": \"Home\", \"housePeerId\": \"h\", \"rooms\": ["
            + "{\"roomName\": \"Living\", \"peerId\": \"p1\"}, {\"roomName\": \"Bath\", \"peerId\": \"p2\"}]}";

    @Test
    void otpKeepsTheDigits() {
        assertEquals("123456789", PairingSupport.otpDigits(" 123-456-789 "));
        assertNull(PairingSupport.otpDigits(""));
        assertNull(PairingSupport.otpDigits("12"));
        assertNull(PairingSupport.otpDigits(null));
    }

    private static byte[] chunkedHeader(int size, byte[] start) {
        ByteBuffer buffer = ByteBuffer.allocate(8 + start.length);
        buffer.putInt(0);
        buffer.order(ByteOrder.LITTLE_ENDIAN).putInt(size);
        buffer.put(start);
        return buffer.array();
    }

    @Test
    void reassemblesAChunkedConfiguration() throws IOException {
        byte[] json = HOUSE.getBytes(StandardCharsets.UTF_8);
        PairingSupport.Reassembler reassembler = new PairingSupport.Reassembler();

        assertFalse(reassembler.add(chunkedHeader(json.length, Arrays.copyOfRange(json, 0, 20))));
        assertFalse(reassembler.add(Arrays.copyOfRange(json, 20, 60)));
        assertTrue(reassembler.add(Arrays.copyOfRange(json, 60, json.length)));

        assertEquals(HOUSE, reassembler.text());
    }

    @Test
    void takesARawConfigurationInOneChunk() throws IOException {
        PairingSupport.Reassembler reassembler = new PairingSupport.Reassembler();

        assertTrue(reassembler.add(HOUSE.getBytes(StandardCharsets.UTF_8)));
        assertEquals("Home", PairingSupport.parseHouse(reassembler.text()).houseName);
    }

    @Test
    void rejectsBrokenTransfers() {
        assertThrows(IOException.class, () -> new PairingSupport.Reassembler().add(null));
        assertThrows(IOException.class, () -> {
            PairingSupport.Reassembler reassembler = new PairingSupport.Reassembler();
            reassembler.add(chunkedHeader(4, new byte[] { 1, 2 }));
            reassembler.add(new byte[] { 3, 4, 5 }); // More than announced
        });
        assertThrows(IOException.class, () -> new PairingSupport.Reassembler().add(chunkedHeader(-1, new byte[1])));
        assertThrows(IOException.class, () -> PairingSupport.parseHouse(""));
    }

    @Test
    void buildsTheConfigurationTheBridgeReads() throws IOException {
        DominionConfiguration.Response house = PairingSupport.parseHouse(HOUSE);

        JsonObject config = PairingSupport.buildConfig("KEY", "PEER", "ha-user", house, Map.of("p1", "123"));

        assertEquals("KEY", config.get("privateKey").getAsString());
        assertEquals("PEER", config.get("peerId").getAsString());
        assertEquals("h", config.get("homePeerId").getAsString());
        JsonObject first = config.getAsJsonArray("rooms").get(0).getAsJsonObject();
        assertEquals("p1", first.get("devicePeerID").getAsString());
        assertEquals("123", first.get("serialNumber").getAsString());
        // No answer from the second thermostat yet: no serial number, filled in by --verify
        assertFalse(config.getAsJsonArray("rooms").get(1).getAsJsonObject().has("serialNumber"));
    }

    @Test
    void aHouseWithoutRoomsGivesAnEmptyList() throws IOException {
        JsonObject config = PairingSupport.buildConfig("KEY", "PEER", "u", PairingSupport.parseHouse("{\"houseName\": \"x\"}"),
                Map.of());

        assertEquals(0, config.getAsJsonArray("rooms").size());
    }

    @Test
    void writesPrivatelyAndKeepsTheFormerFile(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("devi_config.json");
        Files.writeString(target, "{\"old\": true}");
        JsonObject config = new JsonObject();
        config.addProperty("privateKey", "KEY");

        PairingSupport.write(target, config);

        assertEquals("KEY", JsonParser.parseString(Files.readString(target)).getAsJsonObject().get("privateKey").getAsString());
        assertEquals("{\"old\": true}", Files.readString(dir.resolve("devi_config.json.bak")));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("devi_config.json.bak"))));
        try (var files = Files.list(dir)) {
            assertEquals(2, files.count()); // No temporary file left
        }
    }
}
