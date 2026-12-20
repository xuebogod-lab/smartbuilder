package com.smartbuilder.network;

import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.data.BlueprintData;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.SpawnerBlock;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Server-side block allow/deny policy for blueprint creation and survival blueprint cannons.
 */
public final class BlueprintBlockPolicy {

    private BlueprintBlockPolicy() {}

    public static Set<String> parseBlacklist(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String token : raw.split("[,;\\s]+")) {
            String cleaned = token.trim().toLowerCase(Locale.ROOT);
            if (cleaned.isEmpty()) continue;
            if (!cleaned.contains(":")) {
                cleaned = "minecraft:" + cleaned;
            }
            result.add(cleaned);
        }
        return Set.copyOf(result);
    }

    static boolean matchesBlacklist(ResourceLocation id, Set<String> blacklist) {
        if (blacklist.isEmpty()) return false;
        String full = id.toString().toLowerCase(Locale.ROOT);
        if (blacklist.contains(full)) return true;
        String wildcard = id.getNamespace().toLowerCase(Locale.ROOT) + ":*";
        return blacklist.contains(wildcard);
    }

    @Nullable
    public static String validateBlockState(@Nullable String rawState, boolean opCreative, Set<String> extraBlacklist) {
        if (rawState == null || rawState.isBlank() || rawState.length() > BlueprintData.MAX_STATE_STRING_LENGTH) {
            return "invalid block state";
        }
        String trimmed = rawState.trim();
        if (trimmed.indexOf('{') >= 0 || trimmed.indexOf('}') >= 0) {
            return "NBT payload not allowed in block state: " + trimmed;
        }
        int bracket = trimmed.indexOf('[');
        String blockPart = bracket >= 0 ? trimmed.substring(0, bracket).trim() : trimmed;
        if (!blockPart.contains(":")) {
            blockPart = "minecraft:" + blockPart;
        }
        ResourceLocation id = ResourceLocation.tryParse(blockPart);
        if (id == null) {
            return "invalid block id: " + blockPart;
        }
        Optional<Block> opt = BuiltInRegistries.BLOCK.getOptional(id);
        if (opt.isEmpty()) {
            return "unknown block id: " + id;
        }
        if (opCreative) {
            return null;
        }
        return validateBlockForSurvival(opt.get(), id, extraBlacklist);
    }

    public static boolean isAllowedForSurvival(BlockState state, Set<String> extraBlacklist) {
        Block block = state.getBlock();
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        return validateBlockForSurvival(block, id, extraBlacklist) == null;
    }

    @Nullable
    static String validateBlockForSurvival(Block block, ResourceLocation id, Set<String> extraBlacklist) {
        if (block.defaultBlockState().isAir() || block == Blocks.WATER) {
            return null;
        }
        if (matchesBlacklist(id, extraBlacklist)) {
            return "blacklisted block: " + id;
        }
        if (isForbiddenOperatorOrHazardBlock(block)) {
            return "forbidden block: " + id;
        }
        if (block.defaultDestroyTime() < 0.0f) {
            return "unbreakable block: " + id;
        }
        if (block.asItem() == Items.AIR) {
            return "non-item technical block: " + id;
        }
        if (block.defaultBlockState().hasBlockEntity() && !ModpackBlockMatcher.isAllowedBlueprintBlockEntity(block)) {
            return "disallowed block entity: " + id;
        }
        return null;
    }

    private static boolean isForbiddenOperatorOrHazardBlock(Block block) {
        return block instanceof GameMasterBlock
                || block instanceof SpawnerBlock
                || block instanceof TntBlock
                || block instanceof BaseFireBlock
                || block instanceof ShulkerBoxBlock
                || block instanceof RespawnAnchorBlock
                || block == Blocks.LAVA
                || block == Blocks.BEDROCK
                || block == Blocks.BARRIER
                || block == Blocks.LIGHT
                || block == Blocks.STRUCTURE_VOID
                || block == Blocks.END_PORTAL
                || block == Blocks.END_PORTAL_FRAME
                || block == Blocks.END_GATEWAY
                || block == Blocks.NETHER_PORTAL
                || block == Blocks.REINFORCED_DEEPSLATE
                || block == Blocks.BUDDING_AMETHYST
                || block == Blocks.DRAGON_EGG
                || block == Blocks.BEACON
                || block == Blocks.CONDUIT;
    }
}
