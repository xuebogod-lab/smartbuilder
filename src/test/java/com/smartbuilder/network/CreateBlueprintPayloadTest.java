package com.smartbuilder.network;

import com.smartbuilder.data.BlueprintData;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CreateBlueprintPayloadTest {

    @Test
    void acceptsValidBlueprintWithinBoundsAndVolume() {
        BlueprintData valid = new BlueprintData(
                "Cottage",
                new BlockPos(10, 64, -20),
                4, 5, 4,
                List.of(
                        new BlueprintData.BlockChange(0, 0, 0, "minecraft:stone"),
                        new BlueprintData.BlockChange(3, 4, 3, "minecraft:oak_planks")
                )
        );
        assertNull(CreateBlueprintPayload.validateBlueprint(valid, 80));
    }

    @Test
    void rejectsEmptyInvalidDimensionsExcessVolumeAndOutOfBoundsOffsets() {
        var change = new BlueprintData.BlockChange(0, 0, 0, "minecraft:stone");

        assertNotNull(CreateBlueprintPayload.validateBlueprint(BlueprintData.EMPTY, 1000));
        assertNotNull(CreateBlueprintPayload.validateBlueprint(
                new BlueprintData("BadDim", BlockPos.ZERO, 0, 2, 2, List.of(change)), 1000));
        assertNotNull(CreateBlueprintPayload.validateBlueprint(
                new BlueprintData("TooWide", BlockPos.ZERO, CreateBlueprintPayload.MAX_DIMENSION + 1, 1, 1, List.of(change)), 10_000_000));
        assertNotNull(CreateBlueprintPayload.validateBlueprint(
                new BlueprintData("TooLargeVol", BlockPos.ZERO, 10, 10, 10, List.of(change)), 500));
        assertNotNull(CreateBlueprintPayload.validateBlueprint(
                new BlueprintData("OutOfBounds", BlockPos.ZERO, 2, 2, 2,
                        List.of(new BlueprintData.BlockChange(2, 0, 0, "minecraft:stone"))), 1000));
        assertNotNull(CreateBlueprintPayload.validateBlueprint(
                new BlueprintData("NegativeOffset", BlockPos.ZERO, 2, 2, 2,
                        List.of(new BlueprintData.BlockChange(-1, 0, 0, "minecraft:stone"))), 1000));
        assertNotNull(CreateBlueprintPayload.validateBlueprint(
                new BlueprintData("BlankState", BlockPos.ZERO, 2, 2, 2,
                        List.of(new BlueprintData.BlockChange(0, 0, 0, ""))), 1000));
    }

    @Test
    void sanitizesBlankAndOversizedTitles() {
        var change = new BlueprintData.BlockChange(0, 0, 0, "minecraft:stone");
        var blank = CreateBlueprintPayload.sanitizeTitle(new BlueprintData("   ", BlockPos.ZERO, 1, 1, 1, List.of(change)));
        assertEquals("AI Blueprint", blank.title());

        String longTitle = "A".repeat(BlueprintData.MAX_TITLE_LENGTH + 50);
        var truncated = CreateBlueprintPayload.sanitizeTitle(new BlueprintData(longTitle, BlockPos.ZERO, 1, 1, 1, List.of(change)));
        assertEquals(BlueprintData.MAX_TITLE_LENGTH, truncated.title().length());
    }

    @Test
    void enforcesPerPlayerCreationCooldown() {
        UUID playerId = UUID.randomUUID();
        long t0 = 10_000_000_000L;
        assertTrue(CreateBlueprintPayload.tryConsumeCooldown(playerId, t0));
        assertFalse(CreateBlueprintPayload.tryConsumeCooldown(playerId, t0 + CreateBlueprintPayload.CREATE_COOLDOWN_NANOS - 1));
        assertTrue(CreateBlueprintPayload.tryConsumeCooldown(playerId, t0 + CreateBlueprintPayload.CREATE_COOLDOWN_NANOS));
    }

    @Test
    void enlargedConfigCapsAllowLargeMasterBlueprints() {
        assertEquals(16_777_216, com.smartbuilder.config.SmartBuilderConfig.MAX_OUTER_VOLUME_LIMIT);
        assertEquals(4_194_304, com.smartbuilder.config.SmartBuilderConfig.MAX_INNER_VOLUME_LIMIT);
        assertEquals(134_217_728, com.smartbuilder.config.SmartBuilderConfig.MASTER_MAX_OUTER_VOLUME_LIMIT);
        assertEquals(67_108_864, com.smartbuilder.config.SmartBuilderConfig.MASTER_MAX_INNER_VOLUME_LIMIT);
        assertTrue(com.smartbuilder.config.SmartBuilderConfig.MAX_INNER_VOLUME_LIMIT <= com.smartbuilder.config.SmartBuilderConfig.MAX_OUTER_VOLUME_LIMIT);
        assertTrue(com.smartbuilder.config.SmartBuilderConfig.MASTER_MAX_INNER_VOLUME_LIMIT <= com.smartbuilder.config.SmartBuilderConfig.MASTER_MAX_OUTER_VOLUME_LIMIT);

        var change = new BlueprintData.BlockChange(0, 0, 0, "minecraft:stone");
        BlueprintData large = new BlueprintData("MegaCity", BlockPos.ZERO, 400, 200, 400, List.of(change));
        assertNull(CreateBlueprintPayload.validateBlueprint(large, com.smartbuilder.config.SmartBuilderConfig.MASTER_MAX_INNER_VOLUME_LIMIT));
    }
}
