package com.smartbuilder.data;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintDataSecurityTest {

    @Test
    void packAndUnpackRoundTripValidBlueprint() {
        List<BlueprintData.BlockChange> changes = List.of(
                new BlueprintData.BlockChange(0, 0, 0, "minecraft:stone"),
                new BlueprintData.BlockChange(1, 2, 3, "minecraft:oak_stairs[facing=north]"),
                new BlueprintData.BlockChange(4, 0, 2, "minecraft:stone")
        );
        byte[] packed = BlueprintData.packChanges(changes);
        assertEquals(changes, BlueprintData.unpackChanges(packed));
    }

    @Test
    void rejectsOversizedPaletteCountBeforeLargeAllocation() throws IOException {
        byte[] malicious = gzipPayload(dos -> {
            writeVarInt(dos, BlueprintData.MAX_PALETTE_SIZE + 1);
            writeVarInt(dos, 0);
        });
        assertThrows(RuntimeException.class, () -> BlueprintData.unpackChanges(malicious));
    }

    @Test
    void rejectsOversizedChangeCountBeforeLargeAllocation() throws IOException {
        byte[] malicious = gzipPayload(dos -> {
            writeVarInt(dos, 1);
            dos.writeUTF("minecraft:stone");
            writeVarInt(dos, BlueprintData.MAX_CHANGES + 1);
        });
        assertThrows(RuntimeException.class, () -> BlueprintData.unpackChanges(malicious));
    }

    @Test
    void rejectsOutOfBoundsPaletteIndex() throws IOException {
        byte[] malicious = gzipPayload(dos -> {
            writeVarInt(dos, 1);
            dos.writeUTF("minecraft:stone");
            writeVarInt(dos, 1);
            writeVarInt(dos, 0);
            writeVarInt(dos, 0);
            writeVarInt(dos, 0);
            writeVarInt(dos, 5);
        });
        assertThrows(RuntimeException.class, () -> BlueprintData.unpackChanges(malicious));
    }

    @Test
    void rejectsGzipDecompressionBomb() throws IOException {
        String longState = "a".repeat(BlueprintData.MAX_STATE_STRING_LENGTH);
        int entries = BlueprintData.MAX_PALETTE_SIZE; // 65,536 * 514 bytes ~= 33.7 MiB > 32 MiB limit
        byte[] bomb = gzipPayload(dos -> {
            writeVarInt(dos, entries);
            for (int i = 0; i < entries; i++) {
                dos.writeUTF(longState);
            }
            writeVarInt(dos, 0);
        });
        assertTrue(bomb.length < 150_000, "Bomb should stay compact when compressed, was " + bomb.length);
        assertThrows(RuntimeException.class, () -> BlueprintData.unpackChanges(bomb));
    }

    @FunctionalInterface
    private interface PayloadWriter {
        void write(DataOutputStream dos) throws IOException;
    }

    private static byte[] gzipPayload(PayloadWriter writer) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos);
             DataOutputStream dos = new DataOutputStream(gzip)) {
            writer.write(dos);
            dos.flush();
            gzip.finish();
        }
        return baos.toByteArray();
    }

    private static void writeVarInt(DataOutputStream out, int v) throws IOException {
        while ((v & ~0x7F) != 0) {
            out.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.writeByte(v);
    }
}
