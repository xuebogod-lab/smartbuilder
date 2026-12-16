package com.smartbuilder.data;

import com.mojang.datafixers.util.Either;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public record BlueprintData(
        String title,
        BlockPos origin,
        int sizeX,
        int sizeY,
        int sizeZ,
        List<BlockChange> changes
) {

    public record BlockChange(int dx, int dy, int dz, String blockState) {

        public static final Codec<BlockChange> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.fieldOf("x").forGetter(BlockChange::dx),
                Codec.INT.fieldOf("y").forGetter(BlockChange::dy),
                Codec.INT.fieldOf("z").forGetter(BlockChange::dz),
                Codec.STRING.fieldOf("state").forGetter(BlockChange::blockState)
        ).apply(instance, BlockChange::new));

        public BlockPos worldPos(BlockPos origin) {
            return origin.offset(dx, dy, dz);
        }
    }

    public static final BlueprintData EMPTY = new BlueprintData(
            "Empty Blueprint",
            BlockPos.ZERO,
            0, 0, 0,
            List.of()
    );

    /**
     * Compact Palette + VarInt + GZIP serialization (~50x-100x smaller than raw CompoundTag lists).
     * Allows 100,000+ block Master Architect blueprints to fit effortlessly inside ~40-100 KB,
     * well below Minecraft's 2MB network NBT limit.
     */
    private static final Codec<BlueprintData> COMPACT_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.STRING.optionalFieldOf("title", "AI Blueprint").forGetter(BlueprintData::title),
            BlockPos.CODEC.fieldOf("origin").forGetter(BlueprintData::origin),
            Codec.INT.fieldOf("size_x").forGetter(BlueprintData::sizeX),
            Codec.INT.fieldOf("size_y").forGetter(BlueprintData::sizeY),
            Codec.INT.fieldOf("size_z").forGetter(BlueprintData::sizeZ),
            Codec.BYTE_BUFFER.fieldOf("packed_changes").forGetter(bp -> ByteBuffer.wrap(packChanges(bp.changes())))
    ).apply(instance, (title, origin, sx, sy, sz, buf) -> {
        byte[] bytes = new byte[buf.remaining()];
        buf.duplicate().get(bytes);
        return new BlueprintData(title, origin, sx, sy, sz, unpackChanges(bytes));
    }));

    /**
     * Legacy uncompressed list codec kept for seamless backwards-compatibility with pre-v1.2 saves.
     */
    private static final Codec<BlueprintData> LEGACY_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.STRING.optionalFieldOf("title", "AI Blueprint").forGetter(BlueprintData::title),
            BlockPos.CODEC.fieldOf("origin").forGetter(BlueprintData::origin),
            Codec.INT.fieldOf("size_x").forGetter(BlueprintData::sizeX),
            Codec.INT.fieldOf("size_y").forGetter(BlueprintData::sizeY),
            Codec.INT.fieldOf("size_z").forGetter(BlueprintData::sizeZ),
            BlockChange.CODEC.listOf().fieldOf("changes").forGetter(BlueprintData::changes)
    ).apply(instance, BlueprintData::new));

    public static final Codec<BlueprintData> CODEC = Codec.either(COMPACT_CODEC, LEGACY_CODEC)
            .xmap(either -> either.map(a -> a, b -> b), Either::left);

// @neo
    public static final StreamCodec<ByteBuf, BlueprintData> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, BlueprintData::title,
            BlockPos.STREAM_CODEC, BlueprintData::origin,
            ByteBufCodecs.VAR_INT, BlueprintData::sizeX,
            ByteBufCodecs.VAR_INT, BlueprintData::sizeY,
            ByteBufCodecs.VAR_INT, BlueprintData::sizeZ,
            ByteBufCodecs.byteArray(1_500_000), bp -> packChanges(bp.changes()),
            (title, origin, sx, sy, sz, packed) -> new BlueprintData(title, origin, sx, sy, sz, unpackChanges(packed))
    );
// @forge
// @end


    public SelectionBox toSelectionBox() {
        return new SelectionBox(origin, origin.offset(Math.max(0, sizeX - 1), Math.max(0, sizeY - 1), Math.max(0, sizeZ - 1)));
    }

    // ==================== Compact Palette + GZIP Codec Helpers ====================

    private static byte[] packChanges(List<BlockChange> changes) {
        if (changes == null || changes.isEmpty()) {
            return new byte[0];
        }
        List<String> palette = new ArrayList<>();
        Map<String, Integer> paletteIndex = new HashMap<>();
        int[] palIds = new int[changes.size()];
        for (int i = 0; i < changes.size(); i++) {
            String state = changes.get(i).blockState();
            Integer idx = paletteIndex.get(state);
            if (idx == null) {
                idx = palette.size();
                palette.add(state);
                paletteIndex.put(state, idx);
            }
            palIds[i] = idx;
        }

        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gzip = new GZIPOutputStream(baos);
             DataOutputStream dos = new DataOutputStream(gzip)) {

            writeVarInt(dos, palette.size());
            for (String s : palette) {
                dos.writeUTF(s);
            }
            writeVarInt(dos, changes.size());
            for (int i = 0; i < changes.size(); i++) {
                BlockChange c = changes.get(i);
                writeZigZagVarInt(dos, c.dx());
                writeZigZagVarInt(dos, c.dy());
                writeZigZagVarInt(dos, c.dz());
                writeVarInt(dos, palIds[i]);
            }
            dos.flush();
            gzip.finish();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("Failed to compress BlueprintData", e);
        }
    }

    private static List<BlockChange> unpackChanges(byte[] packed) {
        if (packed == null || packed.length == 0) {
            return List.of();
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(packed);
             GZIPInputStream gzip = new GZIPInputStream(bais);
             DataInputStream dis = new DataInputStream(gzip)) {

            int palSize = readVarInt(dis);
            List<String> palette = new ArrayList<>(palSize);
            for (int i = 0; i < palSize; i++) {
                palette.add(dis.readUTF());
            }
            int count = readVarInt(dis);
            List<BlockChange> result = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int dx = readZigZagVarInt(dis);
                int dy = readZigZagVarInt(dis);
                int dz = readZigZagVarInt(dis);
                int pid = readVarInt(dis);
                String state = (pid >= 0 && pid < palette.size()) ? palette.get(pid) : "minecraft:air";
                result.add(new BlockChange(dx, dy, dz, state));
            }
            return result;
        } catch (IOException e) {
            throw new RuntimeException("Failed to decompress BlueprintData", e);
        }
    }

    private static void writeVarInt(DataOutputStream out, int v) throws IOException {
        while ((v & ~0x7F) != 0) {
            out.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.writeByte(v);
    }

    private static int readVarInt(DataInputStream in) throws IOException {
        int val = 0, shift = 0;
        while (true) {
            int b = in.readUnsignedByte();
            val |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return val;
            shift += 7;
            if (shift > 35) throw new IOException("Malformed VarInt in BlueprintData");
        }
    }

    private static void writeZigZagVarInt(DataOutputStream out, int v) throws IOException {
        writeVarInt(out, (v << 1) ^ (v >> 31));
    }

    private static int readZigZagVarInt(DataInputStream in) throws IOException {
        int n = readVarInt(in);
        return (n >>> 1) ^ -(n & 1);
    }
}
