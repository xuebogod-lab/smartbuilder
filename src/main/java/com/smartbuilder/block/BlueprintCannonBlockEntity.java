package com.smartbuilder.block;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.BlockStateUtil;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.BlueprintMaterialEditor;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.network.CannonProjectilePayload;
import com.smartbuilder.network.CannonSupplyPayload;
import com.smartbuilder.platform.PlatformBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.resources.ResourceLocation;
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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class BlueprintCannonBlockEntity extends BlockEntity implements MenuProvider {

    public static final int SLOT_BLUEPRINT = 0;
    public static final int TOTAL_SLOTS = 10; // 0 = blueprint, 1..9 = supply buffer

    public static final int STATUS_IDLE = 0;
    public static final int STATUS_BUILDING = 1;
    public static final int STATUS_MISSING_MATERIAL = 2;
    public static final int STATUS_DONE = 3;
    public static final int STATUS_BLOCKED = 4;
    public static final int STATUS_UNDOING = 5;
    public static final int STATUS_UNDO_WAIT = 6;
    public static final int STATUS_UNDONE = 7;
    public static final int STATUS_UNDO_SKIPPED = 8;
    public static final int STATUS_PROTECTED = 9;
    public static final int DATA_COUNT = 9;
    private static final int SCAN_BATCH = 4096;
    private static final int UNDO_BATCH = 64;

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
            if (slot == SLOT_BLUEPRINT && level != null && !level.isClientSide()) {
                resetProgress();
            }
        }
    };

    private boolean running = false;
    private boolean highSpeedMode = false;
    private int currentIndex = 0;
    private int tickCooldown = 0;
    private int statusCode = STATUS_IDLE;
    private String missingMaterialName = ""; // Also read older saves with a literal name.
    private Item missingItem = Items.AIR;
    private final CannonUndoLog undoLog = new CannonUndoLog();
    private boolean newPrint = true;
    private boolean undoing;
    private int undoSkipped;
    private final Map<String, BlockState> targetStates = new HashMap<>();
    private final Map<Item, Integer> scannedNeeds = new HashMap<>();
    private final Map<Item, Integer> remainingNeeds = new HashMap<>();
    private final Map<List<Item>, Integer> scannedPriorityNeeds = new HashMap<>();
    private final Map<List<Item>, Integer> remainingPriorityNeeds = new HashMap<>();
    private BlueprintData planBlueprint;
    private BlueprintMaterialEditor.BlueprintSlotPlan slotPlan;
    private BlueprintData scannedBlueprint;
    private boolean scanning;
    private int scanIndex;
    private boolean scanUnloaded;
    private boolean reportUnloaded;
    private long repeatScanAt;
    private long reportTick = Long.MIN_VALUE;
    private CannonSupplyPayload.Report supplyReport = CannonSupplyPayload.EMPTY;

    public final ContainerData dataAccess = new ContainerData() {
        @Override
        public int get(int index) {
            return switch (index) {
                case 0 -> running ? 1 : 0;
                case 1 -> currentIndex & 0xffff;
                case 2 -> getTotalChanges() & 0xffff;
                case 3 -> isCreativeCannon() ? 1 : 0;
                case 4 -> statusCode;
                case 5 -> highSpeedMode ? 1 : 0;
                case 6 -> currentIndex >>> 16;
                case 7 -> getTotalChanges() >>> 16;
                case 8 -> !undoLog.isEmpty() ? 1 : 0;
                default -> 0;
            };
        }

        @Override
        public void set(int index, int value) {}

        @Override
        public int getCount() {
            return DATA_COUNT;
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
// @neo
// @forge
//|    private net.minecraftforge.common.util.LazyOptional<IItemHandler> capability = net.minecraftforge.common.util.LazyOptional.of(this::getExternalItemHandler);
//|    @Override public <T> net.minecraftforge.common.util.LazyOptional<T> getCapability(net.minecraftforge.common.capabilities.Capability<T> cap, net.minecraft.core.Direction side) {
//|        if (cap == net.minecraftforge.common.capabilities.ForgeCapabilities.ITEM_HANDLER && !isRemoved()) return capability.cast();
//|        return super.getCapability(cap, side);
//|    }
//|    @Override public void invalidateCaps() { super.invalidateCaps(); capability.invalidate(); }
//|    @Override public void reviveCaps() { super.reviveCaps(); capability = net.minecraftforge.common.util.LazyOptional.of(this::getExternalItemHandler); }
// @end

    public Component getMissingMaterial() {
        return missingItem == Items.AIR ? Component.literal(missingMaterialName) : missingItem.getDescription();
    }

    public int getUndoSkipped() {
        return undoSkipped;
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
        if (undoing || statusCode == STATUS_UNDO_WAIT) return;
        BlueprintData bp = getActiveBlueprint();
        if (bp.changes().isEmpty()) {
            running = false;
            statusCode = STATUS_IDLE;
            syncToClient();
            return;
        }
        if (currentIndex >= bp.changes().size()) resetProgress();
        tickCooldown = 0;
        running = !running;
        statusCode = running ? STATUS_BUILDING : STATUS_IDLE;
        clearMissing();
        setChanged();
        syncToClient();
    }

    public void resetProgress() {
        if (undoing || statusCode == STATUS_UNDO_WAIT) return;
        running = false;
        currentIndex = 0;
        statusCode = STATUS_IDLE;
        newPrint = true;
        tickCooldown = 0;
        targetStates.clear();
        planBlueprint = null;
        slotPlan = null;
        scannedBlueprint = null;
        remainingNeeds.clear();
        remainingPriorityNeeds.clear();
        scannedNeeds.clear();
        scannedPriorityNeeds.clear();
        repeatScanAt = 0;
        reportTick = Long.MIN_VALUE;
        clearMissing();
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
        if (be.undoing) {
            be.undoTick(level);
            return;
        }
        if (!be.running) {
            return;
        }
        BlueprintData bp = be.getActiveBlueprint();
        if (bp.changes().isEmpty()) {
            be.running = false;
            be.statusCode = STATUS_IDLE;
            be.setChanged();
            be.syncToClient();
            return;
        }

        boolean creative = be.isCreativeCannon();
        if (creative) {
            int batchLimit = Math.max(1, SmartBuilderConfig.COMMON.creativeCannonBlocksPerTick.get());
            int placedThisTick = 0;
            int scanned = 0;
            BlockPos lastPlacedPos = null;
            BlockState lastPlacedState = null;
            var plan = be.slotPlan(bp);

            while (placedThisTick < batchLimit && scanned < SCAN_BATCH && be.currentIndex < bp.changes().size()) {
                scanned++;
                BlueprintData.BlockChange change = bp.changes().get(be.currentIndex);
                var resolved = plan.resolve(be.currentIndex);
                if (resolved.skip()) {
                    be.currentIndex++;
                    be.setChanged();
                    continue;
                }
                BlockPos targetPos = change.worldPos(bp.origin());
                if (!level.isInWorldBounds(targetPos) || !level.getWorldBorder().isWithinBounds(targetPos)
                        || !level.hasChunkAt(targetPos) || level.isDebug()) {
                    be.pauseAt(STATUS_BLOCKED, Items.AIR);
                    return;
                }
                BlockState targetState = resolved.primaryState();
                if (targetState == null) {
                    be.currentIndex++;
                    be.setChanged();
                    continue;
                }
                BlockState existing = level.getBlockState(targetPos);

                if (existing.equals(targetState)) {
                    be.currentIndex++;
                    be.setChanged();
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
                    PlatformBridge.sendToPlayersTrackingChunk(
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
            be.tickCooldown = be.highSpeedMode ? 0 : Math.max(0, SmartBuilderConfig.COMMON.cannonTicksPerBlock.get() - 1);
            be.printNext(level, bp);
        }

        if (be.currentIndex >= bp.changes().size()) {
            be.running = false;
            be.statusCode = STATUS_DONE;
            be.clearMissing();
            level.playSound(null, pos, SoundEvents.PLAYER_LEVELUP, SoundSource.BLOCKS, 0.6f, 1.2f);
            be.setChanged();
            be.syncToClient();
        }
    }

    private BlueprintMaterialEditor.BlueprintSlotPlan slotPlan(BlueprintData bp) {
        if (planBlueprint != bp || slotPlan == null) {
            planBlueprint = bp;
            slotPlan = BlueprintMaterialEditor.compilePlan(bp);
        }
        return slotPlan;
    }

    private static List<Item> candidateItems(List<BlockState> states) {
        List<Item> items = new ArrayList<>(states.size());
        for (BlockState st : states) {
            if (!st.isAir()) {
                Item item = st.getBlock().asItem();
                if (item != Items.AIR && !items.contains(item)) {
                    items.add(item);
                }
            }
        }
        return List.copyOf(items);
    }

    private final BlueprintBeds beds = new BlueprintBeds();

    private BlueprintBeds.Mate bedMate(BlueprintData bp, BlockPos pos, BlockState target) {
        return beds.mate(bp, pos, target, i -> slotPlan(bp).resolve(i).primaryState());
    }

    private void printNext(Level level, BlueprintData bp) {
        var plan = slotPlan(bp);
        // Bound the work when a large stretch of the blueprint already matches the world.
        for (int skipped = 0; currentIndex < bp.changes().size() && skipped < SCAN_BATCH; skipped++) {
            var change = bp.changes().get(currentIndex);
            var resolved = plan.resolve(currentIndex);
            if (resolved.skip()) {
                currentIndex++;
                setChanged();
                continue;
            }
            BlockPos targetPos = change.worldPos(bp.origin());
            if (!level.isInWorldBounds(targetPos) || !level.getWorldBorder().isWithinBounds(targetPos)
                    || !level.hasChunkAt(targetPos) || level.isDebug()) {
                pauseAt(STATUS_BLOCKED, Items.AIR);
                return;
            }
            BlockState before = level.getBlockState(targetPos);
            if (resolved.candidates().contains(before)) {
                currentIndex++;
                setChanged();
                continue;
            }
            // Containers can drop their contents from onRemove. Preserve existing block entities in place.
            if (before.hasBlockEntity()) {
                pauseAt(STATUS_PROTECTED, Items.AIR);
                return;
            }

            // Place both bed halves together, charging one item whichever appears first.
            var mate = resolved.candidates().size() == 1 ? bedMate(bp, targetPos, resolved.primaryState()) : null;
            BlockState mateBefore = null;
            if (mate != null) {
                if (!level.isInWorldBounds(mate.pos()) || !level.getWorldBorder().isWithinBounds(mate.pos()) || !level.hasChunkAt(mate.pos())) {
                    pauseAt(STATUS_BLOCKED, Items.AIR);
                    return;
                }
                mateBefore = level.getBlockState(mate.pos());
                if (mateBefore == mate.state()) mate = null;
                else if (mateBefore.hasBlockEntity()) {
                    pauseAt(STATUS_PROTECTED, Items.AIR);
                    return;
                }
            }
            BlockState target = null;
            Item consumedItem = Items.AIR;
            CannonSupply.Extraction material = null;
            boolean multiPriority = resolved.candidates().size() > 1;

            if (!multiPriority) {
                target = resolved.candidates().get(0);
                Item needed = target.getBlock().asItem();
                if (!target.isAir() && needed != Items.AIR) {
                    material = new CannonSupply(level, worldPosition, inventory).takeOne(needed);
                    if (material == null) {
                        pauseAt(STATUS_MISSING_MATERIAL, needed);
                        return;
                    }
                    consumedItem = needed;
                }
            } else {
                var supply = new CannonSupply(level, worldPosition, inventory);
                for (BlockState candidate : resolved.candidates()) {
                    Item needed = candidate.getBlock().asItem();
                    if (candidate.isAir() || needed == Items.AIR) {
                        target = candidate;
                        break;
                    }
                    CannonSupply.Extraction taken = supply.takeOne(needed);
                    if (taken != null) {
                        target = candidate;
                        material = taken;
                        consumedItem = needed;
                        break;
                    }
                }
                if (target == null) {
                    pauseAt(STATUS_MISSING_MATERIAL, resolved.candidates().get(0).getBlock().asItem());
                    return;
                }
            }

            int flags = mate == null ? Block.UPDATE_ALL : Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            if (!level.setBlock(targetPos, target, flags)) {
                if (material != null) material.refund(level, worldPosition);
                pauseAt(STATUS_BLOCKED, Items.AIR);
                return;
            }
            if (mate != null && !level.setBlock(mate.pos(), mate.state(), Block.UPDATE_ALL)) {
                level.setBlock(targetPos, before, flags | Block.UPDATE_SUPPRESS_DROPS);
                if (material != null) material.refund(level, worldPosition);
                pauseAt(STATUS_BLOCKED, Items.AIR);
                return;
            }
            if (newPrint) {
                undoLog.clear();
                newPrint = false;
                undoSkipped = 0;
            }
            if (mate != null) {
                level.updateNeighborsAt(targetPos, target.getBlock());
                undoLog.record(mate.pos(), mateBefore, level.getBlockState(mate.pos()), blockEntityTag(level, mate.pos()));
            }
            undoLog.record(targetPos, before, level.getBlockState(targetPos), blockEntityTag(level, targetPos));
            if (material != null) {
                if (!multiPriority) {
                    remainingNeeds.computeIfPresent(consumedItem, (item, count) -> count > 1 ? count - 1 : null);
                    if (scanning && currentIndex < scanIndex) {
                        scannedNeeds.computeIfPresent(consumedItem, (item, count) -> count > 1 ? count - 1 : null);
                    }
                } else {
                    List<Item> groupKey = candidateItems(resolved.candidates());
                    if (!groupKey.isEmpty()) {
                        remainingPriorityNeeds.computeIfPresent(groupKey, (k, count) -> count > 1 ? count - 1 : null);
                        if (scanning && currentIndex < scanIndex) {
                            scannedPriorityNeeds.computeIfPresent(groupKey, (k, count) -> count > 1 ? count - 1 : null);
                        }
                    }
                }
            }
            currentIndex++;
            statusCode = STATUS_BUILDING;
            setChanged();
            if (!highSpeedMode || currentIndex % 3 == 0) {
                level.playSound(null, worldPosition, SoundEvents.GENERIC_EXPLODE.value(), SoundSource.BLOCKS,
                        highSpeedMode ? 0.14f : 0.25f, 1.8f);
                level.playSound(null, targetPos, target.getSoundType(level, targetPos, null).getPlaceSound(),
                        SoundSource.BLOCKS, 0.6f, 1.0f);
            }
            if (level instanceof ServerLevel serverLevel) {
                PlatformBridge.sendToPlayersTrackingChunk(serverLevel, serverLevel.getChunkAt(worldPosition).getPos(),
                        new CannonProjectilePayload(worldPosition, targetPos));
            }
            break;
        }
    }

    private void clearMissing() {
        missingItem = Items.AIR;
        missingMaterialName = "";
    }

    private void pauseAt(int status, Item item) {
        running = false;
        statusCode = status;
        clearMissing();
        missingItem = item;
        repeatScanAt = 0;
        reportTick = Long.MIN_VALUE;
        setChanged();
        syncToClient();
    }

    public void startUndo() {
        if (isCreativeCannon() || undoing || undoLog.isEmpty()) return;
        running = false;
        undoing = true;
        statusCode = STATUS_UNDOING;
        clearMissing();
        setChanged();
        syncToClient();
    }

    private void undoTick(Level level) {
        for (int count = 0; count < UNDO_BATCH && !undoLog.isEmpty(); count++) {
            var entry = undoLog.next();
            BlockPos pos = entry.getKey();
            if (level.isInWorldBounds(pos) && !level.hasChunkAt(pos)) {
                undoing = false;
                statusCode = STATUS_UNDO_WAIT;
                setChanged();
                syncToClient();
                return;
            }
            if (!level.isInWorldBounds(pos) || !level.getWorldBorder().isWithinBounds(pos)) {
                undoSkipped++;
                undoLog.advance();
                continue;
            }
            var change = entry.getValue();
            BlockState current = level.getBlockState(pos);
            CompoundTag data = blockEntityTag(level, pos);
            BlockState expected = change.after();
            // Adjacent printed blocks can change connection properties after a block was recorded.
            Block block = expected.getBlock();
            boolean connected = block instanceof FenceBlock || block instanceof FenceGateBlock || block instanceof WallBlock
                    || block instanceof IronBarsBlock || block instanceof StairBlock;
            boolean matches = change.matches(current, data) || (connected && current.is(expected.getBlock())
                    && data == null && Block.updateFromNeighbourShapes(expected, level, pos) == current);
            if (matches) {
                // The other bed half has its own undo entry and its own original terrain.
                int flags = block instanceof net.minecraft.world.level.block.BedBlock
                        ? Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE : Block.UPDATE_ALL;
                if (current != change.before() && !level.setBlock(pos, change.before(), flags | Block.UPDATE_SUPPRESS_DROPS)) {
                    undoSkipped++;
                }
            } else if (current != change.before() || data != null) {
                undoSkipped++;
            }
            undoLog.advance();
        }
        setChanged();
        if (undoLog.isEmpty()) {
            undoing = false;
            resetProgress();
            statusCode = undoSkipped == 0 ? STATUS_UNDONE : STATUS_UNDO_SKIPPED;
            setChanged();
            syncToClient();
        }
    }

    @Nullable
    private static CompoundTag blockEntityTag(Level level, BlockPos pos) {
        BlockEntity existing = level.getBlockEntity(pos);
        return existing == null ? null : existing.saveWithFullMetadata(level.registryAccess());
    }

    public CannonSupplyPayload.Report supplyReport(Level level) {
        long now = level.getGameTime();
        if (reportTick == now) return supplyReport;
        reportTick = now;
        BlueprintData bp = getActiveBlueprint();
        var source = new CannonSupply(level, worldPosition, inventory);
        if (bp.changes().isEmpty() || currentIndex >= bp.changes().size()) {
            supplyReport = source.report(Map.of(), false, false, Items.AIR);
            return supplyReport;
        }
        if (scannedBlueprint != bp) {
            scannedBlueprint = bp;
            scanning = false;
            remainingNeeds.clear();
            remainingPriorityNeeds.clear();
            reportUnloaded = false;
            repeatScanAt = 0;
        }
        if (!scanning && now >= repeatScanAt) {
            scanning = true;
            scanIndex = Math.max(0, currentIndex);
            scannedNeeds.clear();
            scannedPriorityNeeds.clear();
            scanUnloaded = false;
        }
        if (scanning) {
            var plan = slotPlan(bp);
            int end = Math.min(scanIndex + SCAN_BATCH, bp.changes().size());
            for (; scanIndex < end; scanIndex++) {
                if (scanIndex < currentIndex) continue;
                var change = bp.changes().get(scanIndex);
                var resolved = plan.resolve(scanIndex);
                if (resolved.skip()) continue;
                BlockPos pos = change.worldPos(bp.origin());
                if (!level.isInWorldBounds(pos)) continue;
                if (level.hasChunkAt(pos)) {
                    if (resolved.candidates().contains(level.getBlockState(pos))) continue;
                } else {
                    scanUnloaded = true;
                }
                if (resolved.candidates().size() == 1) {
                    BlockState target = resolved.candidates().get(0);
                    Item item = target.getBlock().asItem();
                    if (target.isAir() || item == Items.AIR) continue;
                    var mate = bedMate(bp, pos, target);
                    if (mate != null && mate.index() >= currentIndex && mate.index() < scanIndex
                            && (!level.hasChunkAt(mate.pos()) || level.getBlockState(mate.pos()) != mate.state())) continue;
                    scannedNeeds.merge(item, 1, Integer::sum);
                } else {
                    List<Item> groupKey = candidateItems(resolved.candidates());
                    if (!groupKey.isEmpty()) {
                        scannedPriorityNeeds.merge(groupKey, 1, Integer::sum);
                    }
                }
            }
            if (scanIndex >= bp.changes().size()) {
                remainingNeeds.clear();
                remainingNeeds.putAll(scannedNeeds);
                remainingPriorityNeeds.clear();
                remainingPriorityNeeds.putAll(scannedPriorityNeeds);
                scanning = false;
                reportUnloaded = scanUnloaded;
                repeatScanAt = now + 20;
            }
        }
        supplyReport = source.reportWithPriority(remainingNeeds, remainingPriorityNeeds, scanning, reportUnloaded, missingItem);
        return supplyReport;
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
        saveStatus(tag);
        tag.putBoolean("NewPrint", newPrint);
        tag.putBoolean("Undoing", undoing);
        if (!undoLog.isEmpty()) tag.put("UndoLog", undoLog.save());
    }

    private void saveStatus(CompoundTag tag) {
        tag.putString("MissingMaterial", missingMaterialName);
        tag.putString("MissingItem", BuiltInRegistries.ITEM.getKey(missingItem).toString());
        tag.putInt("UndoSkipped", undoSkipped);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        if (tag.contains("Inventory")) {
            inventory.deserializeNBT(registries, tag.getCompound("Inventory"));
        }
        running = tag.getBoolean("Running");
        highSpeedMode = tag.getBoolean("HighSpeedMode");
        currentIndex = Math.max(0, tag.getInt("CurrentIndex"));
        statusCode = tag.getInt("StatusCode");
        missingMaterialName = tag.getString("MissingMaterial");
        var itemId = ResourceLocation.tryParse(tag.getString("MissingItem"));
        missingItem = itemId == null ? Items.AIR : BuiltInRegistries.ITEM.get(itemId);
        undoSkipped = tag.getInt("UndoSkipped");
        if (tag.contains("Inventory")) {
            undoLog.load(tag.getCompound("UndoLog"));
            newPrint = !tag.contains("NewPrint") || tag.getBoolean("NewPrint");
            undoing = tag.getBoolean("Undoing") && !undoLog.isEmpty();
            // Older saves could be marked running while waiting for material.
            if (statusCode == STATUS_MISSING_MATERIAL) running = false;
        }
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
        saveStatus(tag);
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
