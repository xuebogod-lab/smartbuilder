package com.smartbuilder.block;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Stores the 6-direction face expansion distances from the machine's origin BlockPos,
 * along with outer context margin, solo/dual mode, and world wireframe visibility.
 */
public class MasterArchitectMachineBlockEntity extends BlockEntity {

    public static final int MAX_OUTER_MARGIN = 32;

    public static int getMaxFaceExtent() {
        try {
            return SmartBuilderConfig.COMMON.masterMachineMaxFaceRange.get();
        } catch (IllegalStateException e) {
            return 128;
        }
    }

    private int eastPosX = 16;
    private int westNegX = 16;
    private int upPosY = 32;
    private int downNegY = 0;
    private int southPosZ = 16;
    private int northNegZ = 16;
    private int outerMargin = 8;
    private boolean soloMode = false;
    private boolean showBounds = true;

    public MasterArchitectMachineBlockEntity(BlockPos pos, BlockState blockState) {
        super(SmartBuilderMod.MASTER_ARCHITECT_MACHINE_BE.get(), pos, blockState);
    }

    public int getEastPosX() { return eastPosX; }
    public int getWestNegX() { return westNegX; }
    public int getUpPosY() { return upPosY; }
    public int getDownNegY() { return downNegY; }
    public int getSouthPosZ() { return southPosZ; }
    public int getNorthNegZ() { return northNegZ; }
    public int getOuterMargin() { return outerMargin; }
    public boolean isSoloMode() { return soloMode; }
    public boolean isShowBounds() { return showBounds; }

    public SelectionBox getInnerBox() {
        return computeInnerBox(worldPosition, eastPosX, westNegX, upPosY, downNegY, southPosZ, northNegZ);
    }

    public SelectionBox getOuterBox() {
        return computeOuterBox(getInnerBox(), outerMargin, soloMode);
    }

    public static SelectionBox computeInnerBox(BlockPos origin, int east, int west, int up, int down, int south, int north) {
        BlockPos min = origin.offset(-west, -down, -north);
        BlockPos max = origin.offset(east, up, south);
        return new SelectionBox(min, max);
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

    public void applyConfig(
            int east, int west, int up, int down, int south, int north,
            int outerMargin, boolean soloMode, boolean showBounds
    ) {
        int maxFace = getMaxFaceExtent();
        this.eastPosX = clamp(east, 0, maxFace);
        this.westNegX = clamp(west, 0, maxFace);
        this.upPosY = clamp(up, 0, maxFace);
        this.downNegY = clamp(down, 0, maxFace);
        this.southPosZ = clamp(south, 0, maxFace);
        this.northNegZ = clamp(north, 0, maxFace);
        this.outerMargin = clamp(outerMargin, 0, MAX_OUTER_MARGIN);
        this.soloMode = soloMode;
        this.showBounds = showBounds;
        setChanged();
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        tag.putInt("EastPosX", eastPosX);
        tag.putInt("WestNegX", westNegX);
        tag.putInt("UpPosY", upPosY);
        tag.putInt("DownNegY", downNegY);
        tag.putInt("SouthPosZ", southPosZ);
        tag.putInt("NorthNegZ", northNegZ);
        tag.putInt("OuterMargin", outerMargin);
        tag.putBoolean("SoloMode", soloMode);
        tag.putBoolean("ShowBounds", showBounds);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        int maxFace = getMaxFaceExtent();
        if (tag.contains("EastPosX")) eastPosX = clamp(tag.getInt("EastPosX"), 0, maxFace);
        if (tag.contains("WestNegX")) westNegX = clamp(tag.getInt("WestNegX"), 0, maxFace);
        if (tag.contains("UpPosY")) upPosY = clamp(tag.getInt("UpPosY"), 0, maxFace);
        if (tag.contains("DownNegY")) downNegY = clamp(tag.getInt("DownNegY"), 0, maxFace);
        if (tag.contains("SouthPosZ")) southPosZ = clamp(tag.getInt("SouthPosZ"), 0, maxFace);
        if (tag.contains("NorthNegZ")) northNegZ = clamp(tag.getInt("NorthNegZ"), 0, maxFace);
        if (tag.contains("OuterMargin")) outerMargin = clamp(tag.getInt("OuterMargin"), 0, MAX_OUTER_MARGIN);
        if (tag.contains("SoloMode")) soloMode = tag.getBoolean("SoloMode");
        if (tag.contains("ShowBounds")) showBounds = tag.getBoolean("ShowBounds");
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        CompoundTag tag = new CompoundTag();
        saveAdditional(tag, registries);
        return tag;
    }

    @Nullable
    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
