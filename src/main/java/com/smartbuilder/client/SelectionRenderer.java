package com.smartbuilder.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.SelectionBox;
import com.smartbuilder.data.WandSelectionData;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.item.MasterBuilderWandItem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

public final class SelectionRenderer {

    private SelectionRenderer() {}

    public static void onRenderLevelStage(RenderLevelStageEvent event) {
// @neo
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
// @forge
//|        // Forge 1.20.1 dispatches translucent terrain events per chunk-layer pass.
//|        // Draw the world overlay once outside terrain passes (including shader shadows).
//|        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
// @end
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null || mc.level == null) {
            return;
        }

        ItemStack held = player.getMainHandItem();
        if (!isRenderableTool(held)) {
            held = player.getOffhandItem();
        }

        if (held.getItem() instanceof MasterBuilderWandItem) {
            renderMasterWandSelection(event, MasterBuilderWandItem.getData(held));
        } else if (held.getItem() instanceof BuilderWandItem) {
            renderWandSelection(event, BuilderWandItem.getSelection(held));
        } else if (held.getItem() instanceof BlueprintItem) {
            BlueprintData bp = BlueprintItem.getBlueprint(held);
            if (!bp.changes().isEmpty()) {
                renderBox(event, bp.toSelectionBox(), 1.0f, 0.82f, 0.2f, 0.95f);
            }
        }
    }

    private static boolean isRenderableTool(ItemStack stack) {
        return stack.getItem() instanceof MasterBuilderWandItem
                || stack.getItem() instanceof BuilderWandItem
                || stack.getItem() instanceof BlueprintItem;
    }

    private static void renderMasterWandSelection(RenderLevelStageEvent event, MasterWandData data) {
        if (!data.showBounds() || data.center().isEmpty()) {
            return;
        }
        BlockPos origin = data.center().get();
        SelectionBox inner = data.getInnerBox().orElseThrow();
        SelectionBox outer = data.getOuterBox().orElseThrow();

        // Outer context box (Purple / Magenta) when in Dual Context Mode
        if (!data.soloMode() && data.outerMargin() > 0) {
            renderBox(event, outer, 0.85f, 0.35f, 1.0f, 0.80f);
        }

        // Inner build box (Radiant Gold translucent boundary walls + crisp wireframe)
        renderInnerBoxWithWalls(event, inner, 1.0f, 0.82f, 0.18f, 0.98f, 0.16f, 0.08f);

        // Highlight the center origin block + RGB direction axes (+X Red, +Y Yellow, +Z Blue)
        renderSingleBlock(event, origin, 0.95f, 0.55f, 1.0f, 1.0f);
        renderOriginAxes(event, origin, data);
    }

    private static void renderOriginAxes(RenderLevelStageEvent event, BlockPos origin, MasterWandData data) {
        PoseStack poseStack = event.getPoseStack();
        Vec3 cam = event.getCamera().getPosition();
        MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        VertexConsumer lines = bufferSource.getBuffer(RenderType.lines());

        poseStack.pushPose();
        poseStack.translate(origin.getX() - cam.x, origin.getY() - cam.y, origin.getZ() - cam.z);
        PoseStack.Pose pose = poseStack.last();
        drawAxis(pose, lines, 0.5f, 0.5f, 0.5f, 0.5f + Math.max(2.5f, Math.min(6f, data.eastPosX())), 0.5f, 0.5f, 1.0f, 0.25f, 0.25f);
        drawAxis(pose, lines, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f + Math.max(2.5f, Math.min(6f, data.upPosY())), 0.5f, 1.0f, 0.92f, 0.2f);
        drawAxis(pose, lines, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f + Math.max(2.5f, Math.min(6f, data.southPosZ())), 0.3f, 0.65f, 1.0f);
        poseStack.popPose();
        bufferSource.endBatch(RenderType.lines());
    }

    private static void drawAxis(PoseStack.Pose pose, VertexConsumer vc,
                                 float x1, float y1, float z1,
                                 float x2, float y2, float z2,
                                 float r, float g, float b) {
        float dx = x2 - x1, dy = y2 - y1, dz = z2 - z1;
        float len = (float) Math.max(1e-4, Math.sqrt(dx * dx + dy * dy + dz * dz));
        float nx = dx / len, ny = dy / len, nz = dz / len;
        ClientRenderCompat.addLineVertex(vc, pose, x1, y1, z1, r, g, b, 0.95f, nx, ny, nz);
        ClientRenderCompat.addLineVertex(vc, pose, x2, y2, z2, r, g, b, 0.95f, nx, ny, nz);
    }

    private static void renderWandSelection(RenderLevelStageEvent event, WandSelectionData data) {
        // Outer box (Cyan / Blue) — only shown in Dual Environment Mode
        if (!data.soloMode()) {
            if (data.getOuterBox().isPresent()) {
                renderBox(event, data.getOuterBox().get(), 0.2f, 0.85f, 1.0f, 0.95f);
            } else {
                data.outerPos1().ifPresent(p -> renderSingleBlock(event, p, 0.2f, 0.85f, 1.0f, 0.95f));
                data.outerPos2().ifPresent(p -> renderSingleBlock(event, p, 0.2f, 0.85f, 1.0f, 0.95f));
            }
            data.outerPos1().ifPresent(p -> renderSingleBlock(event, p, 0.0f, 0.6f, 1.0f, 0.85f));
            data.outerPos2().ifPresent(p -> renderSingleBlock(event, p, 0.4f, 0.95f, 1.0f, 0.85f));
        }

        // Inner box (Bright Green translucent boundary walls + crisp wireframe)
        if (data.getInnerBox().isPresent()) {
            renderInnerBoxWithWalls(event, data.getInnerBox().get(), 0.25f, 1.0f, 0.35f, 0.98f, 0.14f, 0.07f);
        } else {
            data.innerPos1().ifPresent(p -> renderSingleBlock(event, p, 0.25f, 1.0f, 0.35f, 0.98f));
            data.innerPos2().ifPresent(p -> renderSingleBlock(event, p, 0.25f, 1.0f, 0.35f, 0.98f));
        }

        data.innerPos1().ifPresent(p -> renderSingleBlock(event, p, 0.1f, 0.9f, 0.2f, 0.9f));
        data.innerPos2().ifPresent(p -> renderSingleBlock(event, p, 0.6f, 1.0f, 0.3f, 0.9f));
    }

    private static void renderSingleBlock(RenderLevelStageEvent event, BlockPos pos, float r, float g, float b, float a) {
        renderBox(event, new SelectionBox(pos, pos), r, g, b, a);
    }

    private static void renderInnerBoxWithWalls(
            RenderLevelStageEvent event,
            SelectionBox box,
            float r, float g, float b,
            float lineAlpha,
            float wallAlpha,
            float capAlpha
    ) {
        PoseStack poseStack = event.getPoseStack();
        Vec3 cam = event.getCamera().getPosition();

        AABB wallAabb = new AABB(
                box.min().getX(), box.min().getY(), box.min().getZ(),
                box.max().getX() + 1.0, box.max().getY() + 1.0, box.max().getZ() + 1.0
        ).inflate(0.003);
        AABB lineAabb = wallAabb.inflate(0.003);

        MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();

        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);

        RenderType quadType = ClientRenderCompat.debugQuadsRenderType();
        VertexConsumer quads = bufferSource.getBuffer(quadType);
        renderTranslucentWalls(poseStack, quads, wallAabb, r, g, b, wallAlpha, capAlpha);
        bufferSource.endBatch(quadType);

        VertexConsumer lines = bufferSource.getBuffer(RenderType.lines());
        LevelRenderer.renderLineBox(poseStack, lines, lineAabb, r, g, b, lineAlpha);
        bufferSource.endBatch(RenderType.lines());

        poseStack.popPose();
    }

    /**
     * Renders semi-transparent double-sided boundary walls (4 vertical walls + subtle floor/ceiling)
     * using RenderType.debugStructureQuads() (NO_CULL, LEQUAL depth test, COLOR_WRITE).
     */
    public static void renderTranslucentWalls(
            PoseStack poseStack,
            VertexConsumer quads,
            AABB box,
            float r, float g, float b,
            float wallAlpha,
            float capAlpha
    ) {
        PoseStack.Pose pose = poseStack.last();
        float x0 = (float) box.minX, y0 = (float) box.minY, z0 = (float) box.minZ;
        float x1 = (float) box.maxX, y1 = (float) box.maxY, z1 = (float) box.maxZ;

        // North wall (z = z0)
        quad(pose, quads, x0, y0, z0, x1, y0, z0, x1, y1, z0, x0, y1, z0, r, g, b, wallAlpha);
        // South wall (z = z1)
        quad(pose, quads, x0, y0, z1, x0, y1, z1, x1, y1, z1, x1, y0, z1, r, g, b, wallAlpha);
        // West wall (x = x0)
        quad(pose, quads, x0, y0, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1, r, g, b, wallAlpha);
        // East wall (x = x1)
        quad(pose, quads, x1, y0, z0, x1, y0, z1, x1, y1, z1, x1, y1, z0, r, g, b, wallAlpha);

        if (capAlpha > 0.001f) {
            // Floor (y = y0)
            quad(pose, quads, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, r, g, b, capAlpha);
            // Ceiling (y = y1)
            quad(pose, quads, x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0, r, g, b, capAlpha);
        }
    }

    private static void quad(
            PoseStack.Pose pose, VertexConsumer vc,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            float x4, float y4, float z4,
            float r, float g, float b, float a
    ) {
        ClientRenderCompat.addColorVertex(vc, pose, x1, y1, z1, r, g, b, a);
        ClientRenderCompat.addColorVertex(vc, pose, x2, y2, z2, r, g, b, a);
        ClientRenderCompat.addColorVertex(vc, pose, x3, y3, z3, r, g, b, a);
        ClientRenderCompat.addColorVertex(vc, pose, x4, y4, z4, r, g, b, a);
    }

    private static void renderBox(RenderLevelStageEvent event, SelectionBox box, float r, float g, float b, float a) {
        PoseStack poseStack = event.getPoseStack();
        Vec3 cam = event.getCamera().getPosition();

        AABB aabb = new AABB(
                box.min().getX(), box.min().getY(), box.min().getZ(),
                box.max().getX() + 1.0, box.max().getY() + 1.0, box.max().getZ() + 1.0
        ).inflate(0.005);

        MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        VertexConsumer consumer = bufferSource.getBuffer(RenderType.lines());

        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);
        LevelRenderer.renderLineBox(poseStack, consumer, aabb, r, g, b, a);
        poseStack.popPose();

        bufferSource.endBatch(RenderType.lines());
    }
}
