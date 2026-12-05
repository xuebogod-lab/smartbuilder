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
import net.neoforged.neoforge.network.PacketDistributor;

public class BlueprintCannonMenu extends AbstractContainerMenu {

    public final BlueprintCannonBlockEntity blockEntity;
    private final ContainerLevelAccess access;
    private final ContainerData data;
    private final Player viewer;
    private CannonSupplyPayload.Report supplyReport;
    private long nextReportAt;
    private ItemStack reportedBlueprint;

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
        return combineProgress(data.get(1), data.get(6));
    }

    public int getTotalChanges() {
        return combineProgress(data.get(2), data.get(7));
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
        return supplyReport;
    }

    public void setSupplyReport(CannonSupplyPayload.Report report) {
        supplyReport = report;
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
            PacketDistributor.sendToPlayer(player, new CannonSupplyPayload(containerId, report));
        }
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        ItemStack result = ItemStack.EMPTY;
        Slot slot = this.slots.get(index);
        if (slot.hasItem() && slot.mayPickup(player)) {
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
