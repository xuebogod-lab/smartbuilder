package com.smartbuilder.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.smartbuilder.block.MasterArchitectMachineBlockEntity;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;

/**
 * Renders the Master Architect Machine's live 3D expansion wireframe (golden inner build box,
 * purple outer context box, and RGB origin compass axes) directly in the world, similar to Structure Blocks.
 */
public class MasterArchitectMachineRenderer implements BlockEntityRenderer<MasterArchitectMachineBlockEntity> {

    public MasterArchitectMachineRenderer(BlockEntityRendererProvider.Context context) {
    }

    @Override
    public void render(
            MasterArchitectMachineBlockEntity be,
            float partialTick,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int packedLight,
            int packedOverlay
    ) {
        if (!be.isShowBounds()) {
            return;
        }

        BlockPos origin = be.getBlockPos();
        SelectionBox inner = be.getInnerBox();
        SelectionBox outer = be.getOuterBox();

        VertexConsumer lines = bufferSource.getBuffer(RenderType.lines());

        // 1. Outer context box (Purple / Magenta) when in Dual Context Mode
        if (!be.isSoloMode() && be.getOuterMargin() > 0) {
            AABB outerLocal = toLocalAabb(origin, outer).inflate(0.01);
            LevelRenderer.renderLineBox(poseStack, lines, outerLocal, 0.85f, 0.35f, 1.0f, 0.80f);
        }

        // 2. Inner build box (Radiant Gold)
        AABB innerLocal = toLocalAabb(origin, inner).inflate(0.005);
        LevelRenderer.renderLineBox(poseStack, lines, innerLocal, 1.0f, 0.82f, 0.18f, 0.98f);

        // 3. RGB Direction Guides radiating from the machine origin (so players know +X East, +Y Up, +Z South)
        PoseStack.Pose pose = poseStack.last();
        drawAxis(pose, lines, 0.5f, 0.5f, 0.5f, 0.5f + Math.max(2.5f, Math.min(6f, be.getEastPosX())), 0.5f, 0.5f, 1.0f, 0.25f, 0.25f); // +X Red
        drawAxis(pose, lines, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f + Math.max(2.5f, Math.min(6f, be.getUpPosY())), 0.5f, 1.0f, 0.92f, 0.2f);   // +Y Yellow
        drawAxis(pose, lines, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f + Math.max(2.5f, Math.min(6f, be.getSouthPosZ())), 0.3f, 0.65f, 1.0f); // +Z Blue
    }

    private static AABB toLocalAabb(BlockPos origin, SelectionBox box) {
        return new AABB(
                box.min().getX() - origin.getX(),
                box.min().getY() - origin.getY(),
                box.min().getZ() - origin.getZ(),
                box.max().getX() - origin.getX() + 1.0,
                box.max().getY() - origin.getY() + 1.0,
                box.max().getZ() - origin.getZ() + 1.0
        );
    }

    private static void drawAxis(PoseStack.Pose pose, VertexConsumer vc,
                                 float x1, float y1, float z1,
                                 float x2, float y2, float z2,
                                 float r, float g, float b) {
        float dx = x2 - x1, dy = y2 - y1, dz = z2 - z1;
        float len = (float) Math.max(1e-4, Math.sqrt(dx * dx + dy * dy + dz * dz));
        float nx = dx / len, ny = dy / len, nz = dz / len;
        vc.addVertex(pose, x1, y1, z1).setColor(r, g, b, 0.95f).setNormal(pose, nx, ny, nz);
        vc.addVertex(pose, x2, y2, z2).setColor(r, g, b, 0.95f).setNormal(pose, nx, ny, nz);
    }

    @Override
    public boolean shouldRenderOffScreen(MasterArchitectMachineBlockEntity blockEntity) {
        return true;
    }

    @Override
    public int getViewDistance() {
        return 256;
    }

    @Override
    public AABB getRenderBoundingBox(MasterArchitectMachineBlockEntity blockEntity) {
        return AABB.INFINITE;
    }
}
