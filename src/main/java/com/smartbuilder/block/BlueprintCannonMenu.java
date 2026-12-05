package com.smartbuilder.block;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.network.CannonSupplyPayload;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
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

import java.util.ArrayList;
import java.util.List;

public class BlueprintCannonMenu extends AbstractContainerMenu {

    public final BlueprintCannonBlockEntity blockEntity;
    private final ContainerLevelAccess access;
    private final ContainerData data;
    private final Player viewer;
    private CannonSupplyPayload.Report supplyReport;
    private final List<CannonSupplyPayload.Shortage> pendingShortages = new ArrayList<>();
    private long nextReportAt;
    private ItemStack reportedBlueprint;
    private ItemStack pendingBlueprint;

    // Client constructor
    public BlueprintCannonMenu(int containerId, Inventory playerInv, FriendlyByteBuf extraData) {
        this(containerId, playerInv, getBlockEntity(playerInv, extraData), new SimpleContainerData(BlueprintCannonBlockEntity.DATA_COUNT));
    }

    // Server constructor
    public BlueprintCannonMenu(int containerId, Inventory playerInv, BlueprintCannonBlockEntity be, ContainerData data) {
        super(SmartBuilderMod.BLUEPRINT_CANNON_MENU.get(), containerId);
        this.blockEntity = be;
        this.access = ContainerLevelAccess.create(be.getLevel(), be.getBlockPos());
        this.data = data;
        this.viewer = playerInv.player;

        // Slot 0: Blueprint slot
        this.addSlot(new SlotItemHandler(be.getInventory(), BlueprintCannonBlockEntity.SLOT_BLUEPRINT, 26, 26) {
            @Override
            public boolean mayPlace(ItemStack stack) {
                return !isUndoing() && getStatusCode() != BlueprintCannonBlockEntity.STATUS_UNDO_WAIT && stack.getItem() instanceof BlueprintItem;
            }

            @Override
            public boolean mayPickup(Player player) {
                return !isUndoing() && getStatusCode() != BlueprintCannonBlockEntity.STATUS_UNDO_WAIT && super.mayPickup(player);
            }
        });

        int inventoryX = playerInventoryX();
        int inventoryY = playerInventoryY();
        // Player Inventory (3 rows x 9)
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                this.addSlot(new Slot(playerInv, col + row * 9 + 9, inventoryX + col * 18, inventoryY + row * 18));
            }
        }

        // Player Hotbar
        for (int col = 0; col < 9; col++) {
            this.addSlot(new Slot(playerInv, col, inventoryX + col * 18, inventoryY + 58));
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
        return combineProgress(data.get(1), data.get(6));
    }

    public int getTotalChanges() {
        return combineProgress(data.get(2), data.get(7));
    }

    public boolean isCreativeCannon() {
        // The block type is available when the client creates the menu, before data slots sync.
        return blockEntity.isCreativeCannon();
    }

    int playerInventoryX() {
        return isCreativeCannon() ? 8 : 52;
    }

    int playerInventoryY() {
        return isCreativeCannon() ? 96 : 154;
    }

    public int getStatusCode() {
        return data.get(4);
    }

    public boolean isHighSpeedMode() {
        return data.get(5) != 0;
    }

    static int combineProgress(int low, int high) {
        return (high << 16) | (low & 0xffff);
    }

    public boolean canUndo() {
        return data.get(8) != 0;
    }

    public boolean isUndoing() {
        return getStatusCode() == BlueprintCannonBlockEntity.STATUS_UNDOING;
    }

    public CannonSupplyPayload.Report getSupplyReport() {
        return reportedBlueprint == getSlot(0).getItem() ? supplyReport : null;
    }

    public void receiveSupplyReport(int offset, CannonSupplyPayload.Report page) {
        if (offset == 0) {
            pendingShortages.clear();
            pendingBlueprint = getSlot(0).getItem();
        }
        if (offset != pendingShortages.size() || pendingBlueprint != getSlot(0).getItem()) return;
        pendingShortages.addAll(page.shortages());
        // Keep the previous report on screen until the whole replacement arrives.
        if (pendingShortages.size() == page.shortageTypes()) {
            supplyReport = page.withShortages(List.copyOf(pendingShortages));
            reportedBlueprint = pendingBlueprint;
            pendingBlueprint = null;
            pendingShortages.clear();
        }
    }

    @Override
    public void broadcastChanges() {
        super.broadcastChanges();
        if (isCreativeCannon() || !(viewer instanceof ServerPlayer player) || player.containerMenu != this || !stillValid(player)) return;
        long now = player.level().getGameTime();
        ItemStack blueprint = getSlot(0).getItem();
        boolean blueprintChanged = reportedBlueprint != blueprint;
        if (!blueprintChanged && now < nextReportAt) return;
        reportedBlueprint = blueprint;
        var report = blockEntity.supplyReport(player.level());
        nextReportAt = now + (report.scanning() ? 1 : 10);
        if (blueprintChanged || !report.equals(supplyReport)) {
            supplyReport = report;
            CannonSupplyPayload.send(player, containerId, report);
        }
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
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
        return stillValid(this.access, player, SmartBuilderMod.BLUEPRINT_CANNON_BLOCK.get())
                || stillValid(this.access, player, SmartBuilderMod.CREATIVE_BLUEPRINT_CANNON_BLOCK.get());
    }
}
