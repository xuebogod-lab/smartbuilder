package com.smartbuilder.network;

import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.WandSelectionData;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BlueprintTransferTest {
    private final BlueprintTransfer uploads = new BlueprintTransfer();
    private final UUID player = UUID.randomUUID();

    private static List<BlueprintTransfer.Slice> parts(byte[] data) {
        List<BlueprintTransfer.Slice> list = new ArrayList<>();
        BlueprintTransfer.send(data, list::add);
        return list;
    }

    @Test void twoConcurrentPlayersAtLimit() {
        byte[] data = new byte[BlueprintTransfer.LIMIT];
        new Random(4321).nextBytes(data);
        UUID player2 = UUID.randomUUID();
        var first = parts(data);
        var second = parts(new byte[data.length]);
        for (int i = 0; i < first.size(); i++) {
            assertTrue(first.get(i).bytes().length + 32 < 32767);
            byte[] a = uploads.receive(player, first.get(i), i);
            byte[] b = uploads.receive(player2, second.get(i), i);
            if (i == first.size() - 1) {
                assertArrayEquals(data, a);
                assertArrayEquals(new byte[data.length], b);
            } else { assertNull(a); assertNull(b); }
        }
    }

    @Test void interruptedAndMalformedUploadsCannotComplete() {
        var chunks = parts(new byte[BlueprintTransfer.PART * 2 + 5]);
        assertNull(uploads.receive(player, chunks.get(0), 0));
        assertNull(uploads.receive(player, chunks.get(2), 1));
        assertNull(uploads.receive(player, chunks.get(1), 2));
        assertNull(uploads.receive(player, chunks.get(2), 3));
        assertNull(uploads.receive(player, chunks.get(0), 4));
        uploads.expire(BlueprintTransfer.TTL + 4);
        assertNull(uploads.receive(player, chunks.get(1), BlueprintTransfer.TTL + 5));
        assertNull(uploads.receive(player, chunks.get(2), BlueprintTransfer.TTL + 6));
        assertNull(uploads.receive(player, new BlueprintTransfer.Slice(player, Integer.MAX_VALUE, 0, new byte[1]), 7));
        assertThrows(IllegalArgumentException.class, () -> parts(new byte[BlueprintTransfer.LIMIT + 1]));
        assertArrayEquals(new byte[]{42}, uploads.receive(player, parts(new byte[]{42}).get(0), 8));
    }

    @Test void wandDataRoundTripsThroughForgeNbt() {
        var wand = MasterWandData.DEFAULT.withCenter(new BlockPos(-5, 110, 99));
        var tag = MasterWandData.CODEC.encodeStart(NbtOps.INSTANCE, wand).result().orElseThrow();
        assertEquals(wand, MasterWandData.CODEC.parse(NbtOps.INSTANCE, tag).result().orElseThrow());
        var reference = wand.withConfig(2,3,4,5,6,7,8,false,true,true);
        var referenceTag = MasterWandData.CODEC.encodeStart(NbtOps.INSTANCE, reference).result().orElseThrow();
        assertEquals(reference, MasterWandData.CODEC.parse(NbtOps.INSTANCE, referenceTag).result().orElseThrow());
        var normal = WandSelectionData.EMPTY.withToggledSoloMode();
        var selection = WandSelectionData.CODEC.encodeStart(NbtOps.INSTANCE, normal).result().orElseThrow();
        assertEquals(normal, WandSelectionData.CODEC.parse(NbtOps.INSTANCE, selection).result().orElseThrow());
    }

    @Test void largeBlueprintSurvivesNbtAndTransfer() {
        var changes = new ArrayList<BlueprintData.BlockChange>();
        for (int i = 0; i < 100_000; i++) changes.add(new BlueprintData.BlockChange(i % 200, i / 40000, i / 200 % 200,
                i % 3 == 0 ? "minecraft:oak_stairs[facing=north]" : "minecraft:stone"));
        var original = new BlueprintData("Island", new BlockPos(-8,64,20), 200,3,200,changes);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeNbt((CompoundTag) BlueprintData.CODEC.encodeStart(NbtOps.INSTANCE,original).result().orElseThrow());
            byte[] bytes = new byte[buf.readableBytes()];
            assertTrue(bytes.length > 32767);
            buf.readBytes(bytes);
            byte[] result = null;
            for (var chunk : parts(bytes)) result = uploads.receive(player,chunk,1);
            assertArrayEquals(bytes, result);
            buf.clear().writeBytes(result);
            assertEquals(original, BlueprintData.CODEC.parse(NbtOps.INSTANCE,buf.readNbt()).result().orElseThrow());
        } finally { buf.release(); }
    }

    @Test void largeCompressedEditPayloadSlicesAndRejectsOversizedDecompression() throws Exception {
        byte[] raw = new byte[120_000];
        new Random(99).nextBytes(raw);
        byte[] compressed = BlueprintTransfer.gzip(raw);
        byte[] assembled = null;
        var slices = parts(compressed);
        assertTrue(slices.size() > 1, "Large incompressible payload should split across multiple 24KB slices");
        for (var slice : slices) {
            assertTrue(slice.bytes().length <= BlueprintTransfer.PART);
            assembled = uploads.receive(player, slice, 1);
        }
        assertArrayEquals(compressed, assembled);
        assertArrayEquals(raw, BlueprintTransfer.gunzip(assembled, 256_000));
        assertThrows(java.io.IOException.class, () -> BlueprintTransfer.gunzip(compressed, 50_000));
    }
}
