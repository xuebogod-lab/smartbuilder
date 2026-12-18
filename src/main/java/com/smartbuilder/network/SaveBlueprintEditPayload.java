package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.BlueprintEditorTableMenu;
import com.smartbuilder.data.BlueprintMaterialEditor;
import com.smartbuilder.data.MaterialSlotRule;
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

import java.util.LinkedHashMap;
import java.util.Map;

public record SaveBlueprintEditPayload(
        BlockPos pos,
        int containerId,
        Map<String, MaterialSlotRule> rules
) implements CustomPacketPayload {

// @neo
    public static final Type<SaveBlueprintEditPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "save_blueprint_edit"));

    public static final StreamCodec<ByteBuf, SaveBlueprintEditPayload> STREAM_CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, SaveBlueprintEditPayload::pos,
            ByteBufCodecs.VAR_INT, SaveBlueprintEditPayload::containerId,
            ByteBufCodecs.map(
                    LinkedHashMap::new,
                    ByteBufCodecs.stringUtf8(128),
                    MaterialSlotRule.STREAM_CODEC,
                    BlueprintMaterialEditor.MAX_RULES
            ), SaveBlueprintEditPayload::rules,
            SaveBlueprintEditPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

// @forge
// @end
    public static void handleOnServer(SaveBlueprintEditPayload payload, IPayloadContext context) {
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
            boolean applied = menu.blockEntity.applyMaterialRules(payload.rules());
            if (applied) {
                menu.broadcastChanges();
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.editor_table.saved")
                                .withStyle(ChatFormatting.GREEN),
                        true
                );
            } else {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.editor_table.save_unchanged")
                                .withStyle(ChatFormatting.YELLOW),
                        true
                );
            }
        });
    }
}
