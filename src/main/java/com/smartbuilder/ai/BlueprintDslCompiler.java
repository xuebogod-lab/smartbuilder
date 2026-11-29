package com.smartbuilder.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.data.BlockStateUtil;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class BlueprintDslCompiler {

    private BlueprintDslCompiler() {}

    public record CompiledPlan(
            String title,
            String summary,
            String rawJson,
            Map<BlockPos, BlockState> localBlocks
    ) {}

    public static CompiledPlan compileFromAiResponse(String rawText, SelectionBox innerBox, @Nullable Level level) {
        String jsonText = extractJsonObject(rawText);
        JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();

        String title = root.has("title") ? root.get("title").getAsString() : "AI Building";
        String summary = root.has("summary") ? root.get("summary").getAsString() : "Generated architectural plan.";

        Map<BlockPos, BlockState> blocks = new HashMap<>();
        if (root.has("operations") && root.get("operations").isJsonArray()) {
            JsonArray ops = root.getAsJsonArray("operations");
            for (JsonElement elem : ops) {
                if (!elem.isJsonObject()) continue;
                applyOperation(elem.getAsJsonObject(), innerBox, level, blocks);
            }
        }

        return new CompiledPlan(title, summary, jsonText, blocks);
    }

    private static void applyOperation(
            JsonObject opObj,
            SelectionBox innerBox,
            @Nullable Level level,
            Map<BlockPos, BlockState> blocks
    ) {
        String op = opObj.has("op") ? opObj.get("op").getAsString().toLowerCase() : "";
        switch (op) {
            case "fill" -> {
                int[] from = readVec3(opObj, "from");
                int[] to = readVec3(opObj, "to");
                BlockState state = BlockStateUtil.parseOrAir(readString(opObj, "block", "minecraft:stone"));
                fillBox(from, to, state, innerBox, blocks);
            }
            case "clear" -> {
                int[] from = readVec3(opObj, "from");
                int[] to = readVec3(opObj, "to");
                fillBox(from, to, Blocks.AIR.defaultBlockState(), innerBox, blocks);
            }
            case "hollow_box" -> {
                int[] from = readVec3(opObj, "from");
                int[] to = readVec3(opObj, "to");
                BlockState state = BlockStateUtil.parseOrAir(readString(opObj, "block", "minecraft:oak_planks"));
                int minX = Math.min(from[0], to[0]), maxX = Math.max(from[0], to[0]);
                int minY = Math.min(from[1], to[1]), maxY = Math.max(from[1], to[1]);
                int minZ = Math.min(from[2], to[2]), maxZ = Math.max(from[2], to[2]);
                for (int x = minX; x <= maxX; x++) {
                    for (int y = minY; y <= maxY; y++) {
                        for (int z = minZ; z <= maxZ; z++) {
                            boolean onBoundary = x == minX || x == maxX || y == minY || y == maxY || z == minZ || z == maxZ;
                            if (onBoundary) {
                                putClamped(x, y, z, state, innerBox, blocks);
                            } else {
                                putClamped(x, y, z, Blocks.AIR.defaultBlockState(), innerBox, blocks);
                            }
                        }
                    }
                }
            }
            case "walls" -> {
                int[] from = readVec3(opObj, "from");
                int[] to = readVec3(opObj, "to");
                BlockState state = BlockStateUtil.parseOrAir(readString(opObj, "block", "minecraft:oak_planks"));
                int minX = Math.min(from[0], to[0]), maxX = Math.max(from[0], to[0]);
                int minY = Math.min(from[1], to[1]), maxY = Math.max(from[1], to[1]);
                int minZ = Math.min(from[2], to[2]), maxZ = Math.max(from[2], to[2]);
                for (int x = minX; x <= maxX; x++) {
                    for (int y = minY; y <= maxY; y++) {
                        for (int z = minZ; z <= maxZ; z++) {
                            if (x == minX || x == maxX || z == minZ || z == maxZ) {
                                putClamped(x, y, z, state, innerBox, blocks);
                            }
                        }
                    }
                }
            }
            case "support_foundation" -> {
                // Extends retaining walls or stilts downward from floorY-1 until hitting solid terrain (never floats!)
                int[] from = readVec3(opObj, "from");
                int[] to = readVec3(opObj, "to");
                String style = readString(opObj, "style", "retaining_wall").toLowerCase();
                BlockState wallBlock = BlockStateUtil.parseOrDefault(
                        readString(opObj, "block", "minecraft:cobblestone"),
                        Blocks.COBBLESTONE.defaultBlockState()
                );
                BlockState pillarBlock = BlockStateUtil.parseOrDefault(
                        readString(opObj, "pillar_block", "minecraft:spruce_log"),
                        Blocks.SPRUCE_LOG.defaultBlockState()
                );

                int minX = Math.min(from[0], to[0]), maxX = Math.max(from[0], to[0]);
                int floorY = Math.min(from[1], to[1]);
                int minZ = Math.min(from[2], to[2]), maxZ = Math.max(from[2], to[2]);

                for (int x = minX; x <= maxX; x++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        boolean isCorner = (x == minX || x == maxX) && (z == minZ || z == maxZ);
                        boolean isPerimeter = (x == minX || x == maxX || z == minZ || z == maxZ);
                        boolean shouldSupport;
                        BlockState chosen;

                        if ("stilts".equals(style)) {
                            boolean spacedPillar = isCorner || (isPerimeter && ((x - minX) % 3 == 0 && (z - minZ) % 3 == 0));
                            shouldSupport = spacedPillar;
                            chosen = pillarBlock;
                        } else {
                            shouldSupport = isPerimeter;
                            chosen = isCorner ? pillarBlock : wallBlock;
                        }

                        if (!shouldSupport) continue;
                        extendDownToGround(x, floorY - 1, z, chosen, innerBox, level, blocks);
                    }
                }
            }
            case "terrace" -> {
                // Scenic overhanging deck with fence railings + wooden stilts down to real ground/waterbed
                int[] from = readVec3(opObj, "from");
                int[] to = readVec3(opObj, "to");
                BlockState floorBlock = BlockStateUtil.parseOrDefault(
                        readString(opObj, "floor_block", "minecraft:spruce_planks"),
                        Blocks.SPRUCE_PLANKS.defaultBlockState()
                );
                BlockState fenceBlock = BlockStateUtil.parseOrDefault(
                        readString(opObj, "fence_block", "minecraft:oak_fence"),
                        Blocks.OAK_FENCE.defaultBlockState()
                );
                BlockState pillarBlock = BlockStateUtil.parseOrDefault(
                        readString(opObj, "pillar_block", "minecraft:oak_log"),
                        Blocks.OAK_LOG.defaultBlockState()
                );
                String openSide = readString(opObj, "open_side", "none").toLowerCase();

                int minX = Math.min(from[0], to[0]), maxX = Math.max(from[0], to[0]);
                int floorY = Math.min(from[1], to[1]);
                int minZ = Math.min(from[2], to[2]), maxZ = Math.max(from[2], to[2]);

                for (int x = minX; x <= maxX; x++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        putClamped(x, floorY, z, floorBlock, innerBox, blocks);
                        // Clear air above deck so foliage doesn't block it
                        putClamped(x, floorY + 1, z, Blocks.AIR.defaultBlockState(), innerBox, blocks);
                        putClamped(x, floorY + 2, z, Blocks.AIR.defaultBlockState(), innerBox, blocks);

                        boolean onNorth = z == minZ;
                        boolean onSouth = z == maxZ;
                        boolean onWest = x == minX;
                        boolean onEast = x == maxX;

                        boolean placeFence = (onNorth && !"north".equals(openSide))
                                || (onSouth && !"south".equals(openSide))
                                || (onWest && !"west".equals(openSide))
                                || (onEast && !"east".equals(openSide));
                        if (placeFence) {
                            putClamped(x, floorY + 1, z, fenceBlock, innerBox, blocks);
                        }

                        boolean isCorner = (onWest || onEast) && (onNorth || onSouth);
                        if (isCorner) {
                            extendDownToGround(x, floorY - 1, z, pillarBlock, innerBox, level, blocks);
                        }
                    }
                }
            }
            case "gable_roof" -> {
                int[] from = readVec3(opObj, "from");
                int[] to = readVec3(opObj, "to");
                String axis = readString(opObj, "axis", "x").toLowerCase();
                BlockState roofBlock = BlockStateUtil.parseOrDefault(
                        readString(opObj, "block", "minecraft:spruce_stairs"),
                        Blocks.SPRUCE_STAIRS.defaultBlockState()
                );
                BlockState gableBlock = BlockStateUtil.parseOrDefault(
                        readString(opObj, "gable_block", "minecraft:oak_planks"),
                        Blocks.OAK_PLANKS.defaultBlockState()
                );
                BlockState ridgeBlock = BlockStateUtil.parseOrDefault(
                        readString(opObj, "ridge_block", "minecraft:spruce_slab"),
                        Blocks.SPRUCE_SLAB.defaultBlockState()
                );

                int minX = Math.min(from[0], to[0]), maxX = Math.max(from[0], to[0]);
                int minY = Math.min(from[1], to[1]), maxY = Math.max(from[1], to[1]);
                int minZ = Math.min(from[2], to[2]), maxZ = Math.max(from[2], to[2]);

                if ("x".equals(axis)) {
                    int span = maxZ - minZ;
                    int steps = Math.min(maxY - minY, span / 2);
                    for (int layer = 0; layer <= steps; layer++) {
                        int y = minY + layer;
                        int zLow = minZ + layer;
                        int zHigh = maxZ - layer;
                        for (int x = minX; x <= maxX; x++) {
                            if (zLow == zHigh) {
                                putClamped(x, y, zLow, ridgeBlock, innerBox, blocks);
                            } else {
                                putClamped(x, y, zLow, orientStairs(roofBlock, Direction.SOUTH), innerBox, blocks);
                                putClamped(x, y, zHigh, orientStairs(roofBlock, Direction.NORTH), innerBox, blocks);
                                if (x == minX || x == maxX) {
                                    for (int z = zLow + 1; z < zHigh; z++) {
                                        putClamped(x, y, z, gableBlock, innerBox, blocks);
                                    }
                                }
                            }
                        }
                    }
                } else {
                    int span = maxX - minX;
                    int steps = Math.min(maxY - minY, span / 2);
                    for (int layer = 0; layer <= steps; layer++) {
                        int y = minY + layer;
                        int xLow = minX + layer;
                        int xHigh = maxX - layer;
                        for (int z = minZ; z <= maxZ; z++) {
                            if (xLow == xHigh) {
                                putClamped(xLow, y, z, ridgeBlock, innerBox, blocks);
                            } else {
                                putClamped(xLow, y, z, orientStairs(roofBlock, Direction.EAST), innerBox, blocks);
                                putClamped(xHigh, y, z, orientStairs(roofBlock, Direction.WEST), innerBox, blocks);
                                if (z == minZ || z == maxZ) {
                                    for (int x = xLow + 1; x < xHigh; x++) {
                                        putClamped(x, y, z, gableBlock, innerBox, blocks);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            case "cylinder" -> {
                int[] center = readVec3(opObj, "center");
                int radius = opObj.has("radius") ? opObj.get("radius").getAsInt() : 2;
                int height = opObj.has("height") ? opObj.get("height").getAsInt() : 4;
                boolean hollow = opObj.has("hollow") && opObj.get("hollow").getAsBoolean();
                BlockState state = BlockStateUtil.parseOrAir(readString(opObj, "block", "minecraft:stone_bricks"));
                double rSq = (radius + 0.35) * (radius + 0.35);
                double innerRSq = Math.max(0, (radius - 0.8) * (radius - 0.8));
                for (int dy = 0; dy < height; dy++) {
                    for (int dx = -radius; dx <= radius; dx++) {
                        for (int dz = -radius; dz <= radius; dz++) {
                            double d2 = dx * dx + dz * dz;
                            if (d2 <= rSq && (!hollow || d2 >= innerRSq)) {
                                putClamped(center[0] + dx, center[1] + dy, center[2] + dz, state, innerBox, blocks);
                            }
                        }
                    }
                }
            }
            case "set" -> {
                int[] pos = readVec3(opObj, "pos");
                BlockState state = BlockStateUtil.parseOrAir(readString(opObj, "block", "minecraft:oak_planks"));
                putClamped(pos[0], pos[1], pos[2], state, innerBox, blocks);
            }
            default -> {
                // Unknown op ignored gracefully
            }
        }
    }

    private static void extendDownToGround(
            int localX,
            int startLocalY,
            int localZ,
            BlockState supportBlock,
            SelectionBox innerBox,
            @Nullable Level level,
            Map<BlockPos, BlockState> blocks
    ) {
        for (int y = startLocalY; y >= 0; y--) {
            if (level != null) {
                BlockPos worldPos = innerBox.min().offset(localX, y, localZ);
                BlockState existing = level.getBlockState(worldPos);
                // Stop once we reach true solid terrain (not air, not water, not tree leaves/grass)
                if (existing.getFluidState().isEmpty() && !WorldContextExtractor.isVegetationOrNonGround(existing)) {
                    break;
                }
            }
            putClamped(localX, y, localZ, supportBlock, innerBox, blocks);
        }
    }

    private static BlockState orientStairs(BlockState state, Direction facing) {
        if (state.hasProperty(StairBlock.FACING)) {
            return state.setValue(StairBlock.FACING, facing);
        }
        return state;
    }

    private static void fillBox(int[] from, int[] to, BlockState state, SelectionBox innerBox, Map<BlockPos, BlockState> blocks) {
        int minX = Math.min(from[0], to[0]), maxX = Math.max(from[0], to[0]);
        int minY = Math.min(from[1], to[1]), maxY = Math.max(from[1], to[1]);
        int minZ = Math.min(from[2], to[2]), maxZ = Math.max(from[2], to[2]);
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    putClamped(x, y, z, state, innerBox, blocks);
                }
            }
        }
    }

    private static void putClamped(int x, int y, int z, BlockState state, SelectionBox innerBox, Map<BlockPos, BlockState> blocks) {
        if (x >= 0 && x < innerBox.sizeX() && y >= 0 && y < innerBox.sizeY() && z >= 0 && z < innerBox.sizeZ()) {
            blocks.put(new BlockPos(x, y, z), state);
        }
    }

    private static int[] readVec3(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) {
            return new int[]{0, 0, 0};
        }
        JsonArray arr = obj.getAsJsonArray(key);
        return new int[]{
                arr.size() > 0 ? arr.get(0).getAsInt() : 0,
                arr.size() > 1 ? arr.get(1).getAsInt() : 0,
                arr.size() > 2 ? arr.get(2).getAsInt() : 0
        };
    }

    private static String readString(JsonObject obj, String key, String fallback) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : fallback;
    }

    public static String extractJsonObject(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Empty AI response");
        }
        String trimmed = raw.trim();
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1);
        }
        throw new IllegalArgumentException("No JSON object found in AI response");
    }

    /**
     * Generates a terrain-hugging hillside/waterfront timber cottage with grounded cobblestone
     * retaining foundation, oak log stilts, wooden deck terrace, and overhanging spruce roof.
     */
    public static CompiledPlan buildDemoStructure(@Nullable Level level, SelectionBox innerBox, int groundYLocal) {
        int sx = innerBox.sizeX();
        int sy = innerBox.sizeY();
        int sz = innerBox.sizeZ();

        int baseY = Math.max(0, Math.min(groundYLocal, Math.max(0, sy - 6)));
        int marginX = sx >= 9 ? 1 : 0;
        int marginZ = sz >= 9 ? 1 : 0;
        int x0 = marginX, x1 = Math.max(x0, sx - 1 - marginX);
        int z0 = marginZ, z1 = Math.max(z0, sz - 1 - marginZ);

        // Reserve front 2 blocks for a scenic hillside terrace deck if space allows
        boolean hasTerrace = (z1 - z0) >= 6;
        int houseZ1 = hasTerrace ? z1 - 2 : z1;
        int wallH = Math.min(4, Math.max(2, sy - baseY - 4));
        int roofBaseY = Math.min(sy - 1, baseY + wallH + 1);

        JsonObject root = new JsonObject();
        root.addProperty("title", "Hillside Timber Cottage");
        root.addProperty("summary", "Terrain-adaptive cottage with grounded cobblestone retaining foundation, oak log pillars, scenic deck terrace, and spruce gable roof.");
        JsonArray ops = new JsonArray();

        // 1. Clear foliage/interior space above floor
        ops.add(makeClearOp(x0, baseY + 1, z0, x1, Math.min(sy - 1, baseY + wallH + 2), z1));

        // 2. Grounded foundation reaching down to real hillside/waterbed (never floats!)
        JsonObject support = new JsonObject();
        support.addProperty("op", "support_foundation");
        support.add("from", vec3(x0, baseY, z0));
        support.add("to", vec3(x1, baseY, houseZ1));
        support.addProperty("style", "retaining_wall");
        support.addProperty("block", "minecraft:cobblestone");
        support.addProperty("pillar_block", "minecraft:spruce_log");
        ops.add(support);

        // 3. Floor deck
        ops.add(makeBoxOp("fill", x0, baseY, z0, x1, baseY, houseZ1, "minecraft:stone_bricks"));
        if (x1 - x0 >= 2 && houseZ1 - z0 >= 2) {
            ops.add(makeBoxOp("fill", x0 + 1, baseY, z0 + 1, x1 - 1, baseY, houseZ1 - 1, "minecraft:oak_planks"));
        }

        // 4. Scenic front terrace with stilts down to terrain
        if (hasTerrace) {
            JsonObject terrace = new JsonObject();
            terrace.addProperty("op", "terrace");
            terrace.add("from", vec3(x0, baseY, houseZ1 + 1));
            terrace.add("to", vec3(x1, baseY, z1));
            terrace.addProperty("floor_block", "minecraft:spruce_planks");
            terrace.addProperty("fence_block", "minecraft:oak_fence");
            terrace.addProperty("pillar_block", "minecraft:spruce_log");
            terrace.addProperty("open_side", "north");
            ops.add(terrace);
        }

        // 5. Walls & oak timber frame pillars
        ops.add(makeBoxOp("walls", x0, baseY + 1, z0, x1, baseY + wallH, houseZ1, "minecraft:oak_planks"));
        ops.add(makeBoxOp("fill", x0, baseY + 1, z0, x0, baseY + wallH, z0, "minecraft:spruce_log"));
        ops.add(makeBoxOp("fill", x1, baseY + 1, z0, x1, baseY + wallH, z0, "minecraft:spruce_log"));
        ops.add(makeBoxOp("fill", x0, baseY + 1, houseZ1, x0, baseY + wallH, houseZ1, "minecraft:spruce_log"));
        ops.add(makeBoxOp("fill", x1, baseY + 1, houseZ1, x1, baseY + wallH, houseZ1, "minecraft:spruce_log"));

        // 6. Front door & lanterns
        int midX = (x0 + x1) / 2;
        ops.add(makeSetOp(midX, baseY + 1, houseZ1, "minecraft:oak_door[facing=north,half=lower]"));
        if (baseY + 2 < sy) {
            ops.add(makeSetOp(midX, baseY + 2, houseZ1, "minecraft:oak_door[facing=north,half=upper]"));
        }
        if (midX - 1 > x0 && baseY + 2 < sy) {
            ops.add(makeSetOp(midX - 1, baseY + 2, Math.min(sz - 1, houseZ1 + 1), "minecraft:lantern"));
        }
        if (midX + 1 < x1 && baseY + 2 < sy) {
            ops.add(makeSetOp(midX + 1, baseY + 2, Math.min(sz - 1, houseZ1 + 1), "minecraft:lantern"));
        }

        // 7. Windows
        int midZ = (z0 + houseZ1) / 2;
        if (wallH >= 3) {
            ops.add(makeSetOp(x0, baseY + 2, midZ, "minecraft:glass"));
            ops.add(makeSetOp(x1, baseY + 2, midZ, "minecraft:glass"));
            ops.add(makeSetOp(midX, baseY + 2, z0, "minecraft:glass"));
        }

        // 8. Overhanging Gable Roof
        if (roofBaseY < sy) {
            JsonObject roof = new JsonObject();
            roof.addProperty("op", "gable_roof");
            roof.add("from", vec3(Math.max(0, x0 - 1), roofBaseY, Math.max(0, z0 - 1)));
            roof.add("to", vec3(Math.min(sx - 1, x1 + 1), sy - 1, Math.min(sz - 1, houseZ1 + 1)));
            roof.addProperty("axis", (x1 - x0) >= (houseZ1 - z0) ? "x" : "z");
            roof.addProperty("block", "minecraft:spruce_stairs");
            roof.addProperty("gable_block", "minecraft:oak_planks");
            roof.addProperty("ridge_block", "minecraft:spruce_slab");
            ops.add(roof);
        }

        root.add("operations", ops);
        return compileFromAiResponse(root.toString(), innerBox, level);
    }

    private static JsonObject makeBoxOp(String op, int x0, int y0, int z0, int x1, int y1, int z1, String block) {
        JsonObject obj = new JsonObject();
        obj.addProperty("op", op);
        obj.add("from", vec3(x0, y0, z0));
        obj.add("to", vec3(x1, y1, z1));
        obj.addProperty("block", block);
        return obj;
    }

    private static JsonObject makeClearOp(int x0, int y0, int z0, int x1, int y1, int z1) {
        JsonObject obj = new JsonObject();
        obj.addProperty("op", "clear");
        obj.add("from", vec3(x0, y0, z0));
        obj.add("to", vec3(x1, y1, z1));
        return obj;
    }

    private static JsonObject makeSetOp(int x, int y, int z, String block) {
        JsonObject obj = new JsonObject();
        obj.addProperty("op", "set");
        obj.add("pos", vec3(x, y, z));
        obj.addProperty("block", block);
        return obj;
    }

    private static JsonArray vec3(int x, int y, int z) {
        JsonArray a = new JsonArray();
        a.add(x);
        a.add(y);
        a.add(z);
        return a;
    }

    /**
     * Computes exact diff between the AI preview map inside innerBox and the actual Minecraft world.
     * Only blocks that differ from the real world are recorded, sorted bottom-up for the Blueprint Cannon.
     */
    public static BlueprintData computeDiffBlueprint(
            Level level,
            SelectionBox innerBox,
            String title,
            Map<BlockPos, BlockState> plannedLocalBlocks
    ) {
        List<BlueprintData.BlockChange> changes = new ArrayList<>();
        for (Map.Entry<BlockPos, BlockState> entry : plannedLocalBlocks.entrySet()) {
            BlockPos local = entry.getKey();
            BlockState plannedState = entry.getValue();
            BlockPos worldPos = innerBox.min().offset(local.getX(), local.getY(), local.getZ());
            BlockState realState = level.getBlockState(worldPos);
            if (!plannedState.equals(realState)) {
                changes.add(new BlueprintData.BlockChange(
                        local.getX(),
                        local.getY(),
                        local.getZ(),
                        BlockStateUtil.serialize(plannedState)
                ));
            }
        }

        // Build bottom-to-top, then X, then Z
        changes.sort(Comparator.comparingInt(BlueprintData.BlockChange::dy)
                .thenComparingInt(BlueprintData.BlockChange::dx)
                .thenComparingInt(BlueprintData.BlockChange::dz));

        return new BlueprintData(
                title == null || title.isBlank() ? "AI Blueprint" : title,
                innerBox.min(),
                innerBox.sizeX(),
                innerBox.sizeY(),
                innerBox.sizeZ(),
                changes
        );
    }
}
