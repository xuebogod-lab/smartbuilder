package com.smartbuilder.data;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

import java.util.List;
import java.util.Locale;

/**
 * Defines how a single material placeholder ("占位") in a blueprint resolves to blocks.
 * - PRIORITY (先后): try candidates from index 0 onward; fall back when earlier materials run out.
 * - ALTERNATE (交替): cycle through candidates in order for each occurrence of this slot.
 * - RANDOM (随机): deterministically pick a pseudo-random candidate per block position.
 * An empty candidate list preserves the slot in the blueprint while skipping placement in the cannon.
 */
public record MaterialSlotRule(SlotMode mode, List<String> candidates) {

    public static final int MAX_CANDIDATES_PER_SLOT = 32;

    public enum SlotMode {
        PRIORITY("priority"),
        ALTERNATE("alternate"),
        RANDOM("random");

        private final String serializedName;

        SlotMode(String serializedName) {
            this.serializedName = serializedName;
        }

        public String serializedName() {
            return serializedName;
        }

        public SlotMode next() {
            return switch (this) {
                case PRIORITY -> ALTERNATE;
                case ALTERNATE -> RANDOM;
                case RANDOM -> PRIORITY;
            };
        }

        public static SlotMode byName(String raw) {
            if (raw == null) {
                return PRIORITY;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "alternate" -> ALTERNATE;
                case "random" -> RANDOM;
                default -> PRIORITY;
            };
        }

        public static SlotMode byOrdinal(int ordinal) {
            SlotMode[] values = values();
            return (ordinal >= 0 && ordinal < values.length) ? values[ordinal] : PRIORITY;
        }
    }

    public static final Codec<MaterialSlotRule> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.STRING.optionalFieldOf("mode", "priority")
                    .xmap(SlotMode::byName, SlotMode::serializedName)
                    .forGetter(MaterialSlotRule::mode),
            Codec.STRING.listOf().optionalFieldOf("candidates", List.of())
                    .forGetter(MaterialSlotRule::candidates)
    ).apply(instance, MaterialSlotRule::new));

// @neo
    public static final StreamCodec<ByteBuf, MaterialSlotRule> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT.map(SlotMode::byOrdinal, SlotMode::ordinal), MaterialSlotRule::mode,
            ByteBufCodecs.stringUtf8(128).apply(ByteBufCodecs.list(MAX_CANDIDATES_PER_SLOT)), MaterialSlotRule::candidates,
            MaterialSlotRule::new
    );
// @forge
// @end

    public MaterialSlotRule {
        mode = mode == null ? SlotMode.PRIORITY : mode;
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    public static MaterialSlotRule defaultFor(String originalBlockId) {
        return new MaterialSlotRule(SlotMode.PRIORITY, List.of(originalBlockId));
    }

    public boolean isEmpty() {
        return candidates.isEmpty();
    }

    public boolean isDefaultFor(String originalBlockId) {
        return mode == SlotMode.PRIORITY
                && candidates.size() == 1
                && originalBlockId.equals(candidates.get(0));
    }
}
