package com.smartbuilder.block;

import com.mojang.serialization.MapCodec;
import com.smartbuilder.config.SmartBuilderConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.block.BaseEntityBlock;

import java.util.List;

/**
 * Creative-only Blueprint Cannon: builds without consuming any materials and prints
 * a configurable batch of blocks every single tick (default 50 blocks/tick = 1000 blocks/sec).
 */
public class CreativeBlueprintCannonBlock extends BlueprintCannonBlock {

// @neo
    public static final MapCodec<CreativeBlueprintCannonBlock> CODEC = simpleCodec(CreativeBlueprintCannonBlock::new);

// @forge
// @end
    public CreativeBlueprintCannonBlock(Properties properties) {
        super(properties);
    }

// @neo
    @Override
    protected MapCodec<? extends BaseEntityBlock> codec() {
        return CODEC;
    }

// @forge
// @end
    @Override
    public void appendHoverText(ItemStack stack, Item.TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("tooltip.smartbuilder.creative_cannon.tier")
                .withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD));
        tooltip.add(Component.translatable("tooltip.smartbuilder.creative_cannon.desc",
                        SmartBuilderConfig.COMMON.creativeCannonBlocksPerTick.get())
                .withStyle(ChatFormatting.GOLD));
    }
}
