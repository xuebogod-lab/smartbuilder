package com.smartbuilder.block;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.BlockStateUtil;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.network.CannonProjectilePayload;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Containers;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

public class BlueprintCannonBlockEntity extends BlockEntity implements MenuProvider {

    public static final int SLOT_BLUEPRINT = 0;
    public static final int TOTAL_SLOTS = 10; // 0 = blueprint, 1..9 = supply buffer

    public static final int STATUS_IDLE = 0;
    public static final int STATUS_BUILDING = 1;
    public static final int STATUS_MISSING_MATERIAL = 2;
    public static final int STATUS_DONE = 3;

    private final ItemStackHandler inventory = new ItemStackHandler(TOTAL_SLOTS) {
        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            if (slot == SLOT_BLUEPRINT) {
                return stack.getItem() instanceof BlueprintItem;
            }
            return true;
        }

        @Override
        protected void onContentsChanged(int slot) {
            setChanged();
            if (slot == SLOT_BLUEPRINT) {
                if (getStackInSlot(SLOT_BLUEPRINT).isEmpty()) {
                    running = false;
                    currentIndex = 0;
                    statusCode = STATUS_IDLE;
                    missingMaterialName = "";
                }
                syncToClient();
            }
        }
    };

    private boolean running = false;
    private boolean highSpeedMode = false;
    private int currentIndex = 0;
    private int tickCooldown = 0;
    private int statusCode = STATUS_IDLE;
    private String missingMaterialName = "";

    public final ContainerData dataAccess = new ContainerData() {
        @Override
        public int get(int index) {
            return switch (index) {
                case 0 -> running ? 1 : 0;
                case 1 -> currentIndex;
                case 2 -> getTotalChanges();
                case 3 -> isCreativeCannon() ? 1 : 0;
                case 4 -> statusCode;
                case 5 -> highSpeedMode ? 1 : 0;
                default -> 0;
            };
        }

        @Override
        public void set(int index, int value) {
            switch (index) {
                case 0 -> running = value != 0;
                case 1 -> currentIndex = value;
                case 4 -> statusCode = value;
                case 5 -> highSpeedMode = value != 0;
            }
        }

        @Override
        public int getCount() {
            return 6;
        }
    };

    public BlueprintCannonBlockEntity(BlockPos pos, BlockState blockState) {
        super(SmartBuilderMod.BLUEPRINT_CANNON_BE.get(), pos, blockState);
    }

    public boolean isCreativeCannon() {
        return getBlockState().is(SmartBuilderMod.CREATIVE_BLUEPRINT_CANNON_BLOCK.get());
    }

    public ItemStackHandler getInventory() {
        return inventory;
    }

    public IItemHandler getExternalItemHandler() {
        return inventory;
    }

    public String getMissingMaterialName() {
        return missingMaterialName;
    }

    private BlueprintData getActiveBlueprint() {
        ItemStack stack = inventory.getStackInSlot(SLOT_BLUEPRINT);
        if (stack.isEmpty() || !(stack.getItem() instanceof BlueprintItem)) {
            return BlueprintData.EMPTY;
        }
        return BlueprintItem.getBlueprint(stack);
    }

    public int getTotalChanges() {
        return getActiveBlueprint().changes().size();
    }

    public void toggleRunning() {
        BlueprintData bp = getActiveBlueprint();
        if (bp.changes().isEmpty()) {
            running = false;
            statusCode = STATUS_IDLE;
            syncToClient();
            return;
        }
        if (currentIndex >= bp.changes().size()) {
            currentIndex = 0;
        }
        running = !running;
        statusCode = running ? STATUS_BUILDING : STATUS_IDLE;
        missingMaterialName = "";
        setChanged();
        syncToClient();
    }

    public void resetProgress() {
        running = false;
        currentIndex = 0;
        statusCode = STATUS_IDLE;
        missingMaterialName = "";
        setChanged();
        syncToClient();
    }

    public void toggleHighSpeedMode() {
        highSpeedMode = !highSpeedMode;
        if (highSpeedMode) {
            tickCooldown = 0;
        }
        setChanged();
        syncToClient();
    }

    public static void serverTick(Level level, BlockPos pos, BlockState state, BlueprintCannonBlockEntity be) {
        if (!be.running) {
            return;
        }
        BlueprintData bp = be.getActiveBlueprint();
        if (bp.changes().isEmpty()) {
            be.running = false;
            be.statusCode = STATUS_IDLE;
            be.syncToClient();
            return;
        }

        boolean creative = be.isCreativeCannon();
        if (creative) {
            int batchLimit = Math.max(1, SmartBuilderConfig.COMMON.creativeCannonBlocksPerTick.get());
            int placedThisTick = 0;
            BlockPos lastPlacedPos = null;
            BlockState lastPlacedState = null;

            while (placedThisTick < batchLimit && be.currentIndex < bp.changes().size()) {
                BlueprintData.BlockChange change = bp.changes().get(be.currentIndex);
                BlockPos targetPos = change.worldPos(bp.origin());
                BlockState targetState = BlockStateUtil.parseOrAir(change.blockState());
                BlockState existing = level.getBlockState(targetPos);

                if (existing.equals(targetState)) {
                    be.currentIndex++;
                    continue;
                }

                // Creative Cannon: always free, prints up to batchLimit blocks per tick!
                level.setBlock(targetPos, targetState, 3);
                be.currentIndex++;
                placedThisTick++;
                lastPlacedPos = targetPos;
                lastPlacedState = targetState;
            }

            if (placedThisTick > 0 && lastPlacedPos != null) {
                be.statusCode = STATUS_BUILDING;
                be.missingMaterialName = "";
                if (level.getGameTime() % 4 == 0) {
                    level.playSound(null, pos, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.BLOCKS, 0.35f, 1.4f);
                    if (lastPlacedState != null) {
                        level.playSound(null, lastPlacedPos, lastPlacedState.getSoundType(level, lastPlacedPos, null).getPlaceSound(),
                                SoundSource.BLOCKS, 0.45f, 1.1f);
                    }
                }
                if (level instanceof ServerLevel serverLevel) {
                    PacketDistributor.sendToPlayersTrackingChunk(
                            serverLevel,
                            serverLevel.getChunkAt(pos).getPos(),
                            new CannonProjectilePayload(pos, lastPlacedPos)
                    );
                }
                be.setChanged();
            }
        } else {
            if (be.tickCooldown > 0) {
                be.tickCooldown--;
                return;
            }
            // Standard Blueprint Cannon: strictly survival (consumes required materials)
            be.tickCooldown = be.highSpeedMode ? 0 : Math.max(0, SmartBuilderConfig.COMMON.cannonTicksPerBlock.get() - 1);

            while (be.currentIndex < bp.changes().size()) {
                BlueprintData.BlockChange change = bp.changes().get(be.currentIndex);
                BlockPos targetPos = change.worldPos(bp.origin());
                BlockState targetState = BlockStateUtil.parseOrAir(change.blockState());
                BlockState existing = level.getBlockState(targetPos);

                if (existing.equals(targetState)) {
                    be.currentIndex++;
                    continue;
                }

                // Require material (air/clear requires no item)
                if (!targetState.isAir()) {
                    Item requiredItem = targetState.getBlock().asItem();
                    if (requiredItem != Items.AIR) {
                        if (!be.consumeRequiredItem(level, pos, requiredItem)) {
                            be.statusCode = STATUS_MISSING_MATERIAL;
                            String itemName = targetState.getBlock().getName().getString();
                            if (!itemName.equals(be.missingMaterialName)) {
                                be.missingMaterialName = itemName;
                                be.syncToClient();
                            }
                            return;
                        }
                    }
                }

                // Fire the block!
                level.setBlock(targetPos, targetState, 3);
                be.currentIndex++;
                be.statusCode = STATUS_BUILDING;
                if (!be.missingMaterialName.isEmpty()) {
                    be.missingMaterialName = "";
                    be.syncToClient();
                }

                if (!be.highSpeedMode || (be.currentIndex % 3 == 0)) {
                    level.playSound(null, pos, SoundEvents.GENERIC_EXPLODE.value(), SoundSource.BLOCKS,
                            be.highSpeedMode ? 0.14f : 0.25f, 1.8f);
                    level.playSound(null, targetPos, targetState.getSoundType(level, targetPos, null).getPlaceSound(),
                            SoundSource.BLOCKS, 0.6f, 1.0f);
                }

                if (level instanceof ServerLevel serverLevel) {
                    PacketDistributor.sendToPlayersTrackingChunk(
                            serverLevel,
                            serverLevel.getChunkAt(pos).getPos(),
                            new CannonProjectilePayload(pos, targetPos)
                    );
                }

                be.setChanged();
                break;
            }
        }

        if (be.currentIndex >= bp.changes().size()) {
            be.running = false;
            be.statusCode = STATUS_DONE;
            be.missingMaterialName = "";
            level.playSound(null, pos, SoundEvents.PLAYER_LEVELUP, SoundSource.BLOCKS, 0.6f, 1.2f);
            be.setChanged();
            be.syncToClient();
        }
    }

    private boolean consumeRequiredItem(Level level, BlockPos cannonPos, Item required) {
        // 1. Check internal supply slots (1..9)
        for (int slot = 1; slot < TOTAL_SLOTS; slot++) {
            ItemStack stack = inventory.getStackInSlot(slot);
            if (!stack.isEmpty() && stack.is(required)) {
                inventory.extractItem(slot, 1, false);
                return true;
            }
        }

        // 2. Check adjacent chests/barrels/inventories
        for (Direction dir : Direction.values()) {
            BlockPos neighborPos = cannonPos.relative(dir);
            IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, neighborPos, dir.getOpposite());
            if (handler != null) {
                for (int slot = 0; slot < handler.getSlots(); slot++) {
                    ItemStack stack = handler.getStackInSlot(slot);
                    if (!stack.isEmpty() && stack.is(required)) {
                        ItemStack extracted = handler.extractItem(slot, 1, false);
                        if (!extracted.isEmpty()) {
                            return true;
                        }
                    }
                }
            }
        }

        return false;
    }

    public void dropContents(Level level, BlockPos pos) {
        SimpleContainer container = new SimpleContainer(TOTAL_SLOTS);
        for (int i = 0; i < TOTAL_SLOTS; i++) {
            container.setItem(i, inventory.getStackInSlot(i));
        }
        Containers.dropContents(level, pos, container);
    }

    private void syncToClient() {
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        tag.put("Inventory", inventory.serializeNBT(registries));
        tag.putBoolean("Running", running);
        tag.putBoolean("HighSpeedMode", highSpeedMode);
        tag.putInt("CurrentIndex", currentIndex);
        tag.putInt("StatusCode", statusCode);
        tag.putString("MissingMaterial", missingMaterialName);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        if (tag.contains("Inventory")) {
            inventory.deserializeNBT(registries, tag.getCompound("Inventory"));
        }
        running = tag.getBoolean("Running");
        highSpeedMode = tag.getBoolean("HighSpeedMode");
        currentIndex = tag.getInt("CurrentIndex");
        statusCode = tag.getInt("StatusCode");
        missingMaterialName = tag.getString("MissingMaterial");
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        // Only sync lightweight UI/status metadata to clients on chunk load!
        // Never serialize the full Inventory (which may hold large Blueprint items) into chunk packets,
        // avoiding Minecraft's 2MB NbtAccounter network packet limit.
        CompoundTag tag = new CompoundTag();
        tag.putBoolean("Running", running);
        tag.putBoolean("HighSpeedMode", highSpeedMode);
        tag.putInt("CurrentIndex", currentIndex);
        tag.putInt("StatusCode", statusCode);
        tag.putString("MissingMaterial", missingMaterialName);
        return tag;
    }

    @Nullable
    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public Component getDisplayName() {
        return Component.translatable(isCreativeCannon()
                ? "block.smartbuilder.creative_blueprint_cannon"
                : "block.smartbuilder.blueprint_cannon");
    }

    @Nullable
    @Override
    public AbstractContainerMenu createMenu(int containerId, Inventory playerInventory, Player player) {
        return new BlueprintCannonMenu(containerId, playerInventory, this, this.dataAccess);
    }
}
