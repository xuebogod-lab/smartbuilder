package com.smartbuilder.platform;

import com.smartbuilder.block.BlueprintCannonBlockEntity;
import com.smartbuilder.block.BlueprintEditorTableBlockEntity;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.WandSelectionData;
import com.smartbuilder.item.ForgeItemData;
import com.smartbuilder.network.CannonActionPayload;
import com.smartbuilder.network.CannonProjectilePayload;
import com.smartbuilder.network.CannonSupplyPayload;
import com.smartbuilder.network.CreateBlueprintPayload;
import com.smartbuilder.network.EditorTableActionPayload;
import com.smartbuilder.network.ForgeNetwork;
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
import net.minecraftforge.fml.ModList;
import net.minecraftforge.network.NetworkHooks;

import java.io.IOException;
import java.nio.file.Path;

public final class PlatformBridge {
    private PlatformBridge() {}

    public static void openCannonMenu(ServerPlayer player, BlueprintCannonBlockEntity cannon, BlockPos pos) {
        NetworkHooks.openScreen(player, cannon, pos);
    }

    public static void openEditorTableMenu(ServerPlayer player, BlueprintEditorTableBlockEntity table, BlockPos pos) {
        NetworkHooks.openScreen(player, table, pos);
    }

    public static boolean isModLoaded(String modId) {
        return ModList.get().isLoaded(modId);
    }

    public static void writeCompressedNbt(CompoundTag root, Path outputPath) throws IOException {
        NbtIo.writeCompressed(root, outputPath.toFile());
    }

    public static BlueprintData getBlueprint(ItemStack stack) {
        return ForgeItemData.blueprint(stack);
    }

    public static void setBlueprint(ItemStack stack, BlueprintData data) {
        ForgeItemData.write(stack, "BLUEPRINT_DATA", BlueprintData.CODEC, data);
    }

    public static WandSelectionData getWandSelection(ItemStack stack) {
        return ForgeItemData.read(stack, "WAND_SELECTION", WandSelectionData.CODEC, WandSelectionData.EMPTY);
    }

    public static void setWandSelection(ItemStack stack, WandSelectionData data) {
        ForgeItemData.write(stack, "WAND_SELECTION", WandSelectionData.CODEC, data);
    }

    public static MasterWandData getMasterWandData(ItemStack stack) {
        return ForgeItemData.read(stack, "MASTER_WAND_DATA", MasterWandData.CODEC, MasterWandData.DEFAULT);
    }

    public static void setMasterWandData(ItemStack stack, MasterWandData data) {
        ForgeItemData.write(stack, "MASTER_WAND_DATA", MasterWandData.CODEC, data);
    }

    public static void sendToServer(CreateBlueprintPayload payload) {
        ForgeNetwork.sendToServer(payload);
    }

    public static void sendToServer(CannonActionPayload payload) {
        ForgeNetwork.sendToServer(payload);
    }

    public static void sendToServer(SaveMasterWandPayload payload) {
        ForgeNetwork.sendToServer(payload);
    }

    public static void sendToServer(ToggleWandStylePayload payload) {
        ForgeNetwork.sendToServer(payload);
    }

    public static void sendToServer(SaveBlueprintEditPayload payload) {
        ForgeNetwork.sendToServer(payload);
    }

    public static void sendToServer(EditorTableActionPayload payload) {
        ForgeNetwork.sendToServer(payload);
    }

    public static void sendToPlayer(ServerPlayer player, CannonSupplyPayload payload) {
        ForgeNetwork.sendToPlayer(player, payload);
    }

    public static void sendToPlayersTrackingChunk(ServerLevel level, ChunkPos pos, CannonProjectilePayload payload) {
        ForgeNetwork.sendToPlayersTrackingChunk(level, pos, payload);
    }
}
