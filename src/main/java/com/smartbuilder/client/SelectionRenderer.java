package com.smartbuilder.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.SelectionBox;
import com.smartbuilder.data.WandSelectionData;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.item.BuilderWandItem;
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
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null || mc.level == null) {
            return;
        }

        ItemStack held = player.getMainHandItem();
        if (!(held.getItem() instanceof BuilderWandItem) && !(held.getItem() instanceof BlueprintItem)) {
            held = player.getOffhandItem();
        }

        if (held.getItem() instanceof BuilderWandItem wand) {
            renderWandSelection(event, BuilderWandItem.getSelection(held), wand.isMasterWand());
        } else if (held.getItem() instanceof BlueprintItem) {
            BlueprintData bp = BlueprintItem.getBlueprint(held);
            if (!bp.changes().isEmpty()) {
                renderBox(event, bp.toSelectionBox(), 1.0f, 0.82f, 0.2f, 0.95f);
            }
        }
    }

    private static void renderWandSelection(RenderLevelStageEvent event, WandSelectionData data, boolean masterMode) {
        // Outer box (Cyan for Standard Wand, Magenta-Purple for Master Wand)
        float or = masterMode ? 0.85f : 0.2f;
        float og = masterMode ? 0.35f : 0.85f;
        float ob = 1.0f;
        // Inner box (Bright Green for Standard Wand, Radiant Gold for Master Wand)
        float ir = masterMode ? 1.0f : 0.25f;
        float ig = masterMode ? 0.82f : 1.0f;
        float ib = masterMode ? 0.18f : 0.35f;

        if (!data.soloMode()) {
            if (data.getOuterBox().isPresent()) {
                renderBox(event, data.getOuterBox().get(), or, og, ob, 0.95f);
            } else {
                data.outerPos1().ifPresent(p -> renderSingleBlock(event, p, or, og, ob, 0.95f));
                data.outerPos2().ifPresent(p -> renderSingleBlock(event, p, or, og, ob, 0.95f));
            }
            data.outerPos1().ifPresent(p -> renderSingleBlock(event, p, or * 0.8f, og * 0.8f, ob, 0.85f));
            data.outerPos2().ifPresent(p -> renderSingleBlock(event, p, or, og, ob, 0.85f));
        }

        if (data.getInnerBox().isPresent()) {
            renderBox(event, data.getInnerBox().get(), ir, ig, ib, 0.98f);
        } else {
            data.innerPos1().ifPresent(p -> renderSingleBlock(event, p, ir, ig, ib, 0.98f));
            data.innerPos2().ifPresent(p -> renderSingleBlock(event, p, ir, ig, ib, 0.98f));
        }

        data.innerPos1().ifPresent(p -> renderSingleBlock(event, p, ir * 0.8f, ig * 0.9f, ib, 0.9f));
        data.innerPos2().ifPresent(p -> renderSingleBlock(event, p, ir, ig, ib * 0.8f, 0.9f));
    }

    private static void renderSingleBlock(RenderLevelStageEvent event, BlockPos pos, float r, float g, float b, float a) {
        renderBox(event, new SelectionBox(pos, pos), r, g, b, a);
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
