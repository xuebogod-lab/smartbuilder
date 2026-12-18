package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Frozen on the client thread. No live Level, entities, inventories or NBT reach the worker. */
public final class WorldReference {
    private final SelectionBox outer, local, inner;
    private final BlockState[] cells;
    private final int[] tops;

    public static WorldReference capture(Level level, SelectionBox outer, SelectionBox inner) {
        // ClientLevel.hasChunk may always return true. Resolve loaded chunks once without loading any.
        int x0 = outer.min().getX() >> 4, z0 = outer.min().getZ() >> 4;
        LevelChunk[][] chunks = new LevelChunk[(outer.max().getX() >> 4) - x0 + 1][(outer.max().getZ() >> 4) - z0 + 1];
        for (int x = 0; x < chunks.length; x++) {
            for (int z = 0; z < chunks[x].length; z++) {
                chunks[x][z] = level.getChunkSource().getChunkNow(x0 + x, z0 + z);
            }
        }
        return new WorldReference(outer, inner, p -> {
            LevelChunk chunk = chunks[(p.getX() >> 4) - x0][(p.getZ() >> 4) - z0];
            return chunk != null && level.isInWorldBounds(p) ? chunk.getBlockState(p) : null;
        });
    }

    WorldReference(SelectionBox outer, SelectionBox inner, Function<BlockPos, BlockState> read) {
        if (!outer.containsBox(inner)) throw new IllegalArgumentException("Reference must contain build area");
        this.outer = outer;
        this.inner = new SelectionBox(BlockPos.ZERO, inner.max().subtract(inner.min()));
        local = new SelectionBox(outer.min().subtract(inner.min()), outer.max().subtract(inner.min()));
        cells = new BlockState[Math.toIntExact(outer.volume())];
        tops = new int[outer.sizeX() * outer.sizeZ()];
        Arrays.fill(tops, Integer.MIN_VALUE);
        for (BlockPos p : BlockPos.betweenClosed(outer.min(), outer.max())) {
            int x = p.getX() - inner.min().getX(), y = p.getY() - inner.min().getY(), z = p.getZ() - inner.min().getZ();
            var state = read.apply(p);
            cells[index(x,y,z)] = state;
            if (state != null && !state.isAir()) tops[column(x,z)] = y;
        }
    }

    public SelectionBox outer() { return outer; }
    SelectionBox local() { return local; }
    private int column(int x, int z) { return (z - local.min().getZ()) * outer.sizeX() + (x - local.min().getX()); }
    private int index(int x, int y, int z) { return column(x,z) + (y - local.min().getY()) * tops.length; }
    private boolean inside(int x, int z) {
        return x >= local.min().getX() && z >= local.min().getZ() && x <= local.max().getX() && z <= local.max().getZ();
    }

    @Nullable public BlockState at(int x, int y, int z) {
        if (!inside(x,z) || y < local.min().getY() || y > local.max().getY()) return null;
        return cells[index(x,y,z)];
    }

    @Nullable Integer top(int x, int z) {
        return !inside(x,z) || tops[column(x,z)] == Integer.MIN_VALUE ? null : tops[column(x,z)];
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

    public Changes changes(Map<BlockPos,BlockState> edits) {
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
        Map<Block,Integer> counts = new HashMap<>();
        int empty = 0, missing = 0;
        for (BlockPos p : BlockPos.betweenClosed(box.min(), box.max())) {
            var state = at(p.getX(),p.getY(),p.getZ());
            if (state == null) missing++;
            else if (state.isAir()) empty++;
            else counts.merge(state.getBlock(), 1, Integer::sum);
        }
        String common = counts.entrySet().stream().sorted(Map.Entry.<Block,Integer>comparingByValue().reversed())
                .limit(14).map(e -> BuiltInRegistries.BLOCK.getKey(e.getKey()) + "=" + e.getValue())
                .collect(Collectors.joining(" "));
        return bounds(box) + " air=" + empty + " unknown=" + missing + " nonair=" + (box.volume()-empty-missing) + " common: " + common;
    }

    String query(JsonObject q) {
        if (q.has("x")) {
            int x = coord(q,"x"), y = coord(q,"y"), z = coord(q,"z");
            var state = at(x,y,z);
            return x+","+y+","+z+" " + (state == null ? "? unknown/outside" : id(state) + "[" + properties(state) + "]");
        }
        var a = new BlockPos(coord(q,"min_x"),coord(q,"min_y"),coord(q,"min_z"));
        var b = new BlockPos(coord(q,"max_x"),coord(q,"max_y"),coord(q,"max_z"));
        var box = SelectionBox.of(a,b);
        if (!local.containsBox(box)) throw new IllegalArgumentException("Use local XYZ inside " + bounds(local));
        if (box.sizeX() > 64 || box.sizeZ() > 64 || box.sizeY() > 64 || box.volume() > 2048) {
            return describe(box) + ". For exact slices query <=2048 cells, <=64 along each axis.";
        }
        String symbols = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        Map<String, Character> legend = new LinkedHashMap<>();
        var out = new StringBuilder(bounds(box) + " rows +Z, columns +X, . air, ? unknown, * other");
        for (int y=box.max().getY(); y>=box.min().getY(); y--) {
            out.append("\ny=").append(y);
            for (int z=box.min().getZ(); z<=box.max().getZ(); z++) {
                out.append('\n');
                for (int x=box.min().getX(); x<=box.max().getX(); x++) {
                    var state = at(x,y,z);
                    if (state == null || state.isAir()) out.append(state == null ? '?' : '.');
                    else {
                        String name = id(state);
                        if (legend.size() < symbols.length()) legend.putIfAbsent(name, symbols.charAt(legend.size()));
                        out.append(legend.getOrDefault(name, '*'));
                    }
                }
            }
        }
        legend.forEach((name,c) -> out.append('\n').append(c).append('=').append(name));
        return out.toString();
    }

    private static int coord(JsonObject q, String name) {
        if (!q.has(name)) throw new IllegalArgumentException("Missing coordinate " + name);
        return q.get(name).getAsInt();
    }
}
