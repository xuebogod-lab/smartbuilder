package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.item.MasterBuilderWandItem;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public record SaveMasterWandPayload(boolean mainHand, MasterWandData data) implements CustomPacketPayload {

// @neo
    public static final Type<SaveMasterWandPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "save_master_wand"));

    public static final StreamCodec<ByteBuf, SaveMasterWandPayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.BOOL, SaveMasterWandPayload::mainHand,
            MasterWandData.STREAM_CODEC, SaveMasterWandPayload::data,
            SaveMasterWandPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

// @forge
// @end
    public static void handleOnServer(SaveMasterWandPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            InteractionHand hand = payload.mainHand() ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
            ItemStack stack = player.getItemInHand(hand);
            if (!(stack.getItem() instanceof MasterBuilderWandItem)) {
                // Fallback: check the other hand
                hand = payload.mainHand() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
                stack = player.getItemInHand(hand);
            }
            if (stack.getItem() instanceof MasterBuilderWandItem) {
                MasterWandData existing = MasterBuilderWandItem.getData(stack);
                MasterWandData incoming = payload.data().clamped();
                // Preserve server-authoritative center if client omitted it
                MasterWandData merged = incoming.center().isPresent()
                        ? incoming
                        : existing.withConfig(
                                incoming.eastPosX(), incoming.westNegX(),
                                incoming.upPosY(), incoming.downNegY(),
                                incoming.southPosZ(), incoming.northNegZ(),
                                incoming.outerMargin(), incoming.soloMode(), incoming.showBounds(), incoming.worldReference()
                        );
                MasterBuilderWandItem.setData(stack, merged);
            }
        });
    }
}
