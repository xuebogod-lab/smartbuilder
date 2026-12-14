package com.smartbuilder.ai.master;

import com.smartbuilder.ai.BlockSurfaceColorIndex;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;

/** Orthographic silhouettes of accepted edits only. No level access or Ponder capture. */
final class VoxelProjection {
    enum Face { SOUTH, EAST, NORTH, WEST, TOP }
    private static final int SIZE = 768;
    private static final int BACKGROUND = 0x465466;

    private VoxelProjection() {}

    static BufferedImage render(Map<BlockPos, BlockState> scene, List<Face> faces) {
        if (faces.isEmpty() || faces.size() > 4) throw new IllegalArgumentException("Choose 1..4 faces");
        int x0 = Integer.MAX_VALUE, y0 = x0, z0 = x0, x1 = -1, y1 = -1, z1 = -1;
        for (var entry : scene.entrySet()) {
            if (entry.getValue().isAir()) continue;
            var p = entry.getKey();
            x0 = Math.min(x0, p.getX()); y0 = Math.min(y0, p.getY()); z0 = Math.min(z0, p.getZ());
            x1 = Math.max(x1, p.getX()); y1 = Math.max(y1, p.getY()); z1 = Math.max(z1, p.getZ());
        }
        if (x1 < x0) throw new IllegalArgumentException("No visible blocks in the accepted scene");
        int sx = x1 - x0 + 1, sy = y1 - y0 + 1, sz = z1 - z0 + 1;
        int span = Math.max(sx, Math.max(sy, sz));
        // One common scale. Cap the depth buffer even for very long, sparse selections.
        int grid = Math.min(SIZE - 32, span);
        int scale = (SIZE - 32) / grid;
        int pad = (SIZE - grid * scale) / 2;
        var image = new BufferedImage(SIZE * Math.min(2, faces.size()), SIZE * ((faces.size() + 1) / 2), BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            g.setColor(new java.awt.Color(BACKGROUND));
            g.fillRect(0, 0, image.getWidth(), image.getHeight());
            int[] depth = new int[grid * grid];
            int[] colors = new int[depth.length];
            for (int i = 0; i < faces.size(); i++) {
                Face face = faces.get(i);
                Arrays.fill(depth, Integer.MIN_VALUE);
                var palette = new HashMap<BlockState, Integer>();
                for (var entry : scene.entrySet()) {
                    BlockState state = entry.getValue();
                    if (state.isAir()) continue;
                    var p = entry.getKey();
                    int x = p.getX() - x0, y = p.getY() - y0, z = p.getZ() - z0;
                    int u, v = sy - 1 - y, d;
                    switch (face) {
                        case SOUTH -> { u = x; d = z; }
                        case NORTH -> { u = sx - 1 - x; d = -z; }
                        case EAST -> { u = sz - 1 - z; d = x; }
                        case WEST -> { u = z; d = -x; }
                        case TOP -> { u = x; v = z; d = y; }
                        default -> throw new AssertionError(face);
                    }
                    u += (span - (face == Face.EAST || face == Face.WEST ? sz : sx)) / 2;
                    v += (span - (face == Face.TOP ? sz : sy)) / 2;
                    int index = (v * grid / span) * grid + u * grid / span;
                    if (d <= depth[index]) continue;
                    depth[index] = d;
                    colors[index] = palette.computeIfAbsent(state, s -> {
                        var color = BlockSurfaceColorIndex.getSurfaceColor(s.getBlock());
                        return face == Face.TOP ? color.topR() << 16 | color.topG() << 8 | color.topB()
                                : color.sideR() << 16 | color.sideG() << 8 | color.sideB();
                    });
                }
                int left = (i % 2) * SIZE + pad, top = (i / 2) * SIZE + pad;
                for (int j = 0; j < depth.length; j++) {
                    if (depth[j] == Integer.MIN_VALUE) continue;
                    g.setColor(new java.awt.Color(colors[j]));
                    g.fillRect(left + j % grid * scale, top + j / grid * scale, scale, scale);
                }
            }
        } finally {
            g.dispose();
        }
        return image;
    }

    static String encode(Map<BlockPos, BlockState> scene, List<Face> faces) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(render(scene, faces), "png", out);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }
}
