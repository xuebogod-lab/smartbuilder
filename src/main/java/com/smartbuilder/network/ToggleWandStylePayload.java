package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.item.BuilderWandItem;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public record ToggleWandStylePayload() implements CustomPacketPayload {

// @neo
    public static final Type<ToggleWandStylePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "toggle_wand_style"));

    public static final StreamCodec<ByteBuf, ToggleWandStylePayload> STREAM_CODEC =
            StreamCodec.unit(new ToggleWandStylePayload());

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

// @forge
// @end
    public static void handleOnServer(ToggleWandStylePayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            ItemStack main = player.getMainHandItem();
            if (main.getItem() instanceof BuilderWandItem wand) {
                wand.toggleSoloMode(player, main);
            }
        });
    }
}
