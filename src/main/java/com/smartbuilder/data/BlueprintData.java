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
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
        List<BlockChange> changes,
        Map<String, MaterialSlotRule> materialRules
) {

    public BlueprintData {
        changes = changes == null ? List.of() : List.copyOf(changes);
        materialRules = materialRules == null || materialRules.isEmpty()
                ? Map.of()
                : Map.copyOf(new LinkedHashMap<>(materialRules));
    }

    public BlueprintData(
            String title,
            BlockPos origin,
            int sizeX,
            int sizeY,
            int sizeZ,
            List<BlockChange> changes
    ) {
        this(title, origin, sizeX, sizeY, sizeZ, changes, Map.of());
    }

    public BlueprintData withMaterialRules(Map<String, MaterialSlotRule> rules) {
        return new BlueprintData(title, origin, sizeX, sizeY, sizeZ, changes, rules);
    }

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

    public static final int MAX_TITLE_LENGTH = 128;
    public static final int MAX_PALETTE_SIZE = 65_536;
    public static final int MAX_CHANGES = 2_000_000;
    public static final int MAX_DECOMPRESSED_BYTES = 32 * 1024 * 1024;
    public static final int MAX_STATE_STRING_LENGTH = 512;
    public static final int MAX_MATERIAL_RULES = 4096;

    public static final BlueprintData EMPTY = new BlueprintData(
            "Empty Blueprint",
            BlockPos.ZERO,
            0, 0, 0,
            List.of(),
            Map.of()
    );

    private static final Codec<Map<String, MaterialSlotRule>> RULES_CODEC =
            Codec.unboundedMap(Codec.STRING, MaterialSlotRule.CODEC);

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
            Codec.BYTE_BUFFER.fieldOf("packed_changes").forGetter(bp -> ByteBuffer.wrap(packChanges(bp.changes()))),
            RULES_CODEC.optionalFieldOf("material_rules", Map.of()).forGetter(BlueprintData::materialRules)
    ).apply(instance, (title, origin, sx, sy, sz, buf, rules) -> {
        byte[] bytes = new byte[buf.remaining()];
        buf.duplicate().get(bytes);
        return new BlueprintData(title, origin, sx, sy, sz, unpackChanges(bytes), rules);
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
            BlockChange.CODEC.listOf().fieldOf("changes").forGetter(BlueprintData::changes),
            RULES_CODEC.optionalFieldOf("material_rules", Map.of()).forGetter(BlueprintData::materialRules)
    ).apply(instance, BlueprintData::new));

    public static final Codec<BlueprintData> CODEC = Codec.either(COMPACT_CODEC, LEGACY_CODEC)
            .xmap(either -> either.map(a -> a, b -> b), Either::left);

// @neo
    private static final StreamCodec<ByteBuf, byte[]> PACKED_CHANGES_STREAM = ByteBufCodecs.byteArray(1_500_000);
    private static final StreamCodec<ByteBuf, String> TITLE_STREAM = ByteBufCodecs.stringUtf8(MAX_TITLE_LENGTH);
    private static final StreamCodec<ByteBuf, Map<String, MaterialSlotRule>> RULES_STREAM =
            ByteBufCodecs.map(LinkedHashMap::new, ByteBufCodecs.stringUtf8(128), MaterialSlotRule.STREAM_CODEC, MAX_MATERIAL_RULES);

    public static final StreamCodec<ByteBuf, BlueprintData> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public BlueprintData decode(ByteBuf buf) {
            String title = TITLE_STREAM.decode(buf);
            BlockPos origin = BlockPos.STREAM_CODEC.decode(buf);
            int sx = ByteBufCodecs.VAR_INT.decode(buf);
            int sy = ByteBufCodecs.VAR_INT.decode(buf);
            int sz = ByteBufCodecs.VAR_INT.decode(buf);
            byte[] packed = PACKED_CHANGES_STREAM.decode(buf);
            Map<String, MaterialSlotRule> rules = RULES_STREAM.decode(buf);
            return new BlueprintData(title, origin, sx, sy, sz, unpackChanges(packed), rules);
        }

        @Override
        public void encode(ByteBuf buf, BlueprintData bp) {
            TITLE_STREAM.encode(buf, bp.title());
            BlockPos.STREAM_CODEC.encode(buf, bp.origin());
            ByteBufCodecs.VAR_INT.encode(buf, bp.sizeX());
            ByteBufCodecs.VAR_INT.encode(buf, bp.sizeY());
            ByteBufCodecs.VAR_INT.encode(buf, bp.sizeZ());
            PACKED_CHANGES_STREAM.encode(buf, packChanges(bp.changes()));
            RULES_STREAM.encode(buf, bp.materialRules());
        }
    };
// @forge
// @end


    public SelectionBox toSelectionBox() {
        return new SelectionBox(origin, origin.offset(Math.max(0, sizeX - 1), Math.max(0, sizeY - 1), Math.max(0, sizeZ - 1)));
    }

    // ==================== Compact Palette + GZIP Codec Helpers ====================

    static byte[] packChanges(List<BlockChange> changes) {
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

    static List<BlockChange> unpackChanges(byte[] packed) {
        if (packed == null || packed.length == 0) {
            return List.of();
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(packed);
             GZIPInputStream gzip = new GZIPInputStream(bais);
             BoundedInputStream bounded = new BoundedInputStream(gzip, MAX_DECOMPRESSED_BYTES);
             DataInputStream dis = new DataInputStream(bounded)) {

            int palSize = readVarInt(dis);
            if (palSize < 0 || palSize > MAX_PALETTE_SIZE) {
                throw new IOException("BlueprintData palette size out of bounds: " + palSize);
            }
            List<String> palette = new ArrayList<>(Math.min(palSize, 4096));
            for (int i = 0; i < palSize; i++) {
                String state = dis.readUTF();
                if (state.length() > MAX_STATE_STRING_LENGTH) {
                    throw new IOException("BlueprintData block state exceeds max length: " + state.length());
                }
                palette.add(state);
            }
            int count = readVarInt(dis);
            if (count < 0 || count > MAX_CHANGES) {
                throw new IOException("BlueprintData change count out of bounds: " + count);
            }
            List<BlockChange> result = new ArrayList<>(Math.min(count, 4096));
            for (int i = 0; i < count; i++) {
                int dx = readZigZagVarInt(dis);
                int dy = readZigZagVarInt(dis);
                int dz = readZigZagVarInt(dis);
                int pid = readVarInt(dis);
                if (pid < 0 || pid >= palette.size()) {
                    throw new IOException("BlueprintData palette index out of bounds: " + pid);
                }
                result.add(new BlockChange(dx, dy, dz, palette.get(pid)));
            }
            return result;
        } catch (IOException e) {
            throw new RuntimeException("Failed to decompress BlueprintData", e);
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private final long maxBytes;
        private long readBytes;

        BoundedInputStream(InputStream in, long maxBytes) {
            super(in);
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1 && ++readBytes > maxBytes) {
                throw new IOException("Decompressed BlueprintData exceeds " + maxBytes + " bytes");
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                readBytes += n;
                if (readBytes > maxBytes) {
                    throw new IOException("Decompressed BlueprintData exceeds " + maxBytes + " bytes");
                }
            }
            return n;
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
