package com.smartbuilder.item;

import com.smartbuilder.config.SmartBuilderConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;

import java.util.List;

/**
 * End-game Nether Star tier Architect Wand.
 * Unlocks the Master Architect Agent: sandboxed ES6 JavaScript (Mozilla Rhino) +
 * ArchLib procedural standard library + 6-stage pipeline + local voxel diagnostics
 * & autonomous self-critique refinement + expanded selection volume limits.
 */
public class MasterBuilderWandItem extends BuilderWandItem {

    public MasterBuilderWandItem(Properties properties) {
        super(properties);
    }

    @Override
    public boolean isMasterWand() {
        return true;
    }

    @Override
    public boolean isFoil(ItemStack stack) {
        return true;
    }

    @Override
    protected int getMaxOuterVolume() {
        return SmartBuilderConfig.COMMON.masterMaxOuterVolume.get();
    }

    @Override
    protected int getMaxInnerVolume() {
        return SmartBuilderConfig.COMMON.masterMaxInnerVolume.get();
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("tooltip.smartbuilder.master_wand.tier")
                .withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD));
        tooltip.add(Component.translatable("tooltip.smartbuilder.master_wand.desc")
                .withStyle(ChatFormatting.GOLD));
        super.appendHoverText(stack, context, tooltip, flag);
    }
}
