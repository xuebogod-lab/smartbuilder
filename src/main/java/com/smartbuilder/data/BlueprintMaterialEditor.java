package com.smartbuilder.data;

import com.smartbuilder.data.MaterialSlotRule.SlotMode;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Manages blueprint material placeholder slots ("占位"), multi-material selection modes
 * (PRIORITY / ALTERNATE / RANDOM), empty-slot skipping, and property-preserving BlockState mapping.
 */
public final class BlueprintMaterialEditor {

    public static final int MAX_RULES = BlueprintData.MAX_MATERIAL_RULES;

    public record MaterialSlotSummary(
            String originalId,
            Block originalBlock,
            SlotMode mode,
            List<Block> candidates,
            int count
    ) {
        public boolean isEmpty() {
            return candidates.isEmpty();
        }

        public boolean isModified() {
            return mode != SlotMode.PRIORITY
                    || candidates.size() != 1
                    || candidates.get(0) != originalBlock;
        }
    }

    /**
     * Resolved placement decision for one blueprint BlockChange index:
     * - skip == true: the slot has 0 candidates -> cannon skips without placing.
     * - candidates: 1 state for unmodified / ALTERNATE / RANDOM / single-item PRIORITY,
     *   or multiple states in priority order for multi-item PRIORITY slots.
     */
    public record ResolvedPlacement(boolean skip, SlotMode mode, List<BlockState> candidates) {
        public static final ResolvedPlacement SKIP = new ResolvedPlacement(true, SlotMode.PRIORITY, List.of());

        @Nullable
        public BlockState primaryState() {
            return (skip || candidates.isEmpty()) ? null : candidates.get(0);
        }
    }

    /**
     * Precomputed per-blueprint resolver so 3D previews and cannons can resolve any changeIndex in O(1).
     */
    public static final class BlueprintSlotPlan {
        private final BlueprintData blueprint;
        private final Map<String, MaterialSlotRule> rules;
        private final Map<String, List<Block>> resolvedRuleBlocks = new HashMap<>();
        private final Map<String, BlockState> parsedBaseStates = new HashMap<>();
        private final Map<String, String> baseBlockIds = new HashMap<>();
        private final int[] occurrenceIndices;

        BlueprintSlotPlan(BlueprintData blueprint, Map<String, MaterialSlotRule> rules) {
            this.blueprint = blueprint;
            this.rules = rules;
            for (Map.Entry<String, MaterialSlotRule> entry : rules.entrySet()) {
                List<Block> blocks = new ArrayList<>(entry.getValue().candidates().size());
                for (String id : entry.getValue().candidates()) {
                    Block b = resolveBlock(id);
                    if (b != null) {
                        blocks.add(b);
                    }
                }
                resolvedRuleBlocks.put(entry.getKey(), blocks);
            }

            List<BlueprintData.BlockChange> changes = blueprint.changes();
            this.occurrenceIndices = new int[changes.size()];
            Map<String, Integer> seenCounts = new HashMap<>();
            for (int i = 0; i < changes.size(); i++) {
                String origId = baseBlockId(changes.get(i).blockState());
                int occ = seenCounts.getOrDefault(origId, 0);
                occurrenceIndices[i] = occ;
                seenCounts.put(origId, occ + 1);
            }
        }

        private BlockState parseBase(String rawState) {
            return parsedBaseStates.computeIfAbsent(rawState, BlockStateUtil::parseOrAir);
        }

        private String baseBlockId(String rawState) {
            return baseBlockIds.computeIfAbsent(rawState, s -> {
                BlockState st = parseBase(s);
                return BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
            });
        }

        public ResolvedPlacement resolve(int changeIndex) {
            BlueprintData.BlockChange change = blueprint.changes().get(changeIndex);
            BlockState baseState = parseBase(change.blockState());
            if (baseState.isAir()) {
                return new ResolvedPlacement(false, SlotMode.PRIORITY, List.of(baseState));
            }
            String origId = baseBlockId(change.blockState());
            MaterialSlotRule rule = rules.get(origId);
            if (rule == null) {
                return new ResolvedPlacement(false, SlotMode.PRIORITY, List.of(baseState));
            }
            List<Block> targetBlocks = resolvedRuleBlocks.getOrDefault(origId, List.of());
            if (targetBlocks.isEmpty()) {
                return ResolvedPlacement.SKIP;
            }
            if (targetBlocks.size() == 1) {
                Block single = targetBlocks.get(0);
                BlockState mapped = (single == baseState.getBlock()) ? baseState : replaceBlockState(baseState, single);
                return new ResolvedPlacement(false, rule.mode(), List.of(mapped));
            }
            return switch (rule.mode()) {
                case ALTERNATE -> {
                    int idx = Math.floorMod(occurrenceIndices[changeIndex], targetBlocks.size());
                    Block chosen = targetBlocks.get(idx);
                    BlockState mapped = (chosen == baseState.getBlock()) ? baseState : replaceBlockState(baseState, chosen);
                    yield new ResolvedPlacement(false, SlotMode.ALTERNATE, List.of(mapped));
                }
                case RANDOM -> {
                    int idx = pickRandomIndex(change.dx(), change.dy(), change.dz(), origId.hashCode(), targetBlocks.size());
                    Block chosen = targetBlocks.get(idx);
                    BlockState mapped = (chosen == baseState.getBlock()) ? baseState : replaceBlockState(baseState, chosen);
                    yield new ResolvedPlacement(false, SlotMode.RANDOM, List.of(mapped));
                }
                case PRIORITY -> {
                    List<BlockState> states = new ArrayList<>(targetBlocks.size());
                    for (Block b : targetBlocks) {
                        states.add(b == baseState.getBlock() ? baseState : replaceBlockState(baseState, b));
                    }
                    yield new ResolvedPlacement(false, SlotMode.PRIORITY, states);
                }
            };
        }

        @Nullable
        public BlockState resolvePreviewState(int changeIndex) {
            return resolve(changeIndex).primaryState();
        }
    }

    private BlueprintMaterialEditor() {}

    public static BlueprintSlotPlan compilePlan(BlueprintData blueprint) {
        return compilePlan(blueprint, blueprint == null ? Map.of() : blueprint.materialRules());
    }

    public static BlueprintSlotPlan compilePlan(BlueprintData blueprint, @Nullable Map<String, MaterialSlotRule> rules) {
        if (blueprint == null) {
            return new BlueprintSlotPlan(BlueprintData.EMPTY, Map.of());
        }
        return new BlueprintSlotPlan(blueprint, rules == null ? Map.of() : rules);
    }

    public static List<MaterialSlotSummary> summarize(BlueprintData blueprint, @Nullable Map<String, MaterialSlotRule> rules) {
        if (blueprint == null || blueprint.changes().isEmpty()) {
            return List.of();
        }
        Map<String, Integer> counts = new HashMap<>();
        Map<String, Block> blocksById = new HashMap<>();
        Map<String, BlockState> parsedCache = new HashMap<>();

        for (BlueprintData.BlockChange change : blueprint.changes()) {
            BlockState state = parsedCache.computeIfAbsent(change.blockState(), BlockStateUtil::parseOrAir);
            if (state.isAir()) {
                continue;
            }
            Block block = state.getBlock();
            String id = BuiltInRegistries.BLOCK.getKey(block).toString();
            blocksById.putIfAbsent(id, block);
            counts.merge(id, 1, Integer::sum);
        }

        List<MaterialSlotSummary> entries = new ArrayList<>(counts.size());
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String origId = entry.getKey();
            Block origBlock = blocksById.get(origId);
            MaterialSlotRule rule = rules != null ? rules.get(origId) : null;
            SlotMode mode;
            List<Block> candidates;
            if (rule == null) {
                mode = SlotMode.PRIORITY;
                candidates = List.of(origBlock);
            } else {
                mode = rule.mode();
                candidates = new ArrayList<>(rule.candidates().size());
                for (String cid : rule.candidates()) {
                    Block resolved = resolveBlock(cid);
                    if (resolved != null) {
                        candidates.add(resolved);
                    }
                }
            }
            entries.add(new MaterialSlotSummary(origId, origBlock, mode, List.copyOf(candidates), entry.getValue()));
        }

        entries.sort(Comparator.comparingInt(MaterialSlotSummary::count).reversed()
                .thenComparing(MaterialSlotSummary::originalId));
        return entries;
    }

    public static Map<String, MaterialSlotRule> sanitizeRules(@Nullable Map<String, MaterialSlotRule> raw) {
        Map<String, MaterialSlotRule> cleaned = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return cleaned;
        }
        for (Map.Entry<String, MaterialSlotRule> entry : raw.entrySet()) {
            if (cleaned.size() >= MAX_RULES) {
                break;
            }
            String origKey = entry.getKey();
            MaterialSlotRule rule = entry.getValue();
            if (origKey == null || origKey.isBlank() || rule == null) {
                continue;
            }
            Block origBlock = resolveBlock(origKey);
            if (origBlock == null) {
                continue;
            }
            String canonicalOrig = BuiltInRegistries.BLOCK.getKey(origBlock).toString();
            List<String> validCandidates = new ArrayList<>();
            for (String cand : rule.candidates()) {
                if (validCandidates.size() >= MaterialSlotRule.MAX_CANDIDATES_PER_SLOT) {
                    break;
                }
                Block resolved = resolveBlock(cand);
                if (resolved != null) {
                    validCandidates.add(BuiltInRegistries.BLOCK.getKey(resolved).toString());
                }
            }
            MaterialSlotRule normalized = new MaterialSlotRule(rule.mode(), validCandidates);
            if (!normalized.isDefaultFor(canonicalOrig)) {
                cleaned.put(canonicalOrig, normalized);
            }
        }
        return cleaned;
    }

    public static BlueprintData applyMaterialRules(BlueprintData original, @Nullable Map<String, MaterialSlotRule> rawRules) {
        if (original == null || original.changes().isEmpty()) {
            return original == null ? BlueprintData.EMPTY : original;
        }
        Map<String, MaterialSlotRule> clean = sanitizeRules(rawRules);
        if (clean.equals(original.materialRules())) {
            return original;
        }
        return original.withMaterialRules(clean);
    }

    public static int pickRandomIndex(int dx, int dy, int dz, int salt, int bound) {
        if (bound <= 1) {
            return 0;
        }
        long h = ((long) dx * 0x9E3779B97F4A7C15L)
                ^ ((long) dy * 0xBF58476D1CE4E5B9L)
                ^ ((long) dz * 0x94D049BB133111EBL)
                ^ ((long) salt * 0x517CC1B727220A95L);
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        h = h ^ (h >>> 31);
        return (int) Math.floorMod(h, bound);
    }

    public static BlockState replaceBlockState(BlockState original, Block targetBlock) {
        BlockState result = targetBlock.defaultBlockState();
        if (original.getValues().isEmpty() || result.getValues().isEmpty()) {
            return result;
        }
        for (Map.Entry<Property<?>, Comparable<?>> entry : original.getValues().entrySet()) {
            Property<?> prop = entry.getKey();
            if (result.hasProperty(prop)) {
                result = copyPropertyUnchecked(result, prop, entry.getValue());
            } else {
                Property<?> byName = targetBlock.getStateDefinition().getProperty(prop.getName());
                if (byName != null) {
                    result = copyPropertyByName(result, byName, prop, entry.getValue());
                }
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> BlockState copyPropertyUnchecked(
            BlockState target, Property<T> prop, Comparable<?> value) {
        try {
            return target.setValue(prop, (T) value);
        } catch (IllegalArgumentException | ClassCastException ignored) {
            return target;
        }
    }

    @SuppressWarnings("unchecked")
    private static <S extends Comparable<S>, T extends Comparable<T>> BlockState copyPropertyByName(
            BlockState target, Property<T> targetProp, Property<S> sourceProp, Comparable<?> value) {
        String name = sourceProp.getName((S) value);
        Optional<T> parsed = targetProp.getValue(name);
        return parsed.map(v -> target.setValue(targetProp, v)).orElse(target);
    }

    @Nullable
    public static Block resolveBlock(@Nullable String blockId) {
        if (blockId == null || blockId.isBlank()) {
            return null;
        }
        ResourceLocation rl = ResourceLocation.tryParse(blockId.trim());
        if (rl == null || !BuiltInRegistries.BLOCK.containsKey(rl)) {
            return null;
        }
        Block block = BuiltInRegistries.BLOCK.get(rl);
        return block == Blocks.AIR ? null : block;
    }

    @Nullable
    public static Block resolveBlockFromItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        Block block = Block.byItem(stack.getItem());
        return block == Blocks.AIR ? null : block;
    }
}
