package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

/** Inclusive cut planes and optional perspective camera, all in selection-local coordinates. */
public record ReviewView(int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                         Vec3 eye, Vec3 target, float fov, boolean terrain) {
    public static final ReviewView DEFAULT = parse(new JsonObject());

    public static ReviewView parse(JsonObject json) {
        Vec3 eye = point(json, "position"), target = point(json, "look_at");
        if ((eye == null) != (target == null) || (eye == null && json.has("mode") && json.get("mode").getAsString().equals("first_person"))
                || eye != null && eye.distanceToSqr(target) < 1e-6) {
            throw new IllegalArgumentException("Supply distinct position and look_at [x,y,z] in local coordinates");
        }
        float fov = json.has("fov") ? json.get("fov").getAsFloat() : 72;
        if (!Float.isFinite(fov) || fov < 10 || fov > 150) throw new IllegalArgumentException("FOV must be 10..150 degrees");
        ReviewView view = new ReviewView(bound(json,"min_x",true), bound(json,"max_x",false),
                bound(json,"min_y",true), bound(json,"max_y",false), bound(json,"min_z",true), bound(json,"max_z",false),
                eye, target, fov, !json.has("include_terrain") || json.get("include_terrain").getAsBoolean());
        if (view.minX > view.maxX || view.minY > view.maxY || view.minZ > view.maxZ) throw new IllegalArgumentException("Empty section");
        return view;
    }

    private static int bound(JsonObject json, String name, boolean min) {
        String key = "clip_" + name;
        if (name.equals("max_y") && json.has("clip_above_y")) key = "clip_above_y";
        if (name.equals("min_y") && json.has("clip_below_y")) key = "clip_below_y";
        return json.has(key) ? json.get(key).getAsInt() : min ? Integer.MIN_VALUE : Integer.MAX_VALUE;
    }

    private static Vec3 point(JsonObject json, String key) {
        if (!json.has(key)) return null;
        var a = json.getAsJsonArray(key);
        if (a.size() != 3) throw new IllegalArgumentException(key + " needs three coordinates");
        Vec3 point = new Vec3(a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble());
        if (!Double.isFinite(point.lengthSqr()) || point.lengthSqr() > 1e10) throw new IllegalArgumentException("Use local camera coordinates");
        return point;
    }

    public boolean visible(BlockPos p, BlockPos origin) {
        int x = p.getX()-origin.getX(), y = p.getY()-origin.getY(), z = p.getZ()-origin.getZ();
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }

    public Quaternionf rotation() {
        Vec3 forward = target.subtract(eye).normalize();
        return new Quaternionf().lookAlong((float)forward.x, (float)forward.y, (float)forward.z,
                0, Math.abs(forward.y) > 0.9999 ? 0 : 1, Math.abs(forward.y) > 0.9999 ? -1 : 0);
    }
}
