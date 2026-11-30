package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.BlueprintCannonBlockEntity;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public record CannonActionPayload(BlockPos pos, int action) implements CustomPacketPayload {

    public static final int ACTION_TOGGLE_RUNNING = 0;
    public static final int ACTION_RESET_PROGRESS = 1;
    public static final int ACTION_TOGGLE_CREATIVE_MODE = 2;
    public static final int ACTION_TOGGLE_HIGH_SPEED = 3;

    public static final Type<CannonActionPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "cannon_action"));

    public static final StreamCodec<ByteBuf, CannonActionPayload> STREAM_CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, CannonActionPayload::pos,
            ByteBufCodecs.VAR_INT, CannonActionPayload::action,
            CannonActionPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handleOnServer(CannonActionPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            if (player.distanceToSqr(payload.pos().getX() + 0.5, payload.pos().getY() + 0.5, payload.pos().getZ() + 0.5) > 64.0) {
                return;
            }
            BlockEntity be = player.level().getBlockEntity(payload.pos());
            if (be instanceof BlueprintCannonBlockEntity cannon) {
                switch (payload.action()) {
                    case ACTION_TOGGLE_RUNNING -> cannon.toggleRunning();
                    case ACTION_RESET_PROGRESS -> cannon.resetProgress();
                    case ACTION_TOGGLE_CREATIVE_MODE -> {
                        if (player.isCreative()) {
                            cannon.toggleFreeMode();
                        }
                    }
                    case ACTION_TOGGLE_HIGH_SPEED -> cannon.toggleHighSpeedMode();
                }
            }
        });
    }
}
