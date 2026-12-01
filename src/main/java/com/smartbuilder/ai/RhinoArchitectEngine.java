package com.smartbuilder.ai;

import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.ScriptResult;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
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
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Sandboxed full JavaScript (ES6 via Mozilla Rhino) procedural voxel architecture engine
 * used by the Master Builder Wand's Architect Agent.
 *
 * Features:
 * - Strict ClassShutter sandbox (blocks all Java reflection/host class access)
 * - Instruction-count watchdog (prevents infinite loops while allowing 12M JS ops)
 * - Native Java bulk primitives + ArchLib (smooth Perlin/FBM noise, pagoda/gable roofs,
 *   catenary suspension bridges, spiral stairs, arches, domes, organic trees, waterfalls,
 *   and noise-driven weathering scatter).
 */
public final class RhinoArchitectEngine {

    private static final int MAX_INSTRUCTIONS = 12_000_000;
    private static final int WATCHDOG_THRESHOLD = 25_000;

    private static final SandboxContextFactory CONTEXT_FACTORY = new SandboxContextFactory();

    private RhinoArchitectEngine() {}

    public static ScriptResult execute(String jsCode, SelectionBox innerBox, @Nullable Level level) {
        VoxelCanvas canvas = new VoxelCanvas(innerBox, level);
        List<String> warnings = new ArrayList<>();

        SandboxContext cx = (SandboxContext) CONTEXT_FACTORY.enterContext();
        try {
            cx.setInterpretedMode(true); // Interpreted mode required for observeInstructionCount watchdog
            cx.setLanguageVersion(Context.VERSION_ES6);
            cx.setInstructionObserverThreshold(WATCHDOG_THRESHOLD);
            cx.setClassShutter(SANDBOX_SHUTTER);
            cx.resetBudget(MAX_INSTRUCTIONS);

            ScriptableObject scope = cx.initSafeStandardObjects();

            // Expose dimensions & constants
            ScriptableObject.putProperty(scope, "SX", innerBox.sizeX());
            ScriptableObject.putProperty(scope, "SY", innerBox.sizeY());
            ScriptableObject.putProperty(scope, "SZ", innerBox.sizeZ());
            ScriptableObject.putProperty(scope, "PI", Math.PI);

            registerApi(scope, canvas);

            String preparedJs = preprocessJsForRhino(jsCode);
            cx.evaluateString(scope, preparedJs, "architect_agent.js", 1, null);
        } finally {
            Context.exit();
        }

        return new ScriptResult(
                canvas.voxels,
                canvas.usedTags,
                canvas.tagShapes,
                canvas.outOfBoundsCount,
                canvas.unknownFunctions,
                warnings
        );
    }

    // ==================== Strict Sandbox & JS Preprocessor ====================

    /**
     * Normalizes modern JS idioms that older/strict Rhino parser modes choke on:
     * 1. Converts standalone `const` declarations (outside strings & comments) to `let`
     *    so sibling block redeclarations never trigger legacy Rhino "redeclaration of const" errors.
     * 2. Rewrites `for (let/const/var [a, b, ...] of expr)` destructuring loops into
     *    standard `for (var __item of expr) { var a = __item[0], ... }` when possible.
     */
    static String preprocessJsForRhino(String js) {
        if (js == null || js.isEmpty()) return "";
        StringBuilder out = new StringBuilder(js.length() + 64);
        int n = js.length();
        int i = 0;
        while (i < n) {
            char ch = js.charAt(i);
            // Preserve line comments
            if (ch == '/' && i + 1 < n && js.charAt(i + 1) == '/') {
                int end = js.indexOf('\n', i);
                if (end < 0) end = n;
                out.append(js, i, end);
                i = end;
                continue;
            }
            // Preserve block comments
            if (ch == '/' && i + 1 < n && js.charAt(i + 1) == '*') {
                int end = js.indexOf("*/", i + 2);
                end = (end < 0) ? n : end + 2;
                out.append(js, i, end);
                i = end;
                continue;
            }
            // Preserve single/double/template string literals
            if (ch == '"' || ch == '\'' || ch == '`') {
                char quote = ch;
                out.append(ch);
                i++;
                while (i < n) {
                    char sc = js.charAt(i);
                    out.append(sc);
                    if (sc == '\\' && i + 1 < n) {
                        i++;
                        out.append(js.charAt(i));
                    } else if (sc == quote) {
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            // Rewrite standalone `const` keyword -> `var` (safe in Rhino interpreted mode; prevents sibling-loop redeclaration errors)
            if (ch == 'c' && i + 5 <= n && js.startsWith("const", i)) {
                boolean prevOk = (i == 0) || !isJsIdentChar(js.charAt(i - 1));
                boolean nextOk = (i + 5 < n) && Character.isWhitespace(js.charAt(i + 5));
                if (prevOk && nextOk) {
                    out.append("var");
                    i += 5;
                    continue;
                }
            }
            out.append(ch);
            i++;
        }
        return rewriteForOfArrayDestructuring(out.toString());
    }

    private static boolean isJsIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static String rewriteForOfArrayDestructuring(String js) {
        // Matches: for (var/let [a, b, c] of iterable) {   OR   for (var/let [a, b] of iterable) <single-stmt>
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "for\\s*\\(\\s*(?:var|let|const)\\s*\\[([^\\]]+)\\]\\s+of\\s+([^\\)]+)\\)\\s*(\\{)?");
        java.util.regex.Matcher m = p.matcher(js);
        StringBuilder sb = new StringBuilder();
        int idx = 0;
        while (m.find()) {
            String varsRaw = m.group(1);
            String iterExpr = m.group(2).trim();
            String openBrace = m.group(3);
            String tmp = "__sbItem" + (idx++);
            String[] parts = varsRaw.split(",");
            StringBuilder decls = new StringBuilder();
            for (int k = 0; k < parts.length; k++) {
                String v = parts[k].trim();
                if (!v.isEmpty()) {
                    decls.append("var ").append(v).append("=").append(tmp).append("[").append(k).append("];");
                }
            }
            if (openBrace != null) {
                // Block body: inject destructuring right after '{'
                String repl = "for (var " + tmp + " of " + iterExpr + ") { " + decls;
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(repl));
            } else {
                // Single-statement body (no braces): find statement end? Safer: wrap only when followed by another `for` or statement?
                // Actually in Rhino, let's check if blockless for-of with destructuring needs braces around the next statement!
                // We will leave single-line replacement via a tiny balanced-statement helper below instead.
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(m.group(0)));
            }
        }
        m.appendTail(sb);
        // Handle brace-less `for (var/let [a,b] of expr)\n  stmt;` cleanly!
        return rewriteBracelessForOfDestructuring(sb.toString(), idx);
    }

    private static String rewriteBracelessForOfDestructuring(String js, int startIdx) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "for\\s*\\(\\s*(?:var|let|const)\\s*\\[([^\\]]+)\\]\\s+of\\s+([^\\)]+)\\)");
        int idx = startIdx;
        while (true) {
            java.util.regex.Matcher m = p.matcher(js);
            if (!m.find()) break;
            String varsRaw = m.group(1);
            String iterExpr = m.group(2).trim();
            int afterHeader = m.end();
            // Find end of the single statement (handling nested for/if/while/blocks!)
            int stmtEnd = findSingleStatementEnd(js, afterHeader);
            String tmp = "__sbItem" + (idx++);
            String[] parts = varsRaw.split(",");
            StringBuilder decls = new StringBuilder();
            for (int k = 0; k < parts.length; k++) {
                String v = parts[k].trim();
                if (!v.isEmpty()) {
                    decls.append("var ").append(v).append("=").append(tmp).append("[").append(k).append("]; ");
                }
            }
            String body = js.substring(afterHeader, stmtEnd);
            js = js.substring(0, m.start())
                    + "for (var " + tmp + " of " + iterExpr + ") { " + decls + body + " }"
                    + js.substring(stmtEnd);
        }
        return js;
    }

    private static int findSingleStatementEnd(String js, int pos) {
        int n = js.length();
        while (pos < n && Character.isWhitespace(js.charAt(pos))) pos++;
        if (pos >= n) return n;
        // If nested control header (for / if / while), skip its (...) then recursively find its body end
        for (String kw : new String[]{"for", "if", "while"}) {
            if (js.startsWith(kw, pos) && (pos + kw.length() >= n || !isJsIdentChar(js.charAt(pos + kw.length())))) {
                int p = pos + kw.length();
                while (p < n && Character.isWhitespace(js.charAt(p))) p++;
                if (p < n && js.charAt(p) == '(') {
                    p = skipBalanced(js, p, '(', ')');
                    return findSingleStatementEnd(js, p);
                }
            }
        }
        if (js.charAt(pos) == '{') {
            return skipBalanced(js, pos, '{', '}');
        }
        // Simple statement ending at ';' or newline
        int p = pos;
        while (p < n) {
            char c = js.charAt(p);
            if (c == ';') return p + 1;
            if (c == '\n') return p;
            if (c == '"' || c == '\'') {
                char q = c; p++;
                while (p < n && js.charAt(p) != q) { if (js.charAt(p) == '\\') p++; p++; }
            }
            p++;
        }
        return n;
    }

    private static int skipBalanced(String js, int start, char open, char close) {
        int n = js.length(), depth = 0, p = start;
        while (p < n) {
            char c = js.charAt(p);
            if (c == '"' || c == '\'') {
                char q = c; p++;
                while (p < n && js.charAt(p) != q) { if (js.charAt(p) == '\\') p++; p++; }
            } else if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) return p + 1;
            }
            p++;
        }
        return n;
    }

    private static final ClassShutter SANDBOX_SHUTTER = fullClassName -> false;

    private static final class SandboxContext extends Context {
        private int instructionsRemaining = MAX_INSTRUCTIONS;

        SandboxContext(ContextFactory factory) {
            super(factory);
        }

        void resetBudget(int max) {
            this.instructionsRemaining = max;
        }
    }

    private static final class SandboxContextFactory extends ContextFactory {
        @Override
        protected Context makeContext() {
            return new SandboxContext(this);
        }

        @Override
        protected void observeInstructionCount(Context cx, int instructionCount) {
            SandboxContext scx = (SandboxContext) cx;
            scx.instructionsRemaining -= instructionCount;
            if (scx.instructionsRemaining <= 0) {
                throw new RuntimeException("Architect JS script exceeded safety instruction budget (" + MAX_INSTRUCTIONS + ")");
            }
        }
    }

    // ==================== Voxel Canvas & Native ArchLib ====================

    private static final class VoxelCanvas {
        final SelectionBox innerBox;
        @Nullable final Level level;
        final Map<BlockPos, TaggedVoxel> voxels = new HashMap<>();
        final Set<String> usedTags = new LinkedHashSet<>();
        final Map<String, Set<BlockShape>> tagShapes = new HashMap<>();
        final Map<Long, Integer> groundCache = new HashMap<>();
        final Map<Long, Boolean> waterCache = new HashMap<>();
        final Set<String> unknownFunctions = new LinkedHashSet<>();
        int outOfBoundsCount = 0;

        VoxelCanvas(SelectionBox innerBox, @Nullable Level level) {
            this.innerBox = innerBox;
            this.level = level;
        }

        int groundY(int lx, int lz) {
            if (level == null) return 0;
            long key = (((long) lx) << 32) | (lz & 0xFFFFFFFFL);
            return groundCache.computeIfAbsent(key, k -> {
                int wx = innerBox.min().getX() + lx;
                int wz = innerBox.min().getZ() + lz;
                int wy = WorldContextExtractor.findSolidGroundWorldY(
                        level, wx, wz, innerBox.min().getY() - 8, innerBox.max().getY());
                return Math.max(0, wy - innerBox.min().getY());
            });
        }

        boolean isWater(int lx, int lz) {
            if (level == null) return false;
            long key = (((long) lx) << 32) | (lz & 0xFFFFFFFFL);
            return waterCache.computeIfAbsent(key, k -> {
                int wx = innerBox.min().getX() + lx;
                int wz = innerBox.min().getZ() + lz;
                for (int wy = innerBox.max().getY(); wy >= innerBox.min().getY(); wy--) {
                    BlockState s = level.getBlockState(new BlockPos(wx, wy, wz));
                    if (!s.getFluidState().isEmpty()) return true;
                    if (!WorldContextExtractor.isVegetationOrNonGround(s)) return false;
                }
                return false;
            });
        }

        boolean inBounds(int x, int y, int z) {
            return x >= 0 && x < innerBox.sizeX()
                    && y >= 0 && y < innerBox.sizeY()
                    && z >= 0 && z < innerBox.sizeZ();
        }

        void put(int x, int y, int z, BlockShape shape, String tag,
                 @Nullable Direction facing, @Nullable Direction.Axis axis,
                 boolean topHalf, boolean openOrHanging) {
            if (!inBounds(x, y, z)) {
                outOfBoundsCount++;
                return;
            }
            String cleanTag = (tag == null || tag.isBlank()) ? "wall" : tag.trim().toLowerCase(Locale.ROOT);
            if ("air".equals(cleanTag) || shape == BlockShape.AIR) {
                voxels.put(new BlockPos(x, y, z), new TaggedVoxel(BlockShape.AIR, "air", null, null, false, false));
                return;
            }
            voxels.put(new BlockPos(x, y, z), new TaggedVoxel(shape, cleanTag, facing, axis, topHalf, openOrHanging));
            usedTags.add(cleanTag);
            tagShapes.computeIfAbsent(cleanTag, k -> new LinkedHashSet<>()).add(shape);
        }

        @Nullable
        TaggedVoxel get(int x, int y, int z) {
            return voxels.get(new BlockPos(x, y, z));
        }
    }

    // ==================== API Registration ====================

    @FunctionalInterface
    private interface JsFn {
        Object invoke(Object[] args);
    }

    private static void def(ScriptableObject scope, String name, JsFn fn) {
        ScriptableObject.putProperty(scope, name, new BaseFunction() {
            @Override
            public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                return fn.invoke(args);
            }
        });
    }

    private static void registerApi(ScriptableObject scope, VoxelCanvas c) {
        // ---- Base 19 Voxel Primitives ----
        JsFn setFn = args -> {
            int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
            String tag = toStr(args, 3, "wall");
            Direction dir = args.length > 4 ? parseDir(toStr(args, 4, "")) : null;
            BlockShape shape = "air".equalsIgnoreCase(tag) ? BlockShape.AIR : BlockShape.BLOCK;
            c.put(x, y, z, shape, tag, dir, null, false, false);
            return 0;
        };
        def(scope, "set", setFn);
        def(scope, "block", setFn);

        JsFn boxFn = args -> {
            int x1 = toInt(args, 0), y1 = toInt(args, 1), z1 = toInt(args, 2);
            int x2 = toInt(args, 3), y2 = toInt(args, 4), z2 = toInt(args, 5);
            String tag = toStr(args, 6, "wall");
            BlockShape shape = "air".equalsIgnoreCase(tag) ? BlockShape.AIR : BlockShape.BLOCK;
            for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++)
                for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++)
                    for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++)
                        c.put(x, y, z, shape, tag, null, null, false, false);
            return 0;
        };
        def(scope, "box", boxFn);
        def(scope, "fill", boxFn);

        def(scope, "hollowBox", args -> {
            int x1 = Math.min(toInt(args, 0), toInt(args, 3)), x2 = Math.max(toInt(args, 0), toInt(args, 3));
            int y1 = Math.min(toInt(args, 1), toInt(args, 4)), y2 = Math.max(toInt(args, 1), toInt(args, 4));
            int z1 = Math.min(toInt(args, 2), toInt(args, 5)), z2 = Math.max(toInt(args, 2), toInt(args, 5));
            String tag = toStr(args, 6, "wall");
            for (int x = x1; x <= x2; x++)
                for (int y = y1; y <= y2; y++)
                    for (int z = z1; z <= z2; z++)
                        if (x == x1 || x == x2 || y == y1 || y == y2 || z == z1 || z == z2)
                            c.put(x, y, z, BlockShape.BLOCK, tag, null, null, false, false);
            return 0;
        });

        def(scope, "clear", args -> {
            int x1 = toInt(args, 0), y1 = toInt(args, 1), z1 = toInt(args, 2);
            int x2 = toInt(args, 3), y2 = toInt(args, 4), z2 = toInt(args, 5);
            for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++)
                for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++)
                    for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++)
                        c.put(x, y, z, BlockShape.AIR, "air", null, null, false, false);
            return 0;
        });

        def(scope, "pillar", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.PILLAR,
                    toStr(args, 3, "frame"), null, parseAxis(toStr(args, 4, "y")), false, false);
            return 0;
        });

        def(scope, "pillarDown", args -> {
            int x = toInt(args, 0), startY = toInt(args, 1), z = toInt(args, 2);
            String tag = toStr(args, 3, "foundation");
            BlockShape shape = (tag.contains("frame") || tag.contains("pillar") || tag.contains("stilt") || tag.contains("log"))
                    ? BlockShape.PILLAR : BlockShape.BLOCK;
            int gY = c.groundY(x, z);
            for (int y = startY; y >= Math.max(0, gY); y--) {
                c.put(x, y, z, shape, tag, null, Direction.Axis.Y, false, false);
            }
            return 0;
        });

        def(scope, "stairs", args -> {
            Direction d = parseDir(toStr(args, 4, "north"));
            boolean top = "top".equalsIgnoreCase(toStr(args, 5, "bottom"));
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.STAIRS,
                    toStr(args, 3, "roof"), d != null ? d : Direction.NORTH, null, top, false);
            return 0;
        });

        def(scope, "slab", args -> {
            boolean top = "top".equalsIgnoreCase(toStr(args, 4, "bottom"));
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.SLAB,
                    toStr(args, 3, "roof_trim"), null, null, top, false);
            return 0;
        });

        def(scope, "wall", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.WALL,
                    toStr(args, 3, "stone_wall"), null, null, false, false);
            return 0;
        });

        def(scope, "fence", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.FENCE,
                    toStr(args, 3, "fence"), null, null, false, false);
            return 0;
        });

        def(scope, "trapdoor", args -> {
            Direction d = parseDir(toStr(args, 4, "north"));
            boolean open = args.length > 5 ? toBool(args[5]) : true;
            boolean top = "top".equalsIgnoreCase(toStr(args, 6, "bottom"));
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.TRAPDOOR,
                    toStr(args, 3, "shutter"), d != null ? d : Direction.NORTH, null, top, open);
            return 0;
        });

        def(scope, "door", args -> {
            int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
            String tag = args.length >= 5 ? toStr(args, 3, "door") : "door";
            Direction d = parseDir(toStr(args, args.length >= 5 ? 4 : 3, "south"));
            Direction dir = d != null ? d : Direction.SOUTH;
            c.put(x, y, z, BlockShape.DOOR, tag, dir, null, false, false);
            c.put(x, y + 1, z, BlockShape.DOOR, tag, dir, null, true, false);
            return 0;
        });

        def(scope, "glass", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.GLASS,
                    toStr(args, 3, "window"), null, null, false, false);
            return 0;
        });

        JsFn paneFn = args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.GLASS_PANE,
                    toStr(args, 3, "window"), null, null, false, false);
            return 0;
        };
        def(scope, "pane", paneFn);
        def(scope, "glass_pane", paneFn);

        def(scope, "lantern", args -> {
            boolean hanging = args.length > 3 && toBool(args[3]);
            String tag = args.length > 4 ? toStr(args, 4, "light") : "light";
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.LANTERN, tag, null, null, false, hanging);
            return 0;
        });

        def(scope, "torch", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.TORCH, "torch", null, null, false, false);
            return 0;
        });

        JsFn potFn = args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.FLOWER_POT, "decor_pot", null, null, false, false);
            return 0;
        };
        def(scope, "pot", potFn);
        def(scope, "flower_pot", potFn);

        JsFn leavesFn = args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.LEAVES,
                    toStr(args, 3, "foliage"), null, null, false, false);
            return 0;
        };
        def(scope, "leaves", leavesFn);
        def(scope, "foliage", leavesFn);

        def(scope, "chain", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.CHAIN, "metal_chain", null, Direction.Axis.Y, false, false);
            return 0;
        });

        def(scope, "carpet", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.CARPET,
                    toStr(args, 3, "carpet"), null, null, false, false);
            return 0;
        });

        JsFn decorFn = args -> {
            String kind = toStr(args, 3, "barrel").trim().toLowerCase(Locale.ROOT);
            Direction d = args.length > 4 ? parseDir(toStr(args, 4, "north")) : Direction.NORTH;
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.DECOR,
                    "decor:" + kind, d != null ? d : Direction.NORTH, null, false, false);
            return 0;
        };
        def(scope, "decor", decorFn);
        def(scope, "furniture", decorFn);

        def(scope, "water", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.WATER, "water", null, null, false, false);
            return 0;
        });

        def(scope, "glow", args -> {
            c.put(toInt(args, 0), toInt(args, 1), toInt(args, 2), BlockShape.GLOW,
                    toStr(args, 3, "glow_accent"), null, null, false, false);
            return 0;
        });

        // ---- Terrain & Math / Smooth Noise ----
        def(scope, "groundY", args -> c.groundY(toInt(args, 0), toInt(args, 1)));
        def(scope, "isWater", args -> c.isWater(toInt(args, 0), toInt(args, 1)) ? 1 : 0);

        def(scope, "sin", args -> Math.sin(toNum(args, 0)));
        def(scope, "cos", args -> Math.cos(toNum(args, 0)));
        def(scope, "abs", args -> Math.abs(toNum(args, 0)));
        def(scope, "floor", args -> Math.floor(toNum(args, 0)));
        def(scope, "ceil", args -> Math.ceil(toNum(args, 0)));
        def(scope, "round", args -> (double) Math.round(toNum(args, 0)));
        def(scope, "sqrt", args -> Math.sqrt(Math.max(0, toNum(args, 0))));
        def(scope, "pow", args -> Math.pow(toNum(args, 0), toNum(args, 1)));
        def(scope, "min", args -> Math.min(toNum(args, 0), toNum(args, 1)));
        def(scope, "max", args -> Math.max(toNum(args, 0), toNum(args, 1)));
        def(scope, "clamp", args -> Math.max(toNum(args, 1), Math.min(toNum(args, 2), toNum(args, 0))));
        def(scope, "lerp", args -> {
            double a = toNum(args, 0), b = toNum(args, 1), t = toNum(args, 2);
            return a + (b - a) * t;
        });
        def(scope, "smoothstep", args -> {
            double e0 = toNum(args, 0), e1 = toNum(args, 1), x = toNum(args, 2);
            double t = Math.max(0.0, Math.min(1.0, (x - e0) / (e1 - e0 + 1e-9)));
            return t * t * (3.0 - 2.0 * t);
        });
        def(scope, "dist2", args -> Math.hypot(toNum(args, 2) - toNum(args, 0), toNum(args, 3) - toNum(args, 1)));
        def(scope, "dist3", args -> {
            double dx = toNum(args, 3) - toNum(args, 0);
            double dy = toNum(args, 4) - toNum(args, 1);
            double dz = toNum(args, 5) - toNum(args, 2);
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        });
        def(scope, "hash", args -> hash3(toInt(args, 0), toInt(args, 1), toInt(args, 2)));
        def(scope, "noise", args -> smoothNoise2(toNum(args, 0), toNum(args, 1)));
        def(scope, "perlin2", args -> smoothNoise2(toNum(args, 0), toNum(args, 1)));
        def(scope, "fbm2", args -> {
            double x = toNum(args, 0), z = toNum(args, 1);
            int oct = args.length > 2 ? Math.max(1, Math.min(6, toInt(args, 2))) : 3;
            double scale = args.length > 3 ? toNum(args, 3) : 0.08;
            return fbm2(x * scale, z * scale, oct);
        });
        def(scope, "fbm3", args -> {
            double x = toNum(args, 0), y = toNum(args, 1), z = toNum(args, 2);
            int oct = args.length > 3 ? Math.max(1, Math.min(5, toInt(args, 3))) : 3;
            double scale = args.length > 4 ? toNum(args, 4) : 0.08;
            return fbm3(x * scale, y * scale, z * scale, oct);
        });

        // ---- ArchLib: High-Level Architectural & Landscape Macros ----
        def(scope, "cylinder", args -> {
            double cx = toNum(args, 0), cz = toNum(args, 3);
            int y1 = toInt(args, 1), y2 = toInt(args, 2);
            double rx = Math.max(0.5, toNum(args, 4));
            double rz = args.length > 5 && args[5] instanceof Number ? Math.max(0.5, toNum(args, 5)) : rx;
            String tag = toStr(args, 6, "stone");
            boolean hollow = args.length > 7 && toBool(args[7]);
            int minX = (int) Math.floor(cx - rx), maxX = (int) Math.ceil(cx + rx);
            int minZ = (int) Math.floor(cz - rz), maxZ = (int) Math.ceil(cz + rz);
            double irx = Math.max(0, rx - 1.15), irz = Math.max(0, rz - 1.15);
            for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
                for (int x = minX; x <= maxX; x++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        double nx = (x - cx) / rx, nz = (z - cz) / rz;
                        double d2 = nx * nx + nz * nz;
                        if (d2 <= 1.0) {
                            if (hollow && irx > 0 && irz > 0) {
                                double inx = (x - cx) / irx, inz = (z - cz) / irz;
                                if (inx * inx + inz * inz < 1.0) continue;
                            }
                            c.put(x, y, z, BlockShape.BLOCK, tag, null, null, false, false);
                        }
                    }
                }
            }
            return 0;
        });

        def(scope, "cone", args -> {
            double cx = toNum(args, 0), cz = toNum(args, 2);
            int yBase = toInt(args, 1);
            double rBase = Math.max(1.0, toNum(args, 3));
            int h = Math.max(1, toInt(args, 4));
            String tag = toStr(args, 5, "roof");
            boolean hollow = args.length > 6 && toBool(args[6]);
            for (int dy = 0; dy <= h; dy++) {
                double r = rBase * (1.0 - (double) dy / (h + 0.5));
                double ir = Math.max(0, r - 1.2);
                int minX = (int) Math.floor(cx - r), maxX = (int) Math.ceil(cx + r);
                int minZ = (int) Math.floor(cz - r), maxZ = (int) Math.ceil(cz + r);
                for (int x = minX; x <= maxX; x++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        double d = Math.hypot(x - cx, z - cz);
                        if (d <= r + 0.25 && (!hollow || d >= ir)) {
                            c.put(x, yBase + dy, z, BlockShape.BLOCK, tag, null, null, false, false);
                        }
                    }
                }
            }
            return 0;
        });

        def(scope, "dome", args -> {
            double cx = toNum(args, 0), cy = toNum(args, 1), cz = toNum(args, 2);
            double r = Math.max(1.0, toNum(args, 3));
            String tag = toStr(args, 4, "roof");
            boolean hollow = args.length > 5 ? toBool(args[5]) : true;
            int ri = (int) Math.ceil(r);
            for (int dy = 0; dy <= ri; dy++) {
                for (int dx = -ri; dx <= ri; dx++) {
                    for (int dz = -ri; dz <= ri; dz++) {
                        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        if (d <= r + 0.3 && (!hollow || d >= r - 1.15)) {
                            c.put((int) Math.round(cx + dx), (int) Math.round(cy + dy), (int) Math.round(cz + dz),
                                    BlockShape.BLOCK, tag, null, null, false, false);
                        }
                    }
                }
            }
            return 0;
        });

        def(scope, "line3d", args -> {
            double x1 = toNum(args, 0), y1 = toNum(args, 1), z1 = toNum(args, 2);
            double x2 = toNum(args, 3), y2 = toNum(args, 4), z2 = toNum(args, 5);
            String tag = toStr(args, 6, "frame");
            int steps = Math.max(1, (int) Math.ceil(Math.sqrt(
                    (x2 - x1) * (x2 - x1) + (y2 - y1) * (y2 - y1) + (z2 - z1) * (z2 - z1)) * 1.5));
            for (int i = 0; i <= steps; i++) {
                double t = (double) i / steps;
                c.put((int) Math.round(x1 + (x2 - x1) * t),
                        (int) Math.round(y1 + (y2 - y1) * t),
                        (int) Math.round(z1 + (z2 - z1) * t),
                        BlockShape.BLOCK, tag, null, null, false, false);
            }
            return 0;
        });

        def(scope, "catenary", args -> {
            double x1 = toNum(args, 0), y1 = toNum(args, 1), z1 = toNum(args, 2);
            double x2 = toNum(args, 3), y2 = toNum(args, 4), z2 = toNum(args, 5);
            double sag = toNum(args, 6);
            String tag = toStr(args, 7, "bridge_deck");
            boolean isChain = "chain".equalsIgnoreCase(tag) || "metal_chain".equalsIgnoreCase(tag);
            int steps = Math.max(4, (int) Math.ceil(Math.hypot(x2 - x1, z2 - z1) * 2.0));
            for (int i = 0; i <= steps; i++) {
                double t = (double) i / steps;
                double drop = 4.0 * sag * t * (1.0 - t);
                int x = (int) Math.round(x1 + (x2 - x1) * t);
                int y = (int) Math.round(y1 + (y2 - y1) * t - drop);
                int z = (int) Math.round(z1 + (z2 - z1) * t);
                if (isChain) {
                    c.put(x, y, z, BlockShape.CHAIN, "metal_chain", null, Direction.Axis.Y, false, false);
                } else {
                    c.put(x, y, z, BlockShape.SLAB, tag, null, null, false, false);
                }
            }
            return 0;
        });

        def(scope, "arch", args -> {
            double x1 = toNum(args, 0), yBase = toNum(args, 1), z1 = toNum(args, 2);
            double x2 = toNum(args, 3), z2 = toNum(args, 4);
            double h = Math.max(1.0, toNum(args, 5));
            String tag = toStr(args, 6, "stone_trim");
            int steps = Math.max(8, (int) Math.ceil((Math.hypot(x2 - x1, z2 - z1) + h) * 2.0));
            for (int i = 0; i <= steps; i++) {
                double t = (double) i / steps;
                double arcY = yBase + Math.sin(t * Math.PI) * h;
                c.put((int) Math.round(x1 + (x2 - x1) * t),
                        (int) Math.round(arcY),
                        (int) Math.round(z1 + (z2 - z1) * t),
                        BlockShape.BLOCK, tag, null, null, false, false);
            }
            return 0;
        });

        def(scope, "stairsLine", args -> {
            double x1 = toNum(args, 0), y1 = toNum(args, 1), z1 = toNum(args, 2);
            double x2 = toNum(args, 3), y2 = toNum(args, 4), z2 = toNum(args, 5);
            int width = Math.max(1, toInt(args, 6));
            String tag = toStr(args, 7, "stair_stone");
            double dx = x2 - x1, dz = z2 - z1;
            Direction climbDir = Math.abs(dx) >= Math.abs(dz)
                    ? (dx >= 0 ? Direction.EAST : Direction.WEST)
                    : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
            double len = Math.max(1.0, Math.hypot(dx, dz));
            double px = -dz / len, pz = dx / len;
            int steps = Math.max(2, (int) Math.ceil(Math.max(len, Math.abs(y2 - y1)) * 1.6));
            int halfW = width / 2;
            for (int i = 0; i <= steps; i++) {
                double t = (double) i / steps;
                double cx = x1 + dx * t;
                double cy = y1 + (y2 - y1) * t;
                double cz = z1 + dz * t;
                int iy = (int) Math.round(cy);
                for (int w = -halfW; w <= halfW; w++) {
                    int bx = (int) Math.round(cx + px * w);
                    int bz = (int) Math.round(cz + pz * w);
                    c.put(bx, iy, bz, BlockShape.STAIRS, tag, climbDir, null, false, false);
                    c.put(bx, iy - 1, bz, BlockShape.BLOCK, tag, null, null, false, false);
                    c.put(bx, iy + 1, bz, BlockShape.AIR, "air", null, null, false, false);
                    c.put(bx, iy + 2, bz, BlockShape.AIR, "air", null, null, false, false);
                    c.put(bx, iy + 3, bz, BlockShape.AIR, "air", null, null, false, false);
                }
            }
            return 0;
        });

        def(scope, "gableRoof", args -> {
            int x1 = Math.min(toInt(args, 0), toInt(args, 3)), x2 = Math.max(toInt(args, 0), toInt(args, 3));
            int yBase = toInt(args, 1);
            int z1 = Math.min(toInt(args, 2), toInt(args, 4)), z2 = Math.max(toInt(args, 2), toInt(args, 4));
            int overhang = args.length > 5 ? toInt(args, 5) : 1;
            String ridgeAxis = toStr(args, 6, "x").toLowerCase(Locale.ROOT);
            String roofTag = toStr(args, 7, "roof");
            String trimTag = toStr(args, 8, "roof_trim");
            int rx1 = x1 - overhang, rx2 = x2 + overhang;
            int rz1 = z1 - overhang, rz2 = z2 + overhang;
            if ("x".equals(ridgeAxis)) {
                int span = (rz2 - rz1) / 2;
                for (int step = 0; step <= span; step++) {
                    int y = yBase + step;
                    int za = rz1 + step, zb = rz2 - step;
                    for (int x = rx1; x <= rx2; x++) {
                        boolean isTrim = (x == rx1 || x == rx2 || step == 0 || step == span);
                        String t = isTrim ? trimTag : roofTag;
                        if (za == zb) {
                            c.put(x, y, za, BlockShape.SLAB, trimTag, null, null, false, false);
                        } else {
                            c.put(x, y, za, BlockShape.STAIRS, t, Direction.SOUTH, null, false, false);
                            c.put(x, y, zb, BlockShape.STAIRS, t, Direction.NORTH, null, false, false);
                            if (isTrim && step > 0) {
                                c.put(x, y - 1, za, BlockShape.STAIRS, trimTag, Direction.NORTH, null, true, false);
                                c.put(x, y - 1, zb, BlockShape.STAIRS, trimTag, Direction.SOUTH, null, true, false);
                            }
                        }
                    }
                }
            } else {
                int span = (rx2 - rx1) / 2;
                for (int step = 0; step <= span; step++) {
                    int y = yBase + step;
                    int xa = rx1 + step, xb = rx2 - step;
                    for (int z = rz1; z <= rz2; z++) {
                        boolean isTrim = (z == rz1 || z == rz2 || step == 0 || step == span);
                        String t = isTrim ? trimTag : roofTag;
                        if (xa == xb) {
                            c.put(xa, y, z, BlockShape.SLAB, trimTag, null, null, false, false);
                        } else {
                            c.put(xa, y, z, BlockShape.STAIRS, t, Direction.EAST, null, false, false);
                            c.put(xb, y, z, BlockShape.STAIRS, t, Direction.WEST, null, false, false);
                            if (isTrim && step > 0) {
                                c.put(xa, y - 1, z, BlockShape.STAIRS, trimTag, Direction.WEST, null, true, false);
                                c.put(xb, y - 1, z, BlockShape.STAIRS, trimTag, Direction.EAST, null, true, false);
                            }
                        }
                    }
                }
            }
            return 0;
        });

        def(scope, "pagodaRoof", args -> {
            double cx = toNum(args, 0), cz = toNum(args, 2);
            int yBase = toInt(args, 1);
            double rx = Math.max(2.0, toNum(args, 3));
            double rz = Math.max(2.0, toNum(args, 4));
            int h = Math.max(2, toInt(args, 5));
            double curve = args.length > 6 ? toNum(args, 6) : 1.5;
            String roofTag = toStr(args, 7, "roof");
            String trimTag = toStr(args, 8, "roof_trim");
            int minX = (int) Math.floor(cx - rx - 1), maxX = (int) Math.ceil(cx + rx + 1);
            int minZ = (int) Math.floor(cz - rz - 1), maxZ = (int) Math.ceil(cz + rz + 1);
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    double nx = Math.abs(x - cx) / rx;
                    double nz = Math.abs(z - cz) / rz;
                    double d = Math.max(nx, nz); // Chebyshev distance for Chinese square/rectangular hip roof
                    if (d > 1.05) continue;
                    // Concave sweeping roof curve + upturned flying eaves at corners!
                    double cornerFactor = Math.min(nx, nz);
                    double eaveLift = (d > 0.72) ? Math.pow((d - 0.72) / 0.33, 2.0) * curve * (0.4 + 0.9 * cornerFactor) : 0.0;
                    double profile = Math.pow(Math.max(0.0, 1.0 - d), 1.35) * h + eaveLift;
                    int y = yBase + (int) Math.round(profile);
                    boolean isRidge = Math.abs(nx - nz) < 0.14 || d > 0.92 || d < 0.12;
                    String tag = isRidge ? trimTag : roofTag;
                    if (d > 0.88) {
                        c.put(x, y, z, BlockShape.SLAB, tag, null, null, eaveLift > 0.45, false);
                    } else {
                        c.put(x, y, z, BlockShape.BLOCK, tag, null, null, false, false);
                    }
                }
            }
            return 0;
        });

        def(scope, "spiralStair", args -> {
            int cx = toInt(args, 0), y1 = toInt(args, 1), y2 = toInt(args, 2), cz = toInt(args, 3);
            int radius = Math.max(2, toInt(args, 4));
            String stepTag = toStr(args, 5, "stair_wood");
            String coreTag = toStr(args, 6, "frame");
            int stepsPerTurn = Math.max(8, radius * 4);
            for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
                c.put(cx, y, cz, BlockShape.PILLAR, coreTag, null, Direction.Axis.Y, false, false);
                double angle = ((y - y1) * 2.0 * Math.PI) / stepsPerTurn;
                for (int r = 1; r <= radius; r++) {
                    int sx = cx + (int) Math.round(Math.cos(angle) * r);
                    int sz = cz + (int) Math.round(Math.sin(angle) * r);
                    c.put(sx, y, sz, BlockShape.SLAB, stepTag, null, null, false, false);
                    c.put(sx, y + 1, sz, BlockShape.AIR, "air", null, null, false, false);
                    c.put(sx, y + 2, sz, BlockShape.AIR, "air", null, null, false, false);
                }
            }
            return 0;
        });

        def(scope, "tree", args -> {
            int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
            String style = toStr(args, 3, "pine").toLowerCase(Locale.ROOT);
            int h = args.length > 4 ? Math.max(4, toInt(args, 4)) : 9;
            String trunkTag = toStr(args, 5, "tree_trunk");
            String leafTag = toStr(args, 6, "sakura".equals(style) ? "sakura_leaves" : "foliage");
            generateTree(c, x, y, z, style, h, trunkTag, leafTag);
            return 0;
        });

        def(scope, "waterfall", args -> {
            int x = toInt(args, 0), yTop = toInt(args, 1), yBot = toInt(args, 2), z = toInt(args, 3);
            int width = Math.max(1, toInt(args, 4));
            int half = width / 2;
            for (int y = Math.max(yTop, yBot); y >= Math.min(yTop, yBot); y--) {
                for (int dx = -half; dx <= half; dx++) {
                    c.put(x + dx, y, z, BlockShape.WATER, "water", null, null, false, false);
                }
            }
            // Small splash pool at bottom
            for (int dx = -half - 1; dx <= half + 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    c.put(x + dx, Math.min(yTop, yBot), z + dz, BlockShape.WATER, "water", null, null, false, false);
                }
            }
            return 0;
        });

        def(scope, "scatter", args -> {
            int x1 = Math.min(toInt(args, 0), toInt(args, 3)), x2 = Math.max(toInt(args, 0), toInt(args, 3));
            int y1 = Math.min(toInt(args, 1), toInt(args, 4)), y2 = Math.max(toInt(args, 1), toInt(args, 4));
            int z1 = Math.min(toInt(args, 2), toInt(args, 5)), z2 = Math.max(toInt(args, 2), toInt(args, 5));
            String fromTag = toStr(args, 6, "stone").toLowerCase(Locale.ROOT);
            String toTag = toStr(args, 7, "mossy_stone").toLowerCase(Locale.ROOT);
            double prob = args.length > 8 ? toNum(args, 8) : 0.25;
            double scale = args.length > 9 ? toNum(args, 9) : 0.18;
            for (int x = x1; x <= x2; x++) {
                for (int y = y1; y <= y2; y++) {
                    for (int z = z1; z <= z2; z++) {
                        TaggedVoxel tv = c.get(x, y, z);
                        if (tv != null && tv.partTag().equals(fromTag)) {
                            double n = fbm3(x * scale, y * scale, z * scale, 2);
                            if (n < prob) {
                                c.put(x, y, z, tv.shape(), toTag, tv.facing(), tv.axis(), tv.topHalf(), tv.openOrHanging());
                            }
                        }
                    }
                }
            }
            return 0;
        });
    }

    private static void generateTree(VoxelCanvas c, int x, int y, int z, String style, int h, String trunkTag, String leafTag) {
        double leanX = (hash3(x, y, z) - 0.5) * ("pine".equals(style) ? 0.28 : 0.18);
        double leanZ = (hash3(z, y, x) - 0.5) * ("pine".equals(style) ? 0.28 : 0.18);
        int topX = x, topZ = z;
        for (int dy = 0; dy < h; dy++) {
            int tx = x + (int) Math.round(leanX * dy);
            int tz = z + (int) Math.round(leanZ * dy);
            c.put(tx, y + dy, tz, BlockShape.PILLAR, trunkTag, null, Direction.Axis.Y, false, false);
            topX = tx;
            topZ = tz;
        }
        if ("pine".equals(style)) {
            for (int layer = 0; layer < Math.max(3, h / 2); layer++) {
                int ly = y + h - 1 - layer * 2;
                int r = 1 + (int) Math.round(layer * 0.85);
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.hypot(dx, dz) <= r + 0.35 && (Math.abs(dx) + Math.abs(dz) > 0 || layer == 0)) {
                            c.put(topX + dx, ly, topZ + dz, BlockShape.LEAVES, leafTag, null, null, false, false);
                        }
                    }
                }
            }
            c.put(topX, y + h, topZ, BlockShape.LEAVES, leafTag, null, null, false, false);
        } else {
            // Broad / Sakura / Oak organic cloud canopy
            int cr = Math.max(2, h / 3 + 1);
            for (int dy = -1; dy <= cr; dy++) {
                double layerR = cr * Math.sin(((dy + 1.5) / (cr + 2.0)) * Math.PI);
                int ri = (int) Math.ceil(layerR);
                for (int dx = -ri; dx <= ri; dx++) {
                    for (int dz = -ri; dz <= ri; dz++) {
                        double d = Math.hypot(dx, dz);
                        if (d <= layerR + (hash3(topX + dx, y + h + dy, topZ + dz) - 0.35) * 0.8) {
                            c.put(topX + dx, y + h - 1 + dy, topZ + dz, BlockShape.LEAVES, leafTag, null, null, false, false);
                        }
                    }
                }
            }
            if ("willow".equals(style)) {
                for (int dx = -cr; dx <= cr; dx++) {
                    for (int dz = -cr; dz <= cr; dz++) {
                        double d = Math.hypot(dx, dz);
                        if (d >= cr - 0.8 && d <= cr + 0.4 && hash3(x + dx, y, z + dz) < 0.45) {
                            int vineLen = 2 + (int) (hash3(dx, dz, h) * 4);
                            for (int v = 1; v <= vineLen; v++) {
                                c.put(topX + dx, y + h - 1 - v, topZ + dz, BlockShape.LEAVES, leafTag, null, null, false, false);
                            }
                        }
                    }
                }
            }
        }
    }

    // ==================== Smooth Noise Implementation ====================

    private static double hash3(int x, int y, int z) {
        int h = x * 374761393 + y * 668265263 + z * 2147483647;
        h = (h ^ (h >> 13)) * 1274126177;
        h = h ^ (h >> 16);
        return (h & 0x7FFFFFFF) / (double) 0x7FFFFFFF;
    }

    private static double fade(double t) {
        return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
    }

    private static double smoothNoise2(double x, double z) {
        int xi = (int) Math.floor(x);
        int zi = (int) Math.floor(z);
        double xf = fade(x - xi);
        double zf = fade(z - zi);
        double v00 = hash3(xi, 0, zi);
        double v10 = hash3(xi + 1, 0, zi);
        double v01 = hash3(xi, 0, zi + 1);
        double v11 = hash3(xi + 1, 0, zi + 1);
        double ix0 = v00 + (v10 - v00) * xf;
        double ix1 = v01 + (v11 - v01) * xf;
        return ix0 + (ix1 - ix0) * zf;
    }

    private static double smoothNoise3(double x, double y, double z) {
        int xi = (int) Math.floor(x), yi = (int) Math.floor(y), zi = (int) Math.floor(z);
        double xf = fade(x - xi), yf = fade(y - yi), zf = fade(z - zi);
        double c000 = hash3(xi, yi, zi), c100 = hash3(xi + 1, yi, zi);
        double c010 = hash3(xi, yi + 1, zi), c110 = hash3(xi + 1, yi + 1, zi);
        double c001 = hash3(xi, yi, zi + 1), c101 = hash3(xi + 1, yi, zi + 1);
        double c011 = hash3(xi, yi + 1, zi + 1), c111 = hash3(xi + 1, yi + 1, zi + 1);
        double x00 = c000 + (c100 - c000) * xf, x10 = c010 + (c110 - c010) * xf;
        double x01 = c001 + (c101 - c001) * xf, x11 = c011 + (c111 - c011) * xf;
        double y0 = x00 + (x10 - x00) * yf, y1 = x01 + (x11 - x01) * yf;
        return y0 + (y1 - y0) * zf;
    }

    private static double fbm2(double x, double z, int octaves) {
        double sum = 0.0, amp = 0.5, freq = 1.0, norm = 0.0;
        for (int i = 0; i < octaves; i++) {
            sum += smoothNoise2(x * freq, z * freq) * amp;
            norm += amp;
            amp *= 0.5;
            freq *= 2.03;
        }
        return sum / norm;
    }

    private static double fbm3(double x, double y, double z, int octaves) {
        double sum = 0.0, amp = 0.5, freq = 1.0, norm = 0.0;
        for (int i = 0; i < octaves; i++) {
            sum += smoothNoise3(x * freq, y * freq, z * freq) * amp;
            norm += amp;
            amp *= 0.5;
            freq *= 2.03;
        }
        return sum / norm;
    }

    // ==================== Arg Conversion Helpers ====================

    private static double toNum(Object[] args, int idx) {
        if (idx >= args.length || args[idx] == null) return 0.0;
        if (args[idx] instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(args[idx].toString()); } catch (Exception e) { return 0.0; }
    }

    private static int toInt(Object[] args, int idx) {
        return (int) Math.round(toNum(args, idx));
    }

    private static String toStr(Object[] args, int idx, String def) {
        if (idx >= args.length || args[idx] == null || args[idx] == org.mozilla.javascript.Undefined.instance) return def;
        return args[idx].toString();
    }

    private static boolean toBool(Object val) {
        if (val == null || val == org.mozilla.javascript.Undefined.instance) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.doubleValue() != 0.0;
        String s = val.toString().trim().toLowerCase(Locale.ROOT);
        return !s.isEmpty() && !"false".equals(s) && !"0".equals(s);
    }

    @Nullable
    private static Direction parseDir(String s) {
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
