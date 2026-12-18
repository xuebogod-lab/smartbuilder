package com.smartbuilder.ai.master;

import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Coordinates version-bound per-module Ponder camera framing and asynchronous PNG captures
 * (Section 5 of Master Architect Spec), including active camera steering by the Vision Reviewer.
 */
public final class PonderCaptureCoordinator {

    public enum CameraPreset {
        OBLIQUE_OVERVIEW,
        ENTRANCE_FRONT,
        BACK_OVERVIEW,
        LEFT_SIDE,
        RIGHT_SIDE,
        SLOPE_FOOT_CLOSEUP,
        ANCHOR_CLOSEUP,
        TOP_DOWN,
        FULL_PANORAMA;

        public static CameraPreset parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return OBLIQUE_OVERVIEW;
            String s = raw.trim().toUpperCase(Locale.ROOT);
            if (s.contains("BACK") || s.contains("REAR") || s.contains("OPPOSITE")) return BACK_OVERVIEW;
            if (s.contains("LEFT")) return LEFT_SIDE;
            if (s.contains("RIGHT")) return RIGHT_SIDE;
            if (s.contains("TOP") || s.contains("BIRD") || s.contains("PLAN")) return TOP_DOWN;
            if (s.contains("ENTRANCE") || s.contains("FRONT") || s.contains("GATE")) return ENTRANCE_FRONT;
            if (s.contains("SLOPE") || s.contains("FOOT") || s.contains("BASE")) return SLOPE_FOOT_CLOSEUP;
            if (s.contains("ANCHOR") || s.contains("CLOSE") || s.contains("SEAM")) return ANCHOR_CLOSEUP;
            if (s.contains("PANORAMA") || s.contains("FULL") || s.contains("ALL")) return FULL_PANORAMA;
            return OBLIQUE_OVERVIEW;
        }
    }

    public record CameraPose(
            double focusWorldX,
            double focusWorldY,
            double focusWorldZ,
            float yaw,
            float pitch,
            float zoom,
            float focusMaxDim
    ) {}

    public record CaptureRequest(
            String taskId,
            String moduleId,
            int candidateVersion,
            CameraPreset preset,
            SelectionBox worldFocusBox,
            @Nullable BlockPos worldTargetAnchor,
            String anchorFacing,
            boolean includeSurroundingTerrain,
            Map<BlockPos, BlockState> previewInnerBlocks,
            @Nullable Float customYaw,
            @Nullable Float customPitch,
            @Nullable Float customZoom,
            ReviewView view,
            CompletableFuture<CaptureResult> future
    ) {}

    public record CaptureResult(
            String moduleId,
            int candidateVersion,
            CameraPreset preset,
            float actualYaw,
            float actualPitch,
            float actualZoom,
            @Nullable String pngBase64,
            @Nullable String failureReason
    ) {
        public boolean isSuccess() {
            return pngBase64 != null && !pngBase64.isBlank() && failureReason == null;
        }
    }

    /**
     * Abstraction allowing PonderSessionState/PonderPreviewScreen to execute captures in-game
     * and unit tests to inject mock captures or simulated timeouts cleanly.
     */
    public interface CaptureGateway {
        CompletableFuture<CaptureResult> capture(
                String taskId,
                String moduleId,
                int candidateVersion,
                CameraPreset preset,
                SelectionBox worldFocusBox,
                @Nullable BlockPos worldTargetAnchor,
                String anchorFacing,
                boolean includeSurroundingTerrain,
                Map<BlockPos, BlockState> previewInnerBlocks
        );

        default CompletableFuture<CaptureResult> captureWithOverrides(
                String taskId,
                String moduleId,
                int candidateVersion,
                CameraPreset preset,
                SelectionBox worldFocusBox,
                @Nullable BlockPos worldTargetAnchor,
                String anchorFacing,
                boolean includeSurroundingTerrain,
                Map<BlockPos, BlockState> previewInnerBlocks,
                @Nullable Float customYaw,
                @Nullable Float customPitch,
                @Nullable Float customZoom
        ) {
            return capture(taskId, moduleId, candidateVersion, preset, worldFocusBox,
                    worldTargetAnchor, anchorFacing, includeSurroundingTerrain, previewInnerBlocks);
        }

        default CompletableFuture<CaptureResult> captureView(String taskId, String moduleId, int candidateVersion,
                CameraPreset preset, SelectionBox box, @Nullable BlockPos anchor, String facing, boolean terrain,
                Map<BlockPos, BlockState> blocks, @Nullable Float yaw, @Nullable Float pitch, @Nullable Float zoom,
                ReviewView view) {
            return captureWithOverrides(taskId, moduleId, candidateVersion, preset, box, anchor, facing, terrain, blocks, yaw, pitch, zoom);
        }

        default void publishLivePreview(
                String statusLabel,
                Map<BlockPos, BlockState> compositeCompiledBlocks,
                com.smartbuilder.ai.VoxelScriptEngine.ScriptResult compositeVoxels,
                Map<String, com.smartbuilder.ai.BlueprintDslCompiler.PaletteEntry> palette
        ) {}
    }

    private PonderCaptureCoordinator() {}

    public static CameraPose computePose(
            CameraPreset preset,
            SelectionBox worldFocusBox,
            @Nullable BlockPos worldTargetAnchor,
            String anchorFacing
    ) {
        return computePose(preset, worldFocusBox, worldTargetAnchor, anchorFacing, null, null, null);
    }

    public static SelectionBox framingBox(CameraPreset preset, SelectionBox extent, @Nullable BlockPos targetAnchor) {
        if (preset != CameraPreset.ANCHOR_CLOSEUP || targetAnchor == null) return extent;
        return new SelectionBox(targetAnchor.offset(-8, -5, -8), targetAnchor.offset(8, 7, 8));
    }

    /**
     * Computes deterministic Ponder camera pose centered on the requested frame
     * so the entire module stays framed with margin (never cropped off-screen by edge anchors),
     * while honoring optional Vision-LLM-requested yaw/pitch/zoom overrides.
     */
    public static CameraPose computePose(
            CameraPreset preset,
            SelectionBox worldFocusBox,
            @Nullable BlockPos worldTargetAnchor,
            String anchorFacing,
            @Nullable Float customYaw,
            @Nullable Float customPitch,
            @Nullable Float customZoom
    ) {
        worldFocusBox = framingBox(preset, worldFocusBox, worldTargetAnchor);
        double cx = (worldFocusBox.min().getX() + worldFocusBox.max().getX() + 1) * 0.5;
        double cy = (worldFocusBox.min().getY() + worldFocusBox.max().getY() + 1) * 0.5;
        double cz = (worldFocusBox.min().getZ() + worldFocusBox.max().getZ() + 1) * 0.5;
        float maxDim = Math.max(6, Math.max(worldFocusBox.sizeX(), Math.max(worldFocusBox.sizeY(), worldFocusBox.sizeZ())));

        // OpenGL GUI ortho coords: yaw=0 looks from South (+Z) toward North (-Z)
        float frontYaw = switch (anchorFacing == null ? "south" : anchorFacing.toLowerCase(Locale.ROOT)) {
            case "north" -> 180.0f;
            case "east" -> -90.0f;
            case "west" -> 90.0f;
            default -> 0.0f; // south
        };

        CameraPose base = switch (preset) {
            case ENTRANCE_FRONT -> new CameraPose(cx, cy, cz, frontYaw + 18.0f, 22.0f, 1.12f, maxDim);
            case BACK_OVERVIEW -> new CameraPose(cx, cy, cz, frontYaw + 180.0f + 28.0f, 30.0f, 1.05f, maxDim);
            case LEFT_SIDE -> new CameraPose(cx, cy, cz, frontYaw - 78.0f, 24.0f, 1.08f, maxDim);
            case RIGHT_SIDE -> new CameraPose(cx, cy, cz, frontYaw + 78.0f, 24.0f, 1.08f, maxDim);
            case SLOPE_FOOT_CLOSEUP -> new CameraPose(cx, Math.min(cy, worldFocusBox.min().getY() + Math.max(3.0, worldFocusBox.sizeY() * 0.4)), cz, frontYaw + 38.0f, 22.0f, 1.12f, maxDim);
            case ANCHOR_CLOSEUP -> new CameraPose(cx, cy, cz, frontYaw + 30.0f, 24.0f, 1.08f, maxDim);
            case TOP_DOWN -> new CameraPose(cx, cy, cz, frontYaw, 68.0f, 1.05f, maxDim);
            case FULL_PANORAMA -> new CameraPose(cx, cy, cz, 45.0f, 30.0f, 0.95f, maxDim);
            case OBLIQUE_OVERVIEW -> new CameraPose(cx, cy, cz, frontYaw + 38.0f, 30.0f, 1.08f, maxDim);
        };

        float finalYaw = customYaw != null ? customYaw : base.yaw();
        float finalPitch = customPitch != null ? Math.max(-90.0f, Math.min(90.0f, customPitch)) : base.pitch();
        float finalZoom = customZoom != null ? Math.max(0.45f, Math.min(2.2f, customZoom)) : base.zoom();
        return new CameraPose(base.focusWorldX(), base.focusWorldY(), base.focusWorldZ(),
                finalYaw, finalPitch, finalZoom, base.focusMaxDim());
    }
}
