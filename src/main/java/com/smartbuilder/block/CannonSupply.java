package com.smartbuilder.block;

import com.smartbuilder.network.CannonSupplyPayload.Report;
import com.smartbuilder.network.CannonSupplyPayload.Shortage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Containers;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Uses the same sided item handlers for the supply report and actual extraction. */
final class CannonSupply {
    private record Source(IItemHandler handler, int firstSlot) {}

    record Extraction(IItemHandler handler, int slot, ItemStack stack) {
        void refund(Level level, BlockPos cannonPos) {
            ItemStack remainder = handler.insertItem(slot, stack, false);
            if (!remainder.isEmpty()) {
                Containers.dropItemStack(level, cannonPos.getX() + 0.5, cannonPos.getY() + 1.0,
                        cannonPos.getZ() + 0.5, remainder);
            }
        }
    }

    private final ArrayList<Source> sources = new ArrayList<>();
    private int faces;

    CannonSupply(Level level, BlockPos cannonPos, IItemHandler buffer) {
        sources.add(new Source(buffer, 1));
        Set<BlockPos> seenChests = new HashSet<>();
        Set<IItemHandler> seenHandlers = Collections.newSetFromMap(new IdentityHashMap<>());
        seenHandlers.add(buffer);
        for (Direction side : Direction.values()) {
            BlockPos neighbor = cannonPos.relative(side);
            if (!level.isInWorldBounds(neighbor) || !level.hasChunkAt(neighbor)) continue;
            var state = level.getBlockState(neighbor);
            BlockPos chest = null;
            if (state.getBlock() instanceof ChestBlock && state.getValue(BlockStateProperties.CHEST_TYPE) != ChestType.SINGLE) {
                BlockPos other = neighbor.relative(ChestBlock.getConnectedDirection(state));
                // A double chest handler can query both halves. Avoid loading the second chunk for a supply scan.
                if (!level.hasChunkAt(other)) continue;
                var paired = level.getBlockState(other);
                if (paired.is(state.getBlock()) && paired.getValue(BlockStateProperties.CHEST_TYPE) != ChestType.SINGLE
                        && ChestBlock.getConnectedDirection(paired) == ChestBlock.getConnectedDirection(state).getOpposite()) {
                    chest = neighbor.compareTo(other) <= 0 ? neighbor : other;
                }
            }
// @neo
            IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, neighbor, side.getOpposite());
// @forge
//|            var adjacent = level.getBlockEntity(neighbor);
//|            IItemHandler handler = adjacent == null ? null : adjacent.getCapability(net.minecraftforge.common.capabilities.ForgeCapabilities.ITEM_HANDLER, side.getOpposite()).orElse(null);
// @end
            if (handler == null) continue;
            faces |= 1 << side.get3DDataValue();
            if (seenHandlers.add(handler) && (chest == null || seenChests.add(chest))) sources.add(new Source(handler, 0));
        }
    }

    Extraction takeOne(Item item) {
        for (Source source : sources) {
            IItemHandler handler = source.handler();
            for (int slot = source.firstSlot(); slot < handler.getSlots(); slot++) {
                if (!handler.getStackInSlot(slot).is(item)) continue;
                ItemStack taken = handler.extractItem(slot, 1, false);
                if (!taken.isEmpty()) return new Extraction(handler, slot, taken);
            }
        }
        return null;
    }

    Report report(Map<Item, Integer> needed, boolean scanning, boolean unloaded, Item firstMissing) {
        Map<Item, Integer> stock = new HashMap<>();
        if (!needed.isEmpty()) {
            for (Source source : sources) {
                IItemHandler handler = source.handler();
                for (int slot = source.firstSlot(); slot < handler.getSlots(); slot++) {
                    ItemStack visible = handler.getStackInSlot(slot);
                    if (visible.isEmpty() || !needed.containsKey(visible.getItem())) continue;
                    // Simulate the same single-item extraction used during printing, including output-only sides.
                    ItemStack extractable = handler.extractItem(slot, 1, true);
                    if (extractable.is(visible.getItem())) stock.merge(visible.getItem(), visible.getCount(), Integer::sum);
                }
            }
        }
        return shortages(faces, needed, stock, scanning, unloaded, firstMissing);
    }

    static Report shortages(int faces, Map<Item, Integer> needed, Map<Item, Integer> stock,
                            boolean scanning, boolean unloaded, Item firstMissing) {
        var shortages = new ArrayList<Shortage>();
        needed.forEach((item, total) -> {
            int available = stock.getOrDefault(item, 0);
            if (available < total) shortages.add(new Shortage(item, available, total));
        });
        shortages.sort(Comparator.comparing((Shortage shortage) -> shortage.item() != firstMissing)
                .thenComparing(Comparator.comparingInt((Shortage shortage) -> shortage.needed() - shortage.available()).reversed())
                .thenComparing(shortage -> shortage.item().getDescriptionId()));
        return new Report(faces, scanning, unloaded, shortages.size(),
                List.copyOf(shortages));
    }
}
