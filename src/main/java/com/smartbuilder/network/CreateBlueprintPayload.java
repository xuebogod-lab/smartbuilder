package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.item.MasterBuilderWandItem;
import io.netty.buffer.ByteBuf;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public record CreateBlueprintPayload(BlueprintData blueprint) implements CustomPacketPayload {

    static final int MAX_DIMENSION = 1025;
    static final long CREATE_COOLDOWN_NANOS = 1_000_000_000L;
    private static final long COOLDOWN_EXPIRE_NANOS = 60_000_000_000L;
    private static final Map<UUID, Long> LAST_CREATE_NANOS = new ConcurrentHashMap<>();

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
            int maxVolume = resolveAllowedVolume(player);
            if (maxVolume <= 0) {
                SmartBuilderMod.LOGGER.warn("Rejected blueprint creation from {} without a Builder Wand equipped", player.getUUID());
                return;
            }
            if (!tryConsumeCooldown(player.getUUID(), System.nanoTime())) {
                SmartBuilderMod.LOGGER.warn("Rate-limited blueprint creation from {}", player.getUUID());
                return;
            }
            BlueprintData data = sanitizeTitle(payload.blueprint());
            String error = validateBlueprint(data, maxVolume);
            if (error != null) {
                SmartBuilderMod.LOGGER.warn("Rejected invalid blueprint from {}: {}", player.getUUID(), error);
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

    private static int resolveAllowedVolume(ServerPlayer player) {
        ItemStack main = player.getMainHandItem();
        ItemStack off = player.getOffhandItem();
        if (main.getItem() instanceof MasterBuilderWandItem || off.getItem() instanceof MasterBuilderWandItem) {
            return SmartBuilderConfig.COMMON.masterMaxInnerVolume.get();
        }
        if (main.getItem() instanceof BuilderWandItem || off.getItem() instanceof BuilderWandItem) {
            return SmartBuilderConfig.COMMON.maxInnerVolume.get();
        }
        return 0;
    }

    static boolean tryConsumeCooldown(UUID playerId, long nowNanos) {
        if (LAST_CREATE_NANOS.size() > 256) {
            LAST_CREATE_NANOS.entrySet().removeIf(entry -> nowNanos - entry.getValue() > COOLDOWN_EXPIRE_NANOS);
        }
        Long previous = LAST_CREATE_NANOS.get(playerId);
        if (previous != null && nowNanos - previous < CREATE_COOLDOWN_NANOS) {
            return false;
        }
        LAST_CREATE_NANOS.put(playerId, nowNanos);
        return true;
    }

    static BlueprintData sanitizeTitle(@Nullable BlueprintData data) {
        if (data == null) {
            return BlueprintData.EMPTY;
        }
        String raw = data.title();
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            trimmed = "AI Blueprint";
        } else if (trimmed.length() > BlueprintData.MAX_TITLE_LENGTH) {
            trimmed = trimmed.substring(0, BlueprintData.MAX_TITLE_LENGTH);
        }
        if (trimmed.equals(raw)) {
            return data;
        }
        return new BlueprintData(trimmed, data.origin(), data.sizeX(), data.sizeY(), data.sizeZ(), data.changes());
    }

    @Nullable
    static String validateBlueprint(@Nullable BlueprintData data, int maxVolume) {
        if (data == null || data.changes() == null || data.changes().isEmpty()) {
            return "empty changes";
        }
        if (data.sizeX() <= 0 || data.sizeY() <= 0 || data.sizeZ() <= 0
                || data.sizeX() > MAX_DIMENSION || data.sizeY() > MAX_DIMENSION || data.sizeZ() > MAX_DIMENSION) {
            return "invalid dimensions " + data.sizeX() + "x" + data.sizeY() + "x" + data.sizeZ();
        }
        long volume = (long) data.sizeX() * data.sizeY() * data.sizeZ();
        if (volume > maxVolume || data.changes().size() > maxVolume) {
            return "volume/changes exceed limit (" + volume + " / " + data.changes().size() + " > " + maxVolume + ")";
        }
        for (BlueprintData.BlockChange change : data.changes()) {
            if (change == null) {
                return "null block change";
            }
            if (change.dx() < 0 || change.dx() >= data.sizeX()
                    || change.dy() < 0 || change.dy() >= data.sizeY()
                    || change.dz() < 0 || change.dz() >= data.sizeZ()) {
                return "change offset out of bounds (" + change.dx() + "," + change.dy() + "," + change.dz() + ")";
            }
            String state = change.blockState();
            if (state == null || state.isEmpty() || state.length() > BlueprintData.MAX_STATE_STRING_LENGTH) {
                return "invalid block state";
            }
        }
        return null;
    }
}
