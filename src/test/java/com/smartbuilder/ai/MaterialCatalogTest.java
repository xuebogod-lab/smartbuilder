package com.smartbuilder.ai;

import com.google.gson.JsonParser;
import com.smartbuilder.ai.MaterialCatalog.Row;
import com.smartbuilder.ai.ModpackBlockMatcher.Scope;
import com.smartbuilder.ai.ModpackBlockMatcher.TextureFeel;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class MaterialCatalogTest {
    private final List<Row> rows = List.of(
            new Row("create:blue_stairs", "\u84dd\u94dc", "create:blue", TextureFeel.METAL, List.of("minecraft:stairs"), "#000000", "#ffffff", false, "sample"),
            new Row("create:red_stairs", "\u7ea2\u94dc", "create:red", TextureFeel.METAL, List.of("minecraft:stairs"), "#ffffff", "#000000", false, "sample"),
            new Row("test:trim", "\u7ea2\u94dc", "test:red", TextureFeel.METAL, List.of(), "#ffffff", "#000000", true, "map"));

    @Test void localizedNamesTagsAndMissingTags() {
        var q = JsonParser.parseString("{\"query\":\"\\u7ea2\\u94dc\"}").getAsJsonObject();
        assertTrue(MaterialCatalog.search(rows,q).contains("test:trim"));
        q.addProperty("tag", "#minecraft:stairs");
        String found = MaterialCatalog.search(rows,q);
        assertTrue(found.contains("total=1"));
        assertTrue(found.contains("create:red_stairs"));
        q.addProperty("group_by", "mod");
        assertTrue(MaterialCatalog.search(rows,q).contains("create=1"));
    }

    @Test void surfaceAndPaginationChangeFirstChoice() {
        var q = JsonParser.parseString("{\"color\":\"#000000\",\"mod\":\"create\",\"limit\":1}").getAsJsonObject();
        String page = MaterialCatalog.search(rows,q);
        assertTrue(page.contains("next_offset=1"));
        assertTrue(page.contains("create:red_stairs"));
        assertFalse(page.contains("create:blue_stairs"));
        q.addProperty("offset",1);
        assertTrue(MaterialCatalog.search(rows,q).contains("create:blue_stairs"));
        q.addProperty("offset",0);
        q.addProperty("face","top");
        assertTrue(MaterialCatalog.search(rows,q).contains("create:blue_stairs"));
    }

    @Test void liveAcquisitionAndSavedSnapshot(@TempDir Path dir) throws Exception {
        var q = JsonParser.parseString("{\"shape\":\"STAIRS\",\"query\":\"minecraft:oak_stairs\"}").getAsJsonObject();
        MaterialCatalog.reset();
        assertTrue(MaterialCatalog.find(q, Scope.ACQUIRED, Set.of()).contains("total=0"));
        assertTrue(MaterialCatalog.find(q, Scope.ACQUIRED, Set.of(Blocks.OAK_STAIRS)).contains("minecraft:oak_stairs"));
        assertTrue(MaterialCatalog.advance(Long.MAX_VALUE, dir, "fixture", "en_us", List.of("vanilla")));
        Path file = dir.resolve("catalog.json");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!Files.exists(file) && System.nanoTime() < deadline) Thread.sleep(10);
        var root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertTrue(root.getAsJsonObject("blocks").has("minecraft:oak_stairs"));
        assertFalse(root.getAsJsonObject("blocks").has("minecraft:tnt"));
        assertTrue(MaterialCatalog.find(q, Scope.ALL_VANILLA, Set.of()).contains("ALL_MODPACK STAIRS matches: total=1"));
        q.addProperty("scope", "ALL_VANILLA");
        assertTrue(MaterialCatalog.find(q, Scope.ALL_VANILLA, Set.of()).contains("ALL_VANILLA STAIRS matches: total=1"));
        assertTrue(MaterialCatalog.find(new com.google.gson.JsonObject(), Scope.ACQUIRED, Set.of()).contains("total=0"));
        MaterialCatalog.reset();
    }
}
