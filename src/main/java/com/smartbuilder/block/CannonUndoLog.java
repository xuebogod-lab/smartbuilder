package com.smartbuilder.block;

import com.smartbuilder.data.BlockStateUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Persists the first and last state of each position changed by one print job. */
final class CannonUndoLog {
    record Change(BlockState before, BlockState after, @Nullable CompoundTag printedEntity) {
        boolean matches(BlockState state, @Nullable CompoundTag entity) {
            return state == after && Objects.equals(printedEntity, entity);
        }
    }

    private java.util.ArrayDeque<BlockPos> undoOrder;
    private final LinkedHashMap<BlockPos, Change> changes = new LinkedHashMap<>();

    boolean isEmpty() {
        return changes.isEmpty();
    }

    void clear() {
        changes.clear();
        undoOrder = null;
    }

    void record(BlockPos pos, BlockState before, BlockState after, @Nullable CompoundTag printedEntity) {
        if (before == after) return;
        undoOrder = null;
        Change earlier = changes.remove(pos);
        if (earlier != null && earlier.after() == before && earlier.printedEntity() == null) before = earlier.before();
        if (before != after) changes.put(pos.immutable(), new Change(before, after, printedEntity));
    }

    Map.Entry<BlockPos, Change> next() {
        if (changes.isEmpty()) return null;
        if (undoOrder == null) undoOrder = new java.util.ArrayDeque<>(changes.keySet());
        BlockPos last = undoOrder.getLast();
        return Map.entry(last, changes.get(last));
    }

    void advance() {
        if (changes.isEmpty()) return;
        if (undoOrder == null) undoOrder = new java.util.ArrayDeque<>(changes.keySet());
        changes.remove(undoOrder.removeLast());
    }

    CompoundTag save() {
        CompoundTag tag = new CompoundTag();
        ListTag palette = new ListTag();
        Map<BlockState, Integer> paletteIds = new HashMap<>();
        CompoundTag entities = new CompoundTag();
        long[] positions = new long[changes.size()];
        int[] states = new int[changes.size() * 2];
        int index = 0;
        for (var entry : changes.entrySet()) {
            positions[index] = entry.getKey().asLong();
            Change change = entry.getValue();
            states[2 * index] = paletteId(palette, paletteIds, change.before());
            states[2 * index + 1] = paletteId(palette, paletteIds, change.after());
            if (change.printedEntity() != null) entities.put(Integer.toString(index), change.printedEntity());
            index++;
        }
        tag.put("Palette", palette);
        tag.putLongArray("Positions", positions);
        tag.putIntArray("States", states);
        if (!entities.isEmpty()) tag.put("PrintedEntities", entities);
        return tag;
    }

    void load(CompoundTag tag) {
        clear();
        ListTag palette = tag.getList("Palette", Tag.TAG_STRING);
        var values = new ArrayList<BlockState>(palette.size());
        for (int i = 0; i < palette.size(); i++) values.add(BlockStateUtil.parseOrDefault(palette.getString(i), null));
        long[] positions = tag.getLongArray("Positions");
        int[] states = tag.getIntArray("States");
        if (positions.length != states.length / 2) return;
        CompoundTag entities = tag.getCompound("PrintedEntities");
        for (int i = 0; i < positions.length; i++) {
            int beforeId = states[2 * i];
            int afterId = states[2 * i + 1];
            if (beforeId < 0 || afterId < 0 || beforeId >= values.size() || afterId >= values.size()) continue;
            BlockState before = values.get(beforeId);
            BlockState after = values.get(afterId);
            if (before == null || after == null) continue;
            String key = Integer.toString(i);
            changes.put(BlockPos.of(positions[i]), new Change(before, after, entities.contains(key) ? entities.getCompound(key) : null));
        }
    }

    private static int paletteId(ListTag palette, Map<BlockState, Integer> ids, BlockState state) {
        return ids.computeIfAbsent(state, value -> {
            int index = palette.size();
            palette.add(StringTag.valueOf(BlockStateUtil.serialize(value)));
            return index;
        });
    }
}
