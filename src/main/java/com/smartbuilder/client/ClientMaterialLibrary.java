package com.smartbuilder.client;

import com.smartbuilder.ai.BlockSurfaceColorIndex;
import com.smartbuilder.ai.MaterialCatalog;
import com.smartbuilder.ai.ModpackBlockMatcher;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ClientMaterialLibrary {
    private ClientMaterialLibrary() {}
    private static final AtomicBoolean dirty = new AtomicBoolean(true);
    private static int version;
    private static boolean ready;
    private static List<String> packs = List.of();

    public static void invalidate() { dirty.set(true); }

    public static void tick() {
        Minecraft mc = Minecraft.getInstance();
        if (dirty.getAndSet(false)) {
            ModpackBlockMatcher.invalidateTags();
            MaterialCatalog.reset();
            version = 0;
            ready = false;
        }
        if (mc.level == null || mc.player == null) return;
        int resources = BlockSurfaceColorIndex.getResourceVersion();
        if (version != resources) {
            version = resources;
            ready = false;
            MaterialCatalog.reset();
            packs = List.copyOf(mc.getResourcePackRepository().getSelectedIds());
        }
        if (!ready) {
            ready = MaterialCatalog.advance(System.nanoTime() + 2_000_000L,
                    mc.gameDirectory.toPath().resolve("smartbuilder/work/materials"),
                    SharedConstants.getCurrentVersion().getName(), mc.getLanguageManager().getSelected(), packs);
        }
    }
}
