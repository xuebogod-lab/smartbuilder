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
 * (Section 5 of Master Architect Spec).
 */
public final class PonderCaptureCoordinator {

    public enum CameraPreset {
        OBLIQUE_OVERVIEW,
        ENTRANCE_FRONT,
        SLOPE_FOOT_CLOSEUP,
        ANCHOR_CLOSEUP,
        FULL_PANORAMA;

        public static CameraPreset parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return OBLIQUE_OVERVIEW;
            String s = raw.trim().toUpperCase(Locale.ROOT);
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

        default void publishLivePreview(
                String statusLabel,
                Map<BlockPos, BlockState> compositeCompiledBlocks,
                com.smartbuilder.ai.VoxelScriptEngine.ScriptResult compositeVoxels,
                Map<String, com.smartbuilder.ai.BlueprintDslCompiler.PaletteEntry> palette
        ) {}
    }

    private PonderCaptureCoordinator() {}

    /**
     * Computes deterministic Ponder camera pose for a given module bounding box, optional anchor, and preset.
     */
    public static CameraPose computePose(
            CameraPreset preset,
            SelectionBox worldFocusBox,
            @Nullable BlockPos worldTargetAnchor,
            String anchorFacing
    ) {
        double cx = (worldFocusBox.min().getX() + worldFocusBox.max().getX() + 1) * 0.5;
        double cy = (worldFocusBox.min().getY() + worldFocusBox.max().getY() + 1) * 0.5;
        double cz = (worldFocusBox.min().getZ() + worldFocusBox.max().getZ() + 1) * 0.5;
        float maxDim = Math.max(4, Math.max(worldFocusBox.sizeX(), Math.max(worldFocusBox.sizeY(), worldFocusBox.sizeZ())));

        if (worldTargetAnchor != null && (preset == CameraPreset.ANCHOR_CLOSEUP || preset == CameraPreset.ENTRANCE_FRONT)) {
            cx = worldTargetAnchor.getX() + 0.5;
            cy = worldTargetAnchor.getY() + 1.5;
            cz = worldTargetAnchor.getZ() + 0.5;
        }

        float frontYaw = switch (anchorFacing == null ? "south" : anchorFacing.toLowerCase(Locale.ROOT)) {
            case "north" -> 180.0f;
            case "east" -> -90.0f;
            case "west" -> 90.0f;
            default -> 0.0f; // south
        };

        return switch (preset) {
            case ENTRANCE_FRONT -> new CameraPose(cx, cy, cz, frontYaw + 14.0f, 16.0f, 1.45f, Math.max(8, maxDim * 0.7f));
            case SLOPE_FOOT_CLOSEUP -> new CameraPose(cx, worldFocusBox.min().getY() + 2.5, cz, frontYaw + 38.0f, 18.0f, 1.35f, Math.max(10, maxDim * 0.8f));
            case ANCHOR_CLOSEUP -> new CameraPose(cx, cy, cz, frontYaw + 32.0f, 24.0f, 1.75f, Math.max(6, maxDim * 0.55f));
            case FULL_PANORAMA -> new CameraPose(cx, cy, cz, 45.0f, 32.0f, 0.95f, maxDim);
            case OBLIQUE_OVERVIEW -> new CameraPose(cx, cy, cz, frontYaw + 42.0f, 28.0f, 1.15f, maxDim);
        };
    }
}
