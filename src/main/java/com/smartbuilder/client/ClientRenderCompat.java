package com.smartbuilder.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.renderer.RenderType;

/**
 * Client-only cross-loader rendering and widget compatibility helpers (NeoForge 1.21.1 / Forge 1.20.1).
 * Centralizes API differences so forge1201/shared.gradle does not need fragile source regexes.
 */
public final class ClientRenderCompat {

    private ClientRenderCompat() {}

    public static void addLineVertex(
            VertexConsumer vc, PoseStack.Pose pose,
            float x, float y, float z,
            float r, float g, float b, float a,
            float nx, float ny, float nz
    ) {
// @neo
        vc.addVertex(pose, x, y, z).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
// @forge
//|        vc.vertex(pose.pose(), x, y, z).color(r, g, b, a).normal(pose.normal(), nx, ny, nz).endVertex();
// @end
    }

    public static void addColorVertex(
            VertexConsumer vc, PoseStack.Pose pose,
            float x, float y, float z,
            float r, float g, float b, float a
    ) {
// @neo
        vc.addVertex(pose, x, y, z).setColor(r, g, b, a);
// @forge
//|        vc.vertex(pose.pose(), x, y, z).color(r, g, b, a).endVertex();
// @end
    }

    public static void addColorVertex(
            VertexConsumer vc, PoseStack.Pose pose,
            float x, float y, float z,
            int argb
    ) {
// @neo
        vc.addVertex(pose, x, y, z).setColor(argb);
// @forge
//|        vc.vertex(pose.pose(), x, y, z).color(argb).endVertex();
// @end
    }

    public static RenderType debugQuadsRenderType() {
// @neo
        return RenderType.debugStructureQuads();
// @forge
//|        return RenderType.debugQuads();
// @end
    }

    public static void pushModelView() {
// @neo
        RenderSystem.getModelViewStack().pushMatrix();
// @forge
//|        RenderSystem.getModelViewStack().pushPose();
// @end
    }

    public static void setModelViewIdentity() {
// @neo
        RenderSystem.getModelViewStack().identity();
// @forge
//|        RenderSystem.getModelViewStack().setIdentity();
// @end
    }

    public static void popModelView() {
// @neo
        RenderSystem.getModelViewStack().popMatrix();
// @forge
//|        RenderSystem.getModelViewStack().popPose();
// @end
    }

    public static void moveCursorToStart(EditBox box) {
// @neo
        box.moveCursorToStart(false);
// @forge
//|        box.moveCursorToStart();
// @end
    }
}
