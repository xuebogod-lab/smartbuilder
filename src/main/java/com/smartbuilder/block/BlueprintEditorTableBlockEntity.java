package com.smartbuilder.block;

import com.mojang.serialization.Codec;
import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.BlueprintMaterialEditor;
import com.smartbuilder.data.MaterialSlotRule;
import com.smartbuilder.item.BlueprintItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Containers;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

public class BlueprintEditorTableBlockEntity extends BlockEntity implements MenuProvider {

    public static final int SLOT_BLUEPRINT = 0;
    public static final int TOTAL_SLOTS = 1;
    public static final int DATA_COUNT = 2;
    public static final int MAX_UNDO_HISTORY = 8;
    private static final Codec<Map<String, MaterialSlotRule>> RULES_CODEC =
            Codec.unboundedMap(Codec.STRING, MaterialSlotRule.CODEC);

    private final Deque<Map<String, MaterialSlotRule>> undoHistory = new ArrayDeque<>();
    private int editRevision = 0;
    private boolean internalSlotWrite = false;

    private final ItemStackHandler inventory = new ItemStackHandler(TOTAL_SLOTS) {
        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return slot == SLOT_BLUEPRINT && stack.getItem() instanceof BlueprintItem;
        }

        @Override
        public int getSlotLimit(int slot) {
            return 1;
        }

        @Override
        protected void onContentsChanged(int slot) {
            if (slot == SLOT_BLUEPRINT && !internalSlotWrite) {
                undoHistory.clear();
                editRevision++;
            }
            setChanged();
        }
    };

    private final ContainerData dataAccess = new ContainerData() {
        @Override
        public int get(int index) {
            return switch (index) {
                case 0 -> undoHistory.size();
                case 1 -> editRevision;
                default -> 0;
            };
        }

        @Override
        public void set(int index, int value) {
            // Server-authoritative
        }

        @Override
        public int getCount() {
            return DATA_COUNT;
        }
    };

    public BlueprintEditorTableBlockEntity(BlockPos pos, BlockState state) {
        super(SmartBuilderMod.BLUEPRINT_EDITOR_TABLE_BE.get(), pos, state);
    }

    public ItemStackHandler getInventory() {
        return inventory;
    }

    public ContainerData getDataAccess() {
        return dataAccess;
    }

    public BlueprintData getActiveBlueprint() {
        ItemStack stack = inventory.getStackInSlot(SLOT_BLUEPRINT);
        if (stack.isEmpty() || !(stack.getItem() instanceof BlueprintItem)) {
            return BlueprintData.EMPTY;
        }
        return BlueprintItem.getBlueprint(stack);
    }

    public int getUndoDepth() {
        return undoHistory.size();
    }

    public boolean applyMaterialRules(Map<String, MaterialSlotRule> rawRules) {
        ItemStack stack = inventory.getStackInSlot(SLOT_BLUEPRINT);
        if (stack.isEmpty() || !(stack.getItem() instanceof BlueprintItem)) {
            return false;
        }
        BlueprintData current = BlueprintItem.getBlueprint(stack);
        if (current.changes().isEmpty()) {
            return false;
        }
        BlueprintData updated = BlueprintMaterialEditor.applyMaterialRules(current, rawRules);
        if (updated.equals(current)) {
            return false;
        }

        if (undoHistory.size() >= MAX_UNDO_HISTORY) {
            undoHistory.removeLast();
        }
        undoHistory.push(current.materialRules());

        writeBlueprintInternal(updated);
        return true;
    }

    public boolean rollback() {
        ItemStack stack = inventory.getStackInSlot(SLOT_BLUEPRINT);
        if (stack.isEmpty() || !(stack.getItem() instanceof BlueprintItem) || undoHistory.isEmpty()) {
            return false;
        }
        Map<String, MaterialSlotRule> previousRules = undoHistory.pop();
        BlueprintData current = BlueprintItem.getBlueprint(stack);
        writeBlueprintInternal(current.withMaterialRules(previousRules));
        return true;
    }

    private void writeBlueprintInternal(BlueprintData data) {
        ItemStack updatedStack = BlueprintItem.createStack(data);
        internalSlotWrite = true;
        try {
            inventory.setStackInSlot(SLOT_BLUEPRINT, updatedStack);
            editRevision++;
        } finally {
            internalSlotWrite = false;
        }
        setChanged();
    }

    public void dropContents(Level level, BlockPos pos) {
        SimpleContainer container = new SimpleContainer(TOTAL_SLOTS);
        for (int i = 0; i < TOTAL_SLOTS; i++) {
            container.setItem(i, inventory.getStackInSlot(i));
        }
        Containers.dropContents(level, pos, container);
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        tag.put("Inventory", inventory.serializeNBT(registries));
        tag.putInt("EditRevision", editRevision);
        if (!undoHistory.isEmpty()) {
            ListTag list = new ListTag();
            for (Map<String, MaterialSlotRule> rulesSnapshot : undoHistory) {
                RULES_CODEC.encodeStart(NbtOps.INSTANCE, rulesSnapshot)
                        .result()
                        .ifPresent(list::add);
            }
            if (!list.isEmpty()) {
                tag.put("UndoRuleHistory", list);
            }
        }
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        internalSlotWrite = true;
        try {
            if (tag.contains("Inventory")) {
                inventory.deserializeNBT(registries, tag.getCompound("Inventory"));
            }
        } finally {
            internalSlotWrite = false;
        }
        editRevision = tag.getInt("EditRevision");
        undoHistory.clear();
        if (tag.contains("UndoRuleHistory", Tag.TAG_LIST)) {
            ListTag list = tag.getList("UndoRuleHistory", Tag.TAG_COMPOUND);
            int limit = Math.min(list.size(), MAX_UNDO_HISTORY);
            for (int i = 0; i < limit; i++) {
                RULES_CODEC.parse(NbtOps.INSTANCE, list.getCompound(i))
                        .result()
                        .map(BlueprintMaterialEditor::sanitizeRules)
                        .ifPresent(undoHistory::addLast);
            }
        } else if (tag.contains("UndoHistory", Tag.TAG_LIST)) {
            ListTag list = tag.getList("UndoHistory", Tag.TAG_COMPOUND);
            int limit = Math.min(list.size(), MAX_UNDO_HISTORY);
            for (int i = 0; i < limit; i++) {
                BlueprintData.CODEC.parse(NbtOps.INSTANCE, list.getCompound(i))
                        .result()
                        .map(BlueprintData::materialRules)
                        .ifPresent(undoHistory::addLast);
            }
        }
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        // Keep chunk sync packets lightweight; inventory syncs via the container menu.
        return new CompoundTag();
    }

    @Override
    public Component getDisplayName() {
        return Component.translatable("block.smartbuilder.blueprint_editor_table");
    }

    @Nullable
    @Override
    public AbstractContainerMenu createMenu(int containerId, Inventory playerInventory, Player player) {
        return new BlueprintEditorTableMenu(containerId, playerInventory, this, dataAccess);
    }
}
