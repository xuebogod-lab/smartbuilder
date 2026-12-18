package com.smartbuilder.client;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.math.Axis;
import com.smartbuilder.ai.SceneBlockConnections;
import com.smartbuilder.ai.master.PonderCaptureCoordinator;
import com.smartbuilder.ai.master.ReviewView;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** Renders the requested project version into a separate framebuffer at a fixed pixel size. */
final class PonderReviewRenderer {
    private static final int WIDTH = 1920;
    private static final int HEIGHT = 1200;
    private static final Direction[] NEIGHBORS = Direction.values();

    private PonderReviewRenderer() {}

    static String capture(PonderCaptureCoordinator.CaptureRequest request, PonderCaptureCoordinator.CameraPose camera,
                          SelectionBox innerBox, Map<BlockPos, BlockState> terrain) throws IOException {
        Minecraft minecraft = Minecraft.getInstance();
        var projection = new Matrix4f(RenderSystem.getProjectionMatrix());
        var sorting = RenderSystem.getVertexSorting();
        float fogStart = RenderSystem.getShaderFogStart();
        float fogEnd = RenderSystem.getShaderFogEnd();
        TextureTarget target = null;
        ClientRenderCompat.pushModelView();
        try (ByteBufferBuilder buffer = new ByteBufferBuilder(1 << 20)) {
            target = new TextureTarget(WIDTH, HEIGHT, true, Minecraft.ON_OSX);
            target.setClearColor(0.30f, 0.36f, 0.43f, 1.0f);
            target.clear(Minecraft.ON_OSX);
            target.bindWrite(true);
            if (request.view().eye() != null) {
                RenderSystem.setProjectionMatrix(new Matrix4f().setPerspective((float)Math.toRadians(request.view().fov()),
                        (float)WIDTH / HEIGHT, 0.045f, 512f), VertexSorting.DISTANCE_TO_ORIGIN);
            } else {
                RenderSystem.setProjectionMatrix(new Matrix4f().setOrtho(0, WIDTH, HEIGHT, 0, 1, 65536), VertexSorting.ORTHOGRAPHIC_Z);
            }
            ClientRenderCompat.setModelViewIdentity();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setShaderFogStart(Float.MAX_VALUE);
            RenderSystem.setShaderFogEnd(Float.MAX_VALUE);
            RenderSystem.enableDepthTest();
            Lighting.setupFor3DItems();
            draw(minecraft, MultiBufferSource.immediate(buffer), request, camera, innerBox, terrain);
            try (NativeImage screenshot = Screenshot.takeScreenshot(target)) {
                return Base64.getEncoder().encodeToString(screenshot.asByteArray());
            }
        } finally {
            if (target != null) target.destroyBuffers();
            minecraft.getMainRenderTarget().bindWrite(true);
            ClientRenderCompat.popModelView();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setProjectionMatrix(projection, sorting);
            RenderSystem.setShaderFogStart(fogStart);
            RenderSystem.setShaderFogEnd(fogEnd);
            Lighting.setupForFlatItems();
        }
    }

    private static void draw(Minecraft minecraft, MultiBufferSource.BufferSource buffers,
                             PonderCaptureCoordinator.CaptureRequest request, PonderCaptureCoordinator.CameraPose camera,
                             SelectionBox innerBox, Map<BlockPos, BlockState> terrain) {
        SelectionBox frame = PonderCaptureCoordinator.framingBox(request.preset(), request.worldFocusBox(), request.worldTargetAnchor());
        int padding = request.preset() == PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA ? 14 : 8;
        var clip = new SelectionBox(frame.min().offset(-padding, -6, -padding), frame.max().offset(padding, 6, padding));
        Quaternionf rotation = Axis.XP.rotationDegrees(camera.pitch()).mul(Axis.YP.rotationDegrees(camera.yaw()));
        float scale = fit(frame, camera, rotation);
        var pose = new PoseStack();
        var view = request.view();
        var origin = innerBox.min();
        if (view.eye() != null) {
            var eye = view.eye();
            BlockPos center = origin.offset((int)Math.floor(eye.x), (int)Math.floor(eye.y), (int)Math.floor(eye.z));
            clip = new SelectionBox(center.offset(-48,-40,-48), center.offset(48,40,48));
            pose.mulPose(view.rotation());
            pose.translate(-eye.x, -eye.y, -eye.z);
        } else {
            pose.translate(WIDTH * 0.5f, HEIGHT * 0.5f, -32768);
            pose.scale(scale, -scale, scale);
            pose.mulPose(rotation);
            pose.translate(origin.getX()-camera.focusWorldX(), origin.getY()-camera.focusWorldY(), origin.getZ()-camera.focusWorldZ());
        }

        var preview = SceneBlockConnections.preview(request.previewInnerBlocks(), innerBox, minecraft.level);
        var scene = new Scene(origin, preview, terrain, view);
        var dispatcher = minecraft.getBlockRenderer();
        // In Fabulous mode the item-entity render layer can bind a different framebuffer.
        var itemTranslucent = RenderType.itemEntityTranslucentCull(TextureAtlas.LOCATION_BLOCKS);
        var offscreenTranslucent = RenderType.entityTranslucentCull(TextureAtlas.LOCATION_BLOCKS);
        MultiBufferSource blockBuffers = type -> buffers.getBuffer(type == itemTranslucent ? offscreenTranslucent : type);
        List<FluidSurface> fluids = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(clip.min(), clip.max())) {
            BlockState state = scene.stateAt(pos);
            if (state.isAir()) continue;
            if (!state.getFluidState().isEmpty()) {
                addFluidSurface(scene, pos, state, fluids);
            }
            if (state.getRenderShape() == RenderShape.INVISIBLE || isBuried(scene, pos, state)) continue;
            pose.pushPose();
            pose.translate(pos.getX()-origin.getX(), pos.getY()-origin.getY(), pos.getZ()-origin.getZ());
            dispatcher.renderSingleBlock(state, pose, blockBuffers, LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
            pose.popPose();
        }
        buffers.endBatch();
        var surfaceLayer = ClientRenderCompat.debugQuadsRenderType();
        VertexConsumer vertices = buffers.getBuffer(surfaceLayer);
        PoseStack.Pose lastPose = pose.last();
        for (FluidSurface surface : fluids) {
            float x = surface.pos().getX()-origin.getX();
            float y = surface.pos().getY()-origin.getY() + surface.height();
            float z = surface.pos().getZ()-origin.getZ();
            int color = surface.color();
            ClientRenderCompat.addColorVertex(vertices, lastPose, x, y, z, color);
            ClientRenderCompat.addColorVertex(vertices, lastPose, x, y, z + 1, color);
            ClientRenderCompat.addColorVertex(vertices, lastPose, x + 1, y, z + 1, color);
            ClientRenderCompat.addColorVertex(vertices, lastPose, x + 1, y, z, color);
        }
        buffers.endBatch();
    }

    private static float fit(SelectionBox box, PonderCaptureCoordinator.CameraPose camera, Quaternionf rotation) {
        float halfWidth = 0.5f;
        float halfHeight = 0.5f;
        var corner = new Vector3f();
        for (int x : new int[]{box.min().getX(), box.max().getX() + 1}) {
            for (int y : new int[]{box.min().getY(), box.max().getY() + 1}) {
                for (int z : new int[]{box.min().getZ(), box.max().getZ() + 1}) {
                    corner.set((float) (x - camera.focusWorldX()), (float) (y - camera.focusWorldY()),
                            (float) (z - camera.focusWorldZ())).rotate(rotation);
                    halfWidth = Math.max(halfWidth, Math.abs(corner.x));
                    halfHeight = Math.max(halfHeight, Math.abs(corner.y));
                }
            }
        }
        return Math.min(WIDTH / (2 * halfWidth), HEIGHT / (2 * halfHeight)) * 0.90f * camera.zoom();
    }

    private static boolean isBuried(Scene scene, BlockPos pos, BlockState state) {
        if (!state.isSolidRender(EmptyBlockGetter.INSTANCE, pos)) return false;
        for (Direction direction : NEIGHBORS) {
            BlockPos neighbor = pos.relative(direction);
            if (!scene.stateAt(neighbor).isSolidRender(EmptyBlockGetter.INSTANCE, neighbor)) return false;
        }
        return true;
    }

    private static void addFluidSurface(Scene scene, BlockPos pos, BlockState state, List<FluidSurface> fluids) {
        var fluid = state.getFluidState();
        BlockPos upperPos = pos.above();
        BlockState above = scene.stateAt(upperPos);
        if (!above.getFluidState().isEmpty() || above.isSolidRender(EmptyBlockGetter.INSTANCE, upperPos)) return;
        int color;
        if (fluid.getType() == Fluids.WATER || fluid.getType() == Fluids.FLOWING_WATER || fluid.is(FluidTags.WATER)) color = 0xAC357CC5;
        else if (fluid.getType() == Fluids.LAVA || fluid.getType() == Fluids.FLOWING_LAVA || fluid.is(FluidTags.LAVA)) color = 0xFFE4782C;
        else return;
        // Draw the exposed fluid surface. Minecraft's single-block model renderer omits liquids.
        fluids.add(new FluidSurface(pos.immutable(), fluid.getOwnHeight(), color));
    }

    private record FluidSurface(BlockPos pos, float height, int color) {}

    private record Scene(BlockPos origin, SceneBlockConnections.Preview preview, Map<BlockPos, BlockState> terrain, ReviewView view) {
        BlockState stateAt(BlockPos pos) {
            if (!view.visible(pos, origin)) return Blocks.AIR.defaultBlockState();
            BlockState edited = preview.planned().get(pos.subtract(origin));
            return edited != null ? edited : preview.contextState(pos, terrain.getOrDefault(pos, Blocks.AIR.defaultBlockState()));
        }
    }
}
