package com.smartbuilder.platform;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.BlueprintCannonBlockEntity;
import com.smartbuilder.block.BlueprintEditorTableBlockEntity;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.WandSelectionData;
import com.smartbuilder.network.CannonActionPayload;
import com.smartbuilder.network.CannonProjectilePayload;
import com.smartbuilder.network.CannonSupplyPayload;
import com.smartbuilder.network.CreateBlueprintPayload;
import com.smartbuilder.network.EditorTableActionPayload;
import com.smartbuilder.network.SaveBlueprintEditPayload;
import com.smartbuilder.network.SaveMasterWandPayload;
import com.smartbuilder.network.ToggleWandStylePayload;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.network.PacketDistributor;

import java.io.IOException;
import java.nio.file.Path;

public final class PlatformBridge {
    private PlatformBridge() {}

    public static void openCannonMenu(ServerPlayer player, BlueprintCannonBlockEntity cannon, BlockPos pos) {
        player.openMenu(cannon, pos);
    }

    public static void openEditorTableMenu(ServerPlayer player, BlueprintEditorTableBlockEntity table, BlockPos pos) {
        player.openMenu(table, pos);
    }

    public static boolean isModLoaded(String modId) {
        return ModList.get().isLoaded(modId);
    }

    public static void writeCompressedNbt(CompoundTag root, Path outputPath) throws IOException {
        NbtIo.writeCompressed(root, outputPath);
    }

    public static BlueprintData getBlueprint(ItemStack stack) {
        return stack.getOrDefault(SmartBuilderMod.BLUEPRINT_DATA.get(), BlueprintData.EMPTY);
    }

    public static void setBlueprint(ItemStack stack, BlueprintData data) {
        stack.set(SmartBuilderMod.BLUEPRINT_DATA.get(), data);
    }

    public static WandSelectionData getWandSelection(ItemStack stack) {
        return stack.getOrDefault(SmartBuilderMod.WAND_SELECTION.get(), WandSelectionData.EMPTY);
    }

    public static void setWandSelection(ItemStack stack, WandSelectionData data) {
        stack.set(SmartBuilderMod.WAND_SELECTION.get(), data);
    }

    public static MasterWandData getMasterWandData(ItemStack stack) {
        return stack.getOrDefault(SmartBuilderMod.MASTER_WAND_DATA.get(), MasterWandData.DEFAULT);
    }

    public static void setMasterWandData(ItemStack stack, MasterWandData data) {
        stack.set(SmartBuilderMod.MASTER_WAND_DATA.get(), data);
    }

    public static void sendToServer(CreateBlueprintPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    public static void sendToServer(CannonActionPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    public static void sendToServer(SaveMasterWandPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    public static void sendToServer(ToggleWandStylePayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    public static void sendToServer(SaveBlueprintEditPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    public static void sendToServer(EditorTableActionPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    public static void sendToPlayer(ServerPlayer player, CannonSupplyPayload payload) {
        PacketDistributor.sendToPlayer(player, payload);
    }

    public static void sendToPlayersTrackingChunk(ServerLevel level, ChunkPos pos, CannonProjectilePayload payload) {
        PacketDistributor.sendToPlayersTrackingChunk(level, pos, payload);
    }
}
