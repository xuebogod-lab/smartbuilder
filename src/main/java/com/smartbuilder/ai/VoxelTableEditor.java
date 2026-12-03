package com.smartbuilder.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.ScriptResult;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class VoxelTableEditor {
    private static final int DETAIL_LIMIT = 160;
    private static final int PART_LIMIT = 48;
    private static final int MAX_OPERATIONS = 64;
    private static final int MAX_WRITES = 200_000;
    private static final Comparator<BlockPos> POSITION_ORDER = Comparator.<BlockPos>comparingInt(BlockPos::getX)
            .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ);
    private static final TaggedVoxel AIR = new TaggedVoxel(BlockShape.AIR, "air", null, null, false, false);

    private VoxelTableEditor() {}

    public record EditResult(ScriptResult shape, String summary, int changedEntries) {}

    public static JsonObject describe(ScriptResult shape, SelectionBox box, long revision) {
        var context = new JsonObject();
        context.addProperty("revision", revision);
        context.add("size", coordinates(box.sizeX(), box.sizeY(), box.sizeZ()));
        context.addProperty("entries", shape.voxels().size());
        if (shape.voxels().size() <= DETAIL_LIMIT) {
            context.add("rows", inspect(shape, box, new JsonObject()).get("rows"));
            return context;
        }

        var parts = new TreeMap<String, Part>();
        shape.voxels().forEach((pos, voxel) -> parts.computeIfAbsent(voxel.partTag(), ignored -> new Part()).add(pos, voxel));
        var regions = new JsonArray();
        parts.entrySet().stream().sorted(Comparator.<Map.Entry<String, Part>>comparingInt(entry -> entry.getValue().count)
                        .reversed().thenComparing(Map.Entry::getKey)).limit(PART_LIMIT).forEach(entry -> {
                    Part part = entry.getValue();
                    var record = new JsonObject();
                    record.addProperty("tag", entry.getKey());
                    record.addProperty("count", part.count);
                    record.add("from", coordinates(part.minX, part.minY, part.minZ));
                    record.add("to", coordinates(part.maxX, part.maxY, part.maxZ));
                    var shapes = new JsonArray();
                    part.shapes.forEach(type -> shapes.add(type.name()));
                    record.add("shapes", shapes);
                    regions.add(record);
                });
        context.add("parts", regions);
        context.addProperty("totalPartTags", parts.size());
        return context;
    }

    public static JsonObject inspect(ScriptResult shape, SelectionBox box, JsonObject query) {
        var selector = selector(query, box);
        var matching = shape.voxels().entrySet().stream().filter(entry -> selector.matches(entry.getKey(), entry.getValue())).toList();
        var rows = new JsonArray();
        matching.stream().sorted(Map.Entry.comparingByKey(POSITION_ORDER)).limit(DETAIL_LIMIT).forEach(entry -> {
            var row = coordinates(entry.getKey().getX(), entry.getKey().getY(), entry.getKey().getZ());
            TaggedVoxel voxel = entry.getValue();
            row.add(voxel.shape().name());
            row.add(voxel.partTag());
            row.add(voxel.facing() == null ? null : voxel.facing().getName());
            row.add(voxel.axis() == null ? null : voxel.axis().getName());
            row.add(voxel.topHalf());
            row.add(voxel.openOrHanging());
            rows.add(row);
        });
        var result = new JsonObject();
        result.addProperty("matches", matching.size());
        result.addProperty("truncated", matching.size() > DETAIL_LIMIT);
        result.add("rows", rows);
        return result;
    }

    public static void requireRevision(JsonObject reply, long revision) {
        if (integer(reply.get("revision"), "revision") != revision) {
            throw new IllegalArgumentException("方块表版本不匹配，请在当前预览重新提交修改。");
        }
    }

    public static EditResult apply(ScriptResult base, SelectionBox box, long revision, JsonObject reply) {
        requireRevision(reply, revision);
        if (!reply.has("ops") || !reply.get("ops").isJsonArray()) throw new IllegalArgumentException("缺少 ops 编辑列表。");
        var operations = reply.getAsJsonArray("ops");
        if (operations.size() > MAX_OPERATIONS) throw new IllegalArgumentException("单次最多提交 " + MAX_OPERATIONS + " 条方块编辑。");
        String summary = text(reply, "summary", "");
        var tiles = new HashMap<>(base.voxels());
        long writes = 0;
        for (int i = 0; i < operations.size(); i++) {
            try {
                var op = operations.get(i).getAsJsonObject();
                var target = selector(op, box);
                String action = text(op, "op", "");
                switch (action) {
                    case "remove", "clear", "put" -> {
                        if (target.bounds() == null && target.tag() == null) {
                            throw new IllegalArgumentException("请指定坐标、范围或部位标签。");
                        }
                        if (action.equals("put") && (target.bounds() == null || target.tag() != null)) {
                            throw new IllegalArgumentException("put 需要坐标或范围，请用 voxel.tag 指定新部位。");
                        }
                        if (action.equals("remove") || target.tag() != null) {
                            var matches = tiles.entrySet().stream().filter(entry -> target.matches(entry.getKey(), entry.getValue()))
                                    .map(Map.Entry::getKey).toList();
                            if (matches.isEmpty()) throw new IllegalArgumentException("选择条件未匹配当前表中的任何条目。");
                            writes = checkBudget(writes + matches.size());
                            if (action.equals("remove")) matches.forEach(tiles::remove);
                            else matches.forEach(pos -> tiles.put(pos, AIR));
                        } else {
                            var area = target.bounds();
                            writes = checkBudget(writes + area.volume());
                            TaggedVoxel voxel = action.equals("clear") ? AIR : parseVoxel(op.getAsJsonObject("voxel"));
                            for (BlockPos pos : BlockPos.betweenClosed(area.min(), area.max())) {
                                tiles.put(pos.immutable(), voxel);
                            }
                        }
                    }
                    default -> throw new IllegalArgumentException("未知编辑操作 " + action);
                }
            } catch (RuntimeException error) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条方块编辑无效。" + error.getMessage(), error);
            }
        }

        int changed = (int) tiles.entrySet().stream().filter(entry -> !entry.getValue().equals(base.voxels().get(entry.getKey()))).count();
        changed += (int) base.voxels().keySet().stream().filter(pos -> !tiles.containsKey(pos)).count();
        if (changed == 0) return new EditResult(base, summary, 0);
        var tags = new TreeMap<String, Set<BlockShape>>();
        for (TaggedVoxel voxel : tiles.values()) {
            if (voxel.shape() != BlockShape.AIR) {
                tags.computeIfAbsent(voxel.partTag(), ignored -> EnumSet.noneOf(BlockShape.class)).add(voxel.shape());
            }
        }
        tags.replaceAll((tag, shapes) -> Set.copyOf(shapes));
        var edited = new ScriptResult(Map.copyOf(tiles), Set.copyOf(tags.keySet()), Map.copyOf(tags), 0, Set.of(), List.of());
        return new EditResult(edited, summary, changed);
    }

    private static TaggedVoxel parseVoxel(JsonObject object) {
        if (object == null) throw new IllegalArgumentException("put 缺少 voxel 定义。");
        var shape = BlockShape.valueOf(text(object, "shape", "").toUpperCase(Locale.ROOT));
        if (shape == BlockShape.AIR) throw new IllegalArgumentException("空气请使用 clear。");
        String tag = text(object, "tag", "").trim().toLowerCase(Locale.ROOT);
        if (tag.isEmpty() || tag.equals("air") || tag.length() > 80) throw new IllegalArgumentException("需要有效的方块部位标签。");
        if (shape == BlockShape.DECOR && !tag.startsWith("decor:")) throw new IllegalArgumentException("家具标签应为 decor:<家具类型>。");
        String facingName = text(object, "facing", "").toUpperCase(Locale.ROOT);
        Direction facing = facingName.isEmpty() ? null : Direction.valueOf(facingName);
        if (facing != null && !facing.getAxis().isHorizontal()) throw new IllegalArgumentException("朝向必须是 north、south、east 或 west。");
        String axisName = text(object, "axis", "").toUpperCase(Locale.ROOT);
        Direction.Axis axis = axisName.isEmpty() ? null : Direction.Axis.valueOf(axisName);
        return new TaggedVoxel(shape, tag, facing, axis, bool(object, "topHalf"), bool(object, "openOrHanging"));
    }

    private static Selector selector(JsonObject object, SelectionBox box) {
        String tag = text(object, "tag", "").trim().toLowerCase(Locale.ROOT);
        if (!object.has("from")) {
            if (object.has("to")) throw new IllegalArgumentException("to 必须与 from 一起使用。");
            return new Selector(null, tag.isEmpty() ? null : tag);
        }
        var start = position(object.get("from"), box);
        var end = object.has("to") ? position(object.get("to"), box) : start;
        return new Selector(SelectionBox.of(start, end), tag.isEmpty() ? null : tag);
    }

    private record Selector(SelectionBox bounds, String tag) {
        boolean matches(BlockPos pos, TaggedVoxel voxel) {
            return (bounds == null || bounds.contains(pos)) && (tag == null || tag.equals(voxel.partTag()));
        }
    }

    private static BlockPos position(JsonElement value, SelectionBox box) {
        if (!value.isJsonArray() || value.getAsJsonArray().size() != 3) throw new IllegalArgumentException("坐标需要三个整数 [x,y,z]。");
        var tuple = value.getAsJsonArray();
        long x = integer(tuple.get(0), "x"), y = integer(tuple.get(1), "y"), z = integer(tuple.get(2), "z");
        if (x < 0 || x >= box.sizeX() || y < 0 || y >= box.sizeY() || z < 0 || z >= box.sizeZ()) {
            throw new IllegalArgumentException("坐标超出施工选区 " + tuple);
        }
        return new BlockPos((int) x, (int) y, (int) z);
    }

    private static JsonArray coordinates(int x, int y, int z) {
        var point = new JsonArray(3);
        point.add(x);
        point.add(y);
        point.add(z);
        return point;
    }

    private static long checkBudget(long writes) {
        if (writes > MAX_WRITES) throw new IllegalArgumentException("本次修改涉及过多方块，请缩小编辑范围。");
        return writes;
    }

    private static long integer(JsonElement value, String name) {
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try { return value.getAsBigDecimal().longValueExact(); }
            catch (ArithmeticException | NumberFormatException ignored) { }
        }
        throw new IllegalArgumentException(name + " 必须是整数。");
    }

    private static String text(JsonObject object, String name, String fallback) {
        JsonElement value = object.get(name);
        if (value == null || value.isJsonNull()) return fallback;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException(name + " 必须是字符串。");
        return value.getAsString();
    }

    private static boolean bool(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || value.isJsonNull()) return false;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException(name + " 必须是布尔值。");
        return value.getAsBoolean();
    }

    private static final class Part {
        private int count;
        private int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        private int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        private final Set<BlockShape> shapes = EnumSet.noneOf(BlockShape.class);

        private void add(BlockPos pos, TaggedVoxel voxel) {
            count++;
            shapes.add(voxel.shape());
            minX = Math.min(minX, pos.getX());
            minY = Math.min(minY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX());
            maxY = Math.max(maxY, pos.getY());
            maxZ = Math.max(maxZ, pos.getZ());
        }
    }
}
