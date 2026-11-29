package com.smartbuilder.item;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.data.BlockStateUtil;
import com.smartbuilder.data.BlueprintData;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class BlueprintItem extends Item {

    public BlueprintItem(Properties properties) {
        super(properties);
    }

    public static BlueprintData getBlueprint(ItemStack stack) {
        return stack.getOrDefault(SmartBuilderMod.BLUEPRINT_DATA.get(), BlueprintData.EMPTY);
    }

    public static void setBlueprint(ItemStack stack, BlueprintData data) {
        stack.set(SmartBuilderMod.BLUEPRINT_DATA.get(), data);
    }

    public static ItemStack createStack(BlueprintData data) {
        ItemStack stack = new ItemStack(SmartBuilderMod.BLUEPRINT.get());
        setBlueprint(stack, data);
        return stack;
    }

    @Override
    public Component getName(ItemStack stack) {
        BlueprintData data = getBlueprint(stack);
        if (!data.changes().isEmpty() && data.title() != null && !data.title().isBlank()) {
            return Component.translatable("item.smartbuilder.blueprint.named", data.title());
        }
        return super.getName(stack);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        BlueprintData data = getBlueprint(stack);
        if (data.changes().isEmpty()) {
            tooltip.add(Component.translatable("tooltip.smartbuilder.blueprint.empty").withStyle(ChatFormatting.GRAY));
            return;
        }

        tooltip.add(Component.translatable("tooltip.smartbuilder.blueprint.origin",
                        data.origin().getX(), data.origin().getY(), data.origin().getZ())
                .withStyle(ChatFormatting.AQUA));
        tooltip.add(Component.translatable("tooltip.smartbuilder.blueprint.size",
                        data.sizeX(), data.sizeY(), data.sizeZ())
                .withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.smartbuilder.blueprint.changes",
                        data.changes().size())
                .withStyle(ChatFormatting.GREEN));

        // Top 4 required materials summary
        Map<String, Integer> counts = new HashMap<>();
        int clearCount = 0;
        for (BlueprintData.BlockChange change : data.changes()) {
            BlockState state = BlockStateUtil.parseOrAir(change.blockState());
            if (state.isAir()) {
                clearCount++;
            } else {
                String name = state.getBlock().getName().getString();
                counts.merge(name, 1, Integer::sum);
            }
        }

        if (!counts.isEmpty()) {
            tooltip.add(Component.translatable("tooltip.smartbuilder.blueprint.materials_header")
                    .withStyle(ChatFormatting.GOLD));
            counts.entrySet().stream()
                    .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                    .limit(4)
                    .forEach(entry -> tooltip.add(
                            Component.literal("  - " + entry.getKey() + " x" + entry.getValue())
                                    .withStyle(ChatFormatting.GRAY)
                    ));
            if (counts.size() > 4) {
                tooltip.add(Component.translatable("tooltip.smartbuilder.blueprint.materials_more",
                                counts.size() - 4)
                        .withStyle(ChatFormatting.DARK_GRAY));
            }
        }
        if (clearCount > 0) {
            tooltip.add(Component.translatable("tooltip.smartbuilder.blueprint.clear_count", clearCount)
                    .withStyle(ChatFormatting.DARK_GRAY));
        }
        tooltip.add(Component.translatable("tooltip.smartbuilder.blueprint.cannon_hint")
                .withStyle(ChatFormatting.YELLOW));
    }
}
