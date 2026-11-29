package com.smartbuilder.item;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.client.ClientHooks;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;
import com.smartbuilder.data.WandSelectionData;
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
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

public class BuilderWandItem extends Item {

    public BuilderWandItem(Properties properties) {
        super(properties);
    }

    public static WandSelectionData getSelection(ItemStack stack) {
        return stack.getOrDefault(SmartBuilderMod.WAND_SELECTION.get(), WandSelectionData.EMPTY);
    }

    public static void setSelection(ItemStack stack, WandSelectionData data) {
        stack.set(SmartBuilderMod.WAND_SELECTION.get(), data);
    }

    @Override
    public boolean canAttackBlock(BlockState state, Level level, BlockPos pos, Player player) {
        // Prevent breaking blocks when left-clicking in creative mode
        return false;
    }

    public void setCorner1(Player player, ItemStack stack, BlockPos pos) {
        WandSelectionData current = getSelection(stack);
        WandSelectionData updated = current.withPos1(pos);
        setSelection(stack, updated);

        Component modeName = modeComponent(updated.mode());
        player.displayClientMessage(
                Component.translatable("message.smartbuilder.wand.set_pos1",
                        modeName, pos.getX(), pos.getY(), pos.getZ()),
                true
        );
    }

    @Override
    public InteractionResult useOn(UseOnContext context) {
        Player player = context.getPlayer();
        if (player == null) {
            return InteractionResult.PASS;
        }
        ItemStack stack = context.getItemInHand();

        // Shift + Right-Click toggles between OUTER (AI context) and INNER (build area) modes
        if (player.isShiftKeyDown()) {
            if (!context.getLevel().isClientSide()) {
                toggleMode(player, stack);
            }
            return InteractionResult.SUCCESS;
        }

        if (!context.getLevel().isClientSide()) {
            BlockPos pos = context.getClickedPos();
            WandSelectionData current = getSelection(stack);
            WandSelectionData updated = current.withPos2(pos);
            setSelection(stack, updated);

            Component modeName = modeComponent(updated.mode());
            player.displayClientMessage(
                    Component.translatable("message.smartbuilder.wand.set_pos2",
                            modeName, pos.getX(), pos.getY(), pos.getZ()),
                    true
            );
        }
        return InteractionResult.SUCCESS;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);

        // Shift + Right-Click in air toggles mode
        if (player.isShiftKeyDown()) {
            if (!level.isClientSide()) {
                toggleMode(player, stack);
            }
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
        }

        // Right-Click in air opens the Ponder-style 3D AI Preview & Planning Screen
        WandSelectionData data = getSelection(stack);
        if (!data.isReadyForAi()) {
            if (level.isClientSide()) {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.wand.incomplete_selection")
                                .withStyle(ChatFormatting.YELLOW),
                        true
                );
            }
            return InteractionResultHolder.fail(stack);
        }

        SelectionBox outer = data.getOuterBox().orElseThrow();
        SelectionBox inner = data.getInnerBox().orElseThrow();

        if (!outer.containsBox(inner)) {
            if (level.isClientSide()) {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.wand.inner_outside_outer")
                                .withStyle(ChatFormatting.RED),
                        true
                );
            }
            return InteractionResultHolder.fail(stack);
        }

        if (outer.volume() > SmartBuilderConfig.COMMON.maxOuterVolume.get()) {
            if (level.isClientSide()) {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.wand.outer_too_large",
                                outer.volume(), SmartBuilderConfig.COMMON.maxOuterVolume.get())
                                .withStyle(ChatFormatting.RED),
                        true
                );
            }
            return InteractionResultHolder.fail(stack);
        }

        if (inner.volume() > SmartBuilderConfig.COMMON.maxInnerVolume.get()) {
            if (level.isClientSide()) {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.wand.inner_too_large",
                                inner.volume(), SmartBuilderConfig.COMMON.maxInnerVolume.get())
                                .withStyle(ChatFormatting.RED),
                        true
                );
            }
            return InteractionResultHolder.fail(stack);
        }

        if (level.isClientSide()) {
            ClientHooks.openPonderPreviewScreen(outer, inner);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
    }

    private void toggleMode(Player player, ItemStack stack) {
        WandSelectionData updated = getSelection(stack).withToggledMode();
        setSelection(stack, updated);
        player.displayClientMessage(
                Component.translatable("message.smartbuilder.wand.mode_switched", modeComponent(updated.mode())),
                true
        );
    }

    public static Component modeComponent(WandSelectionData.Mode mode) {
        if (mode == WandSelectionData.Mode.OUTER) {
            return Component.translatable("mode.smartbuilder.outer").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD);
        }
        return Component.translatable("mode.smartbuilder.inner").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        WandSelectionData data = getSelection(stack);
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.mode", modeComponent(data.mode()))
                .withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.controls_mode")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.controls_select")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.controls_open")
                .withStyle(ChatFormatting.DARK_GRAY));

        data.getOuterBox().ifPresent(box -> tooltip.add(
                Component.translatable("tooltip.smartbuilder.wand.outer_box",
                                box.sizeX(), box.sizeY(), box.sizeZ())
                        .withStyle(ChatFormatting.AQUA)
        ));
        data.getInnerBox().ifPresent(box -> tooltip.add(
                Component.translatable("tooltip.smartbuilder.wand.inner_box",
                                box.sizeX(), box.sizeY(), box.sizeZ())
                        .withStyle(ChatFormatting.GREEN)
        ));
    }
}
