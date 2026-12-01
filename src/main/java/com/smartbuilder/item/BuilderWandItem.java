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

    public boolean isMasterWand() {
        return false;
    }

    protected int getMaxOuterVolume() {
        return SmartBuilderConfig.COMMON.maxOuterVolume.get();
    }

    protected int getMaxInnerVolume() {
        return SmartBuilderConfig.COMMON.maxInnerVolume.get();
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

        Component modeName = activeSelectionLabel(updated);
        player.displayClientMessage(
                Component.translatable("message.smartbuilder.wand.set_pos1",
                        modeName, pos.getX(), pos.getY(), pos.getZ()),
                true
        );
    }

    public void toggleSoloMode(Player player, ItemStack stack) {
        WandSelectionData updated = getSelection(stack).withToggledSoloMode();
        setSelection(stack, updated);
        Component styleName = updated.soloMode()
                ? Component.translatable("mode.smartbuilder.solo").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                : Component.translatable("mode.smartbuilder.dual").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD);
        player.displayClientMessage(
                Component.translatable("message.smartbuilder.wand.style_switched", styleName),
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

            Component modeName = activeSelectionLabel(updated);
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

        // Shift + Right-Click in air toggles outer/inner mode (in Dual mode)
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
                        Component.translatable(data.soloMode()
                                        ? "message.smartbuilder.wand.incomplete_solo"
                                        : "message.smartbuilder.wand.incomplete_selection")
                                .withStyle(ChatFormatting.YELLOW),
                        true
                );
            }
            return InteractionResultHolder.fail(stack);
        }

        SelectionBox inner = data.getInnerBox().orElseThrow();
        SelectionBox outer = data.soloMode() ? inner : data.getOuterBox().orElseThrow();

        if (!data.soloMode() && !outer.containsBox(inner)) {
            if (level.isClientSide()) {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.wand.inner_outside_outer")
                                .withStyle(ChatFormatting.RED),
                        true
                );
            }
            return InteractionResultHolder.fail(stack);
        }

        if (!data.soloMode() && outer.volume() > getMaxOuterVolume()) {
            if (level.isClientSide()) {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.wand.outer_too_large",
                                outer.volume(), getMaxOuterVolume())
                                .withStyle(ChatFormatting.RED),
                        true
                );
            }
            return InteractionResultHolder.fail(stack);
        }

        if (inner.volume() > getMaxInnerVolume()) {
            if (level.isClientSide()) {
                player.displayClientMessage(
                        Component.translatable("message.smartbuilder.wand.inner_too_large",
                                inner.volume(), getMaxInnerVolume())
                                .withStyle(ChatFormatting.RED),
                        true
                );
            }
            return InteractionResultHolder.fail(stack);
        }

        if (level.isClientSide()) {
            ClientHooks.openPonderPreviewScreen(outer, inner, data.soloMode(), isMasterWand());
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
    }

    private void toggleMode(Player player, ItemStack stack) {
        WandSelectionData current = getSelection(stack);
        if (current.soloMode()) {
            player.displayClientMessage(
                    Component.translatable("message.smartbuilder.wand.solo_no_outer")
                            .withStyle(ChatFormatting.GOLD),
                    true
            );
            return;
        }
        WandSelectionData updated = current.withToggledMode();
        setSelection(stack, updated);
        player.displayClientMessage(
                Component.translatable("message.smartbuilder.wand.mode_switched", modeComponent(updated.mode())),
                true
        );
    }

    public static Component activeSelectionLabel(WandSelectionData data) {
        if (data.soloMode()) {
            return Component.translatable("mode.smartbuilder.solo").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD);
        }
        return modeComponent(data.mode());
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
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.mode", activeSelectionLabel(data))
                .withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.controls_style")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.controls_mode")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.controls_select")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("tooltip.smartbuilder.wand.controls_open")
                .withStyle(ChatFormatting.DARK_GRAY));

        if (!data.soloMode()) {
            data.getOuterBox().ifPresent(box -> tooltip.add(
                    Component.translatable("tooltip.smartbuilder.wand.outer_box",
                                    box.sizeX(), box.sizeY(), box.sizeZ())
                            .withStyle(ChatFormatting.AQUA)
            ));
        }
        data.getInnerBox().ifPresent(box -> tooltip.add(
                Component.translatable("tooltip.smartbuilder.wand.inner_box",
                                box.sizeX(), box.sizeY(), box.sizeZ())
                        .withStyle(ChatFormatting.GREEN)
        ));
    }
}
