package com.smartbuilder.block;

import com.mojang.serialization.MapCodec;
import com.smartbuilder.client.ClientHooks;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Nether Star tier Master Architect Machine block.
 * Placed on the ground as the spatial origin (0,0,0); players open its UI to configure
 * 6 outward face distances (+X, -X, +Y, -Y, +Z, -Z) and launch the Master Architect Agent.
 */
public class MasterArchitectMachineBlock extends BaseEntityBlock {

    public static final MapCodec<MasterArchitectMachineBlock> CODEC = simpleCodec(MasterArchitectMachineBlock::new);

    public MasterArchitectMachineBlock(Properties properties) {
        super(properties);
    }

    @Override
    protected MapCodec<? extends BaseEntityBlock> codec() {
        return CODEC;
    }

    @Override
    public RenderShape getRenderShape(BlockState state) {
        return RenderShape.MODEL;
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new MasterArchitectMachineBlockEntity(pos, state);
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (level.isClientSide()) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof MasterArchitectMachineBlockEntity machine) {
                ClientHooks.openMasterMachineScreen(machine);
            }
        }
        return InteractionResult.sidedSuccess(level.isClientSide());
    }

    @Override
    public void appendHoverText(ItemStack stack, Item.TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("tooltip.smartbuilder.master_machine.tier")
                .withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD));
        tooltip.add(Component.translatable("tooltip.smartbuilder.master_machine.desc")
                .withStyle(ChatFormatting.GOLD));
        tooltip.add(Component.translatable("tooltip.smartbuilder.master_machine.usage")
                .withStyle(ChatFormatting.GRAY));
    }
}
