package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.item.BlueprintItem;
import io.netty.buffer.ByteBuf;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public record CreateBlueprintPayload(BlueprintData blueprint) implements CustomPacketPayload {

// @neo
    public static final Type<CreateBlueprintPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "create_blueprint"));

    public static final StreamCodec<ByteBuf, CreateBlueprintPayload> STREAM_CODEC =
            BlueprintData.STREAM_CODEC.map(CreateBlueprintPayload::new, CreateBlueprintPayload::blueprint);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

// @forge
// @end
    public static void handleOnServer(CreateBlueprintPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            BlueprintData data = payload.blueprint();
            if (data.changes().isEmpty()) {
                return;
            }
            ItemStack blueprintStack = BlueprintItem.createStack(data);
            if (!player.getInventory().add(blueprintStack)) {
                player.drop(blueprintStack, false);
            }
            player.displayClientMessage(
                    Component.translatable("message.smartbuilder.blueprint.created",
                                    data.title(), data.changes().size())
                            .withStyle(ChatFormatting.GREEN),
                    false
            );
        });
    }
}
