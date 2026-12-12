package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.ModpackBlockMatcher.Scope;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;

/** Project-local source and material tools. No script gets filesystem or registry access. */
final class ArchitectWorkshop {
    final Map<String, String> libraries = new LinkedHashMap<>();
    final Map<String, List<String>> imports = new LinkedHashMap<>();
    final Map<String, Map<String, String>> bindings = new LinkedHashMap<>();
    final Map<String, GeometryDraft> failed = new HashMap<>();
    private final Map<String, Deque<Long>> recentPaint = new HashMap<>();

    String writeLibrary(JsonObject action) {
        String name = action.get("name").getAsString();
        if (!name.matches("[a-z][a-z0-9_]{0,39}")) throw new IllegalArgumentException("Invalid library name");
        if (!libraries.containsKey(name) && libraries.size() >= 16) throw new IllegalArgumentException("16 libraries maximum");
        String source = action.has("edits") ? library(name).replaceLines(action) : action.get("script").getAsString();
        if (source.isBlank() || source.length() > 16000) throw new IllegalArgumentException("Library must be 1..16000 characters");
        libraries.put(name, source);
        return "Stored lib/" + name + ".js. Used on next execution only. Existing geometry unchanged.";
    }

    GeometryDraft library(String name) {
        if (!libraries.containsKey(name)) throw new IllegalArgumentException("Unknown library: " + name);
        return new GeometryDraft("lib/" + name + ".js", libraries.get(name));
    }

    List<String> uses(String id, JsonObject action) {
        if (!action.has("use")) return imports.getOrDefault(id, List.of());
        Set<String> names = new LinkedHashSet<>();
        for (var item : action.getAsJsonArray("use")) {
            String name = item.getAsString();
            library(name);
            names.add(name);
        }
        return List.copyOf(names);
    }

    String executable(String script, List<String> names) {
        StringBuilder source = new StringBuilder();
        for (String name : names) source.append(library(name).source()).append("\n;\n");
        return source.append(script).toString();
    }

    static String find(JsonObject request, Scope scope, Set<Block> acquired) {
        var shape = BlockShape.valueOf(request.has("shape") ? request.get("shape").getAsString().toUpperCase(Locale.ROOT) : "BLOCK");
        if (request.has("scope")) scope = Objects.requireNonNull(Scope.parse(request.get("scope").getAsString()), "Invalid scope");
        String query = request.has("query") ? request.get("query").getAsString().toLowerCase(Locale.ROOT) : "";
        var matches = ModpackBlockMatcher.buildingMaterials(shape, scope, acquired).stream()
                .map(ArchitectWorkshop::key).filter(id -> id.contains(query)).sorted().limit(24).toList();
        return scope + " " + shape + " matches: " + matches;
    }

    private static String key(Block block) { return BuiltInRegistries.BLOCK.getKey(block).toString(); }

    record Paint(Map<BlockPos, BlockState> blocks, Map<String, String> pins, String report) {}

    Paint paint(String id, JsonObject action, Map<BlockPos, TaggedVoxel> voxels, Map<BlockPos, BlockState> retain,
                Map<String, BlueprintDslCompiler.PaletteEntry> palette, Scope scope, Set<Block> acquired) {
        var pins = new LinkedHashMap<>(bindings.getOrDefault(id, Map.of()));
        var changedTags = new LinkedHashSet<String>();
        if (action.has("palette")) {
            var changes = BlueprintDslCompiler.parsePaintPalette(action.getAsJsonObject("palette"));
            changedTags.addAll(changes.keySet());
            palette.putAll(changes);
            changes.keySet().forEach(pins::remove);
        }
        if (action.has("exact")) action.getAsJsonObject("exact").entrySet().forEach(e -> {
            changedTags.add(e.getKey());
            pins.put(e.getKey(), e.getValue().getAsString());
        });
        var shapes = new LinkedHashMap<String, Set<BlockShape>>();
        for (var v : voxels.values()) {
            shapes.computeIfAbsent(v.partTag(), ignored -> EnumSet.noneOf(BlockShape.class)).add(v.shape());
            if (v.partTag().contains(":")) pins.putIfAbsent(v.partTag(), v.partTag());
        }
        pins.keySet().retainAll(shapes.keySet());
        if (!retain.isEmpty() && Collections.disjoint(changedTags, shapes.keySet())) {
            throw new IllegalArgumentException("No matching paint tags. Available: " + shapes.keySet());
        }
        var chosen = new HashMap<String, Block>();
        var notes = new LinkedHashSet<String>();
        record Pool(BlockShape shape, Scope scope) {}
        var pools = new HashMap<Pool, List<Block>>();
        for (var pin : pins.entrySet()) {
            String tag = pin.getKey();
            var pe = palette.get(tag);
            Scope selected = pe == null || pe.scope() == null ? scope : pe.scope();
            for (var shape : shapes.get(tag)) {
                var pool = pools.computeIfAbsent(new Pool(shape, selected), p -> ModpackBlockMatcher.buildingMaterials(p.shape(), p.scope(), acquired));
                Block match = pool.stream().filter(b -> key(b).equals(pin.getValue())).findFirst().orElse(null);
                if (match == null) {
                    if (shape == BlockShape.BLOCK && pin.getValue().equals("minecraft:farmland") && pool.contains(Blocks.DIRT)) {
                        chosen.put(tag + "/" + shape, Blocks.DIRT);
                    }
                    notes.add("Unavailable " + pin.getValue() + " for " + tag + "/" + shape + " in " + selected
                            + (shape == BlockShape.PILLAR ? "; for concrete use set/box instead of pillar" : "")
                            + (pin.getValue().equals("minecraft:farmland") ? "; place dirt and till manually" : ""));
                } else chosen.put(tag + "/" + shape, match);
            }
        }
        var auto = BlueprintDslCompiler.renderClassifiedPalette(voxels, palette, scope, acquired);
        var blocks = auto.blocks();
        var actual = new LinkedHashMap<String, Set<String>>();
        for (var entry : voxels.entrySet()) {
            var p = entry.getKey();
            var v = entry.getValue();
            if (v.shape() == BlockShape.AIR) continue;
            String group = v.partTag() + "/" + v.shape();
            Block match = chosen.get(group);
            if (!changedTags.contains(v.partTag()) && retain.containsKey(p)) blocks.put(p, retain.get(p));
            else if (match != null) blocks.put(p, ModpackBlockMatcher.resolveVoxelState(List.of(match), false, p.getX(), p.getY(), p.getZ(), v));
            actual.computeIfAbsent(group, ignored -> new LinkedHashSet<>()).add(key(blocks.get(p).getBlock()));
        }
        auto.selections().forEach((tag, selection) -> {
            if (!selection.scopeFallbacks().isEmpty()) notes.add("Palette fallback: " + tag + selection.scopeFallbacks());
        });
        notes.addAll(auto.adjacencyWarnings().stream().limit(3).toList());
        return new Paint(blocks, Map.copyOf(pins), notes + " Actual materials: " + actual);
    }

    String changes(LayeredVoxelStore.ModuleLayer before, LayeredVoxelStore.ModuleLayer after) {
        var old = before == null ? Map.<BlockPos, BlockState>of() : before.compiledBlocks();
        var now = after.compiledBlocks();
        int added = 0, changed = 0, removed = 0;
        for (var e : now.entrySet()) {
            if (!old.containsKey(e.getKey())) added++;
            else if (old.get(e.getKey()) != e.getValue()) changed++;
        }
        for (var p : old.keySet()) if (!now.containsKey(p)) removed++;
        var history = recentPaint.computeIfAbsent(after.moduleId(), ignored -> new ArrayDeque<>());
        if (before != null && history.isEmpty()) history.add(before.materialFingerprint());
        boolean repeated = history.contains(after.materialFingerprint());
        history.addLast(after.materialFingerprint());
        if (history.size() > 5) history.removeFirst();
        return "Layer edits: +" + added + " changed=" + changed + " removed=" + removed
                + (repeated ? ". Repeated block result. Skip further color retries; continue the design." : "");
    }
}
