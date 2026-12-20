package com.smartbuilder.network;

import com.smartbuilder.data.BlueprintData;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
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
    void enforcesPermissionAndCreativeAuthorization() {
        assertNull(CreateBlueprintPayload.checkAuthorization(0, false, 0, false));
        assertNotNull(CreateBlueprintPayload.checkAuthorization(0, false, 2, false));
        assertNull(CreateBlueprintPayload.checkAuthorization(2, false, 2, false));
        assertNotNull(CreateBlueprintPayload.checkAuthorization(0, false, 0, true));
        assertNull(CreateBlueprintPayload.checkAuthorization(0, true, 0, true));
        assertNull(CreateBlueprintPayload.checkAuthorization(2, false, 0, true));
    }

    @Test
    void enforcesBuildHeightAndDistanceForNonOperators() {
        assertNull(CreateBlueprintPayload.validateOrigin(
                new BlockPos(10, 64, 10), 4, 8, 4, 12, 65, 12, -64, 320, 512, false));
        assertNotNull(CreateBlueprintPayload.validateOrigin(
                new BlockPos(10, -65, 10), 4, 8, 4, 12, 0, 12, -64, 320, 512, false));
        assertNotNull(CreateBlueprintPayload.validateOrigin(
                new BlockPos(10, 315, 10), 4, 8, 4, 12, 300, 12, -64, 320, 512, false));
        assertNotNull(CreateBlueprintPayload.validateOrigin(
                new BlockPos(1000, 64, 0), 4, 8, 4, 0, 64, 0, -64, 320, 512, false));
        assertNull(CreateBlueprintPayload.validateOrigin(
                new BlockPos(1000, 64, 0), 4, 8, 4, 0, 64, 0, -64, 320, 512, true));
    }

    @Test
    void enforcesBlockPolicyAndNbtSmugglingGuards() {
        var forbidden = List.of(
                "minecraft:command_block",
                "minecraft:bedrock",
                "minecraft:barrier",
                "minecraft:spawner",
                "minecraft:tnt",
                "minecraft:lava",
                "minecraft:end_portal",
                "minecraft:shulker_box",
                "minecraft:chest{Items:[{id:\"minecraft:diamond\",Count:64b}]}",
                "minecraft:does_not_exist"
        );
        for (String state : forbidden) {
            BlueprintData bad = new BlueprintData("Bad", new BlockPos(0, 64, 0), 1, 1, 1,
                    List.of(new BlueprintData.BlockChange(0, 0, 0, state)));
            assertNotNull(CreateBlueprintPayload.validateBlueprint(bad, 10, false, Set.of()),
                    "Expected rejection for " + state);
        }

        // Allowed survival building & approved furniture/beds
        for (String state : List.of("minecraft:stone", "minecraft:air", "minecraft:water",
                "minecraft:chest", "minecraft:red_bed[part=foot]")) {
            BlueprintData ok = new BlueprintData("Ok", new BlockPos(0, 64, 0), 1, 1, 1,
                    List.of(new BlueprintData.BlockChange(0, 0, 0, state)));
            assertNull(CreateBlueprintPayload.validateBlueprint(ok, 10, false, Set.of()),
                    "Expected allow for " + state);
        }

        // Admin blacklist exact & wildcard
        Set<String> blacklist = BlueprintBlockPolicy.parseBlacklist("minecraft:diamond_block, somemod:*");
        BlueprintData diamond = new BlueprintData("Diamond", new BlockPos(0, 64, 0), 1, 1, 1,
                List.of(new BlueprintData.BlockChange(0, 0, 0, "minecraft:diamond_block")));
        assertNotNull(CreateBlueprintPayload.validateBlueprint(diamond, 10, false, blacklist));
        assertNull(CreateBlueprintPayload.validateBlueprint(diamond, 10, true, blacklist));
        assertTrue(BlueprintBlockPolicy.matchesBlacklist(
                net.minecraft.resources.ResourceLocation.tryParse("somemod:anything"), blacklist));

        // OP+Creative may place command blocks (but still no NBT smuggling)
        BlueprintData cmd = new BlueprintData("Cmd", new BlockPos(0, 64, 0), 1, 1, 1,
                List.of(new BlueprintData.BlockChange(0, 0, 0, "minecraft:command_block")));
        assertNull(CreateBlueprintPayload.validateBlueprint(cmd, 10, true, Set.of()));
        BlueprintData cmdNbt = new BlueprintData("CmdNbt", new BlockPos(0, 64, 0), 1, 1, 1,
                List.of(new BlueprintData.BlockChange(0, 0, 0, "minecraft:command_block{Command:\"op x\"}")));
        assertNotNull(CreateBlueprintPayload.validateBlueprint(cmdNbt, 10, true, Set.of()));
    }
}
