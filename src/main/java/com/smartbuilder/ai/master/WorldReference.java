package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Frozen on the client thread using 16x16x16 world-aligned paletted sections (matching vanilla chunks).
 * No live Level, entities, inventories or NBT reach the worker.
 */
public final class WorldReference {
    private static final UniformSection ALL_UNKNOWN = new UniformSection(null);
    private static final UniformSection ALL_AIR = new UniformSection(Blocks.AIR.defaultBlockState());

    private sealed interface Section permits UniformSection, Packed4Section, ByteSection, ShortSection {
        @Nullable BlockState get(int lx, int ly, int lz);
        long estimatedBytes();
    }

    private record UniformSection(@Nullable BlockState state) implements Section {
        @Override
        public @Nullable BlockState get(int lx, int ly, int lz) {
            return state;
        }

        @Override
        public long estimatedBytes() {
            return (this == ALL_UNKNOWN || this == ALL_AIR) ? 0L : 24L;
        }
    }

    private static final class Packed4Section implements Section {
        private final BlockState[] palette;
        private final byte[] nibbles; // 2048 bytes for 4096 entries

        Packed4Section(BlockState[] palette, byte[] nibbles) {
            this.palette = palette;
            this.nibbles = nibbles;
        }

        @Override
        public @Nullable BlockState get(int lx, int ly, int lz) {
            int idx = (ly << 8) | (lz << 4) | lx;
            int b = nibbles[idx >> 1] & 0xFF;
            int p = (idx & 1) == 0 ? (b & 0x0F) : (b >>> 4);
            return palette[p];
        }

        @Override
        public long estimatedBytes() {
            return 2048L + palette.length * 4L + 32L;
        }
    }

    private static final class ByteSection implements Section {
        private final BlockState[] palette;
        private final byte[] indices; // 4096 bytes

        ByteSection(BlockState[] palette, byte[] indices) {
            this.palette = palette;
            this.indices = indices;
        }

        @Override
        public @Nullable BlockState get(int lx, int ly, int lz) {
            return palette[indices[(ly << 8) | (lz << 4) | lx] & 0xFF];
        }

        @Override
        public long estimatedBytes() {
            return 4096L + palette.length * 4L + 32L;
        }
    }

    private static final class ShortSection implements Section {
        private final BlockState[] palette;
        private final short[] indices; // 4096 shorts

        ShortSection(BlockState[] palette, short[] indices) {
            this.palette = palette;
            this.indices = indices;
        }

        @Override
        public @Nullable BlockState get(int lx, int ly, int lz) {
            return palette[indices[(ly << 8) | (lz << 4) | lx] & 0xFFFF];
        }

        @Override
        public long estimatedBytes() {
            return 8192L + palette.length * 4L + 32L;
        }
    }

    @FunctionalInterface
    private interface CellReader {
        @Nullable BlockState read(int wx, int wy, int wz);
    }

    @FunctionalInterface
    private interface SectionFastPath {
        @Nullable Section tryUniform(int secX, int secY, int secZ);
    }

    private final SelectionBox outer, local, inner;
    private final int innerMinX, innerMinY, innerMinZ;
    private final int secMinX, secMinY, secMinZ;
    private final int secCountX, secCountY, secCountZ;
    private final Section[] sections;
    private final int[] tops;

    public static WorldReference capture(Level level, SelectionBox outer, SelectionBox inner) {
        // ClientLevel.hasChunk may always return true. Resolve loaded chunks once without loading any.
        int x0 = outer.min().getX() >> 4;
        int z0 = outer.min().getZ() >> 4;
        int cxCount = (outer.max().getX() >> 4) - x0 + 1;
        int czCount = (outer.max().getZ() >> 4) - z0 + 1;
        LevelChunk[][] chunks = new LevelChunk[cxCount][czCount];
        for (int x = 0; x < cxCount; x++) {
            for (int z = 0; z < czCount; z++) {
                chunks[x][z] = level.getChunkSource().getChunkNow(x0 + x, z0 + z);
            }
        }
        return new WorldReference(outer, inner, (secX, secY, secZ) -> {
            LevelChunk chunk = chunks[secX - x0][secZ - z0];
            if (chunk == null) return ALL_UNKNOWN;
            int mcIdx = chunk.getSectionIndex(secY << 4);
            LevelChunkSection[] mcSections = chunk.getSections();
            if (mcIdx < 0 || mcIdx >= mcSections.length) return ALL_UNKNOWN;
            LevelChunkSection mcSec = mcSections[mcIdx];
            if (mcSec == null || mcSec.hasOnlyAir()) return ALL_AIR;
            return null;
        }, (wx, wy, wz) -> {
            LevelChunk chunk = chunks[(wx >> 4) - x0][(wz >> 4) - z0];
            if (chunk == null) return null;
            int mcIdx = chunk.getSectionIndex(wy);
            LevelChunkSection[] mcSections = chunk.getSections();
            if (mcIdx < 0 || mcIdx >= mcSections.length) return null;
            LevelChunkSection mcSec = mcSections[mcIdx];
            if (mcSec == null || mcSec.hasOnlyAir()) return Blocks.AIR.defaultBlockState();
            return mcSec.getBlockState(wx & 15, wy & 15, wz & 15);
        });
    }

    WorldReference(SelectionBox outer, SelectionBox inner, Function<BlockPos, BlockState> read) {
        this(outer, inner, (sx, sy, sz) -> null, (wx, wy, wz) -> read.apply(new BlockPos(wx, wy, wz)));
    }

    private WorldReference(SelectionBox outer, SelectionBox inner, SectionFastPath fastPath, CellReader cellReader) {
        if (!outer.containsBox(inner)) throw new IllegalArgumentException("Reference must contain build area");
        this.outer = outer;
        this.innerMinX = inner.min().getX();
        this.innerMinY = inner.min().getY();
        this.innerMinZ = inner.min().getZ();
        this.inner = new SelectionBox(BlockPos.ZERO, inner.max().subtract(inner.min()));
        this.local = new SelectionBox(outer.min().subtract(inner.min()), outer.max().subtract(inner.min()));

        int oMinX = outer.min().getX(), oMaxX = outer.max().getX();
        int oMinY = outer.min().getY(), oMaxY = outer.max().getY();
        int oMinZ = outer.min().getZ(), oMaxZ = outer.max().getZ();

        this.secMinX = oMinX >> 4;
        this.secMinY = oMinY >> 4;
        this.secMinZ = oMinZ >> 4;
        this.secCountX = (oMaxX >> 4) - secMinX + 1;
        this.secCountY = (oMaxY >> 4) - secMinY + 1;
        this.secCountZ = (oMaxZ >> 4) - secMinZ + 1;
        this.sections = new Section[secCountX * secCountY * secCountZ];
        this.tops = new int[outer.sizeX() * outer.sizeZ()];
        Arrays.fill(tops, Integer.MIN_VALUE);

        int[] scratch = new int[4096];
        HashMap<BlockState, Integer> paletteMap = new HashMap<>(32);
        ArrayList<BlockState> paletteList = new ArrayList<>(32);

        for (int sy = 0; sy < secCountY; sy++) {
            int secWorldY = (secMinY + sy) << 4;
            int wy1 = Math.max(oMinY, secWorldY);
            int wy2 = Math.min(oMaxY, secWorldY + 15);
            for (int sz = 0; sz < secCountZ; sz++) {
                int secWorldZ = (secMinZ + sz) << 4;
                int wz1 = Math.max(oMinZ, secWorldZ);
                int wz2 = Math.min(oMaxZ, secWorldZ + 15);
                for (int sx = 0; sx < secCountX; sx++) {
                    int secWorldX = (secMinX + sx) << 4;
                    int wx1 = Math.max(oMinX, secWorldX);
                    int wx2 = Math.min(oMaxX, secWorldX + 15);
                    int sIdx = sectionIndex(sx, sy, sz);

                    Section fast = fastPath.tryUniform(secMinX + sx, secMinY + sy, secMinZ + sz);
                    if (fast != null) {
                        sections[sIdx] = fast;
                        continue;
                    }
                    sections[sIdx] = buildSection(scratch, paletteMap, paletteList, cellReader,
                            wx1, wx2, wy1, wy2, wz1, wz2);
                }
            }
        }
    }

    private Section buildSection(
            int[] scratch,
            HashMap<BlockState, Integer> paletteMap,
            ArrayList<BlockState> paletteList,
            CellReader cellReader,
            int wx1, int wx2, int wy1, int wy2, int wz1, int wz2
    ) {
        paletteMap.clear();
        paletteList.clear();
        int nullIdx = -1;
        boolean fullSection = (wx2 - wx1 == 15) && (wy2 - wy1 == 15) && (wz2 - wz1 == 15);
        if (!fullSection) {
            // Unpopulated border cells default to unknown (null)
            nullIdx = 0;
            paletteList.add(null);
            Arrays.fill(scratch, 0);
        }

        boolean allUniform = true;
        boolean seenAny = false;
        BlockState uniformState = null;

        for (int wy = wy1; wy <= wy2; wy++) {
            int localY = wy - innerMinY;
            int ly = wy & 15;
            int yOff = ly << 8;
            for (int wz = wz1; wz <= wz2; wz++) {
                int localZ = wz - innerMinZ;
                int lz = wz & 15;
                int yzOff = yOff | (lz << 4);
                for (int wx = wx1; wx <= wx2; wx++) {
                    BlockState state = cellReader.read(wx, wy, wz);
                    if (!seenAny) {
                        seenAny = true;
                        uniformState = state;
                    } else if (allUniform && state != uniformState && (state == null || !state.equals(uniformState))) {
                        allUniform = false;
                    }
                    int pIdx;
                    if (state == null) {
                        if (nullIdx < 0) {
                            nullIdx = paletteList.size();
                            paletteList.add(null);
                        }
                        pIdx = nullIdx;
                    } else {
                        Integer existing = paletteMap.get(state);
                        if (existing != null) {
                            pIdx = existing;
                        } else {
                            pIdx = paletteList.size();
                            paletteList.add(state);
                            paletteMap.put(state, pIdx);
                        }
                        if (!state.isAir()) {
                            int col = column(wx - innerMinX, localZ);
                            if (localY > tops[col]) tops[col] = localY;
                        }
                    }
                    scratch[yzOff | (wx & 15)] = pIdx;
                }
            }
        }

        if (allUniform) {
            if (uniformState == null) return ALL_UNKNOWN;
            if (uniformState == Blocks.AIR.defaultBlockState()) return ALL_AIR;
            return new UniformSection(uniformState);
        }
        int paletteSize = paletteList.size();
        BlockState[] palette = paletteList.toArray(new BlockState[0]);
        if (paletteSize <= 16) {
            byte[] nibbles = new byte[2048];
            for (int i = 0; i < 4096; i += 2) {
                nibbles[i >> 1] = (byte) ((scratch[i] & 0x0F) | ((scratch[i + 1] & 0x0F) << 4));
            }
            return new Packed4Section(palette, nibbles);
        }
        if (paletteSize <= 256) {
            byte[] indices = new byte[4096];
            for (int i = 0; i < 4096; i++) {
                indices[i] = (byte) scratch[i];
            }
            return new ByteSection(palette, indices);
        }
        short[] indices = new short[4096];
        for (int i = 0; i < 4096; i++) {
            indices[i] = (short) scratch[i];
        }
        return new ShortSection(palette, indices);
    }

    public SelectionBox outer() { return outer; }
    SelectionBox local() { return local; }
    public int sectionCount() { return sections.length; }

    public int uniformSectionCount() {
        int count = 0;
        for (Section s : sections) {
            if (s instanceof UniformSection) count++;
        }
        return count;
    }

    public long estimatedMemoryBytes() {
        long bytes = tops.length * 4L + sections.length * 4L;
        for (Section s : sections) {
            bytes += s.estimatedBytes();
        }
        return bytes;
    }

    private int column(int x, int z) { return (z - local.min().getZ()) * outer.sizeX() + (x - local.min().getX()); }
    private int sectionIndex(int sx, int sy, int sz) { return (sy * secCountZ + sz) * secCountX + sx; }
    private boolean inside(int x, int z) {
        return x >= local.min().getX() && z >= local.min().getZ() && x <= local.max().getX() && z <= local.max().getZ();
    }

    @Nullable public BlockState at(int x, int y, int z) {
        if (!inside(x, z) || y < local.min().getY() || y > local.max().getY()) return null;
        int wx = x + innerMinX;
        int wy = y + innerMinY;
        int wz = z + innerMinZ;
        Section sec = sections[sectionIndex((wx >> 4) - secMinX, (wy >> 4) - secMinY, (wz >> 4) - secMinZ)];
        return sec.get(wx & 15, wy & 15, wz & 15);
    }

    @Nullable Integer top(int x, int z) {
        return !inside(x, z) || tops[column(x, z)] == Integer.MIN_VALUE ? null : tops[column(x, z)];
    }

    static String id(BlockState state) { return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(); }

    static String properties(BlockState state) {
        return state.getValues().entrySet().stream().map(e -> e.getKey().getName() + "=" + e.getValue())
                .sorted().collect(Collectors.joining(","));
    }

    public record Changes(int replacements, int unknown, String examples) {
        String note() {
            if (replacements == 0 && unknown == 0) return "";
            return "\nWorld impact (advisory): " + replacements + " existing nonair blocks changed, "
                    + unknown + " unknown targets. Check unintended changes. Examples:" + examples;
        }
    }

    public Changes changes(Map<BlockPos, BlockState> edits) {
        int replacements = 0, missing = 0;
        StringBuilder examples = new StringBuilder();
        for (var entry : edits.entrySet()) {
            var p = entry.getKey();
            var before = at(p.getX(), p.getY(), p.getZ());
            if (before == null) missing++;
            else if (!before.isAir() && !before.equals(entry.getValue())) replacements++;
            else continue;
            if (missing + replacements <= 4) examples.append(" (").append(p.toShortString()).append(") ")
                    .append(before == null ? "?" : id(before)).append(" -> ").append(id(entry.getValue()));
        }
        return new Changes(replacements, missing, examples.toString());
    }

    String summary() {
        return "\nWORLD REFERENCE (inner-local inclusive XYZ; ? unknown, . air). Build area " + describe(inner)
                + "\nOuter incl. build " + describe(local);
    }

    private static String bounds(SelectionBox b) { return b.min().toShortString() + " .. " + b.max().toShortString(); }

    private String describe(SelectionBox box) {
        Map<Block, Long> counts = new HashMap<>();
        long empty = 0L, missing = 0L;
        int bwx1 = box.min().getX() + innerMinX, bwx2 = box.max().getX() + innerMinX;
        int bwy1 = box.min().getY() + innerMinY, bwy2 = box.max().getY() + innerMinY;
        int bwz1 = box.min().getZ() + innerMinZ, bwz2 = box.max().getZ() + innerMinZ;

        int sx1 = Math.max(0, (bwx1 >> 4) - secMinX);
        int sx2 = Math.min(secCountX - 1, (bwx2 >> 4) - secMinX);
        int sy1 = Math.max(0, (bwy1 >> 4) - secMinY);
        int sy2 = Math.min(secCountY - 1, (bwy2 >> 4) - secMinY);
        int sz1 = Math.max(0, (bwz1 >> 4) - secMinZ);
        int sz2 = Math.min(secCountZ - 1, (bwz2 >> 4) - secMinZ);

        for (int sy = sy1; sy <= sy2; sy++) {
            int secWorldY = (secMinY + sy) << 4;
            int wy1 = Math.max(bwy1, secWorldY), wy2 = Math.min(bwy2, secWorldY + 15);
            for (int sz = sz1; sz <= sz2; sz++) {
                int secWorldZ = (secMinZ + sz) << 4;
                int wz1 = Math.max(bwz1, secWorldZ), wz2 = Math.min(bwz2, secWorldZ + 15);
                for (int sx = sx1; sx <= sx2; sx++) {
                    int secWorldX = (secMinX + sx) << 4;
                    int wx1 = Math.max(bwx1, secWorldX), wx2 = Math.min(bwx2, secWorldX + 15);
                    long clipVol = (long) (wx2 - wx1 + 1) * (wy2 - wy1 + 1) * (wz2 - wz1 + 1);
                    Section sec = sections[sectionIndex(sx, sy, sz)];
                    if (sec instanceof UniformSection u) {
                        BlockState st = u.state();
                        if (st == null) missing += clipVol;
                        else if (st.isAir()) empty += clipVol;
                        else counts.merge(st.getBlock(), clipVol, Long::sum);
                    } else {
                        for (int wy = wy1; wy <= wy2; wy++) {
                            int ly = wy & 15;
                            for (int wz = wz1; wz <= wz2; wz++) {
                                int lz = wz & 15;
                                for (int wx = wx1; wx <= wx2; wx++) {
                                    BlockState st = sec.get(wx & 15, ly, lz);
                                    if (st == null) missing++;
                                    else if (st.isAir()) empty++;
                                    else counts.merge(st.getBlock(), 1L, Long::sum);
                                }
                            }
                        }
                    }
                }
            }
        }

        String common = counts.entrySet().stream().sorted(Map.Entry.<Block, Long>comparingByValue().reversed())
                .limit(14).map(e -> BuiltInRegistries.BLOCK.getKey(e.getKey()) + "=" + e.getValue())
                .collect(Collectors.joining(" "));
        return bounds(box) + " air=" + empty + " unknown=" + missing + " nonair=" + (box.volume() - empty - missing) + " common: " + common;
    }

    String query(JsonObject q) {
        if (q.has("x")) {
            int x = coord(q, "x"), y = coord(q, "y"), z = coord(q, "z");
            var state = at(x, y, z);
            return x + "," + y + "," + z + " " + (state == null ? "? unknown/outside" : id(state) + "[" + properties(state) + "]");
        }
        var a = new BlockPos(coord(q, "min_x"), coord(q, "min_y"), coord(q, "min_z"));
        var b = new BlockPos(coord(q, "max_x"), coord(q, "max_y"), coord(q, "max_z"));
        var box = SelectionBox.of(a, b);
        if (!local.containsBox(box)) throw new IllegalArgumentException("Use local XYZ inside " + bounds(local));
        if (box.sizeX() > 64 || box.sizeZ() > 64 || box.sizeY() > 64 || box.volume() > 2048) {
            return describe(box) + ". For exact slices query <=2048 cells, <=64 along each axis.";
        }
        String symbols = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        Map<String, Character> legend = new LinkedHashMap<>();
        var out = new StringBuilder(bounds(box) + " rows +Z, columns +X, . air, ? unknown, * other");
        for (int y = box.max().getY(); y >= box.min().getY(); y--) {
            out.append("\ny=").append(y);
            for (int z = box.min().getZ(); z <= box.max().getZ(); z++) {
                out.append('\n');
                for (int x = box.min().getX(); x <= box.max().getX(); x++) {
                    var state = at(x, y, z);
                    if (state == null || state.isAir()) out.append(state == null ? '?' : '.');
                    else {
                        String name = id(state);
                        if (legend.size() < symbols.length()) legend.putIfAbsent(name, symbols.charAt(legend.size()));
                        out.append(legend.getOrDefault(name, '*'));
                    }
                }
            }
        }
        legend.forEach((name, c) -> out.append('\n').append(c).append('=').append(name));
        return out.toString();
    }

    private static int coord(JsonObject q, String name) {
        if (!q.has(name)) throw new IllegalArgumentException("Missing coordinate " + name);
        return q.get(name).getAsInt();
    }
}
