package com.smartbuilder.data;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;

public final class BlockStateUtil {

    private BlockStateUtil() {}

    public static String serialize(BlockState state) {
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        String base = key.toString();
        if (state.getValues().isEmpty()) {
            return base;
        }
        StringJoiner joiner = new StringJoiner(",", "[", "]");
        for (Map.Entry<Property<?>, Comparable<?>> entry : state.getValues().entrySet()) {
            Property<?> prop = entry.getKey();
            joiner.add(prop.getName() + "=" + getPropertyValueName(prop, entry.getValue()));
        }
        return base + joiner;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> String getPropertyValueName(Property<T> property, Comparable<?> value) {
        return property.getName((T) value);
    }

    public static BlockState parseOrDefault(String raw, BlockState fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.trim();
        if (!cleaned.contains(":")) {
            cleaned = "minecraft:" + cleaned;
        }
        try {
            BlockStateParser.BlockResult result = BlockStateParser.parseForBlock(
                    BuiltInRegistries.BLOCK.asLookup(),
                    cleaned,
                    false
            );
            return result.blockState();
        } catch (CommandSyntaxException e) {
            // Try stripping invalid properties if AI hallucinated a property name
            int bracketIdx = cleaned.indexOf('[');
            if (bracketIdx > 0) {
                String blockOnly = cleaned.substring(0, bracketIdx);
                ResourceLocation rl = ResourceLocation.tryParse(blockOnly);
                if (rl != null) {
                    Optional<Block> blockOpt = BuiltInRegistries.BLOCK.getOptional(rl);
                    if (blockOpt.isPresent()) {
                        return blockOpt.get().defaultBlockState();
                    }
                }
            }
            return fallback;
        }
    }

    public static BlockState parseOrAir(String raw) {
        return parseOrDefault(raw, Blocks.AIR.defaultBlockState());
    }
}
