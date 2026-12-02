package com.smartbuilder.block;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.item.BlueprintItem;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.SimpleContainerData;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.SlotItemHandler;

public class BlueprintCannonMenu extends AbstractContainerMenu {

    public final BlueprintCannonBlockEntity blockEntity;
    private final ContainerLevelAccess access;
    private final ContainerData data;

    // Client constructor
    public BlueprintCannonMenu(int containerId, Inventory playerInv, FriendlyByteBuf extraData) {
        this(containerId, playerInv, getBlockEntity(playerInv, extraData), new SimpleContainerData(6));
    }

    // Server constructor
    public BlueprintCannonMenu(int containerId, Inventory playerInv, BlueprintCannonBlockEntity be, ContainerData data) {
        super(SmartBuilderMod.BLUEPRINT_CANNON_MENU.get(), containerId);
        this.blockEntity = be;
        this.access = ContainerLevelAccess.create(be.getLevel(), be.getBlockPos());
        this.data = data;

        // Slot 0: Blueprint slot
        this.addSlot(new SlotItemHandler(be.getInventory(), BlueprintCannonBlockEntity.SLOT_BLUEPRINT, 26, 26) {
            @Override
            public boolean mayPlace(ItemStack stack) {
                return stack.getItem() instanceof BlueprintItem;
            }
        });

        // Only the standard cannon exposes its material supply buffer in the menu.
        if (!isCreativeCannon()) {
            int slotIdx = 1;
            for (int row = 0; row < 3; row++) {
                for (int col = 0; col < 3; col++) {
                    this.addSlot(new SlotItemHandler(be.getInventory(), slotIdx++, 116 + col * 18, 18 + row * 18));
                }
            }
        }

        // Player Inventory (3 rows x 9)
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                this.addSlot(new Slot(playerInv, col + row * 9 + 9, 8 + col * 18, 96 + row * 18));
            }
        }

        // Player Hotbar
        for (int col = 0; col < 9; col++) {
            this.addSlot(new Slot(playerInv, col, 8 + col * 18, 154));
        }

        this.addDataSlots(data);
    }

    private static BlueprintCannonBlockEntity getBlockEntity(Inventory playerInv, FriendlyByteBuf buf) {
        BlockEntity be = playerInv.player.level().getBlockEntity(buf.readBlockPos());
        if (be instanceof BlueprintCannonBlockEntity cannon) {
            return cannon;
        }
        throw new IllegalStateException("Expected BlueprintCannonBlockEntity at synced position");
    }

    public boolean isRunning() {
        return data.get(0) != 0;
    }

    public int getCurrentIndex() {
        return data.get(1);
    }

    public int getTotalChanges() {
        return data.get(2);
    }

    public boolean isCreativeCannon() {
        // The block type is available when the client creates the menu, before data slots sync.
        return blockEntity.isCreativeCannon();
    }

    public int getStatusCode() {
        return data.get(4);
    }

    public boolean isHighSpeedMode() {
        return data.get(5) != 0;
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        ItemStack result = ItemStack.EMPTY;
        Slot slot = this.slots.get(index);
        if (slot.hasItem()) {
            ItemStack stack = slot.getItem();
            result = stack.copy();
            int cannonSlots = isCreativeCannon() ? 1 : BlueprintCannonBlockEntity.TOTAL_SLOTS;
            if (index < cannonSlots) {
                if (!this.moveItemStackTo(stack, cannonSlots, this.slots.size(), true)) {
                    return ItemStack.EMPTY;
                }
            } else {
                if (stack.getItem() instanceof BlueprintItem) {
                    if (!this.moveItemStackTo(stack, 0, 1, false)) {
                        return ItemStack.EMPTY;
                    }
                } else {
                    if (cannonSlots <= 1 || !this.moveItemStackTo(stack, 1, cannonSlots, false)) {
                        return ItemStack.EMPTY;
                    }
                }
            }

            if (stack.isEmpty()) {
                slot.set(ItemStack.EMPTY);
            } else {
                slot.setChanged();
            }
        }
        return result;
    }

    @Override
    public boolean stillValid(Player player) {
        return stillValid(this.access, player, SmartBuilderMod.BLUEPRINT_CANNON_BLOCK.get())
                || stillValid(this.access, player, SmartBuilderMod.CREATIVE_BLUEPRINT_CANNON_BLOCK.get());
    }
}
