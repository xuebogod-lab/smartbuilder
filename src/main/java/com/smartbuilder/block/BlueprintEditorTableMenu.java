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

public class BlueprintEditorTableMenu extends AbstractContainerMenu {

    public static final int BLUEPRINT_SLOT_X = 16;
    public static final int BLUEPRINT_SLOT_Y = 28;
    public static final int INV_START_X = 15;
    public static final int INV_START_Y = 106;
    public static final int HOTBAR_Y = 164;

    public final BlueprintEditorTableBlockEntity blockEntity;
    private final ContainerLevelAccess access;
    private final ContainerData data;
    private boolean editorMode = false;

    // Client constructor
    public BlueprintEditorTableMenu(int containerId, Inventory playerInv, FriendlyByteBuf extraData) {
        this(containerId, playerInv, getBlockEntity(playerInv, extraData),
                new SimpleContainerData(BlueprintEditorTableBlockEntity.DATA_COUNT));
    }

    // Server constructor
    public BlueprintEditorTableMenu(int containerId, Inventory playerInv,
                                    BlueprintEditorTableBlockEntity be, ContainerData data) {
        super(SmartBuilderMod.BLUEPRINT_EDITOR_TABLE_MENU.get(), containerId);
        this.blockEntity = be;
        this.access = ContainerLevelAccess.create(be.getLevel(), be.getBlockPos());
        this.data = data;

        // Slot 0: Blueprint slot (hidden while full-screen 3D material editor is active)
        this.addSlot(new SlotItemHandler(be.getInventory(), BlueprintEditorTableBlockEntity.SLOT_BLUEPRINT,
                BLUEPRINT_SLOT_X, BLUEPRINT_SLOT_Y) {
            @Override
            public boolean mayPlace(ItemStack stack) {
                return !editorMode && stack.getItem() instanceof BlueprintItem;
            }

            @Override
            public boolean mayPickup(Player player) {
                return !editorMode && super.mayPickup(player);
            }

            @Override
            public boolean isActive() {
                return !editorMode;
            }
        });

        // Player Inventory (3 rows x 9)
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                this.addSlot(new Slot(playerInv, col + row * 9 + 9,
                        INV_START_X + col * 18, INV_START_Y + row * 18));
            }
        }

        // Player Hotbar
        for (int col = 0; col < 9; col++) {
            this.addSlot(new Slot(playerInv, col, INV_START_X + col * 18, HOTBAR_Y));
        }

        this.addDataSlots(data);
    }

    private static BlueprintEditorTableBlockEntity getBlockEntity(Inventory playerInv, FriendlyByteBuf buf) {
        BlockEntity be = playerInv.player.level().getBlockEntity(buf.readBlockPos());
        if (be instanceof BlueprintEditorTableBlockEntity table) {
            return table;
        }
        throw new IllegalStateException("Expected BlueprintEditorTableBlockEntity at synced position");
    }

    public void setEditorMode(boolean active) {
        this.editorMode = active;
    }

    public boolean isEditorMode() {
        return editorMode;
    }

    public int getServerUndoDepth() {
        return data.get(0);
    }

    public int getEditRevision() {
        return data.get(1);
    }

    public ItemStack getBlueprintStack() {
        return getSlot(0).getItem();
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        if (editorMode) {
            return ItemStack.EMPTY;
        }
        ItemStack result = ItemStack.EMPTY;
        Slot slot = this.slots.get(index);
        if (slot.hasItem() && slot.mayPickup(player)) {
            ItemStack stack = slot.getItem();
            result = stack.copy();
            if (index == 0) {
                if (!this.moveItemStackTo(stack, 1, this.slots.size(), true)) {
                    return ItemStack.EMPTY;
                }
            } else if (!(stack.getItem() instanceof BlueprintItem) || !this.moveItemStackTo(stack, 0, 1, false)) {
                return ItemStack.EMPTY;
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
        return stillValid(this.access, player, SmartBuilderMod.BLUEPRINT_EDITOR_TABLE_BLOCK.get());
    }
}
