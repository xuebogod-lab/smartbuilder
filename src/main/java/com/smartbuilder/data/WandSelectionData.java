package com.smartbuilder.data;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

import java.util.Optional;

public record WandSelectionData(
        Mode mode,
        boolean soloMode,
        Optional<BlockPos> outerPos1,
        Optional<BlockPos> outerPos2,
        Optional<BlockPos> innerPos1,
        Optional<BlockPos> innerPos2
) {

    public enum Mode {
        OUTER("outer"),
        INNER("inner");

        private final String serializedName;

        Mode(String serializedName) {
            this.serializedName = serializedName;
        }

        public String getSerializedName() {
            return serializedName;
        }

        public Mode toggle() {
            return this == OUTER ? INNER : OUTER;
        }

        public static Mode byName(String name) {
            return "inner".equalsIgnoreCase(name) ? INNER : OUTER;
        }

        public static final Codec<Mode> CODEC = Codec.STRING.xmap(Mode::byName, Mode::getSerializedName);
// @neo
        public static final StreamCodec<ByteBuf, Mode> STREAM_CODEC = ByteBufCodecs.STRING_UTF8.map(Mode::byName, Mode::getSerializedName);
// @forge
// @end
    }

    public static final WandSelectionData EMPTY = new WandSelectionData(
            Mode.OUTER,
            false,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty()
    );

    public static final Codec<WandSelectionData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Mode.CODEC.optionalFieldOf("mode", Mode.OUTER).forGetter(WandSelectionData::mode),
            Codec.BOOL.optionalFieldOf("solo_mode", false).forGetter(WandSelectionData::soloMode),
            BlockPos.CODEC.optionalFieldOf("outer_pos1").forGetter(WandSelectionData::outerPos1),
            BlockPos.CODEC.optionalFieldOf("outer_pos2").forGetter(WandSelectionData::outerPos2),
            BlockPos.CODEC.optionalFieldOf("inner_pos1").forGetter(WandSelectionData::innerPos1),
            BlockPos.CODEC.optionalFieldOf("inner_pos2").forGetter(WandSelectionData::innerPos2)
    ).apply(instance, WandSelectionData::new));

// @neo
    public static final StreamCodec<ByteBuf, WandSelectionData> STREAM_CODEC = StreamCodec.composite(
            Mode.STREAM_CODEC, WandSelectionData::mode,
            ByteBufCodecs.BOOL, WandSelectionData::soloMode,
            ByteBufCodecs.optional(BlockPos.STREAM_CODEC), WandSelectionData::outerPos1,
            ByteBufCodecs.optional(BlockPos.STREAM_CODEC), WandSelectionData::outerPos2,
            ByteBufCodecs.optional(BlockPos.STREAM_CODEC), WandSelectionData::innerPos1,
            ByteBufCodecs.optional(BlockPos.STREAM_CODEC), WandSelectionData::innerPos2,
            WandSelectionData::new
    );
// @forge
// @end

    public WandSelectionData withToggledMode() {
        return new WandSelectionData(mode.toggle(), soloMode, outerPos1, outerPos2, innerPos1, innerPos2);
    }

    public WandSelectionData withToggledSoloMode() {
        boolean nextSolo = !soloMode;
        Mode nextMode = nextSolo ? Mode.INNER : mode;
        return new WandSelectionData(nextMode, nextSolo, outerPos1, outerPos2, innerPos1, innerPos2);
    }

    public WandSelectionData withPos1(BlockPos pos) {
        if (!soloMode && mode == Mode.OUTER) {
            return new WandSelectionData(mode, soloMode, Optional.of(pos.immutable()), outerPos2, innerPos1, innerPos2);
        } else {
            return new WandSelectionData(mode, soloMode, outerPos1, outerPos2, Optional.of(pos.immutable()), innerPos2);
        }
    }

    public WandSelectionData withPos2(BlockPos pos) {
        if (!soloMode && mode == Mode.OUTER) {
            return new WandSelectionData(mode, soloMode, outerPos1, Optional.of(pos.immutable()), innerPos1, innerPos2);
        } else {
            return new WandSelectionData(mode, soloMode, outerPos1, outerPos2, innerPos1, Optional.of(pos.immutable()));
        }
    }

    public Optional<SelectionBox> getOuterBox() {
        if (outerPos1.isPresent() && outerPos2.isPresent()) {
            return Optional.of(SelectionBox.of(outerPos1.get(), outerPos2.get()));
        }
        return Optional.empty();
    }

    public Optional<SelectionBox> getInnerBox() {
        if (innerPos1.isPresent() && innerPos2.isPresent()) {
            return Optional.of(SelectionBox.of(innerPos1.get(), innerPos2.get()));
        }
        return Optional.empty();
    }

    public boolean isReadyForAi() {
        if (soloMode) {
            return getInnerBox().isPresent();
        }
        return getOuterBox().isPresent() && getInnerBox().isPresent();
    }
}
