package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.BlueprintCannonMenu;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public record CannonActionPayload(BlockPos pos, int containerId, int action) implements CustomPacketPayload {

    public static final int ACTION_TOGGLE_RUNNING = 0;
    public static final int ACTION_RESET_PROGRESS = 1;
    public static final int ACTION_TOGGLE_HIGH_SPEED = 3;
    public static final int ACTION_UNDO = 4;

// @neo
    public static final Type<CannonActionPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "cannon_action"));

    public static final StreamCodec<ByteBuf, CannonActionPayload> STREAM_CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, CannonActionPayload::pos,
            ByteBufCodecs.VAR_INT, CannonActionPayload::containerId,
            ByteBufCodecs.VAR_INT, CannonActionPayload::action,
            CannonActionPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

// @forge
// @end
    public static void handleOnServer(CannonActionPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            if (!(player.containerMenu instanceof BlueprintCannonMenu menu) || menu.containerId != payload.containerId()
                    || !menu.blockEntity.getBlockPos().equals(payload.pos()) || !menu.stillValid(player)
                    || player.level().getBlockEntity(payload.pos()) != menu.blockEntity) {
                return;
            }
            var cannon = menu.blockEntity;
            switch (payload.action()) {
                case ACTION_TOGGLE_RUNNING -> cannon.toggleRunning();
                case ACTION_RESET_PROGRESS -> cannon.resetProgress();
                case ACTION_UNDO -> cannon.startUndo();
                case ACTION_TOGGLE_HIGH_SPEED -> {
                    if (!cannon.isCreativeCannon()) cannon.toggleHighSpeedMode();
                }
            }
        });
    }
}
