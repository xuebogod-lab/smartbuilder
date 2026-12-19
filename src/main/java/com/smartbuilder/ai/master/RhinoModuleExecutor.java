package com.smartbuilder.ai.master;

import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.VoxelScriptEngine;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import com.smartbuilder.ai.WorldContextExtractor;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;
import org.mozilla.javascript.BaseFunction;
import org.mozilla.javascript.ClassShutter;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Undefined;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sandboxed Mozilla Rhino 1.9.2 module executor (Sections 2 & 3 of Master Architect Spec).
 *
 * Enforces:
 * - Strict ClassShutter (zero host Java access) + instruction and time watchdogs
 * - ES6 const/for-of compatibility preprocessor
 * - Strict module write-bounds enforcement (tracks unauthorized overwrites with exact sample coordinates!)
 * - Read-only access to original terrain + accepted upstream modules + measured upstream anchors
 * - Full 19-shape voxel API + ArchLib procedural macros + setAnchor() declaration hook.
 */
public final class RhinoModuleExecutor {

    private static final int BASE_INSTRUCTIONS = 100_000_000;
    private static final int MAX_INSTRUCTIONS = 600_000_000;
    private static final int INSTRUCTIONS_PER_COLUMN = 24_000;
    private static final long MAX_EXEC_MS = 4_000L;
    private static final int WATCHDOG_THRESHOLD = 100_000;
    private static final SandboxContextFactory CONTEXT_FACTORY = new SandboxContextFactory();

    public record ModuleExecResult(
            Map<BlockPos, TaggedVoxel> voxels,
            Set<String> usedTags,
            Map<String, Set<BlockShape>> tagShapes,
            Map<String, MasterPlan.AnchorSpec> declaredAnchors,
            int outOfInnerBoxCount,
            int outOfModuleBoundsCount,
            List<BlockPos> sampleOutOfBoundsCoords,
            String emptyReason
    ) {}

    private RhinoModuleExecutor() {}

    public static ModuleExecResult execute(
            String jsCode,
            MasterPlan.ModuleSpec module,
            SelectionBox innerBox,
            LayeredVoxelStore.LayeredSiteView siteView
    ) {
        return execute(jsCode, module, innerBox, siteView, null);
    }

    /**
     * Executes a standalone Standard Mode VoxelScript inside the same sandboxed Rhino engine,
     * giving Standard Mode full ES6 support and all ArchLib procedural macros without maintaining
     * a separate hand-written JS interpreter.
     */
    public static VoxelScriptEngine.ScriptResult executeStandard(
            String jsCode,
            SelectionBox innerBox,
            @Nullable Level level
    ) {
        MasterPlan.ModuleBounds bounds = MasterPlan.siteBounds(innerBox);
        ModuleCanvas canvas = new ModuleCanvas(bounds, innerBox, null, level);
        runInSandbox(jsCode, "standard_voxel.js", bounds, innerBox, canvas, null);
        VoxelScriptEngine.validateBeds(canvas.voxels);
        return new VoxelScriptEngine.ScriptResult(
                canvas.voxels,
                canvas.usedTags,
                canvas.tagShapes,
                canvas.outOfInnerBoxCount,
                Set.of(),
                List.of()
        );
    }

    static ModuleExecResult execute(String jsCode, MasterPlan.ModuleSpec module, SelectionBox innerBox,
                                    LayeredVoxelStore.LayeredSiteView siteView, @Nullable WorldReference world) {
        ModuleCanvas canvas = new ModuleCanvas(module.bounds(), innerBox, siteView, null);
        runInSandbox(jsCode, "module_" + module.id() + ".js", module.bounds(), innerBox, canvas, world);
        VoxelScriptEngine.validateBeds(canvas.voxels);
        return new ModuleExecResult(
                canvas.voxels,
                canvas.usedTags,
                canvas.tagShapes,
                canvas.declaredAnchors,
                canvas.outOfInnerBoxCount,
                canvas.outOfModuleBoundsCount,
                canvas.sampleOutOfBounds,
                canvas.voxels.isEmpty() ? canvas.emptyReason() : ""
        );
    }

    private static void runInSandbox(
            String jsCode,
            String sourceName,
            MasterPlan.ModuleBounds bounds,
            SelectionBox innerBox,
            ModuleCanvas canvas,
            @Nullable WorldReference world
    ) {
        SandboxContext cx = (SandboxContext) CONTEXT_FACTORY.enterContext();
        try {
            cx.setInterpretedMode(true);
            cx.setLanguageVersion(Context.VERSION_ES6);
            cx.setInstructionObserverThreshold(WATCHDOG_THRESHOLD);
            cx.setClassShutter(SANDBOX_SHUTTER);
            // Terrain scripts commonly perform substantial profile math once per XZ column.
            long columns = (long) innerBox.sizeX() * innerBox.sizeZ();
            int instructionLimit = (int) Math.min(MAX_INSTRUCTIONS, Math.max(BASE_INSTRUCTIONS, columns * INSTRUCTIONS_PER_COLUMN));
            cx.resetBudget(instructionLimit);

            ScriptableObject scope = cx.initSafeStandardObjects();

            // Expose inner box and module bounds constants
            ScriptableObject.putProperty(scope, "SX", innerBox.sizeX());
            ScriptableObject.putProperty(scope, "SY", innerBox.sizeY());
            ScriptableObject.putProperty(scope, "SZ", innerBox.sizeZ());
            ScriptableObject.putProperty(scope, "MIN_X", bounds.minX());
            ScriptableObject.putProperty(scope, "MAX_X", bounds.maxX());
            ScriptableObject.putProperty(scope, "MIN_Y", bounds.minY());
            ScriptableObject.putProperty(scope, "MAX_Y", bounds.maxY());
            ScriptableObject.putProperty(scope, "MIN_Z", bounds.minZ());
            ScriptableObject.putProperty(scope, "MAX_Z", bounds.maxZ());
            ScriptableObject.putProperty(scope, "PI", Math.PI);

            registerApi(scope, canvas, cx);
            if (world != null) registerWorld(scope, world);

            String prepared = preprocessJsForRhino(jsCode);
            cx.evaluateString(scope, prepared, sourceName, 1, null);
            cx.checkDeadline();
        } catch (ScriptLimitException error) {
            throw new ScriptLimitException(error.getMessage() + " Unique positions staged: " + canvas.voxels.size()
                    + "; acceptedAt queries: " + canvas.acceptedQueries + ". No partial writes applied."
                    + " Check loop bounds. Restrict scans to local extents, cache XZ math, use fillColumn for protected terrain,"
                    + " box for spans or ellipsoid for rounded solids/shells. Patch the expensive loop in the saved file.");
        } finally {
            Context.exit();
        }
    }

    // ==================== Sandbox & Preprocessor ====================

    private static final ClassShutter SANDBOX_SHUTTER = fullClassName -> false;

    static final class ScriptLimitException extends RuntimeException {
        private ScriptLimitException(String message) { super(message); }
    }

    private static final class SandboxContext extends Context {
        private int instructionLimit;
        private int remaining;
        private long deadlineNanos;
        SandboxContext(ContextFactory factory) { super(factory); }
        void resetBudget(int limit) {
            this.instructionLimit = limit;
            this.remaining = limit;
            this.deadlineNanos = System.nanoTime() + MAX_EXEC_MS * 1_000_000L;
        }

        private ScriptLimitException limit(String message) {
            var stack = new org.mozilla.javascript.EvaluatorException(message).getScriptStack();
            if (stack.length > 0 && stack[0].lineNumber > 0) message += " at executable line " + stack[0].lineNumber;
            return new ScriptLimitException(message);
        }

        void checkDeadline() {
            if (System.nanoTime() - deadlineNanos >= 0) {
                throw limit("Module script exceeded execution time limit (" + MAX_EXEC_MS + "ms)");
            }
        }
    }

    private static final class SandboxContextFactory extends ContextFactory {
        @Override protected Context makeContext() { return new SandboxContext(this); }
        @Override
        protected void observeInstructionCount(Context cx, int count) {
            SandboxContext scx = (SandboxContext) cx;
            scx.remaining -= count;
            if (scx.remaining <= 0) {
                throw scx.limit("Module script exceeded safety instruction limit (" + scx.instructionLimit + ")");
            }
            scx.checkDeadline();
        }
    }

    static String preprocessJsForRhino(String js) {
        if (js == null || js.isEmpty()) return "";
        StringBuilder out = new StringBuilder(js.length() + 64);
        int n = js.length(), i = 0;
        while (i < n) {
            char ch = js.charAt(i);
            if (ch == '/' && i + 1 < n && js.charAt(i + 1) == '/') {
                int end = js.indexOf('\n', i); if (end < 0) end = n;
                out.append(js, i, end); i = end; continue;
            }
            if (ch == '/' && i + 1 < n && js.charAt(i + 1) == '*') {
                int end = js.indexOf("*/", i + 2); end = (end < 0) ? n : end + 2;
                out.append(js, i, end); i = end; continue;
            }
            if (ch == '"' || ch == '\'' || ch == '`') {
                char q = ch; out.append(ch); i++;
                while (i < n) {
                    char sc = js.charAt(i); out.append(sc);
                    if (sc == '\\' && i + 1 < n) { i++; out.append(js.charAt(i)); }
                    else if (sc == q) { i++; break; }
                    i++;
                }
                continue;
            }
            if (ch == 'c' && i + 5 <= n && js.startsWith("const", i)) {
                boolean prevOk = (i == 0) || !isIdent(js.charAt(i - 1));
                boolean nextOk = (i + 5 < n) && Character.isWhitespace(js.charAt(i + 5));
                if (prevOk && nextOk) { out.append("var"); i += 5; continue; }
            }
            out.append(ch); i++;
        }
        return rewriteForOfDestructuring(out.toString());
    }

    private static boolean isIdent(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static String rewriteForOfDestructuring(String js) {
        Pattern p = Pattern.compile("for\\s*\\(\\s*(?:var|let|const)\\s*\\[([^\\]]+)\\]\\s+of\\s+([^\\)]+)\\)");
        int idx = 0;
        while (true) {
            Matcher m = p.matcher(js);
            if (!m.find()) break;
            String[] parts = m.group(1).split(",");
            String iter = m.group(2).trim();
            int after = m.end();
            String tmp = "__sbItem" + (idx++);
            StringBuilder decls = new StringBuilder();
            for (int k = 0; k < parts.length; k++) {
                String v = parts[k].trim();
                if (!v.isEmpty()) decls.append("var ").append(v).append("=").append(tmp).append("[").append(k).append("]; ");
            }
            int bodyEnd = findStmtEnd(js, after);
            String body = js.substring(after, bodyEnd);
            js = js.substring(0, m.start()) + "for (var " + tmp + " of " + iter + ") { " + decls + body + " }" + js.substring(bodyEnd);
        }
        return js;
    }

    private static int findStmtEnd(String js, int pos) {
        int n = js.length();
        while (pos < n && Character.isWhitespace(js.charAt(pos))) pos++;
        if (pos >= n) return n;
        for (String kw : new String[]{"for", "if", "while"}) {
            if (js.startsWith(kw, pos) && (pos + kw.length() >= n || !isIdent(js.charAt(pos + kw.length())))) {
                int p = pos + kw.length();
                while (p < n && Character.isWhitespace(js.charAt(p))) p++;
                if (p < n && js.charAt(p) == '(') return findStmtEnd(js, skipBal(js, p, '(', ')'));
            }
        }
        if (js.charAt(pos) == '{') return skipBal(js, pos, '{', '}');
        int p = pos;
        while (p < n) {
            char c = js.charAt(p);
            if (c == ';') return p + 1;
            if (c == '\n') return p;
            if (c == '"' || c == '\'') { char q = c; p++; while (p < n && js.charAt(p) != q) { if (js.charAt(p) == '\\') p++; p++; } }
            p++;
        }
        return n;
    }

    private static int skipBal(String js, int start, char o, char c) {
        int d = 0, p = start, n = js.length();
        while (p < n) {
            char ch = js.charAt(p);
            if (ch == '"' || ch == '\'') { char q = ch; p++; while (p < n && js.charAt(p) != q) { if (js.charAt(p) == '\\') p++; p++; } }
            else if (ch == o) d++;
            else if (ch == c) { d--; if (d == 0) return p + 1; }
            p++;
        }
        return n;
    }

    // ==================== Isolated Module Canvas ====================

    private static final class ModuleCanvas {
        final MasterPlan.ModuleBounds moduleBounds;
        final SelectionBox innerBox;
        @Nullable final LayeredVoxelStore.LayeredSiteView siteView;
        @Nullable final Level standardLevel;
        final Map<Long, Integer> standardGroundCache = new HashMap<>();
        final Map<Long, Boolean> standardWaterCache = new HashMap<>();
        final Map<BlockPos, TaggedVoxel> voxels = new HashMap<>();
        final Set<String> usedTags = new LinkedHashSet<>();
        final Map<String, Set<BlockShape>> tagShapes = new HashMap<>();
        final Map<String, MasterPlan.AnchorSpec> declaredAnchors = new LinkedHashMap<>();
        final List<BlockPos> sampleOutOfBounds = new ArrayList<>();
        int outOfInnerBoxCount = 0;
        int outOfModuleBoundsCount = 0;
        int reversedColumns, outsideColumns, protectedPositions, acceptedQueries, acceptedHits, missedEllipsoids;

        String emptyReason() {
            String reason = "No blocks inside selection. Local X=0.." + (innerBox.sizeX() - 1)
                    + ", Y=0.." + (innerBox.sizeY() - 1) + ", Z=0.." + (innerBox.sizeZ() - 1) + ".";
            if (!sampleOutOfBounds.isEmpty()) reason += " Outside writes=" + outOfInnerBoxCount
                    + ", outside step=" + outOfModuleBoundsCount + ", outside columns=" + outsideColumns
                    + ". Examples: " + sampleOutOfBounds + ". Check local coordinates and heights.";
            if (missedEllipsoids > 0) reason += " Ellipsoids outside selection or between voxel centers: " + missedEllipsoids + ". Check centers and radii.";
            if (reversedColumns > 0) reason += " fillColumn bottom > top: " + reversedColumns + ". Check height order.";
            if (protectedPositions > 0) reason += " fillColumn skipped " + protectedPositions
                    + " protected edits including AIR. Inspect or revise the owning step.";
            if (sampleOutOfBounds.isEmpty() && missedEllipsoids == 0 && reversedColumns == 0 && protectedPositions == 0)
                reason += " No voxel writes reached. Check loop ranges, filters and function calls. Use survey to verify the site.";
            if (acceptedQueries > 0) reason += " acceptedAt hits=" + acceptedHits + "/" + acceptedQueries
                    + " (other steps only, including AIR, not original terrain or the step being replaced).";
            return reason;
        }

        ModuleCanvas(MasterPlan.ModuleBounds moduleBounds, SelectionBox innerBox,
                     @Nullable LayeredVoxelStore.LayeredSiteView siteView, @Nullable Level standardLevel) {
            this.moduleBounds = moduleBounds;
            this.innerBox = innerBox;
            this.siteView = siteView;
            this.standardLevel = standardLevel;
        }

        int groundY(int x, int z) {
            if (siteView != null) return siteView.effectiveGroundY(x, z);
            if (standardLevel == null) return 0;
            long key = (((long) x) << 32) | (z & 0xFFFFFFFFL);
            return standardGroundCache.computeIfAbsent(key, k -> {
                int wx = innerBox.min().getX() + x;
                int wz = innerBox.min().getZ() + z;
                int wy = WorldContextExtractor.findSolidGroundWorldY(
                        standardLevel, wx, wz, innerBox.min().getY() - 8, innerBox.max().getY());
                return Math.max(0, wy - innerBox.min().getY());
            });
        }

        int origGroundY(int x, int z) {
            if (siteView != null) {
                int g = siteView.originalGroundY(x, z);
                return g == TerrainSnapshot.NO_KNOWN_SUPPORT ? -1 : g;
            }
            return groundY(x, z);
        }

        boolean hasSupport(int x, int z) {
            return siteView != null ? siteView.hasKnownSupport(x, z) : true;
        }

        boolean isWater(int x, int z) {
            if (siteView != null) return siteView.isWater(x, z);
            if (standardLevel == null) return false;
            long key = (((long) x) << 32) | (z & 0xFFFFFFFFL);
            return standardWaterCache.computeIfAbsent(key, k -> {
                int wx = innerBox.min().getX() + x;
                int wz = innerBox.min().getZ() + z;
                for (int wy = innerBox.max().getY(); wy >= innerBox.min().getY(); wy--) {
                    BlockState s = standardLevel.getBlockState(new BlockPos(wx, wy, wz));
                    if (!s.getFluidState().isEmpty()) return true;
                    if (!WorldContextExtractor.isVegetationOrNonGround(s)) return false;
                }
                return false;
            });
        }

        @Nullable TaggedVoxel acceptedVoxelAt(BlockPos pos) {
            return siteView == null ? null : siteView.upstreamVoxels().get(pos);
        }

        @Nullable String acceptedOwnerAt(BlockPos pos) {
            return siteView == null ? null : siteView.ownerAt(pos);
        }

        @Nullable MasterPlan.AnchorSpec upstreamAnchor(String name) {
            return siteView == null ? null : siteView.getAnchor(name);
        }

        void put(int x, int y, int z, BlockShape shape, String tag,
                 @Nullable Direction facing, @Nullable Direction.Axis axis,
                 boolean topHalf, boolean openOrHanging) {
            if (x < 0 || x >= innerBox.sizeX() || y < 0 || y >= innerBox.sizeY() || z < 0 || z >= innerBox.sizeZ()) {
                if (outOfInnerBoxCount < Integer.MAX_VALUE) outOfInnerBoxCount++;
                if (sampleOutOfBounds.size() < 8) sampleOutOfBounds.add(new BlockPos(x, y, z));
                return;
            }
            if (!moduleBounds.contains(x, y, z)) {
                outOfModuleBoundsCount++;
                if (sampleOutOfBounds.size() < 8) sampleOutOfBounds.add(new BlockPos(x, y, z));
                return;
            }
            String cleanTag = cleanTag(tag);
            if ("air".equals(cleanTag) || shape == BlockShape.AIR) {
                voxels.put(new BlockPos(x, y, z), new TaggedVoxel(BlockShape.AIR, "air", null, null, false, false));
                return;
            }
            voxels.put(new BlockPos(x, y, z), new TaggedVoxel(shape, cleanTag, facing, axis, topHalf, openOrHanging));
            trackTag(cleanTag, shape);
        }

        void fillColumn(SandboxContext cx, int x, int z, int bottom, int top, String tag) {
            if (bottom > top) {
                reversedColumns++;
                return;
            }
            int low = Math.max(bottom, Math.max(0, moduleBounds.minY()));
            int high = Math.min(top, Math.min(innerBox.sizeY() - 1, moduleBounds.maxY()));
            if (low > high || x < 0 || x >= innerBox.sizeX() || z < 0 || z >= innerBox.sizeZ()
                    || x < moduleBounds.minX() || x > moduleBounds.maxX()
                    || z < moduleBounds.minZ() || z > moduleBounds.maxZ()) {
                outsideColumns++;
                if (sampleOutOfBounds.size() < 8) sampleOutOfBounds.add(new BlockPos(x, bottom, z));
                return;
            }

            String cleanTag = cleanTag(tag);
            BlockShape shape = "air".equals(cleanTag) ? BlockShape.AIR : BlockShape.BLOCK;
            TaggedVoxel voxel = new TaggedVoxel(shape, cleanTag, null, null, false, false);
            Map<BlockPos, TaggedVoxel> upstream = siteView == null ? Map.of() : siteView.upstreamVoxels();
            boolean wrote = false;
            for (int y = low; y <= high; y++) {
                if ((y - low) % 256 == 0) cx.checkDeadline();
                BlockPos pos = new BlockPos(x, y, z);
                // Protect every accepted edit, including AIR used to reserve clearance.
                if (upstream.containsKey(pos)) {
                    protectedPositions++;
                    continue;
                }
                voxels.put(pos, voxel);
                wrote = true;
            }
            if (wrote && shape != BlockShape.AIR) trackTag(cleanTag, shape);
        }

        private static long volume(int x1, int y1, int z1, int x2, int y2, int z2) {
            if (x1 > x2 || y1 > y2 || z1 > z2) return 0L;
            try {
                return Math.multiplyExact(Math.multiplyExact(1L + x2 - x1, 1L + y2 - y1), 1L + z2 - z1);
            } catch (ArithmeticException huge) {
                return Long.MAX_VALUE;
            }
        }

        // Clip before iteration. The original six faces define a hollow box even if some fall outside.
        void box(SandboxContext cx, Object[] args, boolean hollow, boolean clear) {
            int x1 = Math.min(toInt(args, 0), toInt(args, 3)), x2 = Math.max(toInt(args, 0), toInt(args, 3));
            int y1 = Math.min(toInt(args, 1), toInt(args, 4)), y2 = Math.max(toInt(args, 1), toInt(args, 4));
            int z1 = Math.min(toInt(args, 2), toInt(args, 5)), z2 = Math.max(toInt(args, 2), toInt(args, 5));
            int ax = Math.max(0, x1), ay = Math.max(0, y1), az = Math.max(0, z1);
            int bx = Math.min(innerBox.sizeX() - 1, x2), by = Math.min(innerBox.sizeY() - 1, y2), bz = Math.min(innerBox.sizeZ() - 1, z2);
            long requested = volume(x1, y1, z1, x2, y2, z2);
            long inside = volume(ax, ay, az, bx, by, bz);
            if (hollow && (long) x2 - x1 > 1 && (long) y2 - y1 > 1 && (long) z2 - z1 > 1) {
                if (requested != Long.MAX_VALUE) requested -= volume(x1 + 1, y1 + 1, z1 + 1, x2 - 1, y2 - 1, z2 - 1);
                inside -= volume(Math.max(ax, x1 + 1), Math.max(ay, y1 + 1), Math.max(az, z1 + 1),
                        Math.min(bx, x2 - 1), Math.min(by, y2 - 1), Math.min(bz, z2 - 1));
            }
            if (requested > inside) {
                outOfInnerBoxCount += (int) Math.min(Integer.MAX_VALUE - outOfInnerBoxCount, requested - inside);
                if (sampleOutOfBounds.size() < 8) sampleOutOfBounds.add(x1 < 0 || y1 < 0 || z1 < 0
                        ? new BlockPos(x1, y1, z1) : new BlockPos(x2, y2, z2));
            }
            if (inside == 0) return;
            String tag = cleanTag(clear ? "air" : toStr(args, 6, "wall"));
            BlockShape shape = "air".equals(tag) ? BlockShape.AIR : BlockShape.BLOCK;
            var voxel = new TaggedVoxel(shape, tag, null, null, false, false);
            boolean wrote = false;
            for (int x = ax; x <= bx; x++) {
                cx.checkDeadline();
                for (int y = ay; y <= by; y++) {
                    boolean edge = x == x1 || x == x2 || y == y1 || y == y2;
                    for (int z = az; z <= bz; z++) {
                        if (hollow && !edge && z != z1 && z != z2) continue;
                        if (!moduleBounds.contains(x, y, z)) {
                            put(x, y, z, shape, tag, null, null, false, false);
                            continue;
                        }
                        voxels.put(new BlockPos(x, y, z), voxel);
                        wrote = true;
                    }
                }
            }
            if (wrote && shape != BlockShape.AIR) trackTag(tag, shape);
        }

        void ellipsoid(SandboxContext cx, Object[] a) {
            double mx = toNum(a, 0), my = toNum(a, 1), mz = toNum(a, 2);
            double rx = toNum(a, 3), ry = toNum(a, 4), rz = toNum(a, 5);
            if (!Double.isFinite(mx + my + mz + rx + ry + rz) || rx <= 0 || ry <= 0 || rz <= 0)
                throw new IllegalArgumentException("ellipsoid needs finite coordinates and three positive radii");
            String tag = toStr(a, 6, "stone");
            boolean hollow = a.length > 7 && toBool(a[7]) && rx > 1 && ry > 1 && rz > 1;
            int x0 = Math.max(0, (int) Math.ceil(mx - rx)), x1 = Math.min(innerBox.sizeX() - 1, (int) Math.floor(mx + rx));
            int y0 = Math.max(0, (int) Math.ceil(my - ry)), y1 = Math.min(innerBox.sizeY() - 1, (int) Math.floor(my + ry));
            int z0 = Math.max(0, (int) Math.ceil(mz - rz)), z1 = Math.min(innerBox.sizeZ() - 1, (int) Math.floor(mz + rz));
            if (x0 > x1 || y0 > y1 || z0 > z1) {
                missedEllipsoids++;
                return;
            }
            // Resolve each Z span analytically. Skip the inner span in one jump for hollow shells.
            for (int x = x0; x <= x1; x++) {
                cx.checkDeadline();
                for (int y = y0; y <= y1; y++) {
                    double xy = square((x - mx) / rx) + square((y - my) / ry);
                    if (xy > 1) continue;
                    double extent = rz * Math.sqrt(1 - xy);
                    int low = Math.max(z0, (int) Math.ceil(mz - extent - 1e-9));
                    int high = Math.min(z1, (int) Math.floor(mz + extent + 1e-9));
                    int skipLow = high + 1, skipHigh = low - 1;
                    if (hollow) {
                        double inner = square((x - mx) / (rx - 1)) + square((y - my) / (ry - 1));
                        if (inner <= 1) {
                            double gap = (rz - 1) * Math.sqrt(1 - inner);
                            skipLow = (int) Math.ceil(mz - gap - 1e-9);
                            skipHigh = Math.min(high, (int) Math.floor(mz + gap + 1e-9));
                        }
                    }
                    for (int z = low; z <= high; z++) {
                        if (z >= skipLow && z <= skipHigh) {
                            z = skipHigh;
                            continue;
                        }
                        put(x, y, z, BlockShape.BLOCK, tag, null, null, false, false);
                    }
                }
            }
        }

        private static double square(double v) { return v * v; }

        private static String cleanTag(String tag) {
            return (tag == null || tag.isBlank()) ? "wall" : tag.trim().toLowerCase(Locale.ROOT);
        }

        private void trackTag(String tag, BlockShape shape) {
            usedTags.add(tag);
            tagShapes.computeIfAbsent(tag, k -> new LinkedHashSet<>()).add(shape);
        }

        @Nullable
        TaggedVoxel get(int x, int y, int z) {
            return voxels.get(new BlockPos(x, y, z));
        }
    }

    // ==================== API Registration ====================

    @FunctionalInterface
    private interface JsFn { Object invoke(Object[] args); }

    private static void def(ScriptableObject scope, String name, JsFn fn) {
        ScriptableObject.putProperty(scope, name, new BaseFunction() {
            @Override public Object call(Context cx, Scriptable s, Scriptable th, Object[] args) {
                return fn.invoke(args);
            }
        });
    }

    private static void registerWorld(ScriptableObject scope, WorldReference world) {
        NativeObject api = new NativeObject();
        java.util.function.Function<Object[], net.minecraft.world.level.block.state.BlockState> read =
                a -> world.at(toInt(a, 0), toInt(a, 1), toInt(a, 2));
        def(api, "getBlock", a -> {
            var state = read.apply(a);
            return state == null ? null : WorldReference.id(state);
        });
        def(api, "getState", a -> {
            var state = read.apply(a);
            if (state == null) return null;
            var result = new NativeObject();
            state.getValues().forEach((key,value) -> result.put(key.getName(), result, value.toString()));
            return result;
        });
        def(api, "isAir", a -> { var s = read.apply(a); return s != null && s.isAir(); });
        def(api, "isSolid", a -> { var s = read.apply(a); return s != null && s.blocksMotion(); });
        def(api, "isFluid", a -> { var s = read.apply(a); return s != null && !s.getFluidState().isEmpty(); });
        def(api, "getTopY", a -> world.top(toInt(a, 0), toInt(a, 1)));
        api.sealObject();
        scope.defineProperty("world", api, ScriptableObject.READONLY | ScriptableObject.PERMANENT);
    }

    private static void registerApi(ScriptableObject scope, ModuleCanvas c, SandboxContext cx) {
        // ---- Upstream Read-Only Site & Anchor Queries ----
        def(scope, "groundY", a -> c.groundY(toInt(a, 0), toInt(a, 1)));
        def(scope, "origGroundY", a -> c.origGroundY(toInt(a, 0), toInt(a, 1)));
        def(scope, "hasSupport", a -> c.hasSupport(toInt(a, 0), toInt(a, 1)) ? 1 : 0);
        def(scope, "isWater", a -> c.isWater(toInt(a, 0), toInt(a, 1)) ? 1 : 0);

        def(scope, "acceptedAt", a -> {
            BlockPos pos = new BlockPos(toInt(a, 0), toInt(a, 1), toInt(a, 2));
            c.acceptedQueries++;
            TaggedVoxel voxel = c.acceptedVoxelAt(pos);
            if (voxel == null) return null;
            c.acceptedHits++;
            NativeObject block = new NativeObject();
            block.put("shape", block, voxel.shape().name().toLowerCase(Locale.ROOT));
            block.put("tag", block, voxel.partTag());
            block.put("stepId", block, c.acceptedOwnerAt(pos));
            block.put("isAir", block, voxel.shape() == BlockShape.AIR);
            block.put("facing", block, voxel.facing() == null ? null : voxel.facing().getName());
            block.put("axis", block, voxel.axis() == null ? null : voxel.axis().getName());
            block.put("topHalf", block, voxel.topHalf());
            block.put("openOrHanging", block, voxel.openOrHanging());
            return block;
        });

        def(scope, "acceptedStepAt", a -> c.acceptedOwnerAt(new BlockPos(toInt(a, 0), toInt(a, 1), toInt(a, 2))));

        def(scope, "listSteps", a -> {
            Object[] arr = c.siteView == null ? new Object[0] : c.siteView.upstreamStepOrder().toArray();
            return cx.newArray(scope, arr);
        });

        def(scope, "stepBounds", a -> {
            if (c.siteView == null) return null;
            String stepId = toStr(a, 0, "");
            MasterPlan.ModuleBounds b = c.siteView.upstreamBounds().get(stepId);
            if (b == null) return null;
            NativeObject obj = new NativeObject();
            obj.put("stepId", obj, stepId);
            obj.put("minX", obj, b.minX());
            obj.put("maxX", obj, b.maxX());
            obj.put("minY", obj, b.minY());
            obj.put("maxY", obj, b.maxY());
            obj.put("minZ", obj, b.minZ());
            obj.put("maxZ", obj, b.maxZ());
            return obj;
        });

        def(scope, "listAnchors", a -> {
            Map<String, MasterPlan.AnchorSpec> merged = new LinkedHashMap<>();
            if (c.siteView != null) merged.putAll(c.siteView.upstreamAnchors());
            merged.putAll(c.declaredAnchors);
            Object[] items = new Object[merged.size()];
            int i = 0;
            for (MasterPlan.AnchorSpec spec : merged.values()) {
                NativeObject obj = new NativeObject();
                obj.put("name", obj, spec.name());
                obj.put("x", obj, spec.x());
                obj.put("y", obj, spec.y());
                obj.put("z", obj, spec.z());
                obj.put("role", obj, spec.role());
                obj.put("facing", obj, spec.facing());
                items[i++] = obj;
            }
            return cx.newArray(scope, items);
        });

        def(scope, "anchor", a -> {
            String name = toStr(a, 0, "");
            MasterPlan.AnchorSpec spec = c.upstreamAnchor(name);
            if (spec == null) spec = c.declaredAnchors.get(name);
            if (spec == null) return null;
            NativeObject obj = new NativeObject();
            obj.put("name", obj, spec.name());
            obj.put("x", obj, spec.x());
            obj.put("y", obj, spec.y());
            obj.put("z", obj, spec.z());
            obj.put("role", obj, spec.role());
            obj.put("facing", obj, spec.facing());
            return obj;
        });

        def(scope, "setAnchor", a -> {
            String name = toStr(a, 0, "").trim();
            if (!name.isEmpty()) {
                c.declaredAnchors.put(name, new MasterPlan.AnchorSpec(
                        name, toInt(a, 1), toInt(a, 2), toInt(a, 3),
                        toStr(a, 4, "threshold"), toStr(a, 5, "south")
                ));
            }
            return 0;
        });

        // ---- Base 19 Voxel Primitives ----
        JsFn setFn = a -> {
            String tag = toStr(a, 3, "wall");
            Direction dir = a.length > 4 ? parseDir(toStr(a, 4, "")) : null;
            c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), "air".equalsIgnoreCase(tag) ? BlockShape.AIR : BlockShape.BLOCK, tag, dir, null, false, false);
            return 0;
        };
        def(scope, "set", setFn);
        def(scope, "block", setFn);

        JsFn boxFn = a -> { c.box(cx, a, false, false); return 0; };
        def(scope, "box", boxFn);
        def(scope, "fill", boxFn);
        def(scope, "hollowBox", a -> { c.box(cx, a, true, false); return 0; });
        def(scope, "clear", a -> { c.box(cx, a, false, true); return 0; });
        def(scope, "ellipsoid", a -> { c.ellipsoid(cx, a); return 0; });
        def(scope, "fillColumn", a -> {
            c.fillColumn(cx, toInt(a, 0), toInt(a, 1), toInt(a, 2), toInt(a, 3), toStr(a, 4, "wall"));
            return 0;
        });

        def(scope, "pillar", a -> {
            c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.PILLAR, toStr(a, 3, "frame"), null, parseAxis(toStr(a, 4, "y")), false, false);
            return 0;
        });

        def(scope, "pillarDown", a -> {
            int x = toInt(a, 0), startY = toInt(a, 1), z = toInt(a, 2);
            String tag = toStr(a, 3, "foundation");
            BlockShape sh = (tag.contains("frame") || tag.contains("pillar") || tag.contains("stilt") || tag.contains("log")) ? BlockShape.PILLAR : BlockShape.BLOCK;
            int gY = c.groundY(x, z);
            for (int y = startY; y >= Math.max(c.moduleBounds.minY(), gY); y--) {
                c.put(x, y, z, sh, tag, null, Direction.Axis.Y, false, false);
            }
            return 0;
        });

        def(scope, "stairs", a -> {
            Direction d = parseDir(toStr(a, 4, "north"));
            boolean top = "top".equalsIgnoreCase(toStr(a, 5, "bottom"));
            c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.STAIRS, toStr(a, 3, "roof"), d != null ? d : Direction.NORTH, null, top, false);
            return 0;
        });

        def(scope, "slab", a -> {
            boolean top = "top".equalsIgnoreCase(toStr(a, 4, "bottom"));
            c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.SLAB, toStr(a, 3, "roof_trim"), null, null, top, false);
            return 0;
        });

        def(scope, "wall", a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.WALL, toStr(a, 3, "stone_wall"), null, null, false, false); return 0; });
        def(scope, "fence", a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.FENCE, toStr(a, 3, "fence"), null, null, false, false); return 0; });
        def(scope, "trapdoor", a -> {
            Direction d = parseDir(toStr(a, 4, "north"));
            boolean open = a.length > 5 ? toBool(a[5]) : true;
            boolean top = "top".equalsIgnoreCase(toStr(a, 6, "bottom"));
            c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.TRAPDOOR, toStr(a, 3, "shutter"), d != null ? d : Direction.NORTH, null, top, open);
            return 0;
        });
        def(scope, "door", a -> {
            int x = toInt(a, 0), y = toInt(a, 1), z = toInt(a, 2);
            String tag = a.length >= 5 ? toStr(a, 3, "door") : "door";
            Direction d = parseDir(toStr(a, a.length >= 5 ? 4 : 3, "south"));
            Direction dir = d != null ? d : Direction.SOUTH;
            c.put(x, y, z, BlockShape.DOOR, tag, dir, null, false, false);
            c.put(x, y + 1, z, BlockShape.DOOR, tag, dir, null, true, false);
            return 0;
        });
        def(scope, "glass", a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.GLASS, toStr(a, 3, "window"), null, null, false, false); return 0; });
        JsFn paneFn = a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.GLASS_PANE, toStr(a, 3, "window"), null, null, false, false); return 0; };
        def(scope, "pane", paneFn); def(scope, "glass_pane", paneFn);
        def(scope, "lantern", a -> {
            boolean hanging = a.length > 3 && toBool(a[3]);
            c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.LANTERN, a.length > 4 ? toStr(a, 4, "light") : "light", null, null, false, hanging);
            return 0;
        });
        def(scope, "torch", a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.TORCH, "torch", null, null, false, false); return 0; });
        JsFn potFn = a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.FLOWER_POT, "decor_pot", null, null, false, false); return 0; };
        def(scope, "pot", potFn); def(scope, "flower_pot", potFn);
        JsFn leavesFn = a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.LEAVES, toStr(a, 3, "foliage"), null, null, false, false); return 0; };
        def(scope, "leaves", leavesFn); def(scope, "foliage", leavesFn);
        def(scope, "chain", a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.CHAIN, "metal_chain", null, Direction.Axis.Y, false, false); return 0; });
        def(scope, "carpet", a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.CARPET, toStr(a, 3, "carpet"), null, null, false, false); return 0; });
        JsFn decorFn = a -> {
            String kind = toStr(a, 3, "barrel").trim().toLowerCase(Locale.ROOT);
            Direction d = a.length > 4 ? parseDir(toStr(a, 4, "north")) : Direction.NORTH;
            putDecor(c, toInt(a, 0), toInt(a, 1), toInt(a, 2), kind, d);
            return 0;
        };
        def(scope, "decor", decorFn); def(scope, "furniture", decorFn);
        def(scope, "water", a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.WATER, "water", null, null, false, false); return 0; });
        def(scope, "glow", a -> { c.put(toInt(a, 0), toInt(a, 1), toInt(a, 2), BlockShape.GLOW, toStr(a, 3, "glow_accent"), null, null, false, false); return 0; });
        for (String alias : ModpackBlockMatcher.knownDecorAliases()) {
            if (ScriptableObject.hasProperty(scope, alias)) continue;
            final String decorKind = alias;
            def(scope, alias, a -> {
                Direction d = a.length > 3 ? parseDir(toStr(a, 3, "north")) : Direction.NORTH;
                putDecor(c, toInt(a, 0), toInt(a, 1), toInt(a, 2), decorKind, d);
                return 0;
            });
        }

        // ---- Math & Smooth Noise ----
        def(scope, "sin", a -> Math.sin(toNum(a, 0)));
        def(scope, "cos", a -> Math.cos(toNum(a, 0)));
        def(scope, "abs", a -> Math.abs(toNum(a, 0)));
        def(scope, "floor", a -> Math.floor(toNum(a, 0)));
        def(scope, "ceil", a -> Math.ceil(toNum(a, 0)));
        def(scope, "round", a -> (double) Math.round(toNum(a, 0)));
        def(scope, "sqrt", a -> Math.sqrt(Math.max(0, toNum(a, 0))));
        def(scope, "pow", a -> Math.pow(toNum(a, 0), toNum(a, 1)));
        def(scope, "min", a -> Math.min(toNum(a, 0), toNum(a, 1)));
        def(scope, "max", a -> Math.max(toNum(a, 0), toNum(a, 1)));
        def(scope, "clamp", a -> Math.max(toNum(a, 1), Math.min(toNum(a, 2), toNum(a, 0))));
        def(scope, "lerp", a -> toNum(a, 0) + (toNum(a, 1) - toNum(a, 0)) * toNum(a, 2));
        def(scope, "smoothstep", a -> {
            double t = Math.max(0, Math.min(1, (toNum(a, 2) - toNum(a, 0)) / (toNum(a, 1) - toNum(a, 0) + 1e-9)));
            return t * t * (3 - 2 * t);
        });
        def(scope, "dist2", a -> Math.hypot(toNum(a, 2) - toNum(a, 0), toNum(a, 3) - toNum(a, 1)));
        def(scope, "hash", a -> hash3(toInt(a, 0), toInt(a, 1), toInt(a, 2)));
        def(scope, "noise", a -> smoothNoise2(toNum(a, 0), toNum(a, 1)));
        def(scope, "perlin2", a -> smoothNoise2(toNum(a, 0), toNum(a, 1)));
        def(scope, "fbm2", a -> fbm2(toNum(a, 0) * (a.length > 3 ? toNum(a, 3) : 0.08), toNum(a, 1) * (a.length > 3 ? toNum(a, 3) : 0.08), a.length > 2 ? Math.max(1, Math.min(6, toInt(a, 2))) : 3));
        def(scope, "fbm3", a -> fbm3(toNum(a, 0) * (a.length > 4 ? toNum(a, 4) : 0.08), toNum(a, 1) * (a.length > 4 ? toNum(a, 4) : 0.08), toNum(a, 2) * (a.length > 4 ? toNum(a, 4) : 0.08), a.length > 3 ? Math.max(1, Math.min(5, toInt(a, 3))) : 3));

        // ---- ArchLib Procedural Macros ----
        def(scope, "cylinder", a -> {
            double cx0 = toNum(a, 0), cz0 = toNum(a, 3); int y1 = toInt(a, 1), y2 = toInt(a, 2);
            double rx = Math.max(0.5, toNum(a, 4)), rz = (a.length > 5 && a[5] instanceof Number) ? Math.max(0.5, toNum(a, 5)) : rx;
            String tag = toStr(a, 6, "stone"); boolean hollow = a.length > 7 && toBool(a[7]);
            double irx = Math.max(0, rx - 1.15), irz = Math.max(0, rz - 1.15);
            for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++)
                for (int x = (int) Math.floor(cx0 - rx); x <= (int) Math.ceil(cx0 + rx); x++)
                    for (int z = (int) Math.floor(cz0 - rz); z <= (int) Math.ceil(cz0 + rz); z++) {
                        double nx = (x - cx0) / rx, nz = (z - cz0) / rz;
                        if (nx * nx + nz * nz <= 1.0) {
                            if (hollow && irx > 0 && irz > 0 && Math.pow((x - cx0) / irx, 2) + Math.pow((z - cz0) / irz, 2) < 1.0) continue;
                            c.put(x, y, z, BlockShape.BLOCK, tag, null, null, false, false);
                        }
                    }
            return 0;
        });

        def(scope, "cone", a -> {
            double cx0 = toNum(a, 0), cz0 = toNum(a, 2); int yb = toInt(a, 1); double rb = Math.max(1, toNum(a, 3)); int hh = Math.max(1, toInt(a, 4));
            String tag = toStr(a, 5, "roof"); boolean hollow = a.length > 6 && toBool(a[6]);
            for (int dy = 0; dy <= hh; dy++) {
                double r = rb * (1.0 - dy / (hh + 0.5)), ir = Math.max(0, r - 1.2);
                for (int x = (int) Math.floor(cx0 - r); x <= (int) Math.ceil(cx0 + r); x++)
                    for (int z = (int) Math.floor(cz0 - r); z <= (int) Math.ceil(cz0 + r); z++) {
                        double d = Math.hypot(x - cx0, z - cz0);
                        if (d <= r + 0.25 && (!hollow || d >= ir)) c.put(x, yb + dy, z, BlockShape.BLOCK, tag, null, null, false, false);
                    }
            }
            return 0;
        });

        def(scope, "dome", a -> {
            double cx0 = toNum(a, 0), cy0 = toNum(a, 1), cz0 = toNum(a, 2), r = Math.max(1, toNum(a, 3));
            String tag = toStr(a, 4, "roof"); boolean hollow = a.length > 5 ? toBool(a[5]) : true;
            int ri = (int) Math.ceil(r);
            for (int dy = 0; dy <= ri; dy++) for (int dx = -ri; dx <= ri; dx++) for (int dz = -ri; dz <= ri; dz++) {
                double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (d <= r + 0.3 && (!hollow || d >= r - 1.15))
                    c.put((int) Math.round(cx0 + dx), (int) Math.round(cy0 + dy), (int) Math.round(cz0 + dz), BlockShape.BLOCK, tag, null, null, false, false);
            }
            return 0;
        });

        def(scope, "line3d", a -> {
            double x1 = toNum(a, 0), y1 = toNum(a, 1), z1 = toNum(a, 2), x2 = toNum(a, 3), y2 = toNum(a, 4), z2 = toNum(a, 5);
            String tag = toStr(a, 6, "frame");
            int steps = Math.max(1, (int) Math.ceil(Math.sqrt(Math.pow(x2 - x1, 2) + Math.pow(y2 - y1, 2) + Math.pow(z2 - z1, 2)) * 1.5));
            for (int i = 0; i <= steps; i++) {
                double u = (double) i / steps;
                c.put((int) Math.round(x1 + (x2 - x1) * u), (int) Math.round(y1 + (y2 - y1) * u), (int) Math.round(z1 + (z2 - z1) * u), BlockShape.BLOCK, tag, null, null, false, false);
            }
            return 0;
        });

        def(scope, "catenary", a -> {
            double x1 = toNum(a, 0), y1 = toNum(a, 1), z1 = toNum(a, 2), x2 = toNum(a, 3), y2 = toNum(a, 4), z2 = toNum(a, 5), sag = toNum(a, 6);
            String tag = toStr(a, 7, "bridge_deck");
            boolean isChain = "chain".equalsIgnoreCase(tag) || "metal_chain".equalsIgnoreCase(tag);
            int steps = Math.max(4, (int) Math.ceil(Math.hypot(x2 - x1, z2 - z1) * 2));
            for (int i = 0; i <= steps; i++) {
                double u = (double) i / steps, drop = 4 * sag * u * (1 - u);
                int x = (int) Math.round(x1 + (x2 - x1) * u), y = (int) Math.round(y1 + (y2 - y1) * u - drop), z = (int) Math.round(z1 + (z2 - z1) * u);
                c.put(x, y, z, isChain ? BlockShape.CHAIN : BlockShape.SLAB, isChain ? "metal_chain" : tag, null, isChain ? Direction.Axis.Y : null, false, false);
            }
            return 0;
        });

        def(scope, "arch", a -> {
            double x1 = toNum(a, 0), yb = toNum(a, 1), z1 = toNum(a, 2), x2 = toNum(a, 3), z2 = toNum(a, 4), hh = Math.max(1, toNum(a, 5));
            String tag = toStr(a, 6, "stone_trim");
            int steps = Math.max(8, (int) Math.ceil((Math.hypot(x2 - x1, z2 - z1) + hh) * 2));
            for (int i = 0; i <= steps; i++) {
                double u = (double) i / steps;
                c.put((int) Math.round(x1 + (x2 - x1) * u), (int) Math.round(yb + Math.sin(u * Math.PI) * hh), (int) Math.round(z1 + (z2 - z1) * u), BlockShape.BLOCK, tag, null, null, false, false);
            }
            return 0;
        });

        def(scope, "stairsLine", a -> {
            double x1 = toNum(a, 0), y1 = toNum(a, 1), z1 = toNum(a, 2), x2 = toNum(a, 3), y2 = toNum(a, 4), z2 = toNum(a, 5);
            int w = Math.max(1, toInt(a, 6)); String tag = toStr(a, 7, "stair_stone");
            double dx = x2 - x1, dz = z2 - z1;
            Direction climbDir = Math.abs(dx) >= Math.abs(dz) ? (dx >= 0 ? Direction.EAST : Direction.WEST) : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
            double len = Math.max(1, Math.hypot(dx, dz)), px = -dz / len, pz = dx / len;
            int steps = Math.max(2, (int) Math.ceil(Math.max(len, Math.abs(y2 - y1)) * 1.6)), hw = w / 2;
            for (int i = 0; i <= steps; i++) {
                double u = (double) i / steps; int iy = (int) Math.round(y1 + (y2 - y1) * u);
                for (int ww = -hw; ww <= hw; ww++) {
                    int bx = (int) Math.round(x1 + dx * u + px * ww), bz = (int) Math.round(z1 + dz * u + pz * ww);
                    c.put(bx, iy, bz, BlockShape.STAIRS, tag, climbDir, null, false, false);
                    c.put(bx, iy - 1, bz, BlockShape.BLOCK, tag, null, null, false, false);
                    c.put(bx, iy + 1, bz, BlockShape.AIR, "air", null, null, false, false);
                    c.put(bx, iy + 2, bz, BlockShape.AIR, "air", null, null, false, false);
                    c.put(bx, iy + 3, bz, BlockShape.AIR, "air", null, null, false, false);
                }
            }
            return 0;
        });

        def(scope, "gableRoof", a -> {
            int x1 = Math.min(toInt(a, 0), toInt(a, 3)), x2 = Math.max(toInt(a, 0), toInt(a, 3)), yb = toInt(a, 1);
            int z1 = Math.min(toInt(a, 2), toInt(a, 4)), z2 = Math.max(toInt(a, 2), toInt(a, 4));
            int ov = a.length > 5 ? toInt(a, 5) : 1; String axis = toStr(a, 6, "x").toLowerCase(Locale.ROOT);
            String rt = toStr(a, 7, "roof_main"), tt = toStr(a, 8, "roof_trim");
            int rx1 = x1 - ov, rx2 = x2 + ov, rz1 = z1 - ov, rz2 = z2 + ov;
            if ("x".equals(axis)) {
                int sp = (rz2 - rz1) / 2;
                for (int s = 0; s <= sp; s++) {
                    int y = yb + s, za = rz1 + s, zb = rz2 - s;
                    for (int x = rx1; x <= rx2; x++) {
                        boolean tr = (x == rx1 || x == rx2 || s == 0 || s == sp); String t = tr ? tt : rt;
                        if (za == zb) c.put(x, y, za, BlockShape.SLAB, tt, null, null, false, false);
                        else {
                            c.put(x, y, za, BlockShape.STAIRS, t, Direction.SOUTH, null, false, false);
                            c.put(x, y, zb, BlockShape.STAIRS, t, Direction.NORTH, null, false, false);
                            if (tr && s > 0) {
                                c.put(x, y - 1, za, BlockShape.STAIRS, tt, Direction.NORTH, null, true, false);
                                c.put(x, y - 1, zb, BlockShape.STAIRS, tt, Direction.SOUTH, null, true, false);
                            }
                        }
                    }
                }
            } else {
                int sp = (rx2 - rx1) / 2;
                for (int s = 0; s <= sp; s++) {
                    int y = yb + s, xa = rx1 + s, xb = rx2 - s;
                    for (int z = rz1; z <= rz2; z++) {
                        boolean tr = (z == rz1 || z == rz2 || s == 0 || s == sp); String t = tr ? tt : rt;
                        if (xa == xb) c.put(xa, y, z, BlockShape.SLAB, tt, null, null, false, false);
                        else {
                            c.put(xa, y, z, BlockShape.STAIRS, t, Direction.EAST, null, false, false);
                            c.put(xb, y, z, BlockShape.STAIRS, t, Direction.WEST, null, false, false);
                            if (tr && s > 0) {
                                c.put(xa, y - 1, z, BlockShape.STAIRS, tt, Direction.WEST, null, true, false);
                                c.put(xb, y - 1, z, BlockShape.STAIRS, tt, Direction.EAST, null, true, false);
                            }
                        }
                    }
                }
            }
            return 0;
        });

        def(scope, "pagodaRoof", a -> {
            double cx0 = toNum(a, 0), cz0 = toNum(a, 2); int yb = toInt(a, 1); double rx = Math.max(2, toNum(a, 3)), rz = Math.max(2, toNum(a, 4));
            int hh = Math.max(2, toInt(a, 5)); double cv = a.length > 6 ? toNum(a, 6) : 1.5;
            String rt = toStr(a, 7, "roof_main"), tt = toStr(a, 8, "roof_trim");
            for (int x = (int) Math.floor(cx0 - rx - 1); x <= (int) Math.ceil(cx0 + rx + 1); x++)
                for (int z = (int) Math.floor(cz0 - rz - 1); z <= (int) Math.ceil(cz0 + rz + 1); z++) {
                    double nx = Math.abs(x - cx0) / rx, nz = Math.abs(z - cz0) / rz, d = Math.max(nx, nz);
                    if (d > 1.05) continue;
                    double cf = Math.min(nx, nz), lift = (d > 0.72) ? Math.pow((d - 0.72) / 0.33, 2) * cv * (0.4 + 0.9 * cf) : 0;
                    int y = yb + (int) Math.round(Math.pow(Math.max(0, 1 - d), 1.35) * hh + lift);
                    boolean ridge = Math.abs(nx - nz) < 0.14 || d > 0.92 || d < 0.12;
                    c.put(x, y, z, d > 0.88 ? BlockShape.SLAB : BlockShape.BLOCK, ridge ? tt : rt, null, null, lift > 0.45, false);
                }
            return 0;
        });

        def(scope, "spiralStair", a -> {
            int cx0 = toInt(a, 0), y1 = toInt(a, 1), y2 = toInt(a, 2), cz0 = toInt(a, 3), rad = Math.max(2, toInt(a, 4));
            String st = toStr(a, 5, "stair_wood"), ct = toStr(a, 6, "frame");
            int spt = Math.max(8, rad * 4);
            for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
                c.put(cx0, y, cz0, BlockShape.PILLAR, ct, null, Direction.Axis.Y, false, false);
                double ang = ((y - y1) * 2 * Math.PI) / spt;
                for (int r = 1; r <= rad; r++) {
                    int sx = cx0 + (int) Math.round(Math.cos(ang) * r), sz = cz0 + (int) Math.round(Math.sin(ang) * r);
                    c.put(sx, y, sz, BlockShape.SLAB, st, null, null, false, false);
                    c.put(sx, y + 1, sz, BlockShape.AIR, "air", null, null, false, false);
                    c.put(sx, y + 2, sz, BlockShape.AIR, "air", null, null, false, false);
                }
            }
            return 0;
        });

        def(scope, "tree", a -> {
            int x = toInt(a, 0), y = toInt(a, 1), z = toInt(a, 2);
            String st = toStr(a, 3, "pine").toLowerCase(Locale.ROOT);
            int hh = a.length > 4 ? Math.max(4, toInt(a, 4)) : 9;
            String tt = toStr(a, 5, "tree_trunk"), lt = toStr(a, 6, "sakura".equals(st) ? "sakura_leaves" : "foliage");
            double lx = (hash3(x, y, z) - 0.5) * ("pine".equals(st) ? 0.28 : 0.18);
            double lz = (hash3(z, y, x) - 0.5) * ("pine".equals(st) ? 0.28 : 0.18);
            int tx = x, tz = z;
            for (int dy = 0; dy < hh; dy++) {
                tx = x + (int) Math.round(lx * dy); tz = z + (int) Math.round(lz * dy);
                c.put(tx, y + dy, tz, BlockShape.PILLAR, tt, null, Direction.Axis.Y, false, false);
            }
            if ("pine".equals(st)) {
                for (int l = 0; l < Math.max(3, hh / 2); l++) {
                    int ly = y + hh - 1 - l * 2, r = 1 + (int) Math.round(l * 0.85);
                    for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++)
                        if (Math.hypot(dx, dz) <= r + 0.35 && (Math.abs(dx) + Math.abs(dz) > 0 || l == 0))
                            c.put(tx + dx, ly, tz + dz, BlockShape.LEAVES, lt, null, null, false, false);
                }
                c.put(tx, y + hh, tz, BlockShape.LEAVES, lt, null, null, false, false);
            } else {
                int cr = Math.max(2, hh / 3 + 1);
                for (int dy = -1; dy <= cr; dy++) {
                    double lr = cr * Math.sin(((dy + 1.5) / (cr + 2.0)) * Math.PI);
                    int ri = (int) Math.ceil(lr);
                    for (int dx = -ri; dx <= ri; dx++) for (int dz = -ri; dz <= ri; dz++)
                        if (Math.hypot(dx, dz) <= lr + (hash3(tx + dx, y + hh + dy, tz + dz) - 0.35) * 0.8)
                            c.put(tx + dx, y + hh - 1 + dy, tz + dz, BlockShape.LEAVES, lt, null, null, false, false);
                }
            }
            return 0;
        });

        def(scope, "waterfall", a -> {
            int x = toInt(a, 0), yt = toInt(a, 1), yb = toInt(a, 2), z = toInt(a, 3), hw = Math.max(1, toInt(a, 4)) / 2;
            for (int y = Math.max(yt, yb); y >= Math.min(yt, yb); y--)
                for (int dx = -hw; dx <= hw; dx++) c.put(x + dx, y, z, BlockShape.WATER, "water", null, null, false, false);
            return 0;
        });

        def(scope, "scatter", a -> {
            int x1 = Math.min(toInt(a, 0), toInt(a, 3)), x2 = Math.max(toInt(a, 0), toInt(a, 3));
            int y1 = Math.min(toInt(a, 1), toInt(a, 4)), y2 = Math.max(toInt(a, 1), toInt(a, 4));
            int z1 = Math.min(toInt(a, 2), toInt(a, 5)), z2 = Math.max(toInt(a, 2), toInt(a, 5));
            String from = toStr(a, 6, "stone").toLowerCase(Locale.ROOT), to = toStr(a, 7, "mossy_stone").toLowerCase(Locale.ROOT);
            double prob = a.length > 8 ? toNum(a, 8) : 0.25, scale = a.length > 9 ? toNum(a, 9) : 0.18;
            for (int x = x1; x <= x2; x++) for (int y = y1; y <= y2; y++) for (int z = z1; z <= z2; z++) {
                TaggedVoxel tv = c.get(x, y, z);
                if (tv != null && tv.partTag().equals(from) && fbm3(x * scale, y * scale, z * scale, 2) < prob)
                    c.put(x, y, z, tv.shape(), to, tv.facing(), tv.axis(), tv.topHalf(), tv.openOrHanging());
            }
            return 0;
        });
    }

    private static void putDecor(ModuleCanvas c, int x, int y, int z, String rawKind, @Nullable Direction d) {
        String kind = ModpackBlockMatcher.decorName(rawKind);
        ModpackBlockMatcher.resolveDecorBlock(kind);
        Direction dir = (d == null || !d.getAxis().isHorizontal()) ? Direction.NORTH : d;
        c.put(x, y, z, BlockShape.DECOR, "decor:" + kind, dir, null, false, false);
        if (kind.endsWith("_bed")) {
            c.put(x + dir.getStepX(), y, z + dir.getStepZ(), BlockShape.DECOR, "decor:" + kind, dir, null, true, false);
        }
    }

    // ==================== Math & Conversion Helpers ====================

    private static double hash3(int x, int y, int z) {
        int h = x * 374761393 + y * 668265263 + z * 2147483647;
        h = (h ^ (h >> 13)) * 1274126177; h = h ^ (h >> 16);
        return (h & 0x7FFFFFFF) / (double) 0x7FFFFFFF;
    }
    private static double fade(double t) { return t * t * t * (t * (t * 6.0 - 15.0) + 10.0); }
    private static double smoothNoise2(double x, double z) {
        int xi = (int) Math.floor(x), zi = (int) Math.floor(z);
        double xf = fade(x - xi), zf = fade(z - zi);
        double ix0 = hash3(xi, 0, zi) + (hash3(xi + 1, 0, zi) - hash3(xi, 0, zi)) * xf;
        double ix1 = hash3(xi, 0, zi + 1) + (hash3(xi + 1, 0, zi + 1) - hash3(xi, 0, zi + 1)) * xf;
        return ix0 + (ix1 - ix0) * zf;
    }
    private static double smoothNoise3(double x, double y, double z) {
        int xi = (int) Math.floor(x), yi = (int) Math.floor(y), zi = (int) Math.floor(z);
        double xf = fade(x - xi), yf = fade(y - yi), zf = fade(z - zi);
        double x00 = hash3(xi, yi, zi) + (hash3(xi + 1, yi, zi) - hash3(xi, yi, zi)) * xf;
        double x10 = hash3(xi, yi + 1, zi) + (hash3(xi + 1, yi + 1, zi) - hash3(xi, yi + 1, zi)) * xf;
        double x01 = hash3(xi, yi, zi + 1) + (hash3(xi + 1, yi, zi + 1) - hash3(xi, yi, zi + 1)) * xf;
        double x11 = hash3(xi, yi + 1, zi + 1) + (hash3(xi + 1, yi + 1, zi + 1) - hash3(xi, yi + 1, zi + 1)) * xf;
        double y0 = x00 + (x10 - x00) * yf, y1 = x01 + (x11 - x01) * yf;
        return y0 + (y1 - y0) * zf;
    }
    private static double fbm2(double x, double z, int oct) {
        double sum = 0, amp = 0.5, freq = 1, norm = 0;
        for (int i = 0; i < oct; i++) { sum += smoothNoise2(x * freq, z * freq) * amp; norm += amp; amp *= 0.5; freq *= 2.03; }
        return sum / norm;
    }
    private static double fbm3(double x, double y, double z, int oct) {
        double sum = 0, amp = 0.5, freq = 1, norm = 0;
        for (int i = 0; i < oct; i++) { sum += smoothNoise3(x * freq, y * freq, z * freq) * amp; norm += amp; amp *= 0.5; freq *= 2.03; }
        return sum / norm;
    }

    private static double toNum(Object[] args, int idx) {
        if (idx >= args.length || args[idx] == null) return 0.0;
        if (args[idx] instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(args[idx].toString()); } catch (Exception e) { return 0.0; }
    }
    private static int toInt(Object[] args, int idx) { return (int) Math.round(toNum(args, idx)); }
    private static String toStr(Object[] args, int idx, String def) {
        if (idx >= args.length || args[idx] == null || args[idx] == Undefined.instance) return def;
        return args[idx].toString();
    }
    private static boolean toBool(Object val) {
        if (val == null || val == Undefined.instance) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.doubleValue() != 0.0;
        String s = val.toString().trim().toLowerCase(Locale.ROOT);
        return !s.isEmpty() && !"false".equals(s) && !"0".equals(s);
    }
    @Nullable private static Direction parseDir(String s) {
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "north", "n" -> Direction.NORTH;
            case "south", "s" -> Direction.SOUTH;
            case "east", "e" -> Direction.EAST;
            case "west", "w" -> Direction.WEST;
            default -> null;
        };
    }
    private static Direction.Axis parseAxis(String s) {
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "x" -> Direction.Axis.X;
            case "z" -> Direction.Axis.Z;
            default -> Direction.Axis.Y;
        };
    }
}
