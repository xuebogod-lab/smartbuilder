package com.smartbuilder.client;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Shared isometric 3D mini-scene viewport renderer and 6-neighbor solid occlusion culler,
 * used by both PonderPreviewScreen and BlueprintEditorTableScreen.
 */
public final class MiniSceneViewportRenderer {

    public record VoxelEntry(int x, int y, int z, BlockState state) {}

    private static final Direction[] DIRECTIONS = Direction.values();

    private MiniSceneViewportRenderer() {}

    /**
     * Returns only visible voxels up to {@code maxY}, culling opaque full blocks whose
     * 6 neighbors (clamped at {@code maxY} so sliced top cross-sections stay visible) are all opaque.
     */
    public static List<VoxelEntry> cullOccluded(Map<BlockPos, BlockState> grid, int maxY) {
        List<VoxelEntry> visible = new ArrayList<>(Math.min(grid.size(), 4096));
        BlockPos.MutableBlockPos neighbor = new BlockPos.MutableBlockPos();
        for (Map.Entry<BlockPos, BlockState> entry : grid.entrySet()) {
            BlockPos pos = entry.getKey();
            if (pos.getY() > maxY) continue;
            BlockState state = entry.getValue();
            if (state == null || state.isAir()) continue;
            if (isOccluded(pos, state, grid, maxY, neighbor)) continue;
            visible.add(new VoxelEntry(pos.getX(), pos.getY(), pos.getZ(), state));
        }
        return visible;
    }

    public static boolean isOccluded(
            BlockPos pos,
            BlockState state,
            Map<BlockPos, BlockState> grid,
            int maxY,
            BlockPos.MutableBlockPos neighborCursor
    ) {
        if (!state.isSolidRender(EmptyBlockGetter.INSTANCE, pos)) {
            return false;
        }
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        for (Direction dir : DIRECTIONS) {
            int ny = y + dir.getStepY();
            if (ny > maxY) {
                return false;
            }
            neighborCursor.set(x + dir.getStepX(), ny, z + dir.getStepZ());
            BlockState adj = grid.get(neighborCursor);
            if (adj == null || !adj.isSolidRender(EmptyBlockGetter.INSTANCE, neighborCursor)) {
                return false;
            }
        }
        return true;
    }

    public static void render(
            GuiGraphics graphics,
            int scissorX1, int scissorY1, int scissorX2, int scissorY2,
            float centerScreenX, float centerScreenY,
            double worldCenterX, double worldCenterY, double worldCenterZ,
            int spanX, int spanY, int spanZ,
            int diagonalPadding,
            float yaw, float pitch, float scale,
            List<VoxelEntry> voxels,
            @Nullable BiConsumer<PoseStack, MultiBufferSource.BufferSource> overlayDrawer
    ) {
        graphics.enableScissor(scissorX1, scissorY1, scissorX2, scissorY2);

        float diagonal = new Vector3f(spanX + diagonalPadding, spanY + diagonalPadding, spanZ + diagonalPadding).length();
        float depthCompensation = Math.min(1.0f, 600.0f / Math.max(1.0f, diagonal * scale));

        PoseStack poseStack = graphics.pose();
        poseStack.pushPose();
        poseStack.translate(centerScreenX, centerScreenY, 450.0f);
        poseStack.last().pose().scale(1.0f, 1.0f, depthCompensation);
        poseStack.scale(scale, -scale, scale);
        poseStack.mulPose(Axis.XP.rotationDegrees(pitch));
        poseStack.mulPose(Axis.YP.rotationDegrees(yaw));
        poseStack.translate(-worldCenterX, -worldCenterY, -worldCenterZ);

        RenderSystem.enableDepthTest();
        Lighting.setupFor3DItems();

        MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        BlockRenderDispatcher dispatcher = Minecraft.getInstance().getBlockRenderer();

        for (VoxelEntry voxel : voxels) {
            poseStack.pushPose();
            poseStack.translate(voxel.x(), voxel.y(), voxel.z());
            dispatcher.renderSingleBlock(
                    voxel.state(),
                    poseStack,
                    bufferSource,
                    LightTexture.FULL_BRIGHT,
                    OverlayTexture.NO_OVERLAY
            );
            poseStack.popPose();
        }
        bufferSource.endBatch();

        if (overlayDrawer != null) {
            overlayDrawer.accept(poseStack, bufferSource);
            bufferSource.endBatch();
        }

        Lighting.setupForFlatItems();
        poseStack.popPose();
        graphics.disableScissor();
    }

    public static void drawCompassAxes(
            PoseStack poseStack,
            VertexConsumer lineConsumer,
            float ox, float oy, float oz,
            float axisLen
    ) {
        PoseStack.Pose last = poseStack.last();
        // +X Red (East)
        ClientRenderCompat.addLineVertex(lineConsumer, last, ox, oy, oz, 1.0f, 0.25f, 0.25f, 1.0f, 1, 0, 0);
        ClientRenderCompat.addLineVertex(lineConsumer, last, ox + axisLen, oy, oz, 1.0f, 0.25f, 0.25f, 1.0f, 1, 0, 0);
        // +Y Yellow (Up)
        ClientRenderCompat.addLineVertex(lineConsumer, last, ox, oy, oz, 1.0f, 0.9f, 0.25f, 1.0f, 0, 1, 0);
        ClientRenderCompat.addLineVertex(lineConsumer, last, ox, oy + axisLen, oz, 1.0f, 0.9f, 0.25f, 1.0f, 0, 1, 0);
        // +Z Blue (South)
        ClientRenderCompat.addLineVertex(lineConsumer, last, ox, oy, oz, 0.3f, 0.6f, 1.0f, 1.0f, 0, 0, 1);
        ClientRenderCompat.addLineVertex(lineConsumer, last, ox, oy, oz + axisLen, 0.3f, 0.6f, 1.0f, 1.0f, 0, 0, 1);
    }
}
