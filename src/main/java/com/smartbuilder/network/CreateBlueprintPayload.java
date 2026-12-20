package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.item.MasterBuilderWandItem;
import io.netty.buffer.ByteBuf;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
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
            int minPerm = SmartBuilderConfig.COMMON.blueprintPermissionLevel.get();
            boolean requireCreative = SmartBuilderConfig.COMMON.requireCreativeForBlueprints.get();
            boolean isCreative = player.isCreative();
            int permLevel = player.hasPermissions(4) ? 4
                    : player.hasPermissions(3) ? 3
                    : player.hasPermissions(2) ? 2
                    : player.hasPermissions(1) ? 1 : 0;
            String authError = checkAuthorization(permLevel, isCreative, minPerm, requireCreative);
            if (authError != null) {
                reject(player, authError);
                return;
            }
            int maxVolume = resolveAllowedVolume(player);
            if (maxVolume <= 0) {
                reject(player, "without a Builder Wand equipped");
                return;
            }
            if (!tryConsumeCooldown(player.getUUID(), System.nanoTime())) {
                reject(player, "rate-limited (please wait 1 second)");
                return;
            }
            boolean opCreative = isCreative && permLevel >= 2;
            BlueprintData data = sanitizeTitle(payload.blueprint());
            String originError = validateOrigin(
                    data.origin(), data.sizeX(), data.sizeY(), data.sizeZ(),
                    player.getX(), player.getY(), player.getZ(),
                    player.level().getMinBuildHeight(), player.level().getMaxBuildHeight(),
                    SmartBuilderConfig.COMMON.maxBlueprintDistance.get(), opCreative
            );
            if (originError != null) {
                reject(player, originError);
                return;
            }
            Set<String> extraBlacklist = BlueprintBlockPolicy.parseBlacklist(
                    SmartBuilderConfig.COMMON.blacklistedBlueprintBlocks.get());
            String error = validateBlueprint(data, maxVolume, opCreative, extraBlacklist);
            if (error != null) {
                reject(player, error);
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

    private static void reject(ServerPlayer player, String reason) {
        SmartBuilderMod.LOGGER.warn("Rejected blueprint creation from {}: {}", player.getUUID(), reason);
        player.displayClientMessage(
                Component.translatable("message.smartbuilder.blueprint.rejected", reason)
                        .withStyle(ChatFormatting.RED),
                false
        );
    }

    @Nullable
    static String checkAuthorization(int playerPermLevel, boolean isCreative, int minPermLevel, boolean requireCreative) {
        if (playerPermLevel < minPermLevel) {
            return "insufficient permission level (" + playerPermLevel + " < " + minPermLevel + ")";
        }
        if (requireCreative && !isCreative && playerPermLevel < 2) {
            return "creative mode or operator permission required";
        }
        return null;
    }

    @Nullable
    static String validateOrigin(
            BlockPos origin, int sizeX, int sizeY, int sizeZ,
            double playerX, double playerY, double playerZ,
            int minBuildY, int maxBuildY, int maxDistance, boolean opCreative
    ) {
        if (origin == null) {
            return "missing blueprint origin";
        }
        if (origin.getY() < minBuildY || (long) origin.getY() + sizeY > maxBuildY) {
            return "origin Y out of build height (" + origin.getY() + ".." + ((long) origin.getY() + sizeY - 1) + ")";
        }
        if (!opCreative) {
            double clampedX = Math.max(origin.getX(), Math.min(playerX, origin.getX() + Math.max(0, sizeX - 1)));
            double clampedY = Math.max(origin.getY(), Math.min(playerY, origin.getY() + Math.max(0, sizeY - 1)));
            double clampedZ = Math.max(origin.getZ(), Math.min(playerZ, origin.getZ() + Math.max(0, sizeZ - 1)));
            double dx = playerX - clampedX;
            double dy = playerY - clampedY;
            double dz = playerZ - clampedZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            double maxSq = (double) maxDistance * maxDistance;
            if (distSq > maxSq) {
                return "blueprint origin too far from player (" + Math.round(Math.sqrt(distSq)) + " > " + maxDistance + ")";
            }
        }
        return null;
    }

    @Nullable
    static String validateBlueprint(@Nullable BlueprintData data, int maxVolume) {
        return validateBlueprint(data, maxVolume, false, Set.of());
    }

    @Nullable
    static String validateBlueprint(@Nullable BlueprintData data, int maxVolume, boolean opCreative, Set<String> extraBlacklist) {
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
        Set<String> validatedStates = new HashSet<>();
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
            if (validatedStates.add(state)) {
                String stateError = BlueprintBlockPolicy.validateBlockState(state, opCreative, extraBlacklist);
                if (stateError != null) {
                    return stateError;
                }
            }
        }
        return null;
    }
}
