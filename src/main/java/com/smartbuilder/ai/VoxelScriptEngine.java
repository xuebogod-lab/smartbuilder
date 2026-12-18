package com.smartbuilder.ai;

import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Safe, zero-dependency sandboxed mini-script interpreter for procedural 3D voxel architecture.
 * Separates Minecraft universal block geometry types (BlockShape) from architectural part tags,
 * allowing Stage 1 to sculpt true detailed geometry (upside-down stairs, slabs, walls, trapdoors,
 * glass panes, hanging lanterns, flower pots, chains) before Stage 2 paints them by RGB + texture.
 */
public final class VoxelScriptEngine {

    public enum BlockShape {
        AIR,
        BLOCK,
        PILLAR,
        STAIRS,
        SLAB,
        WALL,
        FENCE,
        TRAPDOOR,
        DOOR,
        GLASS,
        GLASS_PANE,
        LANTERN,
        TORCH,
        FLOWER_POT,
        LEAVES,
        CHAIN,
        CARPET,
        DECOR,
        WATER,
        GLOW
    }

    public record TaggedVoxel(
            BlockShape shape,
            String partTag,
            @Nullable Direction facing,
            @Nullable Direction.Axis axis,
            boolean topHalf,
            boolean openOrHanging
    ) {}

    public record ScriptResult(
            Map<BlockPos, TaggedVoxel> voxels,
            Set<String> usedTags,
            Map<String, Set<BlockShape>> tagShapes,
            int outOfBoundsCount,
            Set<String> unknownFunctions,
            List<String> parseWarnings
    ) {}

    private static final int MAX_STEPS = 450_000;

    private VoxelScriptEngine() {}

    public static ScriptResult execute(String script, SelectionBox innerBox, @Nullable Level level) {
        List<Token> tokens = tokenize(script);
        Parser parser = new Parser(tokens);
        List<Stmt> program = parser.parseProgram();

        RuntimeEnv env = new RuntimeEnv(innerBox, level);
        env.setVar("SX", (double) innerBox.sizeX());
        env.setVar("SY", (double) innerBox.sizeY());
        env.setVar("SZ", (double) innerBox.sizeZ());
        env.setVar("PI", Math.PI);

        for (Stmt stmt : program) {
            stmt.exec(env);
        }

        validateBeds(env.voxels);
        return new ScriptResult(
                env.voxels,
                env.usedTags,
                env.tagShapes,
                env.outOfBoundsCount,
                env.unknownFunctions,
                parser.warnings
        );
    }

    public static void validateBeds(Map<BlockPos, TaggedVoxel> voxels) {
        // A clipped or overwritten bed half cannot survive a world update.
        for (var entry : voxels.entrySet()) {
            var v = entry.getValue();
            if (v.shape() != BlockShape.DECOR || !v.partTag().endsWith("_bed")) continue;
            var other = voxels.get(entry.getKey().relative(v.topHalf() ? v.facing().getOpposite() : v.facing()));
            if (other == null || other.shape() != BlockShape.DECOR || !v.partTag().equals(other.partTag())
                    || v.facing() != other.facing() || v.topHalf() == other.topHalf()) {
                throw new IllegalArgumentException("Bed clipped or overwritten at " + entry.getKey().toShortString()
                        + ". Leave both foot and head clear; head is one block in facing direction.");
            }
        }
    }

    // ==================== Runtime Environment ====================

    private static class BreakSignal extends RuntimeException {}
    private static class ContinueSignal extends RuntimeException {}
    private static class ReturnSignal extends RuntimeException {
        final Object value;
        ReturnSignal(Object value) { this.value = value; }
    }

    private record UserFunction(List<String> params, Stmt body) {}

    private static class RuntimeEnv {
        final SelectionBox innerBox;
        @Nullable final Level level;
        final Map<String, Object> vars = new HashMap<>();
        final Map<String, UserFunction> userFunctions = new HashMap<>();
        final Map<BlockPos, TaggedVoxel> voxels = new HashMap<>();
        final Set<String> usedTags = new LinkedHashSet<>();
        final Map<String, Set<BlockShape>> tagShapes = new HashMap<>();
        final Map<Long, Integer> groundCache = new HashMap<>();
        final Map<Long, Boolean> waterCache = new HashMap<>();
        final Set<String> unknownFunctions = new LinkedHashSet<>();
        int outOfBoundsCount = 0;
        int steps = 0;

        RuntimeEnv(SelectionBox innerBox, @Nullable Level level) {
            this.innerBox = innerBox;
            this.level = level;
        }

        void tick() {
            if (++steps > MAX_STEPS) {
                throw new RuntimeException("Voxel script exceeded safety step limit (" + MAX_STEPS + ")");
            }
        }

        void setVar(String name, Object val) {
            vars.put(name, val);
        }

        Object getVar(String name) {
            return vars.getOrDefault(name, 0.0);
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

        void putVoxel(
                int x, int y, int z,
                BlockShape shape,
                String tag,
                @Nullable Direction facing,
                @Nullable Direction.Axis axis,
                boolean topHalf,
                boolean openOrHanging
        ) {
            if (x < 0 || x >= innerBox.sizeX() || y < 0 || y >= innerBox.sizeY() || z < 0 || z >= innerBox.sizeZ()) {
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

        void putDecor(int x, int y, int z, String kind, Direction dir) {
            kind = ModpackBlockMatcher.decorName(kind);
            ModpackBlockMatcher.resolveDecorBlock(kind);
            if (dir == null || !dir.getAxis().isHorizontal()) dir = Direction.NORTH;
            putVoxel(x, y, z, BlockShape.DECOR, "decor:" + kind, dir, null, false, false);
            if (kind.endsWith("_bed")) {
                putVoxel(x + dir.getStepX(), y, z + dir.getStepZ(), BlockShape.DECOR, "decor:" + kind, dir, null, true, false);
            }
        }

        Object callFunction(String name, List<Object> args) {
            tick();
            switch (name) {
                case "set", "block" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "wall");
                    Direction dir = args.size() > 4 ? parseDirection(toStr(args, 4, "")) : null;
                    BlockShape shape = "air".equalsIgnoreCase(tag) ? BlockShape.AIR : BlockShape.BLOCK;
                    putVoxel(x, y, z, shape, tag, dir, null, false, false);
                    return 0.0;
                }
                case "pillar" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "frame");
                    Direction.Axis axis = parseAxis(toStr(args, 4, "y"));
                    putVoxel(x, y, z, BlockShape.PILLAR, tag, null, axis, false, false);
                    return 0.0;
                }
                case "stairs" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "roof");
                    Direction dir = parseDirection(toStr(args, 4, "north"));
                    boolean topHalf = "top".equalsIgnoreCase(toStr(args, 5, "bottom"));
                    putVoxel(x, y, z, BlockShape.STAIRS, tag, dir != null ? dir : Direction.NORTH, null, topHalf, false);
                    return 0.0;
                }
                case "slab" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "roof_trim");
                    boolean topHalf = "top".equalsIgnoreCase(toStr(args, 4, "bottom"));
                    putVoxel(x, y, z, BlockShape.SLAB, tag, null, null, topHalf, false);
                    return 0.0;
                }
                case "wall" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "stone_wall");
                    putVoxel(x, y, z, BlockShape.WALL, tag, null, null, false, false);
                    return 0.0;
                }
                case "fence" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "fence");
                    putVoxel(x, y, z, BlockShape.FENCE, tag, null, null, false, false);
                    return 0.0;
                }
                case "trapdoor" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "shutter");
                    Direction dir = parseDirection(toStr(args, 4, "north"));
                    boolean open = args.size() > 5 ? isTruthy(args.get(5)) : true;
                    boolean topHalf = "top".equalsIgnoreCase(toStr(args, 6, "bottom"));
                    putVoxel(x, y, z, BlockShape.TRAPDOOR, tag, dir != null ? dir : Direction.NORTH, null, topHalf, open);
                    return 0.0;
                }
                case "door" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag;
                    Direction dir;
                    if (args.size() >= 5) {
                        tag = toStr(args, 3, "door");
                        dir = parseDirection(toStr(args, 4, "south"));
                    } else {
                        tag = "door";
                        dir = parseDirection(toStr(args, 3, "south"));
                    }
                    Direction d = dir != null ? dir : Direction.SOUTH;
                    putVoxel(x, y, z, BlockShape.DOOR, tag, d, null, false, false);
                    putVoxel(x, y + 1, z, BlockShape.DOOR, tag, d, null, true, false);
                    return 0.0;
                }
                case "glass" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "window");
                    putVoxel(x, y, z, BlockShape.GLASS, tag, null, null, false, false);
                    return 0.0;
                }
                case "pane", "glass_pane" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "window");
                    putVoxel(x, y, z, BlockShape.GLASS_PANE, tag, null, null, false, false);
                    return 0.0;
                }
                case "lantern" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    boolean hanging = args.size() > 3 && isTruthy(args.get(3));
                    String tag = args.size() > 4 ? toStr(args, 4, "light") : "light";
                    putVoxel(x, y, z, BlockShape.LANTERN, tag, null, null, false, hanging);
                    return 0.0;
                }
                case "torch" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    putVoxel(x, y, z, BlockShape.TORCH, "torch", null, null, false, false);
                    return 0.0;
                }
                case "pot", "flower_pot" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    putVoxel(x, y, z, BlockShape.FLOWER_POT, "decor_pot", null, null, false, false);
                    return 0.0;
                }
                case "leaves", "foliage" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "foliage");
                    putVoxel(x, y, z, BlockShape.LEAVES, tag, null, null, false, false);
                    return 0.0;
                }
                case "chain" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    putVoxel(x, y, z, BlockShape.CHAIN, "metal_chain", null, Direction.Axis.Y, false, false);
                    return 0.0;
                }
                case "carpet" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "carpet");
                    putVoxel(x, y, z, BlockShape.CARPET, tag, null, null, false, false);
                    return 0.0;
                }
                case "decor", "furniture" -> {
                    int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                    String kind = toStr(args, 3, "barrel").trim().toLowerCase(Locale.ROOT);
                    Direction dir = args.size() > 4 ? parseDirection(toStr(args, 4, "north")) : Direction.NORTH;
                    putDecor(x, y, z, kind, dir);
                    return 0.0;
                }
                case "box", "fill" -> {
                    int x1 = toInt(args, 0), y1 = toInt(args, 1), z1 = toInt(args, 2);
                    int x2 = toInt(args, 3), y2 = toInt(args, 4), z2 = toInt(args, 5);
                    String tag = toStr(args, 6, "wall");
                    int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
                    int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
                    int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
                    for (int x = minX; x <= maxX; x++) {
                        for (int y = minY; y <= maxY; y++) {
                            for (int z = minZ; z <= maxZ; z++) {
                                tick();
                                putVoxel(x, y, z, BlockShape.BLOCK, tag, null, null, false, false);
                            }
                        }
                    }
                    return 0.0;
                }
                case "clear" -> {
                    int x1 = toInt(args, 0), y1 = toInt(args, 1), z1 = toInt(args, 2);
                    int x2 = toInt(args, 3), y2 = toInt(args, 4), z2 = toInt(args, 5);
                    int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
                    int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
                    int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
                    for (int x = minX; x <= maxX; x++) {
                        for (int y = minY; y <= maxY; y++) {
                            for (int z = minZ; z <= maxZ; z++) {
                                tick();
                                putVoxel(x, y, z, BlockShape.AIR, "air", null, null, false, false);
                            }
                        }
                    }
                    return 0.0;
                }
                case "pillarDown" -> {
                    int x = toInt(args, 0), startY = toInt(args, 1), z = toInt(args, 2);
                    String tag = toStr(args, 3, "foundation");
                    BlockShape shape = (tag.contains("frame") || tag.contains("pillar") || tag.contains("stilt") || tag.contains("log"))
                            ? BlockShape.PILLAR : BlockShape.BLOCK;
                    int gY = groundY(x, z);
                    for (int y = startY; y >= Math.max(0, gY); y--) {
                        tick();
                        putVoxel(x, y, z, shape, tag, null, Direction.Axis.Y, false, false);
                    }
                    return 0.0;
                }
                case "groundY" -> {
                    return (double) groundY(toInt(args, 0), toInt(args, 1));
                }
                case "isWater" -> {
                    return isWater(toInt(args, 0), toInt(args, 1)) ? 1.0 : 0.0;
                }
                case "sin" -> { return Math.sin(toNum(args, 0)); }
                case "cos" -> { return Math.cos(toNum(args, 0)); }
                case "abs" -> { return Math.abs(toNum(args, 0)); }
                case "floor" -> { return Math.floor(toNum(args, 0)); }
                case "ceil" -> { return Math.ceil(toNum(args, 0)); }
                case "round" -> { return (double) Math.round(toNum(args, 0)); }
                case "sqrt" -> { return Math.sqrt(Math.max(0, toNum(args, 0))); }
                case "pow" -> { return Math.pow(toNum(args, 0), toNum(args, 1)); }
                case "min" -> { return Math.min(toNum(args, 0), toNum(args, 1)); }
                case "max" -> { return Math.max(toNum(args, 0), toNum(args, 1)); }
                case "clamp" -> {
                    double v = toNum(args, 0), lo = toNum(args, 1), hi = toNum(args, 2);
                    return Math.max(lo, Math.min(hi, v));
                }
                case "noise" -> {
                    int x = toInt(args, 0), z = toInt(args, 1);
                    int h = (x * 374761393 + z * 668265263) ^ 0x5bf03635;
                    h = (h ^ (h >> 13)) * 1274126177;
                    return ((h & 0x7FFFFFFF) % 1000) / 1000.0;
                }
                default -> {
                    // Gracefully route direct shorthand decor calls (e.g. chest(x,y,z,"north"), furnace(...))
                    if (ModpackBlockMatcher.isKnownDecorKind(name)) {
                        int x = toInt(args, 0), y = toInt(args, 1), z = toInt(args, 2);
                        Direction dir = args.size() > 3 ? parseDirection(toStr(args, 3, "north")) : Direction.NORTH;
                        putDecor(x, y, z, name, dir);
                        return 0.0;
                    }
                    UserFunction fn = userFunctions.get(name);
                    if (fn != null) {
                        Map<String, Object> saved = new HashMap<>();
                        for (int idx = 0; idx < fn.params().size(); idx++) {
                            String p = fn.params().get(idx);
                            if (vars.containsKey(p)) saved.put(p, vars.get(p));
                            vars.put(p, idx < args.size() ? args.get(idx) : 0.0);
                        }
                        Object ret = 0.0;
                        try {
                            fn.body().exec(this);
                        } catch (ReturnSignal rs) {
                            ret = rs.value;
                        } finally {
                            for (String p : fn.params()) {
                                if (saved.containsKey(p)) vars.put(p, saved.get(p));
                                else vars.remove(p);
                            }
                        }
                        return ret;
                    }
                    unknownFunctions.add(name);
                    return 0.0;
                }
            }
        }
    }

    private static Direction parseDirection(String s) {
        if (s == null) return null;
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "north", "n" -> Direction.NORTH;
            case "south", "s" -> Direction.SOUTH;
            case "east", "e" -> Direction.EAST;
            case "west", "w" -> Direction.WEST;
            default -> null;
        };
    }

    private static Direction.Axis parseAxis(String s) {
        if (s == null) return Direction.Axis.Y;
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "x" -> Direction.Axis.X;
            case "z" -> Direction.Axis.Z;
            default -> Direction.Axis.Y;
        };
    }

    private static double toNum(Object obj) {
        if (obj instanceof Number n) return n.doubleValue();
        if (obj instanceof Boolean b) return b ? 1.0 : 0.0;
        if (obj instanceof String s) {
            try { return Double.parseDouble(s); } catch (NumberFormatException ignored) {}
        }
        return 0.0;
    }

    private static double toNum(List<Object> args, int idx) {
        return idx < args.size() ? toNum(args.get(idx)) : 0.0;
    }

    private static int toInt(List<Object> args, int idx) {
        return (int) Math.round(toNum(args, idx));
    }

    private static String toStr(List<Object> args, int idx, String fallback) {
        if (idx >= args.size() || args.get(idx) == null) return fallback;
        return String.valueOf(args.get(idx));
    }

    private static boolean isTruthy(Object obj) {
        if (obj == null) return false;
        if (obj instanceof Boolean b) return b;
        if (obj instanceof Number n) return Math.abs(n.doubleValue()) > 1e-9;
        if (obj instanceof String s) return !s.isEmpty() && !"false".equalsIgnoreCase(s) && !"0".equals(s);
        return true;
    }

    // ==================== Tokenizer ====================

    private enum TokenType {
        NUMBER, STRING, IDENT,
        LET, IF, ELSE, FOR, WHILE, OF, FUNCTION, RETURN, BREAK, CONTINUE,
        LPAREN, RPAREN, LBRACE, RBRACE, LBRACKET, RBRACKET, DOT, COMMA, SEMI, QUESTION, COLON,
        PLUS, MINUS, STAR, SLASH, PERCENT,
        ASSIGN, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PLUS_PLUS, MINUS_MINUS,
        EQ, NEQ, LT, LTE, GT, GTE, AND, OR, NOT,
        EOF
    }

    private record Token(TokenType type, String text) {}

    private static List<Token> tokenize(String src) {
        List<Token> out = new ArrayList<>();
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) i++;
                i += 2;
                continue;
            }
            if (c == '"' || c == '\'') {
                char q = c;
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < n && src.charAt(i) != q) {
                    if (src.charAt(i) == '\\' && i + 1 < n) i++;
                    sb.append(src.charAt(i++));
                }
                if (i < n) i++;
                out.add(new Token(TokenType.STRING, sb.toString()));
                continue;
            }
            if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(src.charAt(i + 1)))) {
                int start = i;
                while (i < n && (Character.isDigit(src.charAt(i)) || src.charAt(i) == '.')) i++;
                out.add(new Token(TokenType.NUMBER, src.substring(start, i)));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(src.charAt(i)) || src.charAt(i) == '_')) i++;
                String word = src.substring(start, i);
                if ("Math".equals(word) && i < n && src.charAt(i) == '.') {
                    i++;
                    continue;
                }
                TokenType kw = switch (word) {
                    case "let", "var", "const", "int", "float", "double" -> TokenType.LET;
                    case "if" -> TokenType.IF;
                    case "else" -> TokenType.ELSE;
                    case "for" -> TokenType.FOR;
                    case "while" -> TokenType.WHILE;
                    case "of" -> TokenType.OF;
                    case "function" -> TokenType.FUNCTION;
                    case "return" -> TokenType.RETURN;
                    case "break" -> TokenType.BREAK;
                    case "continue" -> TokenType.CONTINUE;
                    default -> TokenType.IDENT;
                };
                out.add(new Token(kw, word));
                continue;
            }

            // Three-char operators (JS strict equality === and !==)
            if (i + 2 < n) {
                String three = src.substring(i, i + 3);
                if ("===".equals(three)) {
                    out.add(new Token(TokenType.EQ, three));
                    i += 3;
                    continue;
                }
                if ("!==".equals(three)) {
                    out.add(new Token(TokenType.NEQ, three));
                    i += 3;
                    continue;
                }
            }

            String two = i + 1 < n ? src.substring(i, i + 2) : "";
            TokenType twoTok = switch (two) {
                case "==" -> TokenType.EQ;
                case "!=" -> TokenType.NEQ;
                case "<=" -> TokenType.LTE;
                case ">=" -> TokenType.GTE;
                case "&&" -> TokenType.AND;
                case "||" -> TokenType.OR;
                case "+=" -> TokenType.PLUS_EQ;
                case "-=" -> TokenType.MINUS_EQ;
                case "*=" -> TokenType.STAR_EQ;
                case "/=" -> TokenType.SLASH_EQ;
                case "++" -> TokenType.PLUS_PLUS;
                case "--" -> TokenType.MINUS_MINUS;
                default -> null;
            };
            if (twoTok != null) {
                out.add(new Token(twoTok, two));
                i += 2;
                continue;
            }

            TokenType oneTok = switch (c) {
                case '(' -> TokenType.LPAREN;
                case ')' -> TokenType.RPAREN;
                case '{' -> TokenType.LBRACE;
                case '}' -> TokenType.RBRACE;
                case '[' -> TokenType.LBRACKET;
                case ']' -> TokenType.RBRACKET;
                case '.' -> TokenType.DOT;
                case ',' -> TokenType.COMMA;
                case ';' -> TokenType.SEMI;
                case '?' -> TokenType.QUESTION;
                case ':' -> TokenType.COLON;
                case '+' -> TokenType.PLUS;
                case '-' -> TokenType.MINUS;
                case '*' -> TokenType.STAR;
                case '/' -> TokenType.SLASH;
                case '%' -> TokenType.PERCENT;
                case '=' -> TokenType.ASSIGN;
                case '<' -> TokenType.LT;
                case '>' -> TokenType.GT;
                case '!' -> TokenType.NOT;
                default -> null;
            };
            if (oneTok != null) {
                out.add(new Token(oneTok, String.valueOf(c)));
            }
            i++;
        }
        out.add(new Token(TokenType.EOF, ""));
        return out;
    }

    // ==================== AST & Parser ====================

    @FunctionalInterface
    private interface Stmt {
        void exec(RuntimeEnv env);
    }

    @FunctionalInterface
    private interface Expr {
        Object eval(RuntimeEnv env);
    }

    private record ArrayIndex(Expr target, Expr index) implements Expr {
        @Override
        public Object eval(RuntimeEnv env) {
            Object array = target.eval(env);
            long slot = Math.round(toNum(index.eval(env)));
            if (array instanceof List<?> list && slot >= 0 && slot < list.size()) {
                return list.get((int) slot);
            }
            return 0.0;
        }

        @SuppressWarnings("unchecked") // Script arrays are mutable lists of Object.
        void assign(RuntimeEnv env, Expr value) {
            Object array = target.eval(env);
            if (!(array instanceof List<?> list)) {
                throw new IllegalArgumentException("VoxelScript indexed assignment requires an array");
            }
            long slot = Math.round(toNum(index.eval(env)));
            if (slot < 0 || slot >= MAX_STEPS) {
                throw new IllegalArgumentException("VoxelScript array index out of range: " + slot);
            }
            Object element = value.eval(env);
            List<Object> elements = (List<Object>) list;
            env.tick();
            while (elements.size() <= slot) {
                env.tick();
                elements.add(0.0);
            }
            elements.set((int) slot, element);
        }
    }

    private static class Parser {
        private final List<Token> tokens;
        final List<String> warnings = new ArrayList<>();
        private int pos = 0;

        Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        private Token peek() { return tokens.get(pos); }
        private Token peekNext() { return pos + 1 < tokens.size() ? tokens.get(pos + 1) : tokens.get(tokens.size() - 1); }
        private Token advance() { return tokens.get(pos++); }
        private boolean match(TokenType type) {
            if (peek().type() == type) { advance(); return true; }
            return false;
        }
        private void expect(TokenType type) {
            if (peek().type() != type) {
                throw new RuntimeException("Expected " + type + " but got " + peek().type() + " ('" + peek().text() + "')");
            }
            advance();
        }

        List<Stmt> parseProgram() {
            List<Stmt> stmts = new ArrayList<>();
            while (peek().type() != TokenType.EOF) {
                if (match(TokenType.SEMI)) continue;
                stmts.add(parseStmt());
            }
            return stmts;
        }

        private Stmt parseStmt() {
            if (match(TokenType.LBRACE)) {
                List<Stmt> body = new ArrayList<>();
                while (peek().type() != TokenType.RBRACE && peek().type() != TokenType.EOF) {
                    if (match(TokenType.SEMI)) continue;
                    body.add(parseStmt());
                }
                match(TokenType.RBRACE);
                return env -> {
                    for (Stmt s : body) s.exec(env);
                };
            }
            if (match(TokenType.IF)) {
                expect(TokenType.LPAREN);
                Expr cond = parseExpr();
                expect(TokenType.RPAREN);
                Stmt thenBranch = parseStmt();
                Stmt elseBranch = match(TokenType.ELSE) ? parseStmt() : null;
                return env -> {
                    env.tick();
                    if (isTruthy(cond.eval(env))) thenBranch.exec(env);
                    else if (elseBranch != null) elseBranch.exec(env);
                };
            }
            if (match(TokenType.FUNCTION)) {
                String fnName = advance().text();
                expect(TokenType.LPAREN);
                List<String> params = new ArrayList<>();
                if (peek().type() != TokenType.RPAREN) {
                    do {
                        params.add(advance().text());
                    } while (match(TokenType.COMMA));
                }
                expect(TokenType.RPAREN);
                Stmt body = parseStmt();
                return env -> env.userFunctions.put(fnName, new UserFunction(params, body));
            }
            if (match(TokenType.RETURN)) {
                Expr val = (peek().type() == TokenType.SEMI || peek().type() == TokenType.RBRACE)
                        ? env -> 0.0 : parseExpr();
                match(TokenType.SEMI);
                return env -> { throw new ReturnSignal(val.eval(env)); };
            }
            if (match(TokenType.BREAK)) {
                match(TokenType.SEMI);
                return env -> { throw new BreakSignal(); };
            }
            if (match(TokenType.CONTINUE)) {
                match(TokenType.SEMI);
                return env -> { throw new ContinueSignal(); };
            }
            if (match(TokenType.WHILE)) {
                expect(TokenType.LPAREN);
                Expr cond = parseExpr();
                expect(TokenType.RPAREN);
                Stmt body = parseStmt();
                return env -> {
                    while (isTruthy(cond.eval(env))) {
                        env.tick();
                        try {
                            body.exec(env);
                        } catch (ContinueSignal ignored) {
                        } catch (BreakSignal ignored) {
                            break;
                        }
                    }
                };
            }
            if (match(TokenType.FOR)) {
                expect(TokenType.LPAREN);
                // Detect `for (let x of iterable)`
                int savedPos = pos;
                boolean hasLet = match(TokenType.LET);
                if (peek().type() == TokenType.IDENT && peekNext().type() == TokenType.OF) {
                    String varName = advance().text();
                    advance(); // consume 'of'
                    Expr iterableExpr = parseExpr();
                    expect(TokenType.RPAREN);
                    Stmt body = parseStmt();
                    return env -> {
                        Object iter = iterableExpr.eval(env);
                        if (iter instanceof List<?> list) {
                            for (Object item : list) {
                                env.tick();
                                env.setVar(varName, item);
                                try {
                                    body.exec(env);
                                } catch (ContinueSignal ignored) {
                                } catch (BreakSignal ignored) {
                                    break;
                                }
                            }
                        }
                    };
                }
                pos = savedPos;

                Stmt init = peek().type() == TokenType.SEMI ? null : parseSimpleStmt();
                expect(TokenType.SEMI);
                Expr cond = peek().type() == TokenType.SEMI ? env -> true : parseExpr();
                expect(TokenType.SEMI);
                Stmt step = peek().type() == TokenType.RPAREN ? null : parseSimpleStmt();
                expect(TokenType.RPAREN);
                Stmt body = parseStmt();
                return env -> {
                    if (init != null) init.exec(env);
                    while (isTruthy(cond.eval(env))) {
                        env.tick();
                        try {
                            body.exec(env);
                        } catch (ContinueSignal ignored) {
                        } catch (BreakSignal ignored) {
                            break;
                        }
                        if (step != null) step.exec(env);
                    }
                };
            }
            Stmt simple = parseSimpleStmt();
            match(TokenType.SEMI);
            return simple;
        }

        private Stmt parseSimpleStmt() {
            if (match(TokenType.LET)) {
                List<Stmt> decls = new ArrayList<>();
                do {
                    String name = advance().text();
                    Expr val = match(TokenType.ASSIGN) ? parseExpr() : env -> 0.0;
                    decls.add(env -> env.setVar(name, val.eval(env)));
                } while (match(TokenType.COMMA));
                if (decls.size() == 1) {
                    return decls.get(0);
                }
                return env -> {
                    for (Stmt d : decls) d.exec(env);
                };
            }
            if (match(TokenType.PLUS_PLUS) && peek().type() == TokenType.IDENT) {
                String name = advance().text();
                return env -> env.setVar(name, toNum(env.getVar(name)) + 1.0);
            }
            if (match(TokenType.MINUS_MINUS) && peek().type() == TokenType.IDENT) {
                String name = advance().text();
                return env -> env.setVar(name, toNum(env.getVar(name)) - 1.0);
            }
            if (peek().type() == TokenType.IDENT) {
                TokenType next = peekNext().type();
                if (next == TokenType.ASSIGN) {
                    String name = advance().text();
                    advance();
                    Expr val = parseExpr();
                    return env -> env.setVar(name, val.eval(env));
                }
                if (next == TokenType.PLUS_EQ) {
                    String name = advance().text();
                    advance();
                    Expr val = parseExpr();
                    return env -> env.setVar(name, toNum(env.getVar(name)) + toNum(val.eval(env)));
                }
                if (next == TokenType.MINUS_EQ) {
                    String name = advance().text();
                    advance();
                    Expr val = parseExpr();
                    return env -> env.setVar(name, toNum(env.getVar(name)) - toNum(val.eval(env)));
                }
                if (next == TokenType.STAR_EQ) {
                    String name = advance().text();
                    advance();
                    Expr val = parseExpr();
                    return env -> env.setVar(name, toNum(env.getVar(name)) * toNum(val.eval(env)));
                }
                if (next == TokenType.SLASH_EQ) {
                    String name = advance().text();
                    advance();
                    Expr val = parseExpr();
                    return env -> {
                        double d = toNum(val.eval(env));
                        env.setVar(name, Math.abs(d) < 1e-9 ? 0.0 : toNum(env.getVar(name)) / d);
                    };
                }
                if (next == TokenType.PLUS_PLUS) {
                    String name = advance().text();
                    advance();
                    return env -> env.setVar(name, toNum(env.getVar(name)) + 1.0);
                }
                if (next == TokenType.MINUS_MINUS) {
                    String name = advance().text();
                    advance();
                    return env -> env.setVar(name, toNum(env.getVar(name)) - 1.0);
                }
            }
            Expr expr = parseExpr();
            if (expr instanceof ArrayIndex slot && match(TokenType.ASSIGN)) {
                Expr value = parseExpr();
                return env -> slot.assign(env, value);
            }
            return expr::eval;
        }

        private Expr parseExpr() { return parseTernary(); }

        private Expr parseTernary() {
            Expr cond = parseOr();
            if (match(TokenType.QUESTION)) {
                Expr t = parseExpr();
                expect(TokenType.COLON);
                Expr f = parseExpr();
                return env -> isTruthy(cond.eval(env)) ? t.eval(env) : f.eval(env);
            }
            return cond;
        }

        private Expr parseOr() {
            Expr left = parseAnd();
            while (match(TokenType.OR)) {
                Expr l = left, r = parseAnd();
                left = env -> isTruthy(l.eval(env)) || isTruthy(r.eval(env));
            }
            return left;
        }

        private Expr parseAnd() {
            Expr left = parseEquality();
            while (match(TokenType.AND)) {
                Expr l = left, r = parseEquality();
                left = env -> isTruthy(l.eval(env)) && isTruthy(r.eval(env));
            }
            return left;
        }

        private Expr parseEquality() {
            Expr left = parseComparison();
            while (peek().type() == TokenType.EQ || peek().type() == TokenType.NEQ) {
                TokenType op = advance().type();
                Expr l = left, r = parseComparison();
                left = env -> {
                    Object lv = l.eval(env), rv = r.eval(env);
                    boolean eq = (lv instanceof String || rv instanceof String)
                            ? String.valueOf(lv).equals(String.valueOf(rv))
                            : Math.abs(toNum(lv) - toNum(rv)) < 1e-9;
                    return op == TokenType.EQ ? eq : !eq;
                };
            }
            return left;
        }

        private Expr parseComparison() {
            Expr left = parseAdditive();
            while (peek().type() == TokenType.LT || peek().type() == TokenType.LTE
                    || peek().type() == TokenType.GT || peek().type() == TokenType.GTE) {
                TokenType op = advance().type();
                Expr l = left, r = parseAdditive();
                left = env -> {
                    double a = toNum(l.eval(env)), b = toNum(r.eval(env));
                    return switch (op) {
                        case LT -> a < b;
                        case LTE -> a <= b;
                        case GT -> a > b;
                        case GTE -> a >= b;
                        default -> false;
                    };
                };
            }
            return left;
        }

        private Expr parseAdditive() {
            Expr left = parseMultiplicative();
            while (peek().type() == TokenType.PLUS || peek().type() == TokenType.MINUS) {
                TokenType op = advance().type();
                Expr l = left, r = parseMultiplicative();
                left = env -> {
                    Object lv = l.eval(env), rv = r.eval(env);
                    if (op == TokenType.PLUS && (lv instanceof String || rv instanceof String)) {
                        return String.valueOf(lv) + String.valueOf(rv);
                    }
                    return op == TokenType.PLUS ? toNum(lv) + toNum(rv) : toNum(lv) - toNum(rv);
                };
            }
            return left;
        }

        private Expr parseMultiplicative() {
            Expr left = parseUnary();
            while (peek().type() == TokenType.STAR || peek().type() == TokenType.SLASH || peek().type() == TokenType.PERCENT) {
                TokenType op = advance().type();
                Expr l = left, r = parseUnary();
                left = env -> {
                    double a = toNum(l.eval(env)), b = toNum(r.eval(env));
                    return switch (op) {
                        case STAR -> a * b;
                        case SLASH -> Math.abs(b) < 1e-9 ? 0.0 : a / b;
                        case PERCENT -> Math.abs(b) < 1e-9 ? 0.0 : a % b;
                        default -> 0.0;
                    };
                };
            }
            return left;
        }

        private Expr parseUnary() {
            if (match(TokenType.MINUS)) {
                Expr e = parseUnary();
                return env -> -toNum(e.eval(env));
            }
            if (match(TokenType.NOT)) {
                Expr e = parseUnary();
                return env -> !isTruthy(e.eval(env));
            }
            return parsePostfix();
        }

        private Expr parsePostfix() {
            Expr expr = parsePrimary();
            while (true) {
                if (match(TokenType.LBRACKET)) {
                    Expr indexExpr = parseExpr();
                    expect(TokenType.RBRACKET);
                    expr = new ArrayIndex(expr, indexExpr);
                } else if (match(TokenType.DOT)) {
                    String prop = advance().text();
                    Expr target = expr;
                    if (match(TokenType.LPAREN)) {
                        List<Expr> args = new ArrayList<>();
                        if (peek().type() != TokenType.RPAREN) {
                            do { args.add(parseExpr()); } while (match(TokenType.COMMA));
                        }
                        expect(TokenType.RPAREN);
                        expr = env -> {
                            Object obj = target.eval(env);
                            if (obj instanceof List<?> list && "includes".equals(prop) && !args.isEmpty()) {
                                Object needle = args.get(0).eval(env);
                                for (Object el : list) {
                                    if (Math.abs(toNum(el) - toNum(needle)) < 1e-9 || String.valueOf(el).equals(String.valueOf(needle))) {
                                        return true;
                                    }
                                }
                                return false;
                            }
                            return 0.0;
                        };
                    } else {
                        expr = env -> {
                            Object obj = target.eval(env);
                            if ("length".equals(prop)) {
                                if (obj instanceof List<?> list) return (double) list.size();
                                if (obj instanceof String s) return (double) s.length();
                            }
                            return 0.0;
                        };
                    }
                } else {
                    break;
                }
            }
            return expr;
        }

        private Expr parsePrimary() {
            Token t = peek();
            if (match(TokenType.LBRACKET)) {
                List<Expr> elements = new ArrayList<>();
                if (peek().type() != TokenType.RBRACKET) {
                    do {
                        if (peek().type() == TokenType.RBRACKET) break; // trailing comma
                        elements.add(parseExpr());
                    } while (match(TokenType.COMMA));
                }
                expect(TokenType.RBRACKET);
                return env -> {
                    List<Object> list = new ArrayList<>(elements.size());
                    for (Expr el : elements) list.add(el.eval(env));
                    return list;
                };
            }
            if (match(TokenType.NUMBER)) {
                double val = Double.parseDouble(t.text());
                return env -> val;
            }
            if (match(TokenType.STRING)) {
                String val = t.text();
                return env -> val;
            }
            if (match(TokenType.IDENT)) {
                String name = t.text();
                if ("true".equals(name)) return env -> true;
                if ("false".equals(name)) return env -> false;
                if (match(TokenType.LPAREN)) {
                    List<Expr> args = new ArrayList<>();
                    if (peek().type() != TokenType.RPAREN) {
                        do {
                            args.add(parseExpr());
                        } while (match(TokenType.COMMA));
                    }
                    expect(TokenType.RPAREN);
                    return env -> {
                        List<Object> evalArgs = new ArrayList<>(args.size());
                        for (Expr a : args) evalArgs.add(a.eval(env));
                        return env.callFunction(name, evalArgs);
                    };
                }
                return env -> env.getVar(name);
            }
            if (match(TokenType.LPAREN)) {
                Expr inner = parseExpr();
                expect(TokenType.RPAREN);
                return inner;
            }
            if (warnings.size() < 20) {
                warnings.add("Unexpected token skipped: " + t.type() + " ('" + t.text() + "')");
            }
            advance();
            return env -> 0.0;
        }
    }
}
