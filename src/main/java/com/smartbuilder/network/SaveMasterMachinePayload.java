package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.MasterArchitectMachineBlockEntity;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public record SaveMasterMachinePayload(
        BlockPos pos,
        int eastPosX,
        int westNegX,
        int upPosY,
        int downNegY,
        int southPosZ,
        int northNegZ,
        int outerMargin,
        boolean soloMode,
        boolean showBounds
) implements CustomPacketPayload {

    public static final Type<SaveMasterMachinePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "save_master_machine"));

    public static final StreamCodec<ByteBuf, SaveMasterMachinePayload> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public SaveMasterMachinePayload decode(ByteBuf buf) {
            BlockPos pos = BlockPos.STREAM_CODEC.decode(buf);
            int east = buf.readInt();
            int west = buf.readInt();
            int up = buf.readInt();
            int down = buf.readInt();
            int south = buf.readInt();
            int north = buf.readInt();
            int outerMargin = buf.readInt();
            boolean soloMode = buf.readBoolean();
            boolean showBounds = buf.readBoolean();
            return new SaveMasterMachinePayload(pos, east, west, up, down, south, north, outerMargin, soloMode, showBounds);
        }

        @Override
        public void encode(ByteBuf buf, SaveMasterMachinePayload value) {
            BlockPos.STREAM_CODEC.encode(buf, value.pos);
            buf.writeInt(value.eastPosX);
            buf.writeInt(value.westNegX);
            buf.writeInt(value.upPosY);
            buf.writeInt(value.downNegY);
            buf.writeInt(value.southPosZ);
            buf.writeInt(value.northNegZ);
            buf.writeInt(value.outerMargin);
            buf.writeBoolean(value.soloMode);
            buf.writeBoolean(value.showBounds);
        }
    };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handleOnServer(SaveMasterMachinePayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            if (player.distanceToSqr(payload.pos.getX() + 0.5, payload.pos.getY() + 0.5, payload.pos.getZ() + 0.5) > 100.0) {
                return;
            }
            BlockEntity be = player.level().getBlockEntity(payload.pos);
            if (be instanceof MasterArchitectMachineBlockEntity machine) {
                machine.applyConfig(
                        payload.eastPosX,
                        payload.westNegX,
                        payload.upPosY,
                        payload.downNegY,
                        payload.southPosZ,
                        payload.northNegZ,
                        payload.outerMargin,
                        payload.soloMode,
                        payload.showBounds
                );
            }
        });
    }
}
