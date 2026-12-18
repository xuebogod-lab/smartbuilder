package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.BlueprintEditorTableMenu;
import io.netty.buffer.ByteBuf;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public record EditorTableActionPayload(
        BlockPos pos,
        int containerId,
        int action
) implements CustomPacketPayload {

    public static final int ACTION_ROLLBACK = 1;

// @neo
    public static final Type<EditorTableActionPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "editor_table_action"));

    public static final StreamCodec<ByteBuf, EditorTableActionPayload> STREAM_CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, EditorTableActionPayload::pos,
            ByteBufCodecs.VAR_INT, EditorTableActionPayload::containerId,
            ByteBufCodecs.VAR_INT, EditorTableActionPayload::action,
            EditorTableActionPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

// @forge
// @end
    public static void handleOnServer(EditorTableActionPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            if (!(player.containerMenu instanceof BlueprintEditorTableMenu menu)
                    || menu.containerId != payload.containerId()
                    || !menu.blockEntity.getBlockPos().equals(payload.pos())
                    || !menu.stillValid(player)) {
                return;
            }
            if (payload.action() == ACTION_ROLLBACK) {
                if (menu.blockEntity.rollback()) {
                    menu.broadcastChanges();
                    player.displayClientMessage(
                            Component.translatable("message.smartbuilder.editor_table.rolled_back")
                                    .withStyle(ChatFormatting.AQUA),
                            true
                    );
                }
            }
        });
    }
}
