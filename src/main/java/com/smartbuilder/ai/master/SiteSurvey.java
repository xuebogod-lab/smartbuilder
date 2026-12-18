package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;

/** Bounded samples of the composite, not a collision or pathfinding validator. */
final class SiteSurvey {
    private SiteSurvey() {}

    static String describe(JsonObject request, SelectionBox box, TerrainSnapshot terrain, Map<BlockPos, BlockState> blocks) {
        return describe(request, box, terrain, blocks, null);
    }

    static String describe(JsonObject request, SelectionBox box, TerrainSnapshot terrain, Map<BlockPos, BlockState> blocks,
                           WorldReference world) {
        int x0 = coord(request, "min_x", 0, box.sizeX());
        int z0 = coord(request, "min_z", 0, box.sizeZ());
        int x1 = coord(request, "max_x", box.sizeX() - 1, box.sizeX());
        int z1 = coord(request, "max_z", box.sizeZ() - 1, box.sizeZ());
        if (x1 < x0 || z1 < z0) throw new IllegalArgumentException("Invalid survey bounds");
        int stride = 1 + Math.max(x1 - x0, z1 - z0) / 14;
        int foot = coord(request, "foot_y", -1, box.sizeY() - 1);
        var result = new StringBuilder("X starts at " + x0 + ", stride " + stride + ". Each cell: original ground/top non-air edit Y (- none)");
        if (foot >= 0) result.append("/at foot Y ").append(foot).append(": # occupied foot or head, + support, ? unknown/unsupported.")
                .append(world == null ? " Approximate terrain surface only." : " Exact nonair occupancy, not collision shapes.");
        for (int z = z0; z <= z1; z += stride) {
            result.append("\nz=").append(z).append(':');
            for (int x = x0; x <= x1; x += stride) {
                int ground = terrain.originalGroundY(x, z);
                int top = -1;
                var pos = new BlockPos.MutableBlockPos();
                for (int y = box.sizeY() - 1; y >= 0; y--) {
                    var state = blocks.get(pos.set(x, y, z));
                    if (state != null && !state.isAir()) { top = y; break; }
                }
                result.append(' ').append(ground).append('/').append(top < 0 ? "-" : top);
                if (foot >= 0) {
                    Boolean feet = occupied(blocks, world, pos.set(x,foot,z), ground);
                    Boolean head = occupied(blocks, world, pos.set(x,foot+1,z), ground);
                    Boolean below = occupied(blocks, world, pos.set(x,foot-1,z), ground);
                    result.append('/').append(Boolean.TRUE.equals(feet) || Boolean.TRUE.equals(head) ? '#'
                            : feet != null && head != null && Boolean.TRUE.equals(below) ? '+' : '?');
                }
                if (x0 == x1 && z0 == z1) {
                    result.append("\nColumn edits (Y:block):");
                    for (int y = 0; y < box.sizeY(); y++) {
                        var state = blocks.get(pos.set(x, y, z));
                        if (state != null) result.append(' ').append(y).append(':').append(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
                    }
                }
            }
        }
        return result.toString();
    }

    private static Boolean occupied(Map<BlockPos, BlockState> blocks, WorldReference world, BlockPos p, int ground) {
        BlockState edit = blocks.get(p);
        if (edit != null) return !edit.isAir();
        if (world == null) return ground >= 0 && p.getY() <= ground;
        BlockState state = world.at(p.getX(), p.getY(), p.getZ());
        return state == null ? null : !state.isAir();
    }

    private static int coord(JsonObject request, String key, int fallback, int size) {
        if (!request.has(key)) return fallback;
        int value = request.get(key).getAsInt();
        if (value < 0 || value >= size) throw new IllegalArgumentException(key + " must be inside 0.." + (size - 1));
        return value;
    }
}
