package com.smartbuilder.data;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import com.smartbuilder.config.SmartBuilderConfig;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.StreamCodec;

import java.util.Optional;

/**
 * Persisted selection & 6-face expansion bounds stored on the Master Builder Wand item.
 */
public record MasterWandData(
        Optional<BlockPos> center,
        int eastPosX,
        int westNegX,
        int upPosY,
        int downNegY,
        int southPosZ,
        int northNegZ,
        int outerMargin,
        boolean soloMode,
        boolean showBounds,
        boolean worldReference
) {
    public MasterWandData {
        if (soloMode) worldReference = false;
    }


    public static final int MAX_OUTER_MARGIN = 32;

    public static final MasterWandData DEFAULT = new MasterWandData(
            Optional.empty(),
            16, 16, 32, 0, 16, 16,
            8,
            false,
            true, false
    );

    public static int getMaxFaceExtent() {
        try {
            return SmartBuilderConfig.COMMON.masterMachineMaxFaceRange.get();
        } catch (IllegalStateException e) {
            return 128;
        }
    }

    public static final Codec<MasterWandData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            BlockPos.CODEC.optionalFieldOf("center").forGetter(MasterWandData::center),
            Codec.INT.optionalFieldOf("east", 16).forGetter(MasterWandData::eastPosX),
            Codec.INT.optionalFieldOf("west", 16).forGetter(MasterWandData::westNegX),
            Codec.INT.optionalFieldOf("up", 32).forGetter(MasterWandData::upPosY),
            Codec.INT.optionalFieldOf("down", 0).forGetter(MasterWandData::downNegY),
            Codec.INT.optionalFieldOf("south", 16).forGetter(MasterWandData::southPosZ),
            Codec.INT.optionalFieldOf("north", 16).forGetter(MasterWandData::northNegZ),
            Codec.INT.optionalFieldOf("outer_margin", 8).forGetter(MasterWandData::outerMargin),
            Codec.BOOL.optionalFieldOf("solo_mode", false).forGetter(MasterWandData::soloMode),
            Codec.BOOL.optionalFieldOf("show_bounds", true).forGetter(MasterWandData::showBounds),
            Codec.BOOL.optionalFieldOf("world_reference", false).forGetter(MasterWandData::worldReference)
    ).apply(instance, MasterWandData::new));

// @neo
    public static final StreamCodec<ByteBuf, MasterWandData> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public MasterWandData decode(ByteBuf buf) {
            Optional<BlockPos> center = buf.readBoolean() ? Optional.of(BlockPos.STREAM_CODEC.decode(buf)) : Optional.empty();
            int east = buf.readInt();
            int west = buf.readInt();
            int up = buf.readInt();
            int down = buf.readInt();
            int south = buf.readInt();
            int north = buf.readInt();
            int outerMargin = buf.readInt();
            boolean soloMode = buf.readBoolean();
            boolean showBounds = buf.readBoolean();
            return new MasterWandData(center, east, west, up, down, south, north, outerMargin, soloMode, showBounds, buf.readBoolean());
        }
        @Override
        public void encode(ByteBuf buf, MasterWandData v) {
            buf.writeBoolean(v.center.isPresent());
            v.center.ifPresent(pos -> BlockPos.STREAM_CODEC.encode(buf, pos));
            buf.writeInt(v.eastPosX);
            buf.writeInt(v.westNegX);
            buf.writeInt(v.upPosY);
            buf.writeInt(v.downNegY);
            buf.writeInt(v.southPosZ);
            buf.writeInt(v.northNegZ);
            buf.writeInt(v.outerMargin);
            buf.writeBoolean(v.soloMode);
            buf.writeBoolean(v.showBounds);
            buf.writeBoolean(v.worldReference);
        }
    };
// @forge
// @end

    public MasterWandData withCenter(BlockPos newCenter) {
        return new MasterWandData(
                Optional.of(newCenter.immutable()),
                eastPosX, westNegX, upPosY, downNegY, southPosZ, northNegZ,
                outerMargin, soloMode, showBounds, worldReference
        );
    }

    public MasterWandData withConfig(
            int east, int west, int up, int down, int south, int north,
            int margin, boolean solo, boolean show
    ) {
        return withConfig(east, west, up, down, south, north, margin, solo, show, worldReference);
    }

    public MasterWandData withConfig(int east, int west, int up, int down, int south, int north,
                                     int margin, boolean solo, boolean show, boolean reference) {
        int maxFace = getMaxFaceExtent();
        return new MasterWandData(
                center,
                clamp(east, 0, maxFace),
                clamp(west, 0, maxFace),
                clamp(up, 0, maxFace),
                clamp(down, 0, maxFace),
                clamp(south, 0, maxFace),
                clamp(north, 0, maxFace),
                clamp(margin, 0, MAX_OUTER_MARGIN),
                solo,
                show, reference
        );
    }

    public MasterWandData clamped() {
        return withConfig(eastPosX, westNegX, upPosY, downNegY, southPosZ, northNegZ, outerMargin, soloMode, showBounds);
    }

    public Optional<SelectionBox> getInnerBox() {
        return center.map(origin -> computeInnerBox(origin, eastPosX, westNegX, upPosY, downNegY, southPosZ, northNegZ));
    }

    public Optional<SelectionBox> getOuterBox() {
        return getInnerBox().map(inner -> computeOuterBox(inner, outerMargin, soloMode));
    }

    public static SelectionBox computeInnerBox(BlockPos origin, int east, int west, int up, int down, int south, int north) {
        return new SelectionBox(origin.offset(-west, -down, -north), origin.offset(east, up, south));
    }

    public static SelectionBox computeOuterBox(SelectionBox inner, int outerMargin, boolean soloMode) {
        if (soloMode || outerMargin <= 0) {
            return inner;
        }
        return new SelectionBox(
                inner.min().offset(-outerMargin, -outerMargin, -outerMargin),
                inner.max().offset(outerMargin, outerMargin, outerMargin)
        );
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
