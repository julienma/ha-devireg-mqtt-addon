package io.github.sonic_amiga.opensdg.protocol;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import io.github.sonic_amiga.opensdg.protocol.generated.ControlProtocol.ProtocolVersion;

/** opensdg_java ships protobuf code generated in 2023: check it still runs on the bundled runtime. */
class ProtobufRuntimeTest {

    @Test
    void generatedMessagesRoundTrip() throws Exception {
        ProtocolVersion version = ProtocolVersion.newBuilder().setMagic(0xF09D8C95).setMajor(1).setMinor(2).build();

        ProtocolVersion parsed = ProtocolVersion.parseFrom(version.toByteArray());

        assertEquals(0xF09D8C95, parsed.getMagic());
        assertEquals(1, parsed.getMajor());
        assertEquals(2, parsed.getMinor());
    }
}
