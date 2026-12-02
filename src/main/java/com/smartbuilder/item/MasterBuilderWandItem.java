package com.smartbuilder.item;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.client.ClientHooks;
import com.smartbuilder.data.MasterWandData;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;

import java.util.List;

/**
 * Nether Star tier Master Builder Wand.
 * - Shift + Right-Click: set spatial center point (clicked block, or player feet if in air)
 * - Right-Click: open the 2-Page Master UI (Page 1: 6-Face Bounds Config <-> Page 2: 3D Ponder Preview)
 */
public class MasterBuilderWandItem extends Item {

    public MasterBuilderWandItem(Properties properties) {
        super(properties);
    }

    public static MasterWandData getData(ItemStack stack) {
        return stack.getOrDefault(SmartBuilderMod.MASTER_WAND_DATA.get(), MasterWandData.DEFAULT);
    }

    public static void setData(ItemStack stack, MasterWandData data) {
        stack.set(SmartBuilderMod.MASTER_WAND_DATA.get(), data);
    }

    @Override
    public boolean isFoil(ItemStack stack) {
        return true;
    }

    @Override
    public InteractionResult useOn(UseOnContext context) {
        Player player = context.getPlayer();
        if (player == null) {
            return InteractionResult.PASS;
        }
        ItemStack stack = context.getItemInHand();
        Level level = context.getLevel();

        if (player.isShiftKeyDown()) {
            if (!level.isClientSide()) {
                BlockPos pos = context.getClickedPos();
                setData(stack, getData(stack).withCenter(pos));
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.master_wand.set_center",
                                pos.getX(), pos.getY(), pos.getZ())
                                .withStyle(ChatFormatting.LIGHT_PURPLE),
                        true
                );
            }
            return InteractionResult.sidedSuccess(level.isClientSide());
        }

        // Normal Right-Click on block opens the 2-page Master UI
        return openUiOrWarn(level, player, context.getHand(), stack)
                ? InteractionResult.sidedSuccess(level.isClientSide())
                : InteractionResult.FAIL;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);

        if (player.isShiftKeyDown()) {
            if (!level.isClientSide()) {
                BlockPos pos = player.blockPosition();
                setData(stack, getData(stack).withCenter(pos));
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.master_wand.set_center",
                                pos.getX(), pos.getY(), pos.getZ())
                                .withStyle(ChatFormatting.LIGHT_PURPLE),
                        true
                );
            }
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
        }

        boolean opened = openUiOrWarn(level, player, hand, stack);
        return opened
                ? InteractionResultHolder.sidedSuccess(stack, level.isClientSide())
                : InteractionResultHolder.fail(stack);
    }

    private boolean openUiOrWarn(Level level, Player player, InteractionHand hand, ItemStack stack) {
        MasterWandData data = getData(stack);
        if (data.center().isEmpty()) {
            if (level.isClientSide()) {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.master_wand.no_center")
                                .withStyle(ChatFormatting.YELLOW),
                        true
                );
            }
            return false;
        }
        if (level.isClientSide()) {
            ClientHooks.openMasterWandConfigScreen(hand, data);
        }
        return true;
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("tooltip.smartbuilder.master_wand.lore")
                .withStyle(ChatFormatting.LIGHT_PURPLE));
        getData(stack).center().ifPresent(pos -> tooltip.add(
                Component.translatable("tooltip.smartbuilder.master_wand.center",
                                pos.getX(), pos.getY(), pos.getZ())
                        .withStyle(ChatFormatting.GOLD)
        ));
    }
}
