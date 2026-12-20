package com.smartbuilder.ai;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.smartbuilder.ai.ModpackBlockMatcher.BlockEntry;
import com.smartbuilder.ai.ModpackBlockMatcher.Scope;
import com.smartbuilder.ai.ModpackBlockMatcher.TextureFeel;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import net.minecraft.world.level.block.Block;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Session-local metadata, shared by all projects. Scope and acquired inventory stay live. */
public final class MaterialCatalog {
    private MaterialCatalog() {}
    private static volatile Scan current = new Scan();
    private static final Gson JSON = new Gson();
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    record Row(String id, String name, String family, TextureFeel texture, List<String> tags,
               String top, String side, boolean approximate, String source) {
        String mod() { return id.substring(0, id.indexOf(':')); }
    }
    private record Snapshot(int schema, String game, String language, List<String> packs,
                            Map<BlockShape, List<String>> shapes, Map<String, Row> blocks) {}
    private static final class Scan {
        final Map<Block, Row> rows = new ConcurrentHashMap<>();
        final Map<BlockShape, List<String>> shapes = new EnumMap<>(BlockShape.class);
        int shape;
        Iterator<BlockEntry> entries = Collections.emptyIterator();
        volatile boolean done;
    }

    public static synchronized void reset() {
        current = new Scan();
    }

    private static String hex(int r, int g, int b) {
        return "#" + Integer.toHexString(0x1000000 | r << 16 | g << 8 | b).substring(1);
    }

    private static Row describe(BlockEntry e, boolean sample) {
        Block block = e.block();
        var tags = block.defaultBlockState().getTags().map(t -> t.location().toString()).sorted().toList();
        String name = block.getName().getString().replaceAll("[\\p{Cntrl}]", " ").strip();
        if (name.length() > 80) name = name.substring(0, 80);
        String top = hex(e.r(), e.g(), e.b()), side = top;
        boolean approximate = true;
        String source = "mapcolor_pending";
        if (sample) {
            var c = BlockSurfaceColorIndex.getSurfaceColor(block);
            top = hex(c.topR(), c.topG(), c.topB());
            side = hex(c.sideR(), c.sideG(), c.sideB());
            approximate = c.approximate();
            source = c.sourceNote();
        }
        return new Row(e.id().toString(), name, e.familyKey(), e.feel(), tags, top, side, approximate, source);
    }

    /** Call only on the client thread; PNG/model reads must not move into the writer. */
    public static boolean advance(long deadline, Path dir, String game, String language, List<String> packs) {
        Scan scan = current;
        if (scan.done) return true;
        if (!ModpackBlockMatcher.advanceIndex(deadline)) return false;
        BlockShape[] shapes = BlockShape.values();
        while (System.nanoTime() < deadline && scan == current) {
            if (!scan.entries.hasNext()) {
                if (scan.shape == shapes.length) {
                    scan.done = true;
                    java.util.concurrent.CompletableFuture.runAsync(() -> save(scan, dir, game, language, packs));
                    return true;
                }
                BlockShape shape = shapes[scan.shape++];
                scan.entries = ModpackBlockMatcher.catalogEntries(shape).iterator();
                scan.shapes.put(shape, new ArrayList<>());
                continue;
            }
            BlockEntry e = scan.entries.next();
            try {
                if (!ModpackBlockMatcher.canPin(e)) continue;
                Row row = scan.rows.computeIfAbsent(e.block(), b -> describe(e, true));
                scan.shapes.get(shapes[scan.shape - 1]).add(row.id());
            } catch (RuntimeException ex) {
                LOG.warn("Cannot sample material {}", e.id(), ex);
            }
        }
        return false;
    }

    private static void save(Scan scan, Path dir, String game, String language, List<String> packs) {
        try {
            var blocks = new TreeMap<String, Row>();
            scan.rows.values().forEach(row -> blocks.put(row.id(), row));
            var snapshot = new Snapshot(1, game, language, packs, scan.shapes, blocks);
            Files.createDirectories(dir);
            Path file = dir.resolve("catalog.json"), tmp = Files.createTempFile(dir, "catalog-", ".tmp");
            try {
                try (var writer = Files.newBufferedWriter(tmp)) { JSON.toJson(snapshot, writer); }
                synchronized (MaterialCatalog.class) {
                    if (scan != current) return;
                    try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                    catch (AtomicMoveNotSupportedException unsupported) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
                }
                LOG.info("SmartBuilder material catalog: {} blocks saved to {}", blocks.size(), file);
            } finally { Files.deleteIfExists(tmp); }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Cannot export SmartBuilder material catalog; in-memory search still available", ex);
        }
    }

    private static String field(JsonObject request, String key, String fallback) {
        return request.has(key) ? request.get(key).getAsString().strip().toLowerCase(Locale.ROOT) : fallback;
    }

    public static String find(JsonObject request, Scope inherited, Set<Block> acquired) {
        Scope scope = inherited == Scope.ALL_VANILLA ? Scope.ALL_MODPACK : inherited;
        if (request.has("scope")) scope = Objects.requireNonNull(Scope.parse(request.get("scope").getAsString()), "Invalid scope");
        String requested = field(request, "shape", "block");
        String term = field(request, "query", "");
        if (requested.equals("bed") || requested.equals("decor") || requested.equals("furniture")) {
            return furniture(request, scope, acquired, requested.equals("bed") && term.isBlank() ? "bed" : term);
        }
        BlockShape shape = BlockShape.valueOf(requested.toUpperCase(Locale.ROOT));
        Scan scan = current;
        List<Row> rows = new ArrayList<>();
        for (var e : ModpackBlockMatcher.compatibleEntries(shape, scope, acquired)) {
            Row row = scan.rows.get(e.block());
            if (row == null) {
                try {
                    if (!ModpackBlockMatcher.canPin(e)) continue;
                    row = describe(e, false);
                } catch (RuntimeException incompatible) { continue; }
            }
            rows.add(row);
        }
        String matches = search(rows, request);
        if (shape == BlockShape.BLOCK && !term.isBlank() && !request.has("group_by") && !request.has("family")
                && !request.has("texture") && !request.has("color") && !request.has("tag") && !request.has("offset")) {
            String extra = furniture(request, scope, acquired, term);
            if (!extra.contains("total=0")) matches += "\n" + extra;
            else if (term.contains("painting")) matches += " Painting is an entity; use a wall mosaic of blocks.";
        }
        return scope + " " + shape + " matches: " + matches + (scan.done ? "" : " (sampling; ~ estimated)");
    }

    private static String furniture(JsonObject request, Scope scope, Set<Block> acquired, String query) {
        String key = query.toLowerCase(Locale.ROOT).replaceFirst("^decor:", "").replaceFirst("^minecraft:", "").replace(' ', '_');
        if (key.equals("workbench")) key = "crafting_table";
        List<String> hits = new ArrayList<>();
        String mod = field(request, "mod", "");
        boolean bedsOnly = field(request, "shape", "").equals("bed");
        for (var entry : ModpackBlockMatcher.FURNITURE.entrySet()) {
            if (bedsOnly && !entry.getKey().endsWith("_bed")) continue;
            var block = entry.getValue();
            if ((!mod.isEmpty() && !mod.equals("minecraft")) || scope == Scope.NATURAL || scope == Scope.ACQUIRED && !acquired.contains(block)) continue;
            String name = block.getName().getString();
            if (!entry.getKey().contains(key) && !name.toLowerCase(Locale.ROOT).contains(query)) continue;
            hits.add("minecraft:" + entry.getKey() + " " + name + " decor(x,y,z,'" + entry.getKey() + "','north')");
        }
        int start = request.has("offset") ? Math.max(0, Math.min(hits.size(), request.get("offset").getAsInt())) : 0;
        int end = Math.min(hits.size(), start + (request.has("limit") ? Math.min(24, Math.max(1, request.get("limit").getAsInt())) : 12));
        return scope + " DECOR matches: total=" + hits.size() + (end < hits.size() ? " next_offset=" + end : "")
                + (key.contains("painting") ? " Painting entities unsupported; build a block mosaic." : "")
                + (bedsOnly || key.contains("bed") ? " Foot at x,y,z; head one block toward facing." : "") + "\n" + String.join("\n", hits.subList(start,end));
    }

    static String search(List<Row> rows, JsonObject request) {
        String q = field(request, "query", ""), mod = field(request, "mod", "");
        String family = field(request, "family", ""), tag = field(request, "tag", "").replaceFirst("^#", "");
        TextureFeel texture = TextureFeel.valueOf(field(request, "texture", "any").toUpperCase(Locale.ROOT));
        String color = field(request, "color", "");
        if (!color.isEmpty() && !color.matches("#?[a-f0-9]{6}")) throw new IllegalArgumentException("color must be #RRGGBB");
        int rgb = color.isEmpty() ? -1 : Integer.parseInt(color.replace("#", ""), 16);
        boolean top = field(request, "face", "side").equals("top");
        int offset = Math.max(0, request.has("offset") ? request.get("offset").getAsInt() : 0);
        int limit = Math.min(24, Math.max(1, request.has("limit") ? request.get("limit").getAsInt() : 12));
        record Hit(Row row, int rank, int distance) {}
        var hits = new ArrayList<Hit>();
        for (Row r : rows) {
            if (!mod.isEmpty() && !mod.equals(r.mod()) || !family.isEmpty() && !family.equals(r.family())
                    || !tag.isEmpty() && !r.tags().contains(tag) || texture != TextureFeel.ANY && texture != r.texture()) continue;
            String name = r.name().toLowerCase(Locale.ROOT);
            int rank = q.isEmpty() || q.equals(r.id()) || q.equals(name) ? 0 : r.id().contains(q) || name.contains(q) ? 1 : 2;
            if (rank == 2 && !r.family().contains(q) && r.tags().stream().noneMatch(t -> t.contains(q))) continue;
            hits.add(new Hit(r, rank, rgb < 0 ? 0 : distance(rgb, top ? r.top() : r.side())));
        }
        var lines = new ArrayList<String>();
        String group = field(request, "group_by", "");
        if (!group.isEmpty()) {
            var counts = new TreeMap<String, Integer>();
            for (Hit hit : hits) {
                Row r = hit.row();
                List<String> keys = switch (group) {
                    case "mod" -> List.of(r.mod());
                    case "tag" -> r.tags();
                    case "family" -> List.of(r.family());
                    default -> throw new IllegalArgumentException("group_by: mod, family or tag");
                };
                for (String key : keys) counts.merge(key, 1, Integer::sum);
            }
            counts.entrySet().stream().sorted(Map.Entry.<String,Integer>comparingByValue().reversed())
                    .forEach(e -> lines.add(e.getKey() + "=" + e.getValue()));
        } else {
            hits.sort(Comparator.comparingInt(Hit::rank).thenComparingInt(Hit::distance).thenComparing(h -> h.row().id()));
        }
        int total = group.isEmpty() ? hits.size() : lines.size();
        int start = Math.min(offset, total), end = Math.min(start + limit, total);
        StringBuilder result = new StringBuilder("total=" + total);
        if (end < total) result.append(" next_offset=").append(end);
        for (int i = start; i < end; i++) {
            if (!group.isEmpty()) { result.append(' ').append(lines.get(i)); continue; }
            Row r = hits.get(i).row();
            result.append('\n').append(r.id()).append(" | ").append(r.name()).append(" | ").append(r.texture())
                    .append(" family=").append(r.family()).append(r.approximate() ? " ~" : " ")
                    .append("side=").append(r.side()).append(" top=").append(r.top());
        }
        return result.toString();
    }

    private static int distance(int target, String hex) {
        int actual = Integer.parseInt(hex.substring(1), 16);
        int r = (target >> 16) - (actual >> 16), g = (target >> 8 & 255) - (actual >> 8 & 255), b = (target & 255) - (actual & 255);
        return 3*r*r + 6*g*g + b*b;
    }
}
