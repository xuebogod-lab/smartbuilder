package com.smartbuilder.ai;

import com.smartbuilder.data.SelectionBox;
import com.smartbuilder.platform.PlatformBridge;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Exports planned inner-box architecture directly to a standard Litematica / Forgematica
 * .litematic file inside <gameDir>/schematics/ with zero external dependencies.
 */
public final class LitematicExporter {

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private LitematicExporter() {}

    public record ExportResult(Path filePath, int totalBlocks, int paletteSize) {}

    public static ExportResult exportToSchematicsFolder(
            String title,
            SelectionBox innerBox,
            Map<BlockPos, BlockState> plannedLocalBlocks
    ) throws IOException {
        Minecraft mc = Minecraft.getInstance();
        Path schematicsDir = mc.gameDirectory.toPath().resolve("schematics").toAbsolutePath().normalize();
        Files.createDirectories(schematicsDir);

        String safeTitle = sanitizeFileName(title);
        String fileName = safeTitle + "_" + LocalDateTime.now().format(FILE_TS) + ".litematic";
        Path outFile = schematicsDir.resolve(fileName);

        String author = mc.player != null ? mc.player.getName().getString() : "SmartBuilder";
        ExportResult result = writeLitematic(outFile, title, author, innerBox, plannedLocalBlocks);
        SmartBuilderDebugLog.logInfo("Exported .litematic schematic: " + outFile
                + " (" + result.totalBlocks() + " blocks, " + result.paletteSize() + " palette entries)");
        return result;
    }

    public static ExportResult writeLitematic(
            Path outputPath,
            String title,
            String author,
            SelectionBox innerBox,
            Map<BlockPos, BlockState> plannedLocalBlocks
    ) throws IOException {
        int sx = innerBox.sizeX();
        int sy = innerBox.sizeY();
        int sz = innerBox.sizeZ();
        int totalVolume = sx * sy * sz;

        // Build BlockStatePalette (index 0 MUST be minecraft:air in Litematica)
        List<BlockState> palette = new ArrayList<>();
        Map<BlockState, Integer> paletteIndex = new HashMap<>();
        BlockState air = Blocks.AIR.defaultBlockState();
        palette.add(air);
        paletteIndex.put(air, 0);

        int[] stateIndices = new int[totalVolume];
        int nonAirCount = 0;

        for (Map.Entry<BlockPos, BlockState> entry : plannedLocalBlocks.entrySet()) {
            BlockPos p = entry.getKey();
            BlockState state = entry.getValue();
            if (state == null || state.isAir()) continue;
            int x = p.getX(), y = p.getY(), z = p.getZ();
            if (x < 0 || x >= sx || y < 0 || y >= sy || z < 0 || z >= sz) continue;

            int idx = paletteIndex.computeIfAbsent(state, s -> {
                palette.add(s);
                return palette.size() - 1;
            });
            // Litematica index order: (y * sizeZ + z) * sizeX + x
            int flatIndex = (y * sz + z) * sx + x;
            stateIndices[flatIndex] = idx;
            nonAirCount++;
        }

        // Bit-pack stateIndices using LitematicaBitArray layout (values may span 64-bit long boundaries)
        int bitsPerEntry = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, palette.size() - 1)));
        long totalBits = (long) totalVolume * bitsPerEntry;
        int longCount = (int) ((totalBits + 63L) / 64L);
        long[] packed = new long[longCount];
        long mask = (1L << bitsPerEntry) - 1L;

        for (int i = 0; i < totalVolume; i++) {
            long val = stateIndices[i] & mask;
            if (val == 0L) continue;
            long startBit = (long) i * bitsPerEntry;
            int startLong = (int) (startBit >>> 6);
            int bitOffset = (int) (startBit & 63L);
            packed[startLong] |= (val << bitOffset);
            if (bitOffset + bitsPerEntry > 64) {
                packed[startLong + 1] |= (val >>> (64 - bitOffset));
            }
        }

        ListTag paletteTag = new ListTag();
        for (BlockState s : palette) {
            paletteTag.add(NbtUtils.writeBlockState(s));
        }

        CompoundTag region = new CompoundTag();
        region.put("Position", vecTag(0, 0, 0));
        region.put("Size", vecTag(sx, sy, sz));
        region.put("BlockStatePalette", paletteTag);
        region.put("BlockStates", new LongArrayTag(packed));
        region.put("Entities", new ListTag());
        region.put("TileEntities", new ListTag());
        region.put("PendingBlockTicks", new ListTag());
        region.put("PendingFluidTicks", new ListTag());

        String regionName = (title == null || title.isBlank()) ? "SmartBuilder" : title;
        CompoundTag regions = new CompoundTag();
        regions.put(regionName, region);

        long now = System.currentTimeMillis();
        CompoundTag metadata = new CompoundTag();
        metadata.putString("Name", regionName);
        metadata.putString("Author", author == null || author.isBlank() ? "SmartBuilder" : author);
        metadata.putString("Description", "Generated by SmartBuilder AI");
        metadata.putInt("RegionCount", 1);
        metadata.putInt("TotalVolume", totalVolume);
        metadata.putInt("TotalBlocks", nonAirCount);
        metadata.putLong("TimeCreated", now);
        metadata.putLong("TimeModified", now);
        metadata.put("EnclosingSize", vecTag(sx, sy, sz));

        CompoundTag root = new CompoundTag();
        root.putInt("Version", 6);
        root.putInt("SubVersion", 1);
        root.putInt("MinecraftDataVersion", SharedConstants.getCurrentVersion().getDataVersion().getVersion());
        root.put("Metadata", metadata);
        root.put("Regions", regions);

        PlatformBridge.writeCompressedNbt(root, outputPath);
        return new ExportResult(outputPath, nonAirCount, palette.size());
    }

    private static CompoundTag vecTag(int x, int y, int z) {
        CompoundTag t = new CompoundTag();
        t.putInt("x", x);
        t.putInt("y", y);
        t.putInt("z", z);
        return t;
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) return "smartbuilder_build";
        String cleaned = raw.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (cleaned.length() > 40) cleaned = cleaned.substring(0, 40);
        return cleaned.isEmpty() ? "smartbuilder_build" : cleaned;
    }
}
