package com.smartbuilder.ai;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local block surface color index (Section 4 of Master Architect Spec).
 *
 * - On Client dist: delegates lazily to ClientBlockTextureSampler (active resource-pack BakedModel quads
 *   for TOP and SIDE faces, averaged in linear RGB space).
 * - On Dedicated Server / headless tests / biome-tinted or unsupported models: falls back safely to MapColor
 *   and flags approximate=true.
 * - Invalidates and bumps resourceVersion automatically on client resource-pack reload.
 */
public final class BlockSurfaceColorIndex {

    @FunctionalInterface
    public interface ClientSampler {
        @Nullable
        SurfaceColor sample(Block block, int resourceVersion);
    }

    public record SurfaceColor(
            int topR, int topG, int topB,
            int sideR, int sideG, int sideB,
            boolean approximate,
            String sourceNote,
            int resourceVersion
    ) {
        public int[] topRgb() { return new int[]{topR, topG, topB}; }
        public int[] sideRgb() { return new int[]{sideR, sideG, sideB}; }
    }

    private static final AtomicInteger RESOURCE_VERSION = new AtomicInteger(1);
    private static final Map<Block, SurfaceColor> CACHE = new ConcurrentHashMap<>();
    @Nullable
    private static volatile ClientSampler clientSampler = null;
    @Nullable
    private static volatile Runnable onReloadHook = null;

    private BlockSurfaceColorIndex() {}

    public static void setClientSampler(@Nullable ClientSampler sampler, @Nullable Runnable reloadHook) {
        clientSampler = sampler;
        onReloadHook = reloadHook;
    }

    public static int getResourceVersion() {
        return RESOURCE_VERSION.get();
    }

    /**
     * Called on client resource-pack reload so sampled texture colors refresh cleanly.
     */
    public static void invalidateOnResourceReload() {
        CACHE.clear();
        Runnable hook = onReloadHook;
        if (hook != null) {
            try { hook.run(); } catch (Throwable ignored) {}
        }
        int v = RESOURCE_VERSION.incrementAndGet();
        SmartBuilderDebugLog.logInfo("BlockSurfaceColorIndex invalidated on resource pack reload (version=" + v + ")");
    }

    public static SurfaceColor getSurfaceColor(Block block) {
        int ver = RESOURCE_VERSION.get();
        SurfaceColor cached = CACHE.get(block);
        if (cached != null && cached.resourceVersion() == ver) {
            return cached;
        }
        SurfaceColor computed = computeSurfaceColor(block, ver);
        CACHE.put(block, computed);
        return computed;
    }

    private static SurfaceColor computeSurfaceColor(Block block, int ver) {
        BlockState state = block.defaultBlockState();
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        int[] mapRgb = readMapColorRgb(state, id);

        boolean biomeTinted = block instanceof LeavesBlock
                || state.is(Blocks.GRASS_BLOCK)
                || (id != null && (id.getPath().contains("leaves") || id.getPath().contains("grass")));
        if (biomeTinted) {
            return new SurfaceColor(
                    mapRgb[0], mapRgb[1], mapRgb[2],
                    mapRgb[0], mapRgb[1], mapRgb[2],
                    true,
                    "mapcolor_biome_tint_fallback",
                    ver
            );
        }

        ClientSampler sampler = clientSampler;
        if (sampler != null) {
            try {
                SurfaceColor sampled = sampler.sample(block, ver);
                if (sampled != null) {
                    return sampled;
                }
            } catch (Throwable ignored) {
                // Fall back gracefully to MapColor
            }
        }

        return new SurfaceColor(
                mapRgb[0], mapRgb[1], mapRgb[2],
                mapRgb[0], mapRgb[1], mapRgb[2],
                true,
                "mapcolor_fallback",
                ver
        );
    }

    private static int[] readMapColorRgb(BlockState state, @Nullable ResourceLocation id) {
        MapColor mapColor = state.getMapColor(null, null);
        int rgb = mapColor != null ? mapColor.col : 0x808080;
        String path = id != null ? id.getPath().toLowerCase(Locale.ROOT) : "";
        if (rgb == 0 && !state.is(Blocks.OBSIDIAN) && !path.contains("black") && !path.contains("deepslate")) {
            rgb = 0x555555;
        }
        return new int[]{(rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF};
    }

    public static double srgbToLinear(double c) {
        return (c <= 0.04045) ? (c / 12.92) : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    public static double linearToSrgb(double l) {
        double clamped = Math.max(0.0, Math.min(1.0, l));
        return (clamped <= 0.0031308) ? (clamped * 12.92) : (1.055 * Math.pow(clamped, 1.0 / 2.4) - 0.055);
    }
}
