package com.smartbuilder.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.smartbuilder.ai.BlockSurfaceColorIndex;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client-dist-only texture sampler for BlockSurfaceColorIndex.
 * Samples actual active resource-pack PNG textures from BakedModel quads (UP + NORTH/EAST) in linear RGB.
 */
public final class ClientBlockTextureSampler {

    private static final Map<ResourceLocation, int[]> TEXTURE_RGB_CACHE = new ConcurrentHashMap<>();

    private ClientBlockTextureSampler() {}

    public static void clearCache() {
        TEXTURE_RGB_CACHE.clear();
    }

    @Nullable
    public static BlockSurfaceColorIndex.SurfaceColor sample(Block block, int resourceVersion) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getBlockRenderer() == null || mc.getResourceManager() == null) {
                return null;
            }
            BlockState state = block.defaultBlockState();
            BakedModel model = mc.getBlockRenderer().getBlockModel(state);
            if (model == null) return null;

            SampleResult topSample = sampleFace(model, state, Direction.UP, mc.getResourceManager());
            SampleResult sideSample = sampleFace(model, state, Direction.NORTH, mc.getResourceManager());
            if (sideSample == null) {
                sideSample = sampleFace(model, state, Direction.EAST, mc.getResourceManager());
            }
            if (sideSample == null) {
                sideSample = sampleFace(model, state, null, mc.getResourceManager());
            }
            if (topSample == null) {
                topSample = sideSample;
            }
            if (topSample == null || sideSample == null) {
                return null;
            }
            boolean approx = topSample.approximate || sideSample.approximate;
            String note = approx ? "texture_sampled_approx" : "texture_sampled_linear_rgb";
            return new BlockSurfaceColorIndex.SurfaceColor(
                    topSample.rgb[0], topSample.rgb[1], topSample.rgb[2],
                    sideSample.rgb[0], sideSample.rgb[1], sideSample.rgb[2],
                    approx,
                    note,
                    resourceVersion
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    private record SampleResult(int[] rgb, boolean approximate) {}

    @Nullable
    private static SampleResult sampleFace(BakedModel model, BlockState state, @Nullable Direction face, ResourceManager rm) {
        RandomSource rnd = RandomSource.create(42L);
        List<BakedQuad> quads = model.getQuads(state, face, rnd, ModelData.EMPTY, null);
        if ((quads == null || quads.isEmpty()) && face != null) {
            quads = model.getQuads(state, null, rnd, ModelData.EMPTY, null);
        }
        if (quads == null || quads.isEmpty()) {
            return null;
        }
        BakedQuad primary = quads.get(0);
        boolean approximate = quads.size() > 1 || primary.isTinted();
        TextureAtlasSprite sprite = primary.getSprite();
        if (sprite == null || sprite.contents() == null) {
            return null;
        }
        ResourceLocation spriteName = sprite.contents().name();
        if (spriteName == null) {
            return null;
        }
        if (sprite.contents().height() > sprite.contents().width()) {
            approximate = true;
        }

        int[] rgb = TEXTURE_RGB_CACHE.computeIfAbsent(spriteName, key -> sampleTexturePngLinearRgb(key, rm));
        if (rgb == null) {
            return null;
        }
        return new SampleResult(rgb, approximate);
    }

    @Nullable
    private static int[] sampleTexturePngLinearRgb(ResourceLocation spriteId, ResourceManager rm) {
        ResourceLocation texLoc = ResourceLocation.fromNamespaceAndPath(
                spriteId.getNamespace(),
                "textures/" + spriteId.getPath() + ".png"
        );
        Optional<Resource> resOpt = rm.getResource(texLoc);
        if (resOpt.isEmpty()) {
            return null;
        }
        try (InputStream is = resOpt.get().open(); NativeImage img = NativeImage.read(is)) {
            int w = img.getWidth();
            int h = Math.min(img.getHeight(), Math.max(1, w));
            double sumLinR = 0.0, sumLinG = 0.0, sumLinB = 0.0;
            long count = 0;

            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int abgr = img.getPixelRGBA(x, y);
                    int a = (abgr >>> 24) & 0xFF;
                    if (a < 16) continue;
                    int r = abgr & 0xFF;
                    int g = (abgr >>> 8) & 0xFF;
                    int b = (abgr >>> 16) & 0xFF;
                    sumLinR += BlockSurfaceColorIndex.srgbToLinear(r / 255.0);
                    sumLinG += BlockSurfaceColorIndex.srgbToLinear(g / 255.0);
                    sumLinB += BlockSurfaceColorIndex.srgbToLinear(b / 255.0);
                    count++;
                }
            }
            if (count == 0) {
                return null;
            }
            int outR = clampByte((int) Math.round(BlockSurfaceColorIndex.linearToSrgb(sumLinR / count) * 255.0));
            int outG = clampByte((int) Math.round(BlockSurfaceColorIndex.linearToSrgb(sumLinG / count) * 255.0));
            int outB = clampByte((int) Math.round(BlockSurfaceColorIndex.linearToSrgb(sumLinB / count) * 255.0));
            return new int[]{outR, outG, outB};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
