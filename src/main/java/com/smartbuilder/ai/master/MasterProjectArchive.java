package com.smartbuilder.ai.master;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import com.mojang.serialization.JsonOps;
import com.smartbuilder.ai.BlueprintDslCompiler.PaletteEntry;
import com.smartbuilder.ai.OpenAiArchitectClient.ChatMessage;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Accepted project checkpoints and immutable layer/image artifacts. Coordinates inside layers are selection-local. */
public final class MasterProjectArchive {
    private static final int SCHEMA = 1;
    private static final int MAX_PNG_BYTES = 6 * 1024 * 1024;
    private static final int MAX_PERSISTED_CONVERSATION_CHARS = 180_000;
    private static final Object HEAD_LOCK = new Object();
    private static final Gson GSON = new GsonBuilder()
            .enableComplexMapKeySerialization()
            .registerTypeAdapter(BlockPos.class, new TypeAdapter<BlockPos>() {
                @Override public void write(JsonWriter writer, BlockPos pos) throws IOException {
                    writer.value(pos.getX() + "," + pos.getY() + "," + pos.getZ());
                }
                @Override public BlockPos read(JsonReader reader) throws IOException {
                    String[] xyz = reader.nextString().split(",", -1);
                    if (xyz.length != 3) throw new IOException("Invalid project position");
                    return new BlockPos(Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2]));
                }
            }.nullSafe()).create();

    public record Site(String worldId, String dimension, SelectionBox outer, SelectionBox inner, boolean solo) {}
    public record Turn(String request, String acceptedSummary) {}
    record LayerRef(String artifactId, String stepId, int version, List<String> imports, Map<String,String> pins,
                    String support, MasterPlan.ModuleSpec spec, boolean draft) {
        LayerRef(String artifactId, String stepId, int version) { this(artifactId, stepId, version, null, null, null, null, false); }
        LayerRef withSource(List<String> uses, Map<String,String> bindings, String support, MasterPlan.ModuleSpec spec) {
            return new LayerRef(artifactId, stepId, version, List.copyOf(uses), Map.copyOf(bindings), support, spec, false);
        }
        LayerRef asDraft() { return new LayerRef(artifactId, stepId, version, null, null, null, null, true); }
    }
    record DraftRef(LayerRef layer, MasterPlan.ModuleSpec spec, String supportMode) {}
    record Shot(String id, String stepId, int stepVersion, int sceneVersion,
                PonderCaptureCoordinator.CameraPreset preset, float yaw, float pitch, float zoom) {}
    record Manifest(int schema, String projectId, int sceneVersion, Site site, String originalBrief,
                    MasterPlan plan, String layout, Map<String, MasterPlan.ModuleSpec> specs,
                    Map<String, String> supportModes, Map<String, String> reviews, Map<String, String> pending,
                    Map<String, PaletteEntry> sharedPalette, List<LayerRef> activeLayers, List<LayerRef> layerHistory,
                    List<Shot> shots, List<Turn> turns, String summary, List<DraftRef> drafts,
                    Map<String, String> libraries, Map<String, List<String>> imports, Map<String, Map<String, String>> bindings,
                    List<ChatMessage> conversation, String systemPromptHash) {
        Manifest {
            // Older checkpoints have no draft index or cached conversation transcript.
            drafts = drafts == null ? List.of() : List.copyOf(drafts);
            libraries = libraries == null ? Map.of() : Map.copyOf(libraries);
            imports = imports == null ? Map.of() : Map.copyOf(imports);
            bindings = bindings == null ? Map.of() : Map.copyOf(bindings);
            conversation = conversation == null ? List.of() : List.copyOf(conversation);
            systemPromptHash = systemPromptHash == null ? "" : systemPromptHash;
        }

        Manifest withSources(Map<String, String> sources, Map<String, List<String>> uses, Map<String, Map<String, String>> pins) {
            return new Manifest(schema, projectId, sceneVersion, site, originalBrief, plan, layout, specs, supportModes, reviews,
                    pending, sharedPalette, activeLayers, layerHistory, shots, turns, summary, drafts, sources, uses, pins,
                    conversation, systemPromptHash);
        }

        Manifest withDrafts(List<DraftRef> updated) {
            return new Manifest(schema, projectId, sceneVersion, site, originalBrief, plan, layout, specs, supportModes, reviews,
                    pending, sharedPalette, activeLayers, layerHistory, shots, turns, summary, updated, libraries, imports, bindings,
                    conversation, systemPromptHash);
        }

        Manifest withShots(List<Shot> updated) {
            return new Manifest(schema, projectId, sceneVersion, site, originalBrief, plan, layout, specs, supportModes, reviews,
                    pending, sharedPalette, activeLayers, layerHistory, updated, turns, summary, drafts, libraries, imports, bindings,
                    conversation, systemPromptHash);
        }

        Manifest withConversation(List<ChatMessage> history, String promptHash) {
            if (history == null || history.isEmpty() || promptHash == null || promptHash.isBlank()) {
                return new Manifest(schema, projectId, sceneVersion, site, originalBrief, plan, layout, specs, supportModes, reviews,
                        pending, sharedPalette, activeLayers, layerHistory, shots, turns, summary, drafts, libraries, imports, bindings,
                        List.of(), "");
            }
            int chars = 0;
            for (ChatMessage msg : history) {
                if (msg == null || msg.content() == null) {
                    return withConversation(List.of(), "");
                }
                chars += msg.content().length();
                if (chars > MAX_PERSISTED_CONVERSATION_CHARS) {
                    return withConversation(List.of(), "");
                }
            }
            return new Manifest(schema, projectId, sceneVersion, site, originalBrief, plan, layout, specs, supportModes, reviews,
                    pending, sharedPalette, activeLayers, layerHistory, shots, turns, summary, drafts, libraries, imports, bindings,
                    List.copyOf(history), promptHash);
        }
    }
    public record Checkpoint(String projectId, String id, int sceneVersion, @Nullable String turnId) {
        public Checkpoint(String projectId, String id, int sceneVersion) { this(projectId, id, sceneVersion, null); }
    }
    // Legacy manifests have no parent ID. Accept only a unique build with the exact prior transcript.
    private Snapshot loadLegacyPrevious(Checkpoint head) throws IOException {
        Path dir = projectPath(head.projectId()).resolve("checkpoints");
        Manifest now = readJson(dir.resolve(uuid(head.id()) + ".json"), Manifest.class);
        if (now.turns().size() < 2 || !now.drafts().isEmpty()) throw new IOException("无法确认旧存档的上轮边界");
        var turns = now.turns().subList(0, now.turns().size() - 1);
        Checkpoint match = null;
        JsonElement geometry = null;
        int shotCount = -1;
        try (var files = Files.newDirectoryStream(dir, "*.json")) {
            for (var file : files) {
                Manifest old = readJson(file, Manifest.class);
                if (!site.equals(old.site()) || !head.projectId().equals(old.projectId()) || !turns.equals(old.turns())
                        || !old.drafts().isEmpty() || !old.summary().equals(turns.get(turns.size() - 1).acceptedSummary())
                        || !prefixOf(old.layerHistory(), now.layerHistory()) || !prefixOf(old.shots(), now.shots())) continue;
                var candidate = GSON.toJsonTree(old.withShots(List.of()));
                if (geometry != null && !geometry.equals(candidate)) throw new IOException("旧项目存在多个不同的候选版本，未执行撤销");
                geometry = candidate;
                if (shotCount < 0 || old.shots().size() < shotCount) {
                    // Later shot-only saves may belong to the next request.
                    shotCount = old.shots().size();
                    String name = file.getFileName().toString();
                    match = new Checkpoint(head.projectId(), name.substring(0, name.length() - 5), old.sceneVersion());
                }
            }
        }
        if (match == null) throw new IOException("未找到与历史吻合的上一轮版本");
        return load(match);
    }

    private static <T> boolean prefixOf(List<T> prior, List<T> current) {
        return prior.size() <= current.size() && prior.equals(current.subList(0, prior.size()));
    }

    private record UndoTarget(@Nullable Checkpoint previous) {}

    private Path undoFile(String projectId, String turnId) {
        return projectPath(projectId).resolve("undo").resolve(uuid(turnId) + ".json");
    }

    @Nullable public Snapshot loadPrevious(Checkpoint current) throws IOException {
        if (current.turnId() == null) return loadLegacyPrevious(current);
        var target = readJson(undoFile(current.projectId(), current.turnId()), UndoTarget.class);
        if (target == null) throw new IOException("Missing undo target");
        var previous = target.previous();
        if (previous == null) return null;
        if (!current.projectId().equals(previous.projectId()) || current.turnId().equals(previous.turnId())) {
            throw new IOException("Invalid previous project revision");
        }
        return load(previous);
    }

    // A different request may already own the project when the cancel callback runs.
    void rollbackTurn(String turnId, @Nullable Checkpoint before) throws IOException {
        synchronized (HEAD_LOCK) {
            var current = readHead();
            if (Objects.equals(current, before)) return;
            if (current == null || !turnId.equals(current.turnId())) throw new IOException("The project's current revision changed");
            moveHead(current, before);
        }
    }
    public record Snapshot(Checkpoint checkpoint, Manifest manifest, TerrainSnapshot terrain,
                           Map<String, LayeredVoxelStore.ModuleLayer> layers, List<Draft> drafts) {
        public String projectId() { return checkpoint.projectId(); }
        public String title() { return manifest.plan().title(); }
        public String summary() { return manifest.summary(); }
        public List<Turn> latestTurns(int limit) {
            List<Turn> turns = manifest.turns();
            return List.copyOf(turns.subList(Math.max(0, turns.size() - limit), turns.size()));
        }
        public LayeredVoxelStore restoreStore() {
            return restoreStore(terrain);
        }
        LayeredVoxelStore restoreStore(TerrainSnapshot base) {
            LayeredVoxelStore store = new LayeredVoxelStore(base);
            layers.values().forEach(store::commitCandidate);
            store.mergeSharedPalette(manifest.sharedPalette());
            return store;
        }
    }
    public record Draft(LayeredVoxelStore.ModuleLayer layer, MasterPlan.ModuleSpec spec, String supportMode) {}
    private record LayerData(String script, Map<BlockPos, TaggedVoxel> voxels,
                             Map<String, MasterPlan.AnchorSpec> anchors, Map<String, PaletteEntry> palette,
                             List<JsonElement> states, Map<BlockPos, Integer> blocks, long geometry, long material) {}
    private record TerrainData(int[][] ground, int[][] water, TerrainSnapshot.SurfaceKind[][] surfaces, boolean[][] reserved) {}
    record ReadResult(String text, @Nullable String image) {}
    private record FileEntry(String path, String type) {}

    private final Path siteDirectory;
    private final Site site;

    public MasterProjectArchive(Path root, Site site) {
        this.site = site;
        this.siteDirectory = root.resolve(digest(GSON.toJson(site)));
    }

    public static String newProjectId() { return "ma-project-" + UUID.randomUUID(); }

    @Nullable public Snapshot load() throws IOException {
        Checkpoint head = readHead();
        if (head == null) return null;
        return load(head);
    }

    public Snapshot load(Checkpoint head) throws IOException {
        Path project = projectPath(head.projectId());
        Manifest manifest = readJson(project.resolve("checkpoints").resolve(uuid(head.id()) + ".json"), Manifest.class);
        if (manifest.schema() != SCHEMA || !site.equals(manifest.site())
                || !head.projectId().equals(manifest.projectId()) || head.sceneVersion() != manifest.sceneVersion()) {
            throw new IOException("Project schema, world, selection or revision does not match");
        }
        TerrainData td = readJson(project.resolve("terrain.json"), TerrainData.class);
        TerrainSnapshot terrain = new TerrainSnapshot(site.inner(), site.solo(), td.ground(), td.water(), td.surfaces(), td.reserved());
        Map<String, LayeredVoxelStore.ModuleLayer> layers = new LinkedHashMap<>();
        for (LayerRef ref : manifest.activeLayers()) layers.put(ref.stepId(), loadLayer(head.projectId(), ref));
        List<Draft> drafts = new ArrayList<>();
        for (DraftRef ref : manifest.drafts()) {
            drafts.add(new Draft(loadLayer(head.projectId(), ref.layer()), ref.spec(), ref.supportMode()));
        }
        return new Snapshot(head, manifest, terrain, layers, List.copyOf(drafts));
    }

    static Manifest manifest(String projectId, int sceneVersion, Site site, String originalBrief,
                             MasterPlan plan, String layout, Map<String, MasterPlan.ModuleSpec> specs,
                             Map<String, String> supportModes, Map<String, String> reviews, Map<String, String> pending,
                             Map<String, PaletteEntry> palette, List<LayerRef> active, List<LayerRef> history,
                             List<Shot> shots, List<Turn> turns, String summary) {
        return new Manifest(SCHEMA, projectId, sceneVersion, site, originalBrief, plan, layout, specs, supportModes,
                reviews, pending, palette, active, history, shots, turns, summary, List.of(), Map.of(), Map.of(), Map.of(),
                List.of(), "");
    }

    Site site() { return site; }

    Checkpoint save(@Nullable Checkpoint expected, Manifest manifest, TerrainSnapshot terrain, BooleanSupplier canPublish) throws IOException {
        return save(expected, manifest, terrain, canPublish, UUID.randomUUID().toString());
    }

    Checkpoint save(@Nullable Checkpoint expected, Manifest manifest, TerrainSnapshot terrain,
                    BooleanSupplier canPublish, String turnId) throws IOException {
        var head = new Checkpoint(manifest.projectId(), UUID.randomUUID().toString(), manifest.sceneVersion(), turnId);
        if (expected == null || !turnId.equals(expected.turnId())) {
            writeJson(undoFile(head.projectId(), turnId), new UndoTarget(expected));
        }
        Path project = projectPath(head.projectId());
        Path terrainFile = project.resolve("terrain.json");
        if (!Files.exists(terrainFile)) writeJson(terrainFile, terrainData(terrain));
        writeJson(project.resolve("checkpoints").resolve(head.id() + ".json"), manifest);
        synchronized (HEAD_LOCK) {
            if (!canPublish.getAsBoolean()) throw new IOException("Project request was cancelled");
            moveHead(expected, head);
        }
        return head;
    }

    /** Used by publishing, undo and clear. Workers from earlier requests cannot overwrite a newer revision. */
    public void moveHead(@Nullable Checkpoint expected, @Nullable Checkpoint next) throws IOException {
        synchronized (HEAD_LOCK) {
            if (!Objects.equals(expected, readHead())) throw new IOException("The project's current revision changed");
            writeJson(siteDirectory.resolve("current.json"), next);
        }
    }

    @Nullable public Checkpoint clearHead() throws IOException {
        synchronized (HEAD_LOCK) {
            // A damaged pointer can be detached. The underlying checkpoints are retained.
            Checkpoint previous;
            try {
                previous = readHead();
            } catch (IOException e) {
                previous = null;
            }
            writeJson(siteDirectory.resolve("current.json"), null);
            return previous;
        }
    }

    @Nullable public Checkpoint readHead() throws IOException {
        Path current = siteDirectory.resolve("current.json");
        return Files.notExists(current) ? null : readJson(current, Checkpoint.class);
    }

    LayerRef writeLayer(String projectId, LayeredVoxelStore.ModuleLayer layer) throws IOException {
        LayerRef ref = new LayerRef(UUID.randomUUID().toString(), layer.moduleId(), layer.version());
        Map<BlockState, Integer> indices = new LinkedHashMap<>();
        Map<BlockPos, Integer> blocks = new LinkedHashMap<>();
        layer.compiledBlocks().forEach((pos, state) -> blocks.put(pos, indices.computeIfAbsent(state, unused -> indices.size())));
        List<JsonElement> states = indices.keySet().stream().map(MasterProjectArchive::encodeState).toList();
        LayerData data = new LayerData(layer.script(), layer.voxels(), layer.measuredAnchors(), layer.palette(),
                states, blocks, layer.geometryFingerprint(), layer.materialFingerprint());
        writeAtomic(layerPath(projectId, ref), file -> {
            try (var out = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(file)), StandardCharsets.UTF_8)) {
                GSON.toJson(data, out);
            }
        });
        return ref;
    }

    LayeredVoxelStore.ModuleLayer loadLayer(String projectId, LayerRef ref) throws IOException {
        try (var in = new InputStreamReader(new GZIPInputStream(Files.newInputStream(layerPath(projectId, ref))), StandardCharsets.UTF_8)) {
            LayerData data = GSON.fromJson(in, LayerData.class);
            List<BlockState> states = data.states().stream().map(MasterProjectArchive::decodeState).toList();
            Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
            data.blocks().forEach((pos, index) -> blocks.put(pos, states.get(index)));
            return new LayeredVoxelStore.ModuleLayer(ref.stepId(), ref.version(), data.script(), data.voxels(),
                    data.anchors(), data.palette(), blocks, data.geometry(), data.material());
        } catch (RuntimeException e) {
            throw new IOException("Cannot restore accepted step " + ref.stepId() + " v" + ref.version(), e);
        }
    }

    Shot writeShot(String projectId, int sceneVersion, PonderCaptureCoordinator.CaptureResult capture) throws IOException {
        String data = capture.pngBase64();
        if (data == null || data.length() > MAX_PNG_BYTES * 4 / 3) throw new IOException("Ponder image is too large or missing");
        byte[] bytes = Base64.getDecoder().decode(data);
        if (!isPng(bytes)) throw new IOException("Invalid Ponder PNG");
        Shot shot = new Shot(UUID.randomUUID().toString(), capture.moduleId(), capture.candidateVersion(), sceneVersion,
                capture.preset(), capture.actualYaw(), capture.actualPitch(), capture.actualZoom());
        writeAtomic(shotPath(projectId, shot), file -> Files.write(file, bytes));
        return shot;
    }

    String listFiles(Manifest manifest, String directory, int offset) {
        String dir = directory.equals("/") ? "" : directory;
        if (!dir.isEmpty() && !dir.matches("(?:captures|steps(?:/[a-z][a-z0-9_]{0,39}(?:/[0-9a-f-]{36})?)?)/?")) {
            throw new IllegalArgumentException("Unknown project directory");
        }
        String prefix = dir.isEmpty() || dir.endsWith("/") ? dir : dir + "/";
        Map<String, FileEntry> entries = new LinkedHashMap<>();
        addEntry(entries, prefix, "world.json", "world and selection");
        addEntry(entries, prefix, "plan.json", "layout and accepted steps");
        addEntry(entries, prefix, "conversation.json", "recent user edits");
        Set<LayerRef> current = Set.copyOf(manifest.activeLayers());
        Set<LayerRef> drafts = Set.copyOf(manifest.drafts().stream().map(DraftRef::layer).toList());
        for (LayerRef layer : com.google.common.collect.Lists.reverse(manifest.layerHistory())) {
            for (String name : List.of("script.js", "palette.json", "anchors.json", "blocks.json", "voxels.json")) {
                addEntry(entries, prefix, layerPrefix(layer) + name,
                        "step v" + layer.version() + (current.contains(layer) ? " (current)"
                                : drafts.contains(layer) ? " (unaccepted draft)" : " (historical)"));
            }
        }
        for (Shot shot : com.google.common.collect.Lists.reverse(manifest.shots())) {
            addEntry(entries, prefix, shotFile(shot), "Ponder scene v" + shot.sceneVersion() + ", " + shot.stepId()
                    + " step v" + shot.stepVersion() + ", " + shot.preset());
        }
        return page(new ArrayList<>(entries.values()), offset, 8);
    }

    ReadResult readFile(Manifest manifest, String path, int offset) throws IOException {
        switch (path) {
            case "world.json":
                var location = manifest.site();
                return textPage(Map.of("world", digest(location.worldId()), "dimension", location.dimension(),
                        "outer", location.outer(), "inner", location.inner(), "solo", location.solo(),
                        "blockCoordinates", "selection-local"), offset);
            case "plan.json":
                return textPage(Map.of("plan", manifest.plan(), "layout", manifest.layout(), "steps", manifest.specs(),
                        "supportModes", manifest.supportModes(), "activeLayers", manifest.activeLayers(),
                        "drafts", manifest.drafts()), offset);
            case "conversation.json":
                return textPage(Map.of("originalBrief", manifest.originalBrief(), "turns", manifest.turns()), offset);
        }
        for (Shot shot : manifest.shots()) {
            if (shotFile(shot).equals(path)) {
                if (offset != 0) throw new IllegalArgumentException("Images do not support offsets");
                Path file = shotPath(manifest.projectId(), shot);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_PNG_BYTES) {
                    throw new IOException("Archived screenshot is missing or too large");
                }
                try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] bytes = input.readNBytes(MAX_PNG_BYTES + 1);
                    if (bytes.length > MAX_PNG_BYTES || !isPng(bytes)) throw new IOException("Invalid archived PNG");
                    return new ReadResult("Attached archived Ponder view: " + GSON.toJson(shot), Base64.getEncoder().encodeToString(bytes));
                }
            }
        }
        for (LayerRef ref : manifest.layerHistory()) {
            String prefix = layerPrefix(ref);
            if (!path.startsWith(prefix)) continue;
            String name = path.substring(prefix.length());
            if (!Set.of("script.js", "palette.json", "anchors.json", "blocks.json", "voxels.json").contains(name)) break;
            var layer = loadLayer(manifest.projectId(), ref);
            return switch (name) {
                case "script.js" -> textPage(layer.script(), offset);
                case "palette.json" -> textPage(layer.palette(), offset);
                case "anchors.json" -> textPage(layer.measuredAnchors(), offset);
                case "blocks.json" -> new ReadResult(blockPage(layer.compiledBlocks(), offset), null);
                case "voxels.json" -> new ReadResult(page(layer.voxels().entrySet().stream().skip(offset).limit(16)
                        .map(e -> List.of(e.getKey(), e.getValue())).toList(), offset, layer.voxels().size(), 16), null);
                default -> throw new IllegalStateException(name);
            };
        }
        throw new IllegalArgumentException("Unknown project file. Use list_files to discover readable paths.");
    }

    private static String blockPage(Map<BlockPos, BlockState> blocks, int offset) {
        var rows = blocks.entrySet().stream().skip(offset).limit(16)
                .map(e -> List.of(e.getKey(), encodeState(e.getValue()))).toList();
        return page(rows, offset, blocks.size(), 16);
    }

    private static String page(List<?> rows, int offset, int size) {
        return page(rows.stream().skip(offset).limit(size).toList(), offset, rows.size(), size);
    }

    private static String page(List<?> rows, int offset, int total, int size) {
        return GSON.toJson(Map.of("entries", rows, "offset", offset, "total", total,
                "next_offset", (long) offset + size < total ? offset + size : -1));
    }

    private static ReadResult textPage(Object content, int offset) {
        String text = content instanceof String s ? s : GSON.toJson(content);
        int start = Math.min(offset, text.length());
        int end = Math.min(start + 3500, text.length());
        return new ReadResult("Characters " + start + "–" + end + " of " + text.length()
                + ", next_offset=" + (end < text.length() ? end : -1) + "\n" + text.substring(start, end), null);
    }

    private static void addEntry(Map<String, FileEntry> entries, String prefix, String path, String type) {
        if (!path.startsWith(prefix)) return;
        int slash = path.indexOf('/', prefix.length());
        if (slash >= 0) {
            String directory = path.substring(0, slash);
            entries.putIfAbsent(directory, new FileEntry(directory, "directory"));
        } else {
            entries.putIfAbsent(path, new FileEntry(path, type));
        }
    }

    private static String layerPrefix(LayerRef layer) { return "steps/" + layer.stepId() + "/" + layer.artifactId() + "/"; }
    private static String shotFile(Shot shot) { return "captures/" + shot.id() + ".png"; }
    private Path layerPath(String projectId, LayerRef layer) { return projectPath(projectId).resolve("layers").resolve(uuid(layer.artifactId()) + ".json.gz"); }
    private Path shotPath(String projectId, Shot shot) { return projectPath(projectId).resolve("captures").resolve(uuid(shot.id()) + ".png"); }
    private Path projectPath(String id) {
        if (!id.startsWith("ma-project-")) throw new IllegalArgumentException("Invalid project ID");
        return siteDirectory.resolve("ma-project-" + uuid(id.substring(11)));
    }
    private static String uuid(String id) {
        if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("Invalid artifact ID");
        return id;
    }

    private static boolean isPng(byte[] bytes) {
        return bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
                && bytes[4] == 13 && bytes[5] == 10 && bytes[6] == 26 && bytes[7] == 10;
    }

    private static JsonElement encodeState(BlockState state) {
        return BlockState.CODEC.encodeStart(JsonOps.INSTANCE, state).result().orElseThrow();
    }

    private static BlockState decodeState(JsonElement state) {
        ResourceLocation id = ResourceLocation.parse(state.getAsJsonObject().get("Name").getAsString());
        if (!BuiltInRegistries.BLOCK.containsKey(id)) throw new IllegalArgumentException("Missing project block: " + id);
        return BlockState.CODEC.parse(JsonOps.INSTANCE, state).result().orElseThrow();
    }

    private static TerrainData terrainData(TerrainSnapshot terrain) {
        int[][] ground = new int[terrain.sizeX()][terrain.sizeZ()];
        int[][] water = new int[terrain.sizeX()][terrain.sizeZ()];
        var surfaces = new TerrainSnapshot.SurfaceKind[terrain.sizeX()][terrain.sizeZ()];
        boolean[][] reserved = new boolean[terrain.sizeX()][terrain.sizeZ()];
        for (int x = 0; x < terrain.sizeX(); x++) for (int z = 0; z < terrain.sizeZ(); z++) {
            ground[x][z] = terrain.originalGroundY(x, z);
            water[x][z] = terrain.waterSurfaceY(x, z);
            surfaces[x][z] = terrain.surfaceKind(x, z);
            reserved[x][z] = terrain.isReserved(x, z);
        }
        return new TerrainData(ground, water, surfaces, reserved);
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T readJson(Path path, Class<T> type) throws IOException {
        try (var reader = Files.newBufferedReader(path)) {
            return GSON.fromJson(reader, type);
        } catch (RuntimeException e) {
            throw new IOException("Invalid project file " + path.getFileName(), e);
        }
    }

    private static void writeJson(Path destination, Object data) throws IOException {
        writeAtomic(destination, file -> {
            try (var out = Files.newBufferedWriter(file)) { GSON.toJson(data, out); }
        });
    }

    @FunctionalInterface private interface FileWriter { void write(Path path) throws IOException; }

    private static void writeAtomic(Path destination, FileWriter writer) throws IOException {
        Path directory = destination.getParent();
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, ".project-", ".tmp");
        try {
            writer.write(temp);
            Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
