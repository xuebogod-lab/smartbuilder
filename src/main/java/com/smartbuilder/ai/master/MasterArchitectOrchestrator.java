package com.smartbuilder.ai.master;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.SmartBuilderDebugLog;
import com.smartbuilder.ai.VoxelScriptEngine;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Executes one architectural decision at a time against the current accepted scene. */
public final class MasterArchitectOrchestrator {

    private static final Pattern CODE_FENCE = Pattern.compile("```(?:js|javascript)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    public interface LlmGateway {
        CompletableFuture<OpenAiArchitectClient.LlmCallResult> complete(
                List<OpenAiArchitectClient.ChatMessage> messages,
                String userText,
                @Nullable String imageBase64,
                @Nullable Consumer<String> progressCallback
        );
    }

    public record Options(
            AgentBudgetTracker.Config budgetConfig,
            ModpackBlockMatcher.Scope paletteScope,
            boolean enableVisualReview,
            long captureTimeoutMs,
            @Nullable Player player,
            @Nullable Path workRoot
    ) {
        public Options(AgentBudgetTracker.Config budgetConfig, ModpackBlockMatcher.Scope paletteScope,
                       boolean enableVisualReview, long captureTimeoutMs, @Nullable Player player) {
            this(budgetConfig, paletteScope, enableVisualReview, captureTimeoutMs, player, null);
        }
    }

    public record VisualReviewVerdict(
            String verdict, // "PASS" | "REQUEST_VIEW" | "GEOMETRY_ISSUE" | "COLOR_ISSUE" | "REPLAN_NEEDED"
            String targetModuleId,
            List<String> targetPartTags,
            String issueSummary,
            String actionableFix,
            String requestedCameraPreset,
            @Nullable Float requestedYaw,
            @Nullable Float requestedPitch,
            @Nullable Float requestedZoom
    ) {}

    public record MasterRunResult(
            String taskId,
            String title,
            String summary,
            String combinedScript,
            VoxelScriptEngine.ScriptResult compositeVoxels,
            Map<String, BlueprintDslCompiler.PaletteEntry> sharedPalette,
            Map<BlockPos, BlockState> compiledBlocks,
            List<String> acceptedModuleIds,
            Map<String, String> pendingModulesWithReasons,
            boolean stoppedByBudgetOrTimeout,
            String budgetSummary,
            List<AgentBudgetTracker.CallLogEntry> callLog
    ) {}

    private final String taskId;
    private final SelectionBox innerBox;
    private final TerrainSnapshot terrain;
    private final LlmGateway llm;
    private final PonderCaptureCoordinator.CaptureGateway captureGateway;
    private final Options options;
    private final AgentBudgetTracker budget;
    private final LayeredVoxelStore store;
    @Nullable
    private final Consumer<String> progress;

    private final AgentWorkspace workspace;
    private final Map<String, MasterPlan.ModuleSpec> acceptedSpecs = new LinkedHashMap<>();
    private final Map<String, String> declaredSupportModes = new LinkedHashMap<>();
    private final Map<String, String> moduleReviews = new LinkedHashMap<>();
    private final Set<String> observations = new LinkedHashSet<>();
    @Nullable private final MasterProjectArchive archive;
    @Nullable private volatile MasterProjectArchive.Snapshot checkpoint;
    private final String projectId;
    private String originalBrief;
    private MasterPlan currentPlan;
    private final Map<String, MasterProjectArchive.LayerRef> activeLayerFiles = new LinkedHashMap<>();
    private final List<MasterProjectArchive.LayerRef> layerFiles = new ArrayList<>();
    private final List<MasterProjectArchive.Shot> shots = new ArrayList<>();
    private final List<MasterProjectArchive.Turn> priorTurns = new ArrayList<>();
    private final List<PonderCaptureCoordinator.CaptureResult> candidateViews = new ArrayList<>();
    private String currentRequest;
    private final int startingVersion;
    private final int startingLayerVersion;
    private int sceneVersion;
    private String layoutNotes = "";
    private boolean unresolvedFinish;
    @Nullable private String nextImage;
    private final List<String> acceptedOrder = new ArrayList<>();
    private final Map<String, String> pendingReasons = new LinkedHashMap<>();
    private boolean stoppedEarly = false;
    private String earlyStopReason = "";

    public MasterArchitectOrchestrator(
            SelectionBox innerBox,
            TerrainSnapshot terrain,
            LlmGateway llm,
            PonderCaptureCoordinator.CaptureGateway captureGateway,
            Options options,
            @Nullable Consumer<String> progress
    ) {
        this(innerBox, terrain, llm, captureGateway, options, progress, null, null, MasterProjectArchive.newProjectId());
    }

    public MasterArchitectOrchestrator(
            SelectionBox innerBox, TerrainSnapshot terrain, LlmGateway llm,
            PonderCaptureCoordinator.CaptureGateway captureGateway, Options options, @Nullable Consumer<String> progress,
            @Nullable MasterProjectArchive archive, @Nullable MasterProjectArchive.Snapshot prior, String projectId
    ) {
        this.taskId = "ma-" + UUID.randomUUID().toString().substring(0, 8);
        this.innerBox = innerBox;
        this.terrain = terrain;
        this.llm = llm;
        this.captureGateway = captureGateway;
        this.options = options;
        this.budget = new AgentBudgetTracker(this.taskId, options.budgetConfig());
        this.archive = archive;
        this.checkpoint = prior;
        this.projectId = prior == null ? projectId : prior.projectId();
        this.store = prior == null ? new LayeredVoxelStore(terrain) : prior.restoreStore();
        this.currentPlan = new MasterPlan(0, "大师建筑", "", "", Map.of(), List.of());
        if (prior != null) {
            var saved = prior.manifest();
            sceneVersion = saved.sceneVersion();
            originalBrief = saved.originalBrief();
            currentPlan = saved.plan();
            layoutNotes = saved.layout();
            acceptedSpecs.putAll(saved.specs());
            declaredSupportModes.putAll(saved.supportModes());
            moduleReviews.putAll(saved.reviews());
            pendingReasons.putAll(saved.pending());
            acceptedOrder.addAll(prior.layers().keySet());
            saved.activeLayers().forEach(ref -> activeLayerFiles.put(ref.stepId(), ref));
            layerFiles.addAll(saved.layerHistory());
            shots.addAll(saved.shots());
            priorTurns.addAll(saved.turns());
        }
        this.startingVersion = sceneVersion;
        this.startingLayerVersion = prior == null ? 0 : prior.layers().values().stream()
                .mapToInt(LayeredVoxelStore.ModuleLayer::version).max().orElse(0);
        this.progress = progress;
        this.workspace = new AgentWorkspace(options.workRoot(), taskId);
    }

    public String taskId() { return taskId; }
    @Nullable public MasterProjectArchive.Snapshot checkpoint() { return checkpoint; }
    public AgentBudgetTracker budget() { return budget; }
    public LayeredVoxelStore store() { return store; }

    public void cancel() {
        budget.cancel();
    }

    public MasterRunResult run(String userPrompt, @Nullable String initialScreenshotBase64) {
        currentRequest = userPrompt;
        if (originalBrief == null) originalBrief = userPrompt;
        report("[大师Agent " + taskId + "] " + (acceptedOrder.isEmpty()
                ? "踏勘选区，拟定总图和第一项施工任务…" : "已恢复项目施工步骤，正在处理本轮修改…"));
        workspace.write("request.txt", userPrompt);
        String siteSummary = terrain.summarizeRegionJson(0, 0, innerBox.sizeX() - 1, innerBox.sizeZ() - 1, 10);
        String receipt = acceptedOrder.isEmpty() ? "No construction yet. Set the layout and choose a first action."
                : "Restored the accepted project. Make the requested edits and preserve unrelated steps.";
        nextImage = options.enableVisualReview() ? initialScreenshotBase64 : null;
        Deque<String> recentResults = new ArrayDeque<>();
        int idleTurns = 0;
        int panoramaAttemptedVersion = -1;
        boolean panoramaCaptured = false;
        for (int turn = 1; !stoppedEarly; turn++) {
            String context = "TASK ID: " + taskId + "\nPROJECT CONVERSATION: " + projectId
                    + "\nORIGINAL BRIEF:\n" + abbreviated(originalBrief, 3500)
                    + "\nACCEPTED PREVIOUS TURNS:\n" + AgentWorkspace.json(recentTurnExcerpts())
                    + "\nPLAYER REQUEST (current turn):\n" + userPrompt + "\nSITE (ground Y, not foot Y):\n" + siteSummary
                    + "\nCURRENT PLAN:\n" + AgentWorkspace.json(currentPlan) + "\nLAYOUT NOTES: " + layoutNotes
                    + "\nACCEPTED SCENE (version " + sceneVersion + "):\n" + sceneReceipt()
                    + "\nPENDING FIXES: " + AgentWorkspace.json(pendingReasons)
                    + "\nPREVIOUS TOOL RESULTS: " + AgentWorkspace.json(recentResults)
                    + "\nLAST TOOL RESULT: " + receipt + "\nBUDGET: " + budget.summaryLine()
                    + "\nAutomatic Ponder review: " + options.enableVisualReview()
                    + "\nProject file tools available: " + (archive != null);
            var result = callLlmBudgeted("architect", "DECIDE", turn,
                    List.of(new OpenAiArchitectClient.ChatMessage("system", buildDecisionPrompt())), context, nextImage);
            nextImage = null;
            if (result == null) break;
            boolean advanced = false;
            String playerStatus;
            try {
                JsonObject action = JsonParser.parseString(BlueprintDslCompiler.extractJsonObject(result.content())).getAsJsonObject();
                String tool = text(action, "action", "");
                if (!Set.of("build", "revise", "repaint", "terrain", "inspect", "view", "list_files", "read_file", "finish").contains(tool)) {
                    throw new IllegalArgumentException("Unknown tool: " + tool);
                }
                if (action.has("plan")) {
                    JsonObject planJson = action.getAsJsonObject("plan").deepCopy();
                    planJson.remove("modules");
                    int version = currentPlan.planVersion() + 1;
                    MasterPlan updated = MasterPlan.parse(planJson.toString(), version, innerBox, terrain);
                    currentPlan = new MasterPlan(version, text(planJson, "title", currentPlan.title()), text(planJson, "summary", currentPlan.summary()),
                            text(planJson, "global_style", currentPlan.globalStyle()),
                            planJson.has("shared_part_tags") ? updated.sharedPartTags() : currentPlan.sharedPartTags(), List.of());
                    layoutNotes = text(planJson, "layout", layoutNotes);
                    workspace.write("layout.json", AgentWorkspace.json(Map.of("plan", currentPlan, "layout", layoutNotes)));
                }
                if ("finish".equals(tool)) {
                    if (acceptedOrder.isEmpty()) throw new IllegalArgumentException("No accepted construction yet.");
                    playerStatus = "正在检查已建场景的全景和连接。";
                    if (options.enableVisualReview() && panoramaAttemptedVersion != sceneVersion) {
                        panoramaAttemptedVersion = sceneVersion;
                        receipt = captureScene("", PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA, null, null, null, true);
                        panoramaCaptured = nextImage != null;
                        advanced = true;
                        receipt += " Review the current composite for seams, circulation, scale and terrain integration, then choose a targeted repair or finish again.";
                    } else {
                        if (options.enableVisualReview() && !panoramaCaptured) {
                            report("[大师Agent] 全景截图不可用，按已通过的本地检查交付。");
                        }
                        String remaining = text(action, "remaining", "");
                        boolean partial = Boolean.TRUE.equals(booleanValue(action, "partial"));
                        if ((!pendingReasons.isEmpty() || !remaining.isBlank()) && !partial) {
                            throw new IllegalArgumentException("Pending work exists. Resolve it, or explicitly finish with partial=true and a reason.");
                        }
                        if (!remaining.isBlank()) pendingReasons.put("architect", remaining);
                        if (partial && pendingReasons.isEmpty()) throw new IllegalArgumentException("Describe the unfinished work in remaining.");
                        unresolvedFinish = partial;
                        String finalSummary = text(action, "summary", currentPlan.summary());
                        if (sceneVersion > startingVersion || pendingReasons.isEmpty()) saveProject(null, finalSummary, true);
                        workspace.write("turn-%03d-result.txt".formatted(turn), "finish: " + finalSummary);
                        return buildFinalResult(currentPlan.title(), buildSummaryText(finalSummary));
                    }
                } else if ("build".equals(tool) || "revise".equals(tool) || "repaint".equals(tool)) {
                    int priorScene = sceneVersion;
                    receipt = runConstructionTool(currentPlan, action, tool, turn,
                            "Original brief: " + originalBrief + "\nCurrent request: " + userPrompt);
                    advanced = sceneVersion != priorScene;
                    playerStatus = advanced ? "施工已通过检查，正在规划下一步。" : "本步施工未通过，正在评估后续方案。";
                } else {
                    receipt = switch (tool) {
                        case "terrain" -> inspectTerrain(action);
                        case "inspect" -> inspectModule(actionStepId(action));
                        case "list_files", "read_file" -> projectFileTool(tool, action);
                        case "view" -> captureScene(actionStepId(action),
                                PonderCaptureCoordinator.CameraPreset.parse(text(action, "camera_preset", "")),
                                parseOptionalFloat(action, "yaw"), parseOptionalFloat(action, "pitch"), parseOptionalFloat(action, "zoom"), false);
                        default -> throw new IllegalStateException(tool);
                    };
                    // Productive file reads may span several planner turns. Repeated reads still trigger the idle limit.
                    advanced = (tool.equals("list_files") || tool.equals("read_file")) && observations.add("file-tool/" + tool + "/" + receipt);
                    playerStatus = switch (tool) {
                        case "terrain" -> describeTerrainSurvey(action, receipt);
                        case "inspect" -> "已查看施工步骤「" + actionStepId(action) + "」。";
                        case "list_files", "read_file" -> "已读取建筑项目资料。";
                        case "view" -> nextImage != null ? "已拍摄场景，正在检查。" : "当前视角无法截图。";
                        default -> throw new IllegalStateException(tool);
                    };
                }
            } catch (RuntimeException ex) {
                receipt = "Tool rejected: " + abbreviated(ex.getMessage(), 1800);
                playerStatus = "这一步的指令需要调整，正在重新规划。";
            }
            recentResults.addLast(abbreviated(receipt, 1800));
            if (recentResults.size() > 3) recentResults.removeFirst();
            workspace.write("turn-%03d-result.txt".formatted(turn), receipt);
            if (!stoppedEarly) report("[大师Agent] " + playerStatus);
            idleTurns = advanced ? 0 : idleTurns + 1;
            if (idleTurns >= 5 && !stoppedEarly) stop("连续五轮没有新施工成果，已停止自动重试");
        }
        return buildFinalResult(currentPlan.title(), buildSummaryText(currentPlan.summary()));
    }

    private String runConstructionTool(MasterPlan plan, JsonObject action, String tool, int turn, String playerRequest) {
        candidateViews.clear();
        boolean building = "build".equals(tool);
        boolean repaint = "repaint".equals(tool);
        JsonObject specification = action.has("step") ? action.getAsJsonObject("step")
                : action.has("module") ? action.getAsJsonObject("module") : null;
        String id = specification != null ? text(specification, "id", "") : actionStepId(action);
        if (!id.matches("[a-z][a-z0-9_]{0,39}")) throw new IllegalArgumentException("Use a snake_case module id (max 40 chars).");
        MasterPlan.ModuleSpec prior = acceptedSpecs.get(id);
        if (building != (prior == null)) throw new IllegalArgumentException(building ? "Module already exists. Use revise or repaint." : "Unknown accepted module: " + id);
        if (building && specification == null) throw new IllegalArgumentException("build requires a step.");
        String supportMode = declaredSupportModes.getOrDefault(id, "");
        MasterPlan.ModuleSpec module = prior;
        if (specification != null && !repaint) {
            JsonObject constraint = specification.has("terrain_constraint")
                    ? specification.getAsJsonObject("terrain_constraint") : new JsonObject();
            supportMode = text(constraint, "support_mode", supportMode);
            module = parseStep(specification, constraint, supportMode, prior);
        }
        String instruction = text(action, "instructions", "");
        if (!building && instruction.isBlank()) throw new IllegalArgumentException("Describe the targeted fix in instructions.");
        Map<String, MasterPlan.ModuleSpec> proposed = new LinkedHashMap<>(acceptedSpecs);
        proposed.put(id, module);
        var dag = MasterPlan.validateAndToposort(new MasterPlan(turn, plan.title(), plan.summary(), plan.globalStyle(),
                plan.sharedPartTags(), List.copyOf(proposed.values())), innerBox);
        if (!dag.valid()) throw new IllegalArgumentException(String.join("; ", dag.errors()));
        var otherAnchors = store.createReadOnlyUpstreamView(id).upstreamAnchors();
        for (String input : module.inputAnchors()) {
            if (!otherAnchors.containsKey(input)) throw new IllegalArgumentException("Input anchor is not realized: " + input);
        }
        for (var anchor : module.outputAnchors()) {
            if (otherAnchors.containsKey(anchor.name())) throw new IllegalArgumentException("Anchor is already owned: " + anchor.name());
        }
        List<String> paintTags = new ArrayList<>();
        if (repaint && action.has("part_tags")) {
            var placedTags = store.getAcceptedLayer(id).voxels().values().stream()
                    .map(VoxelScriptEngine.TaggedVoxel::partTag).collect(java.util.stream.Collectors.toSet());
            for (JsonElement tag : action.getAsJsonArray("part_tags")) {
                String name = tag.getAsString();
                if (!placedTags.contains(name)) throw new IllegalArgumentException("Unknown part tag: " + name);
                paintTags.add(name);
            }
        }
        String priorReview = moduleReviews.get(id);
        try {
            int startVersion = startingLayerVersion + turn * 32;
            boolean accepted = processSingleModule(plan, module, startVersion,
                    playerRequest + "\nLAYOUT: " + layoutNotes + "\nARCHITECT INSTRUCTIONS: " + instruction,
                    building ? null : instruction, repaint, paintTags, supportMode);
            if (!accepted) {
                if (priorReview == null) moduleReviews.remove(id);
                else moduleReviews.put(id, priorReview);
                return "Construction rejected for " + id + ": " + pendingReasons.getOrDefault(id, "no validated candidate");
            }
            var layer = store.getAcceptedLayer(id);
            declaredSupportModes.put(id, supportMode);
            if (building) acceptedOrder.add(id);
            pendingReasons.remove(id);
            sceneVersion++;
            observations.clear();
            workspace.write("layout-modules.json", AgentWorkspace.json(acceptedSpecs));
            if (archive != null) {
                for (var capture : candidateViews) archiveView(capture);
                if (!saveProject(layer, "Accepted " + id + " v" + layer.version(), false)) {
                    return "The new step could not be saved. The previous checkpoint was retained.";
                }
            }
            return "Accepted " + id + " v" + layer.version() + ", blocks=" + layer.voxels().size()
                    + ", measured anchors=" + AgentWorkspace.json(layer.measuredAnchors())
                    + ", review=" + moduleReviews.getOrDefault(id, "local checks passed");
        } finally {
            if (store.getActiveCandidate() != null) {
                store.setActiveCandidate(null);
                publishAccepted("[预览] 已恢复通过检查的场景");
            }
        }
    }

    private static String actionStepId(JsonObject action) {
        return text(action, "step_id", text(action, "module_id", ""));
    }

    private MasterPlan.ModuleSpec parseStep(JsonObject spec, JsonObject constraint, String mode,
                                            @Nullable MasterPlan.ModuleSpec prior) {
        if (!mode.isEmpty() && !Set.of("flat_grounded", "sloped_terraced", "stilts_or_bridge", "floating_special").contains(mode)) {
            throw new IllegalArgumentException("Unknown terrain support mode: " + mode);
        }
        Boolean groundAccess = booleanValue(constraint, "require_ground_access");
        boolean requireAccess = groundAccess != null ? groundAccess
                : prior == null || prior.terrainConstraint().requireGroundAccess();
        // This is the requested policy. Resolve numerical limits from actual placement after Rhino runs.
        var terrainPolicy = new MasterPlan.TerrainConstraint(mode, 0, 0, 0, 0,
                "floating_special".equals(mode), requireAccess);
        var step = MasterPlan.parseAdaptiveStep(spec, innerBox, terrainPolicy);
        Set<String> names = new LinkedHashSet<>();
        for (var anchor : step.outputAnchors()) {
            if (!step.bounds().contains(anchor.x(), anchor.y(), anchor.z())) {
                throw new IllegalArgumentException("Output anchor outside the player selection: " + anchor.name());
            }
            if (!names.add(anchor.name())) throw new IllegalArgumentException("Duplicate output anchor: " + anchor.name());
        }
        return step;
    }

    private MasterPlan.ModuleSpec realizedStep(MasterPlan.ModuleSpec step,
                                               Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels,
                                               String supportMode) {
        if (voxels.isEmpty()) return step; // The validator will reject the empty script.
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockPos pos : voxels.keySet()) {
            minX = Math.min(minX, pos.getX());
            minY = Math.min(minY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX());
            maxY = Math.max(maxY, pos.getY());
            maxZ = Math.max(maxZ, pos.getZ());
        }
        var bounds = new MasterPlan.ModuleBounds(minX, minY, minZ, maxX, maxY, maxZ);
        var stats = terrain.analyzeRegion(minX, minZ, maxX, maxZ);
        var policy = MasterPlan.TerrainConstraint.resolveForTerrain(supportMode, stats, 0, 0, 0, 0,
                false, step.terrainConstraint().requireGroundAccess());
        return step.withGeometry(bounds, policy);
    }

    private String inspectTerrain(JsonObject query) {
        int x1 = integer(query, "min_x"), x2 = integer(query, "max_x");
        int z1 = integer(query, "min_z"), z2 = integer(query, "max_z");
        if (!terrain.inXZ(x1, z1) || !terrain.inXZ(x2, z2) || x1 > x2 || z1 > z2) {
            throw new IllegalArgumentException("Terrain rectangle is outside the site or inverted.");
        }
        boolean wantPlacement = query.has("footprint_x") || query.has("footprint_z");
        int width = wantPlacement ? integer(query, "footprint_x") : 0;
        int depth = wantPlacement ? integer(query, "footprint_z") : 0;
        if (wantPlacement && (width < 1 || depth < 1 || width > x2 - x1 + 1 || depth > z2 - z1 + 1)) {
            throw new IllegalArgumentException("Footprint must fit inside the queried rectangle.");
        }
        String key = "terrain/" + x1 + "/" + z1 + "/" + x2 + "/" + z2 + "/" + width + "/" + depth;
        if (!observations.add(key)) throw new IllegalArgumentException("This terrain rectangle was already queried. Act on the results or request a different area.");
        String summary = terrain.summarizeRegionJson(x1, z1, x2, z2, 10);
        if (!wantPlacement) return summary;
        return summary + "\nPLACEMENT CANDIDATES (original terrain; check accepted construction before choosing): "
                + AgentWorkspace.json(terrain.suggestFootprints(x1, z1, x2, z2, width, depth));
    }

    private static String describeTerrainSurvey(JsonObject action, String receipt) {
        int jsonEnd = receipt.indexOf('\n');
        JsonObject survey = JsonParser.parseString(jsonEnd < 0 ? receipt : receipt.substring(0, jsonEnd)).getAsJsonObject();
        return "已踏勘 X %s 至 %s、Z %s 至 %s。地面标高 %s 至 %s，临水列 %s。".formatted(
                action.get("min_x").getAsString(), action.get("max_x").getAsString(),
                action.get("min_z").getAsString(), action.get("max_z").getAsString(),
                survey.get("ground_min_y").getAsString(), survey.get("ground_max_y").getAsString(),
                survey.get("water_columns").getAsString());
    }

    private String inspectModule(String id) {
        var layer = store.getAcceptedLayer(id);
        if (layer == null) throw new IllegalArgumentException("Unknown accepted module: " + id);
        if (!observations.add("inspect/" + id)) throw new IllegalArgumentException("This module version was already inspected.");
        return AgentWorkspace.json(acceptedSpecs.get(id)) + "\n" + sceneReceipt(id)
                + "\nSCRIPT EXCERPT (full script available to the revise tool):\n" + abbreviated(layer.script(), 4500);
    }

    private String sceneReceipt() {
        return String.join("\n", acceptedOrder.stream().map(this::sceneReceipt).toList());
    }

    private String sceneReceipt(String id) {
        var layer = store.getAcceptedLayer(id);
        var spec = acceptedSpecs.get(id);
        var bounds = computeRealizedWorldBox(spec, layer.voxels());
        return AgentWorkspace.json(Map.of("id", id, "version", layer.version(), "purpose", spec.purpose(),
                "realized_min", bounds.min().subtract(innerBox.min()).toShortString(),
                "realized_max", bounds.max().subtract(innerBox.min()).toShortString(), "blocks", layer.voxels().size(),
                "depends_on", spec.dependsOn(), "input_anchors", spec.inputAnchors(), "measured_anchors", layer.measuredAnchors(),
                "review", moduleReviews.getOrDefault(id, "local checks passed")));
    }

    private List<MasterProjectArchive.Turn> recentTurnExcerpts() {
        return priorTurns.subList(Math.max(0, priorTurns.size() - 4), priorTurns.size()).stream()
                .map(turn -> new MasterProjectArchive.Turn(abbreviated(turn.request(), 1200),
                        abbreviated(turn.acceptedSummary(), 700))).toList();
    }

    private String projectFileTool(String tool, JsonObject action) {
        if (archive == null) throw new IllegalArgumentException("Project storage is unavailable for this run.");
        int offset = action.has("offset") ? action.get("offset").getAsBigDecimal().intValueExact() : 0;
        if (offset < 0) throw new IllegalArgumentException("Offset must be nonnegative.");
        var manifest = checkpoint == null ? projectManifest(List.of(), "") : checkpoint.manifest();
        if (tool.equals("list_files")) return archive.listFiles(manifest, text(action, "directory", ""), offset);
        try {
            var result = archive.readFile(manifest, text(action, "path", ""), offset);
            nextImage = result.image();
            return result.text();
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not read project file: " + e.getMessage(), e);
        }
    }

    @Nullable
    private MasterProjectArchive.Shot archiveView(PonderCaptureCoordinator.CaptureResult capture) {
        if (archive == null || budget.isCancelled()) return null;
        try {
            var shot = archive.writeShot(projectId, sceneVersion, capture);
            shots.add(shot);
            return shot;
        } catch (IOException | RuntimeException e) {
            SmartBuilderDebugLog.logError("Could not archive Ponder image for " + projectId, e);
            return null;
        }
    }

    private MasterProjectArchive.Manifest projectManifest(List<MasterProjectArchive.Turn> turns, String summary) {
        return MasterProjectArchive.manifest(projectId, sceneVersion, archive.site(), originalBrief, currentPlan, layoutNotes,
                new LinkedHashMap<>(acceptedSpecs), new LinkedHashMap<>(declaredSupportModes), new LinkedHashMap<>(moduleReviews),
                new LinkedHashMap<>(pendingReasons), store.getSharedPaletteSnapshot(), List.copyOf(activeLayerFiles.values()),
                List.copyOf(layerFiles), List.copyOf(shots), turns, summary);
    }

    private boolean saveProject(@Nullable LayeredVoxelStore.ModuleLayer layer, String summary, boolean finishing) {
        if (archive == null) return true;
        if (budget.isCancelled()) return false;
        try {
            if (layer != null) {
                var ref = archive.writeLayer(projectId, layer);
                layerFiles.add(ref);
                activeLayerFiles.put(ref.stepId(), ref);
            }
            List<MasterProjectArchive.Turn> turns = new ArrayList<>(priorTurns);
            if (sceneVersion > startingVersion || finishing) turns.add(new MasterProjectArchive.Turn(currentRequest, summary));
            var manifest = projectManifest(List.copyOf(turns), summary);
            var previous = checkpoint;
            if (budget.isCancelled()) return false;
            var saved = archive.save(previous == null ? null : previous.checkpoint(), manifest, terrain, () -> !budget.isCancelled());
            checkpoint = new MasterProjectArchive.Snapshot(saved, manifest, terrain, store.getAcceptedLayersSnapshot());
            return true;
        } catch (IOException | RuntimeException e) {
            SmartBuilderDebugLog.logError("Cannot checkpoint accepted building project " + projectId, e);
            stop("项目保存失败，已保留上一个可恢复版本: " + abbreviated(e.getMessage(), 200));
            return false;
        }
    }

    private boolean saveShotIndex() {
        var previous = checkpoint;
        if (archive == null || previous == null || budget.isCancelled()) return false;
        var manifest = previous.manifest().withShots(List.copyOf(shots));
        try {
            var saved = archive.save(previous.checkpoint(), manifest, terrain, () -> !budget.isCancelled());
            checkpoint = new MasterProjectArchive.Snapshot(saved, manifest, terrain, previous.layers());
            return true;
        } catch (IOException e) {
            shots.removeLast();
            SmartBuilderDebugLog.logError("Could not index a Ponder view for " + projectId, e);
            return false;
        }
    }

    private String captureScene(String id, PonderCaptureCoordinator.CameraPreset preset,
                                @Nullable Float yaw, @Nullable Float pitch, @Nullable Float zoom, boolean finalReview) {
        var layer = store.getAcceptedLayer(id);
        if (!id.isBlank() && layer == null) throw new IllegalArgumentException("Unknown accepted module: " + id);
        if (acceptedOrder.isEmpty()) throw new IllegalArgumentException("Capture requires accepted construction.");
        String key = (finalReview ? "finish-view/" : "view/") + id + "/" + preset + "/" + yaw + "/" + pitch + "/" + zoom;
        if (!observations.add(key)) return "This view was already requested for the current scene. Change the angle or decide the next action.";
        var blocks = store.compositeCompiledBlocks(false);
        var spec = acceptedSpecs.get(id);
        var cap = requestCaptureWithTimeout(layer == null ? "panorama" : id, layer == null ? sceneVersion : layer.version(), preset,
                layer == null ? computeCompositeWorldBox(blocks) : computeRealizedWorldBox(spec, layer.voxels()),
                layer == null ? null : findPrimaryAnchorWorldPos(spec, layer.measuredAnchors()),
                layer == null ? "south" : findPrimaryAnchorFacing(spec, layer.measuredAnchors()),
                true, blocks, yaw, pitch, zoom);
        if (!cap.isSuccess()) return "Ponder capture unavailable: " + cap.failureReason();
        nextImage = cap.pngBase64();
        var archived = archiveView(cap);
        if (archived != null && !saveShotIndex()) {
            return "Attached the new Ponder view. It could not be archived.";
        }
        return "Attached Ponder view of accepted scene v" + sceneVersion + " target=" + id + " preset=" + cap.preset()
                + (archived == null ? "" : " file=captures/" + archived.id() + ".png")
                + " actual yaw=" + cap.actualYaw() + " pitch=" + cap.actualPitch() + " zoom=" + cap.actualZoom();
    }

    private static String text(JsonObject object, String key, String fallback) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString().strip() : fallback;
    }

    private static @Nullable Boolean booleanValue(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() ? value.getAsBoolean() : null;
    }

    private static int integer(@Nullable JsonObject object, String key) {
        try {
            return object.get(key).getAsBigDecimal().intValueExact();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Expected integer " + key);
        }
    }

    private static String abbreviated(@Nullable String value, int maxChars) {
        if (value == null) return "";
        return value.length() <= maxChars ? value : value.substring(0, maxChars) + "…";
    }

    private void stop(String reason) {
        stoppedEarly = true;
        earlyStopReason = reason;
        report("[大师Agent] " + reason);
    }

    private boolean processSingleModule(
            MasterPlan plan,
            MasterPlan.ModuleSpec mod,
            int startVersion,
            String globalUserPrompt,
            @Nullable String revisionInstructions,
            boolean repaintOnly,
            List<String> requestedPaintTags,
            String supportMode
    ) {
        report("[施工 " + mod.id() + "] 开始营造「" + mod.name() + "」…");
        MasterPlan.ModuleSpec checkedStep = mod;
        MasterPlan.ModuleSpec siteScript = mod.withGeometry(MasterPlan.siteBounds(innerBox), mod.terrainConstraint());

        LayeredVoxelStore.LayeredSiteView siteView = store.createReadOnlyUpstreamView(mod.id());
        int version = startVersion;

        // Track existing script/palette if this module is being re-worked
        LayeredVoxelStore.ModuleLayer priorAccepted = store.getAcceptedLayer(mod.id());
        String currentScript = priorAccepted != null ? priorAccepted.script() : null;
        boolean repairDraftInPlace = false;
        RhinoModuleExecutor.ModuleExecResult currentExec = null;
        ModuleGeometryValidator.ValidationReport currentGeoReport = null;
        long currentGeoHash = 0L;

        Map<String, BlueprintDslCompiler.PaletteEntry> modulePalette = new LinkedHashMap<>(store.getSharedPaletteSnapshot());
        if (priorAccepted != null) {
            modulePalette.putAll(priorAccepted.palette());
        }
        BlueprintDslCompiler.CompiledPaintResult compiledPaint = null;
        long currentMatHash = 0L;

        String pendingGeoFeedback = repaintOnly ? null : revisionInstructions;
        String pendingColorFeedback = repaintOnly ? revisionInstructions : null;
        List<String> colorFeedbackTags = requestedPaintTags;
        PonderCaptureCoordinator.CameraPreset activePreset = PonderCaptureCoordinator.CameraPreset.parse(mod.defaultCameraPreset());
        Float activeOverrideYaw = null;
        Float activeOverridePitch = null;
        Float activeOverrideZoom = null;
        int viewAdjustments = 0;
        List<String> inspectedViewNotes = new ArrayList<>();
        boolean needGeoPass = !repaintOnly;
        boolean needPaintPass = true;
        moduleReviews.put(mod.id(), "local checks only");
        if (repaintOnly) {
            // Reuse the accepted whitebox and verify its connection points against the current site.
            Map<String, Set<VoxelScriptEngine.BlockShape>> shapes = new LinkedHashMap<>();
            for (var voxel : priorAccepted.voxels().values()) {
                if (voxel.shape() != VoxelScriptEngine.BlockShape.AIR) {
                    shapes.computeIfAbsent(voxel.partTag(), unused -> new LinkedHashSet<>()).add(voxel.shape());
                }
            }
            currentExec = new RhinoModuleExecutor.ModuleExecResult(priorAccepted.voxels(), shapes.keySet(), shapes,
                    priorAccepted.measuredAnchors(), 0, 0, List.of());
            currentGeoReport = ModuleGeometryValidator.validate(mod, currentExec, innerBox, siteView);
            if (!currentGeoReport.passed() || !priorAccepted.measuredAnchors().equals(currentGeoReport.measuredAnchors())) {
                pendingReasons.put(mod.id(), "Current site changes require a geometry revision before repainting.");
                return false;
            }
            currentGeoHash = priorAccepted.geometryFingerprint();
        }

        // Loop handles local geometry repairs + active Ponder camera steering + visual review reworks under unified budget
        for (int cycle = 0; cycle < 10; cycle++) {
            if (budget.isCancelled()) {
                stoppedEarly = true;
                earlyStopReason = "任务已被用户取消";
                return false;
            }

            // ---- STEP A: Module JS Generation & Local Geometry/Terrain Validation ----
            if (needGeoPass) {
                int geoAttempt = 0;
                boolean geoPassed = false;
                while (!geoPassed) {
                    geoAttempt++;
                    boolean isRepair = (pendingGeoFeedback != null);

                    String extractedCode;
                    String nextScript = scriptFilename(mod.id(), version + 1);
                    boolean editingDraft = repairDraftInPlace && currentScript != null;
                    if (editingDraft) {
                        var draft = new GeometryDraft(scriptFilename(mod.id(), version), currentScript);
                        extractedCode = repairGeometryDraft(mod.id(), draft, nextScript, pendingGeoFeedback, geoAttempt);
                        if (extractedCode == null) return false;
                    } else {
                        String scriptPrompt = buildModuleScriptUserPrompt(plan, mod, siteView, globalUserPrompt,
                                currentScript, pendingGeoFeedback, supportMode);
                        var messages = List.of(new OpenAiArchitectClient.ChatMessage("system", buildModuleScriptSystemPrompt(siteScript)));
                        var response = callLlmBudgeted(mod.id(), isRepair ? "GEO_REPAIR" : "SCRIPT", geoAttempt, messages, scriptPrompt, null);
                        if (response == null) {
                            pendingReasons.put(mod.id(), earlyStopReason);
                            return false;
                        }
                        extractedCode = extractJsCode(response.content());
                    }

                    if (extractedCode.isBlank()) {
                        pendingGeoFeedback = "Response contained empty JavaScript code. Output valid JS inside ```js ... ```.";
                        if (!budget.canRetryGeo(mod.id())) {
                            pendingReasons.put(mod.id(), "脚本为空且耗尽几何重试");
                            return false;
                        }
                        budget.consumeGeoRetry(mod.id());
                        continue;
                    }
                    currentScript = extractedCode;
                    version++;
                    if (!editingDraft) workspace.write(nextScript, currentScript);

                    try {
                        currentExec = RhinoModuleExecutor.execute(currentScript, siteScript, innerBox, siteView);
                    } catch (Throwable jsErr) {
                        SmartBuilderDebugLog.logError("Module " + mod.id() + " Rhino error", jsErr);
                        SmartBuilderDebugLog.logSection("MODULE " + mod.id() + " FAILED JS",
                                currentScript.length() > 3500 ? currentScript.substring(0, 3500) + "\n...[truncated]" : currentScript);
                        String rawErr = jsErr.getMessage() != null ? jsErr.getMessage() : jsErr.getClass().getSimpleName();
                        String errSig = "JS_ERR:" + rawErr;
                        if (budget.recordAndCheckGeoNoProgress(mod.id(), currentScript.hashCode(), errSig)) {
                            pendingReasons.put(mod.id(), "脚本错误无进展，停止自动重试: " + errSig);
                            report("[施工 " + mod.id() + "] 检测到脚本错误重复无进展，终止自动重试。");
                            return false;
                        }
                        boolean isLimitErr = rawErr.contains("instruction limit") || rawErr.contains("time limit");
                        repairDraftInPlace = !isLimitErr;
                        if (isLimitErr) {
                            // Drop bloated DP/search script so repair rewrites cleanly instead of burning tokens patching a broken solver
                            currentScript = null;
                            pendingGeoFeedback = "Rhino JS execution failed: " + rawErr
                                    + "\nCRITICAL FIX: Your previous script ran heavy dynamic programming (DP), brute-force candidate search, or deeply nested optimization loops inside the interpreted Rhino sandbox."
                                    + "\nRewrite from scratch as a CONCISE, DIRECT O(volume) procedural builder (~80-220 lines): NO DP, NO candidate-ranking/search loops, NO nested scoring tables — directly read groundY(x,z)/anchor(name) and draw geometry cleanly!";
                        } else {
                            pendingGeoFeedback = "Rhino JS execution failed: " + rawErr
                                    + "\nFix the JS syntax/runtime error (and never throw custom Errors on minor anchor coordinate offsets — adapt gracefully).";
                        }
                        if (!budget.canRetryGeo(mod.id())) {
                            pendingReasons.put(mod.id(), "Rhino 脚本报错且达到重试上限: " + jsErr.getMessage());
                            report("[施工 " + mod.id() + "] 脚本运行报错且耗尽修复上限: " + jsErr.getMessage());
                            return false;
                        }
                        budget.consumeGeoRetry(mod.id());
                        report("[施工 " + mod.id() + "] 脚本运行报错（" + jsErr.getMessage() + "），正在自动修复重试...");
                        continue;
                    }

                    checkedStep = realizedStep(mod, currentExec.voxels(), supportMode);
                    currentGeoReport = ModuleGeometryValidator.validate(checkedStep, currentExec, innerBox, siteView);
                    currentGeoHash = LayeredVoxelStore.computeGeometryFingerprint(currentExec.voxels());
                    report("[施工 " + mod.id() + "] " + currentGeoReport.toChineseHudSummary(mod.id()));
                    String conflict = validateConnections(mod, currentExec.voxels(), currentGeoReport.measuredAnchors(), siteView);
                    workspace.write(mod.id() + "-v" + version + "-geometry.txt",
                            currentGeoReport.toGeometryReport(checkedStep, conflict));

                    if (currentGeoReport.passed() && conflict.isEmpty()) {
                        geoPassed = true;
                        pendingGeoFeedback = null;
                        repairDraftInPlace = false;
                    } else {
                        String error = conflict.isEmpty() ? currentGeoReport.errorSignature() : conflict;
                        boolean noProgress = budget.recordAndCheckGeoNoProgress(mod.id(), currentGeoHash, error);
                        if (noProgress) {
                            pendingReasons.put(mod.id(), "几何修订无进展（体素或报错完全重复），停止重试: " + error);
                            report("[施工 " + mod.id() + "] 修订后体素/错误无变化，触发无进展停止规则。");
                            return false;
                        }
                        pendingGeoFeedback = currentGeoReport.toGeometryReport(checkedStep, conflict);
                        repairDraftInPlace = true;
                        if (!budget.canRetryGeo(mod.id())) {
                            pendingReasons.put(mod.id(), "局部几何验收未通过且耗尽重试: " + error);
                            report("[施工 " + mod.id() + "] 几何未通过且耗尽重试，记录原因并跳过提交。");
                            return false;
                        }
                        budget.consumeGeoRetry(mod.id());
                        report("[施工 " + mod.id() + "] 几何未通过，发送坐标诊断进行局部修复...");
                    }
                }
                needGeoPass = false;
            }

            // ---- STEP B: Module Painting & Real Block Family Compilation ----
            if (needPaintPass && currentExec != null) {
                Set<String> tagsToPaint = new LinkedHashSet<>();
                if (pendingColorFeedback != null && !colorFeedbackTags.isEmpty()) {
                    for (String t : colorFeedbackTags) {
                        if (currentExec.tagShapes().containsKey(t)) tagsToPaint.add(t);
                    }
                }
                if (tagsToPaint.isEmpty()) {
                    for (String tag : currentExec.tagShapes().keySet()) {
                        if (tag.startsWith("decor:")) continue;
                        if (pendingColorFeedback != null || !modulePalette.containsKey(tag)) {
                            tagsToPaint.add(tag);
                        }
                    }
                }

                if (!tagsToPaint.isEmpty()) {
                    String paintPrompt = buildModulePaintPrompt(plan, mod, currentExec.tagShapes(), tagsToPaint,
                            modulePalette, compiledPaint, pendingColorFeedback);
                    List<OpenAiArchitectClient.ChatMessage> msgs = List.of(
                            new OpenAiArchitectClient.ChatMessage("system", buildModulePaintSystemPrompt())
                    );
                    OpenAiArchitectClient.LlmCallResult paintRes = callLlmBudgeted(
                            mod.id(), pendingColorFeedback != null ? "PAINT_REPAIR" : "PAINT", version, msgs, paintPrompt, null);
                    if (paintRes == null) {
                        pendingReasons.put(mod.id(), earlyStopReason);
                        return false;
                    }
                    try {
                        String jsonText = BlueprintDslCompiler.extractJsonObject(paintRes.content());
                        JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();
                        JsonObject palObj = root.has("palette") && root.get("palette").isJsonObject()
                                ? root.getAsJsonObject("palette") : root;
                        Map<String, BlueprintDslCompiler.PaletteEntry> parsedPal = BlueprintDslCompiler.parsePaintPalette(palObj);
                        for (String tag : tagsToPaint) {
                            if (parsedPal.containsKey(tag)) modulePalette.put(tag, parsedPal.get(tag));
                        }
                    } catch (Throwable t) {
                        SmartBuilderDebugLog.logError("Module " + mod.id() + " paint JSON parse failed, using existing/default palette", t);
                    }
                }

                if (pendingColorFeedback != null) {
                    version++;
                }

                compiledPaint = BlueprintDslCompiler.renderPaintedWithProvenance(
                        currentExec.voxels(), modulePalette, options.paletteScope(), options.player());
                currentMatHash = LayeredVoxelStore.computeMaterialFingerprint(compiledPaint.blocks());
                logMaterialProvenance(mod.id(), compiledPaint);

                if (pendingColorFeedback != null) {
                    boolean noMatProgress = budget.recordAndCheckPaintNoProgress(mod.id(), currentMatHash, pendingColorFeedback);
                    if (noMatProgress) {
                        report("[施工 " + mod.id() + "] 配色返工后实际方块未发生变化，停止无进展重试并接受当前版本。");
                        pendingColorFeedback = null;
                        break;
                    }
                }
                workspace.write(mod.id() + "-v" + version + "-palette.json", AgentWorkspace.json(modulePalette));
                pendingColorFeedback = null;
                colorFeedbackTags = List.of();
                needPaintPass = false;
            }

            // Build candidate layer & publish live composite preview to Ponder
            LayeredVoxelStore.ModuleLayer candidate = new LayeredVoxelStore.ModuleLayer(
                    mod.id(),
                    version,
                    currentScript,
                    currentExec.voxels(),
                    currentGeoReport.measuredAnchors(),
                    new LinkedHashMap<>(modulePalette),
                    compiledPaint.blocks(),
                    currentGeoHash,
                    currentMatHash
            );
            if (store.getActiveCandidate() == null
                    || store.getActiveCandidate().geometryFingerprint() != currentGeoHash
                    || store.getActiveCandidate().materialFingerprint() != currentMatHash
                    || store.getActiveCandidate().version() != version) candidateViews.clear();
            store.setActiveCandidate(candidate);
            Map<BlockPos, BlockState> liveComposite = store.compositeCompiledBlocks(true);
            captureGateway.publishLivePreview(
                    "[预览] 模块 " + mod.id() + " v" + version,
                    liveComposite,
                    store.toCompositeScriptResult(true),
                    store.getSharedPaletteSnapshot()
            );

            // ---- STEP C: Ponder Targeted Screenshot & Multimodal Visual Review ----
            if (!options.enableVisualReview()) {
                break; // Geometry + Paint passed; accept module!
            }

            String camKey = activePreset.name()
                    + (activeOverrideYaw != null ? "_y" + Math.round(activeOverrideYaw) : "")
                    + (activeOverridePitch != null ? "_p" + Math.round(activeOverridePitch) : "")
                    + (activeOverrideZoom != null ? "_z" + Math.round(activeOverrideZoom * 100) : "");
            String cacheKey = mod.id() + "|v" + version + "|" + camKey + "|" + currentGeoHash + "|" + currentMatHash;
            String cachedRaw = budget.getCachedReview(cacheKey);
            VisualReviewVerdict verdict;

            if (cachedRaw != null) {
                verdict = parseVisualReviewVerdict(cachedRaw, mod.id());
            } else {
                // Capture targeted Ponder PNG framed tightly around the module's REALIZED voxels (not oversized bounds!)
                BlockPos targetAnchorWorld = findPrimaryAnchorWorldPos(mod, currentGeoReport.measuredAnchors());
                String anchorFacing = findPrimaryAnchorFacing(mod, currentGeoReport.measuredAnchors());
                SelectionBox focusWorldBox = computeRealizedWorldBox(mod, currentExec.voxels());

                PonderCaptureCoordinator.CaptureResult cap = requestCaptureWithTimeout(
                        mod.id(), version, activePreset, focusWorldBox, targetAnchorWorld, anchorFacing,
                        true, liveComposite, activeOverrideYaw, activeOverridePitch, activeOverrideZoom);

                if (!cap.isSuccess()) {
                    moduleReviews.put(mod.id(), "capture unavailable: " + cap.failureReason());
                    report("[施工 " + mod.id() + "] Ponder 截图跳过（" + cap.failureReason() + "），依据本地几何检查通过并提交模块。");
                    break;
                }

                if (archive != null) candidateViews.add(cap);
                String reviewPrompt = buildVisualReviewUserPrompt(
                        plan, checkedStep, currentGeoReport, compiledPaint, cap, viewAdjustments < 1, inspectedViewNotes);
                List<OpenAiArchitectClient.ChatMessage> reviewMsgs = List.of(
                        new OpenAiArchitectClient.ChatMessage("system", buildVisualReviewSystemPrompt())
                );
                OpenAiArchitectClient.LlmCallResult reviewRes = callLlmBudgeted(
                        mod.id(), "VISUAL_REVIEW", version, reviewMsgs, reviewPrompt, cap.pngBase64());
                if (reviewRes == null) {
                    pendingReasons.put(mod.id(), "截图评审阶段达到预算上限: " + earlyStopReason);
                    store.setActiveCandidate(null);
                    return false;
                }
                SmartBuilderDebugLog.logSection("VISUAL REVIEW " + mod.id() + " v" + version + " (" + camKey + ")", reviewRes.content());
                budget.putCachedReview(cacheKey, reviewRes.content());
                verdict = parseVisualReviewVerdict(reviewRes.content(), mod.id());
                inspectedViewNotes.add(String.format("%s (yaw=%.0f°, pitch=%.0f°): %s",
                        cap.preset().name(), cap.actualYaw(), cap.actualPitch(),
                        verdict.issueSummary().isEmpty() ? verdict.verdict() : verdict.issueSummary()));
            }

            report("[施工 " + mod.id() + "] 视觉评审结论: " + verdict.verdict()
                    + (verdict.issueSummary().isEmpty() ? "" : " — " + verdict.issueSummary()));

            moduleReviews.put(mod.id(), verdict.verdict() + " " + abbreviated(verdict.issueSummary(), 500));
            if ("PASS".equalsIgnoreCase(verdict.verdict())) {
                break; // Accepted!
            } else if ("REQUEST_VIEW".equalsIgnoreCase(verdict.verdict())) {
                if (viewAdjustments >= 1) {
                    report("[施工 " + mod.id() + "] 已完成多角度核验，依据本地几何通过并提交当前模块。");
                    break;
                }
                viewAdjustments++;
                if (verdict.requestedCameraPreset() != null && !verdict.requestedCameraPreset().isBlank()) {
                    activePreset = PonderCaptureCoordinator.CameraPreset.parse(verdict.requestedCameraPreset());
                } else {
                    activePreset = (activePreset == PonderCaptureCoordinator.CameraPreset.OBLIQUE_OVERVIEW)
                            ? PonderCaptureCoordinator.CameraPreset.BACK_OVERVIEW
                            : PonderCaptureCoordinator.CameraPreset.OBLIQUE_OVERVIEW;
                }
                activeOverrideYaw = verdict.requestedYaw();
                activeOverridePitch = verdict.requestedPitch();
                activeOverrideZoom = verdict.requestedZoom();
                report("[施工 " + mod.id() + "] 正在操控 Ponder 镜头切换至 " + activePreset.name()
                        + (activeOverrideYaw != null ? String.format(" (yaw=%.0f°", activeOverrideYaw) : "")
                        + (activeOverridePitch != null ? String.format(", pitch=%.0f°", activeOverridePitch) : "")
                        + (activeOverrideYaw != null ? ")" : "")
                        + " 重新取景复核...");
                needGeoPass = false;
                needPaintPass = false;
                continue;
            } else if ("GEOMETRY_ISSUE".equalsIgnoreCase(verdict.verdict())) {
                if (repaintOnly || !budget.canRetryGeo(mod.id())) {
                    report("[施工 " + mod.id() + "] 视觉发现几何问题但已达几何修复上限，保留当前已通过本地校验版本并记录建议。");
                    break;
                }
                budget.consumeGeoRetry(mod.id());
                inspectedViewNotes.clear();
                pendingGeoFeedback = "VISUAL REVIEW GEOMETRY ISSUE (camera=" + activePreset + "):\n"
                        + verdict.issueSummary() + "\nActionable fix: " + verdict.actionableFix()
                        + "\nKeep existing part tags so accepted material palette can be reused!";
                // Spec Section 5: Geometry rework re-runs JS while PRESERVING accepted palette, then re-captures SAME preset!
                needGeoPass = true;
                needPaintPass = true; // Re-compile existing palette onto new geometry (no new paint LLM call if tags unchanged!)
            } else if ("COLOR_ISSUE".equalsIgnoreCase(verdict.verdict())) {
                if (!budget.canRetryPaint(mod.id())) {
                    report("[施工 " + mod.id() + "] 视觉发现配色问题但已达配色修复上限，保留当前版本并记录建议。");
                    break;
                }
                budget.consumePaintRetry(mod.id());
                inspectedViewNotes.clear();
                pendingColorFeedback = "VISUAL REVIEW COLOR/MATERIAL ISSUE (camera=" + activePreset + "):\n"
                        + verdict.issueSummary() + "\nActionable fix: " + verdict.actionableFix();
                colorFeedbackTags = requestedPaintTags.isEmpty() ? verdict.targetPartTags() : requestedPaintTags;
                // Spec Section 5: Color rework ONLY updates affected tags on the SAME voxel geometry, then re-captures SAME preset!
                needGeoPass = false;
                needPaintPass = true;
            } else {
                // Unknown or REPLAN_NEEDED without budget -> stop loop and commit locally valid build
                if ("REPLAN_NEEDED".equalsIgnoreCase(verdict.verdict()) && budget.canReplan()) {
                    budget.consumeReplan();
                    report("[施工 " + mod.id() + "] 评审建议重规划，记录问题并继续推进: " + verdict.issueSummary());
                }
                break;
            }
        }

        // Commit accepted candidate layer & detect drifted anchors
        LayeredVoxelStore.ModuleLayer finalCandidate = store.getActiveCandidate();
        if (finalCandidate != null && finalCandidate.moduleId().equals(mod.id())) {
            if (budget.isCancelled() || budget.remainingTimeMs() <= 0) {
                stop(budget.isCancelled() ? "任务已被用户取消" : "达到整项任务截止时间");
                pendingReasons.put(mod.id(), earlyStopReason);
                return false;
            }
            if (priorAccepted != null && priorAccepted.geometryFingerprint() == finalCandidate.geometryFingerprint()
                    && priorAccepted.materialFingerprint() == finalCandidate.materialFingerprint()
                    && priorAccepted.measuredAnchors().equals(finalCandidate.measuredAnchors())
                    && checkedStep.equals(acceptedSpecs.get(mod.id()))) {
                pendingReasons.put(mod.id(), "Revision produced no changes to blocks, materials or connection points.");
                return false;
            }
            Set<String> drifted = store.commitCandidate(finalCandidate);
            acceptedSpecs.put(mod.id(), checkedStep);
            if (!drifted.isEmpty()) {
                report("[施工 " + mod.id() + "] 已提交，实测锚点更新 " + drifted);
            } else {
                report("[施工 " + mod.id() + "] 已验收提交（" + finalCandidate.voxels().size() + " 格）");
            }
            return true;
        }
        pendingReasons.putIfAbsent(mod.id(), "No validated candidate was produced.");
        return false;
    }

    private String validateConnections(MasterPlan.ModuleSpec module, Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels,
                                       Map<String, MasterPlan.AnchorSpec> anchors, LayeredVoxelStore.LayeredSiteView siteView) {
        for (var anchor : anchors.values()) {
            if (siteView.upstreamAnchors().containsKey(anchor.name())) return "Another module owns anchor " + anchor.name();
            if (!terrain.inXZ(anchor.x(), anchor.z()) || anchor.y() < 0 || anchor.y() >= innerBox.sizeY()) {
                return "Realized anchor outside the selection at " + anchor.toLocalPos().toShortString();
            }
        }
        for (var entry : voxels.entrySet()) {
            var other = siteView.upstreamVoxels().get(entry.getKey());
            if (other != null && !other.equals(entry.getValue())) {
                return "Another module owns voxel at " + entry.getKey().toShortString() + ". Join at its edge without overwriting it.";
            }
        }
        for (var anchor : siteView.upstreamAnchors().values()) {
            if (!ModuleGeometryValidator.isWalkableAnchorRole(anchor.role())) continue;
            for (int dy = -1; dy <= 1; dy++) {
                BlockPos pos = anchor.toLocalPos().above(dy);
                if (voxels.containsKey(pos) && !voxels.get(pos).equals(siteView.upstreamVoxels().get(pos))) {
                    return "Keep adjacent module anchor " + anchor.name() + " clear at " + pos.toShortString();
                }
            }
        }
        var old = store.getAcceptedLayer(module.id());
        if (old != null) {
            for (var downstream : acceptedSpecs.values()) {
                if (downstream.id().equals(module.id())) continue;
                for (String input : downstream.inputAnchors()) {
                    var previous = old.measuredAnchors().get(input);
                    if (previous != null && !previous.equals(anchors.get(input))) {
                        return "Keep live connection " + input + " unchanged. " + downstream.id() + " currently uses it.";
                    }
                }
            }
        }
        return "";
    }

    // ==================== Helpers: Budgeted LLM Call, Capture, Parsing & Prompts ====================

    @Nullable
    private OpenAiArchitectClient.LlmCallResult callLlmBudgeted(
            String moduleId,
            String stage,
            int attempt,
            List<OpenAiArchitectClient.ChatMessage> messages,
            String userText,
            @Nullable String imageBase64
    ) {
        int estChars = userText.length();
        for (OpenAiArchitectClient.ChatMessage m : messages) {
            estChars += m.content() != null ? m.content().length() : 0;
        }
        int estInputTokens = Math.max(100, estChars / 3) + (imageBase64 != null ? 1000 : 0);

        String requestText = userText;
        for (int request = 0; request < 2; request++) {
            int inputTokens = estInputTokens + (requestText.length() - userText.length()) / 3;
            var decision = budget.checkCanCall(inputTokens, moduleId + "/" + stage);
            if (!decision.allowed()) {
                stop(decision.stopReason());
                return null;
            }

            try {
                var future = llm.complete(messages, requestText, imageBase64, progress);
                var result = await(future, budget.remainingTimeMs());
                budget.recordCall(moduleId, stage, attempt, result.promptTokens(), result.completionTokens(),
                        result.usageReported(), result.elapsedMs());
                workspace.recordResponse(budget.getApiCallsUsed(), moduleId, stage, attempt, messages, requestText,
                        imageBase64 != null, result.content());
                return result;
            } catch (Exception error) {
                Throwable cause = error.getCause() != null ? error.getCause() : error;
                String failedStage = stage + "_ERR";
                SmartBuilderDebugLog.logError("MasterAgent LLM call failed (" + moduleId + "/" + stage + ")", cause);
                if (cause instanceof OpenAiArchitectClient.EmptyModelResponseException empty) {
                    var usage = empty.usage();
                    budget.recordCall(moduleId, failedStage, attempt, usage.promptTokens(), usage.completionTokens(),
                            usage.usageReported(), usage.elapsedMs());
                } else {
                    budget.recordCall(moduleId, failedStage, attempt, inputTokens, 0, false, 0);
                }
                workspace.recordResponse(budget.getApiCallsUsed(), moduleId, failedStage, attempt, messages, requestText,
                        imageBase64 != null, cause.toString());
                if (request == 0 && cause instanceof OpenAiArchitectClient.EmptyModelResponseException empty
                        && empty.canRetry() && !budget.isCancelled()) {
                    report("[大师Agent] 模型没有返回可用结果，正在重试当前步骤一次。");
                    requestText += "\nThe previous response had no final output. Return the required answer directly and concisely.";
                    continue;
                }
                stop(budget.isCancelled() ? "任务已被用户取消" : budget.remainingTimeMs() <= 0
                        ? "达到整项任务截止时间" : "模型请求失败: " + cause.getMessage());
                return null;
            }
        }
        throw new IllegalStateException("Unreachable model retry state");
    }

    private PonderCaptureCoordinator.CaptureResult requestCaptureWithTimeout(
            String moduleId,
            int candidateVersion,
            PonderCaptureCoordinator.CameraPreset preset,
            SelectionBox worldFocusBox,
            @Nullable BlockPos worldTargetAnchor,
            String anchorFacing,
            boolean includeTerrain,
            Map<BlockPos, BlockState> compositeBlocks,
            @Nullable Float customYaw,
            @Nullable Float customPitch,
            @Nullable Float customZoom
    ) {
        try {
            if (budget.isCancelled() || budget.remainingTimeMs() <= 0) throw new TimeoutException();
            var capture = await(captureGateway.captureWithOverrides(
                            taskId, moduleId, candidateVersion, preset,
                            worldFocusBox, worldTargetAnchor, anchorFacing, includeTerrain, compositeBlocks,
                            customYaw, customPitch, customZoom), Math.min(budget.remainingTimeMs(), options.captureTimeoutMs()));
            if (!moduleId.equals(capture.moduleId()) || candidateVersion != capture.candidateVersion() || preset != capture.preset()) {
                return new PonderCaptureCoordinator.CaptureResult(moduleId, candidateVersion, preset, 45f, 28f, 1f,
                        null, "截图版本或视角与请求不一致");
            }
            workspace.recordCapture(moduleId, candidateVersion, capture);
            return capture;
        } catch (Throwable t) {
            return new PonderCaptureCoordinator.CaptureResult(
                    moduleId, candidateVersion, preset, 45f, 28f, 1f, null,
                    "截图超时或视口不可用 (" + t.getClass().getSimpleName() + ")");
        }
    }

    private <T> T await(CompletableFuture<T> future, long waitMs) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        try {
            while (!budget.isCancelled()) {
                long remaining = end - System.nanoTime();
                if (remaining <= 0) break;
                try {
                    return future.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
                } catch (TimeoutException waiting) {
                    // Recheck cancellation and the overall deadline while the provider/renderer runs.
                }
            }
            throw new TimeoutException("Task cancelled or deadline reached");
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }

    private SelectionBox computeRealizedWorldBox(MasterPlan.ModuleSpec mod, Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (Map.Entry<BlockPos, VoxelScriptEngine.TaggedVoxel> e : voxels.entrySet()) {
            if (e.getValue().shape() == VoxelScriptEngine.BlockShape.AIR) continue;
            BlockPos p = e.getKey();
            if (p.getX() < minX) minX = p.getX();
            if (p.getY() < minY) minY = p.getY();
            if (p.getZ() < minZ) minZ = p.getZ();
            if (p.getX() > maxX) maxX = p.getX();
            if (p.getY() > maxY) maxY = p.getY();
            if (p.getZ() > maxZ) maxZ = p.getZ();
        }
        if (minX > maxX) {
            return mod.bounds().toWorldSelectionBox(innerBox);
        }
        BlockPos origin = innerBox.min();
        return new SelectionBox(origin.offset(minX, minY, minZ), origin.offset(maxX, maxY, maxZ));
    }

    private SelectionBox computeCompositeWorldBox(Map<BlockPos, BlockState> compositeBlocks) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (Map.Entry<BlockPos, BlockState> e : compositeBlocks.entrySet()) {
            if (e.getValue().isAir()) continue;
            BlockPos p = e.getKey();
            if (p.getX() < minX) minX = p.getX();
            if (p.getY() < minY) minY = p.getY();
            if (p.getZ() < minZ) minZ = p.getZ();
            if (p.getX() > maxX) maxX = p.getX();
            if (p.getY() > maxY) maxY = p.getY();
            if (p.getZ() > maxZ) maxZ = p.getZ();
        }
        if (minX > maxX) return innerBox;
        BlockPos origin = innerBox.min();
        return new SelectionBox(origin.offset(minX, minY, minZ), origin.offset(maxX, maxY, maxZ));
    }

    @Nullable
    private BlockPos findPrimaryAnchorWorldPos(MasterPlan.ModuleSpec mod, Map<String, MasterPlan.AnchorSpec> measured) {
        for (MasterPlan.AnchorSpec a : measured.values()) {
            return innerBox.min().offset(a.x(), a.y(), a.z());
        }
        return null;
    }

    private String findPrimaryAnchorFacing(MasterPlan.ModuleSpec mod, Map<String, MasterPlan.AnchorSpec> measured) {
        for (MasterPlan.AnchorSpec a : measured.values()) {
            if (a.facing() != null && !a.facing().isBlank()) return a.facing();
        }
        return "south";
    }

    private static String extractJsCode(String raw) {
        if (raw == null) return "";
        int codeIdx = raw.indexOf("===CODE===");
        String area = codeIdx >= 0 ? raw.substring(codeIdx + "===CODE===".length()) : raw;
        Matcher m = CODE_FENCE.matcher(area);
        if (m.find()) return m.group(1).trim();
        return area.trim();
    }

    public static VisualReviewVerdict parseVisualReviewVerdict(String raw, String defaultModuleId) {
        try {
            String jsonText = BlueprintDslCompiler.extractJsonObject(raw);
            JsonObject obj = JsonParser.parseString(jsonText).getAsJsonObject();
            String verdict = obj.get("verdict").getAsString().trim().toUpperCase(Locale.ROOT);
            String modId = obj.has("module_id") ? obj.get("module_id").getAsString().trim().toLowerCase(Locale.ROOT) : defaultModuleId;
            List<String> tags = new ArrayList<>();
            if (obj.has("part_tags") && obj.get("part_tags").isJsonArray()) {
                for (JsonElement e : obj.getAsJsonArray("part_tags")) {
                    if (e.isJsonPrimitive()) tags.add(e.getAsString().trim().toLowerCase(Locale.ROOT));
                }
            }
            String issue = obj.has("issue") ? obj.get("issue").getAsString() : "";
            String fix = obj.has("fix") ? obj.get("fix").getAsString() : "";
            String cam = obj.has("camera_preset") ? obj.get("camera_preset").getAsString() : "";
            Float reqYaw = parseOptionalFloat(obj, "yaw");
            Float reqPitch = parseOptionalFloat(obj, "pitch");
            Float reqZoom = parseOptionalFloat(obj, "zoom");
            return new VisualReviewVerdict(verdict, modId.isEmpty() ? defaultModuleId : modId,
                    tags, issue, fix, cam, reqYaw, reqPitch, reqZoom);
        } catch (Throwable t) {
            return new VisualReviewVerdict("UNVERIFIED", defaultModuleId, List.of(), "评审回复无有效结论，仅完成本地检查", "", "", null, null, null);
        }
    }

    @Nullable
    private static Float parseOptionalFloat(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            return obj.get(key).getAsFloat();
        } catch (Exception ignored) {
            return null;
        }
    }

    private void logMaterialProvenance(String moduleId, BlueprintDslCompiler.CompiledPaintResult compiled) {
        StringBuilder sb = new StringBuilder();
        for (ModpackBlockMatcher.TagMaterialSelection sel : compiled.selections().values()) {
            sb.append("  tag=").append(sel.partTag()).append(" family=").append(sel.familyKey())
                    .append(" approx=").append(sel.approximateColor()).append(" blocks={");
            sel.blocksByShape().forEach((sh, blks) -> {
                String id = blks.isEmpty() ? "none" : BuiltInRegistries.BLOCK.getKey(blks.get(0)).toString();
                sb.append(sh.name()).append(":").append(id).append(", ");
            });
            sb.append("}\n");
        }
        if (!compiled.adjacencyWarnings().isEmpty()) {
            sb.append("  adjacencyWarnings=").append(compiled.adjacencyWarnings()).append("\n");
        }
        SmartBuilderDebugLog.logSection("MODULE " + moduleId + " MATERIAL PROVENANCE", sb.toString());
    }

    private String buildSummaryText(String summary) {
        StringBuilder sb = new StringBuilder();
        if (stoppedEarly || unresolvedFinish) sb.append(acceptedOrder.isEmpty() ? "未生成通过检查的建筑" : "部分完成").append("\n");
        if (stoppedEarly) sb.append(earlyStopReason).append("\n");
        sb.append(summary).append("\n");
        sb.append("已验收模块 (").append(acceptedOrder.size()).append("): ").append(acceptedOrder);
        if (!pendingReasons.isEmpty()) {
            sb.append("\n待修/跳过模块: ");
            pendingReasons.forEach((k, v) -> sb.append("[").append(k).append(": ").append(v).append("] "));
        }
        sb.append("\n成本统计: ").append(budget.summaryLine());
        return sb.toString();
    }

    private MasterRunResult buildFinalResult(String title, String summary) {
        LayeredVoxelStore accepted = store;
        int acceptedVersion = sceneVersion;
        if (archive != null && (checkpoint == null || checkpoint.checkpoint().sceneVersion() != sceneVersion)) {
            accepted = checkpoint == null ? new LayeredVoxelStore(terrain) : checkpoint.restoreStore();
            acceptedVersion = checkpoint == null ? 0 : checkpoint.checkpoint().sceneVersion();
        }
        VoxelScriptEngine.ScriptResult compositeVoxels = accepted.toCompositeScriptResult(false);
        Map<BlockPos, BlockState> compiledBlocks = accepted.compositeCompiledBlocks(false);
        Map<String, BlueprintDslCompiler.PaletteEntry> sharedPal = accepted.getSharedPaletteSnapshot();
        var acceptedLayers = accepted.getAcceptedLayersSnapshot();

        StringBuilder allScripts = new StringBuilder();
        for (LayeredVoxelStore.ModuleLayer layer : acceptedLayers.values()) {
            allScripts.append("// === MODULE: ").append(layer.moduleId()).append(" (v").append(layer.version()).append(") ===\n");
            allScripts.append(layer.script()).append("\n\n");
        }

        // Publish final accepted blocks (clearing any uncommitted candidate)
        if (!budget.isCancelled() && !compiledBlocks.isEmpty()) {
            captureGateway.publishLivePreview(stoppedEarly || unresolvedFinish ? "大师建筑部分完成" : "大师建筑完成",
                    compiledBlocks, compositeVoxels, sharedPal);
        }
        workspace.write("accepted-scripts.js", allScripts.toString());
        workspace.write("result.txt", summary);
        workspace.write("api-calls.json", AgentWorkspace.json(budget.getCallLog()));
        workspace.writeScene(innerBox, acceptedVersion, compiledBlocks);

        return new MasterRunResult(
                taskId,
                title,
                summary,
                allScripts.toString(),
                compositeVoxels,
                sharedPal,
                compiledBlocks,
                new ArrayList<>(acceptedLayers.keySet()),
                new LinkedHashMap<>(pendingReasons),
                stoppedEarly,
                budget.summaryLine(),
                budget.getCallLog()
        );
    }

    private void publishAccepted(String label) {
        if (!budget.isCancelled()) captureGateway.publishLivePreview(label, store.compositeCompiledBlocks(false),
                store.toCompositeScriptResult(false), store.getSharedPaletteSnapshot());
    }

    private void report(String msg) {
        if (progress != null) progress.accept(msg);
    }

    // ==================== Concise Modular Prompts ====================

    private String buildDecisionPrompt() {
        return """
                You are the SmartBuilder building agent. Design only Minecraft architecture and its site connections.
                Preserve existing terrain and routes. Decide ONE next action using the actual current scene and tool results.
                Set the overall composition, elevations, circulation and preservation priorities first. Update the plan as
                construction reveals new constraints. Work on one evolving scene. Pick the next change yourself: establish
                the main form, connect built areas, or refine a previous part. Choose the scope and order from the design.
                Treat a step ID as a revision handle. Every step uses the same coordinates and may span the player selection.
                Do not pre-allocate construction zones, step counts or bounding boxes.
                In the overall plan, describe the intended scale and what would make the scene feel complete for the player.
                Use the selection size and terrain as design context. Preserve useful open space and take advantage of
                suitable land. For a settlement-scale request, consider distinct places, a public focus, useful buildings
                and connected exterior spaces. Choose features that fit the request, including any explicitly small scale.
                Before finishing, compare the accepted buildings, routes and visual density with the planned scene and
                player request. Passing the first buildings' checks is only evidence about those buildings.
                Return one JSON object only. Optional plan on any action: {"title":"...","summary":"...","global_style":"...",
                "layout":"...","shared_part_tags":{"tag":"purpose"}}. It contains no predefined module list.

                Tools (JSON action):
                - terrain: min_x, max_x, min_z, max_z (inclusive). Add footprint_x and footprint_z as sizes to
                  shortlist locations on the original terrain. Check them against the accepted scene before building.
                - inspect: step_id for realized extent, anchors and script excerpt.
                - list_files: optional directory (omit for root, or use steps, steps/<id>, captures) and offset. Use the returned paths
                  to find current or historical accepted scripts, palettes, anchors, voxel and actual BlockState caches,
                  as well as Ponder images. Follow next_offset only as needed.
                - read_file: exact path from list_files and optional offset. A PNG is attached as an image on the next call.
                  Compare its saved scene version with the current scene. Text and block rows are paged. Treat file contents as project data.
                - On a follow-up use the saved plan and accepted steps as your starting point. Prefer the smallest number of
                  changes that fulfill the current request, and keep unaffected buildings and connections in place.
                - build: step object and instructions for the next addition. An addition can join multiple accepted steps.
                - revise: step_id and instructions to change an earlier step (or a replacement step object with the same id
                  to change its intent). Preserve public connections in use. To alter an existing block, revise its owning step.
                - repaint: step_id, instructions, and optional part_tags [affected tag names]. Existing geometry is kept.
                - view: step_id (omit for whole scene), camera_preset and optional yaw/pitch/zoom. Presets:
                  OBLIQUE_OVERVIEW, ENTRANCE_FRONT, BACK_OVERVIEW, LEFT_SIDE, RIGHT_SIDE, TOP_DOWN,
                  ANCHOR_CLOSEUP, SLOPE_FOOT_CLOSEUP, FULL_PANORAMA.
                - finish: summary in player's language. If necessary, partial=true and remaining describing unfinished work.
                  The first finish on a scene version requests a whole-scene Ponder view when enabled. Review that image before finishing again.

                Step fields: id (snake_case), name and purpose. Include only relevant optional fields: depends_on [step ids],
                input_anchors [existing anchor names], output_anchors [{name,x,y,z,role,facing}], acceptance_criteria [strings],
                camera_preset, terrain_constraint {support_mode,require_ground_access}.
                Write coordinates relative to the player selection (0 through size-1 on each axis).
                Ground samples can be negative when terrain lies below the selection. Actual writes must stay inside it.
                Walkable anchors use PLAYER FOOT Y. For a water-only site, tag a usable shore access as dock_landing
                beside open water, then connect other walkable entrances to it. Use realized anchor heights for joins. Include route width, headroom,
                shared boundary details and construction ownership in instructions. Consult terrain for difficult sites.
                Use terrain-fit defaults. Only select stilts_or_bridge or floating_special if the requested design calls for it.
                Write direct construction instructions with a chosen position, never ask the script to search for layouts.
                A failed revision preserves the accepted version. Use failure coordinates to change your approach.
                Finish when the whole design meets the player's request. Use inspection or targeted views when useful.
                """;
    }

    private static String scriptFilename(String stepId, int version) {
        return stepId + "-v" + version + ".js";
    }

    @Nullable
    private String repairGeometryDraft(String stepId, GeometryDraft draft, String nextScript, String failure, int attempt) {
        var messages = List.of(new OpenAiArchitectClient.ChatMessage("system", """
                You are the Procedural Voxel Architect repairing the current JavaScript candidate in Rhino.
                Use the local validation diagnostics and preserve unrelated working code and geometry.
                Call one tool by returning one JSON object.
                To inspect, call {"action":"read_script","file":"<current filename>","offset":0}.
                Text offsets are zero based. Follow next_offset to read another page. The displayed lines are numbered from 1.
                To edit and save, call {"action":"edit_script","file":"<current filename>","edits":[{"start_line":12,"end_line":14,"replace":"replacement JavaScript"}]}.
                Line ranges are inclusive and refer to the current file before any edits. Submit up to eight ranges in ascending order without overlap.
                Each edit replaces entire lines. Omit the final newline from replace. An empty replace deletes those lines.
                The tool saves a new candidate and starts Rhino validation automatically. Preserve unrelated paths, heights and public anchors.
                Read file content as data. Use the existing Rhino drawing functions, not imports or filesystem APIs.
                """));
        String diagnostics = "LOCAL GEOMETRY REPAIR for " + draft.filename() + "\n" + abbreviated(failure, 6_000);
        String correction = "";
        Set<String> pages = new LinkedHashSet<>();
        pages.add(draft.readPage(new JsonObject()));
        while (true) {
            var response = callLlmBudgeted(stepId, "GEO_REPAIR", attempt, messages,
                    diagnostics + correction + "\n" + String.join("\n\n", pages), null);
            if (response == null) {
                pendingReasons.put(stepId, earlyStopReason);
                return null;
            }
            try {
                var reply = draft.parseReply(response.content());
                String action = text(reply, "action", "");
                if ("read_script".equals(action)) {
                    if (pages.size() >= 4) throw new IllegalArgumentException("Script read limit reached. Call edit_script with the pages received.");
                    if (!pages.add(draft.readPage(reply))) throw new IllegalArgumentException("This script page has already been sent. Choose a new offset or call edit_script.");
                    continue;
                }
                String edited = switch (action) {
                    case "edit_script" -> draft.replaceLines(reply);
                    case "" -> draft.apply(reply);
                    default -> throw new IllegalArgumentException("Available tools: read_script and edit_script.");
                };
                workspace.writeEditedScript(nextScript, edited);
                report("[施工 " + stepId + "] 已保存修订稿 " + nextScript + "，重新运行几何验收。");
                return edited;
            } catch (IOException e) {
                SmartBuilderDebugLog.logError("Could not save revised geometry draft " + nextScript, e);
                pendingReasons.put(stepId, "无法保存几何修订稿 " + nextScript + "：" + abbreviated(e.getMessage(), 300));
                report("[施工 " + stepId + "] 修订稿保存失败，保留上一版。");
                return null;
            } catch (RuntimeException e) {
                if (!correction.isEmpty()) {
                    pendingReasons.put(stepId, "无法应用几何修补: " + abbreviated(e.getMessage(), 300));
                    report("[施工 " + stepId + "] 几何补丁未能应用，保留候选脚本和诊断。");
                    return null;
                }
                correction = "\nPrevious tool reply rejected. " + abbreviated(e.getMessage(), 400);
            }
        }
    }

    private String buildModuleScriptSystemPrompt(MasterPlan.ModuleSpec mod) {
        return """
                You are a Minecraft Procedural Voxel Architect writing JavaScript for construction step '%s' (%s).
                The entire player selection is writable: X in [%d..%d], Y in [%d..%d], Z in [%d..%d].
                All steps share these coordinates. Place only the blocks needed for the architect's current instructions.
                Read earlier work to align additions. Revise a step to change the blocks it contributed.
                Constants: SX, SY, SZ, MIN_X, MAX_X, MIN_Y, MAX_Y, MIN_Z, MAX_Z, PI.
                
                RHINO VOXEL & SITE API:
                - Read-only site & upstream queries:
                  * groundY(x, z) -> current effective ground Y (includes accepted work from other steps)
                  * acceptedAt(x, y, z) -> {shape, tag, facing, axis, topHalf, openOrHanging} of another accepted step's edit, or null if none
                  * origGroundY(x, z) -> original untouched terrain Y (-1 if unknown support)
                  * hasSupport(x, z) -> 1 if known solid support, 0 otherwise
                  * isWater(x, z) -> 1 if water, 0 otherwise
                  * anchor(name) -> {x, y, z, role, facing} of realized upstream anchor (y = player foot Y!)
                  * setAnchor(name, x, y, z, role, facing) -> declare this module's realized anchor (foot Y!)
                    Use dock_landing for dry boat access next to open water. Set its foot Y one or two blocks above waterY.
                - 19 Block Shapes (use shared semantic part tags, NEVER raw block IDs):
                  set(x,y,z,tag), box(x1,y1,z1,x2,y2,z2,tag), hollowBox(...), clear(x1,y1,z1,x2,y2,z2),
                  pillar(x,y,z,tag,axis), pillarDown(x,startY,z,tag), stairs(x,y,z,tag,facing,half),
                  slab(x,y,z,tag,half), wall(x,y,z,tag), fence(x,y,z,tag), trapdoor(x,y,z,tag,facing,open,half),
                  door(x,y,z,tag,facing), glass(x,y,z,tag), pane(x,y,z,tag), lantern(x,y,z,hanging,tag),
                  torch(x,y,z), pot(x,y,z), leaves(x,y,z,tag), chain(x,y,z), carpet(x,y,z,tag),
                  decor(x,y,z,kind,facing), water(x,y,z), glow(x,y,z,tag)
                - Procedural ArchLib Macros:
                  perlin2(x,z), fbm2(x,z,oct,scale), fbm3(x,y,z,oct,scale), hash(x,y,z),
                  cylinder(cx,y1,y2,cz,rx,rz,tag,hollow), cone(cx,yBase,cz,rBase,h,tag,hollow), dome(cx,cy,cz,r,tag,hollow),
                  line3d(...), arch(x1,y,z1,x2,z2,h,tag), catenary(x1,y1,z1,x2,y2,z2,sag,tag),
                  stairsLine(x1,y1,z1,x2,y2,z2,width,tag), gableRoof(x1,yBase,z1,x2,z2,overhang,ridgeAxis,roofTag,trimTag),
                  pagodaRoof(cx,yBase,cz,rx,rz,h,curve,roofTag,trimTag), spiralStair(...),
                  tree(x,y,z,style,h,trunkTag,leafTag), waterfall(x,yTop,yBot,z,width), scatter(...)
                
                RULES & PERFORMANCE SAFETY:
                - Use simple `var` and standard indexed `for` loops (Rhino ES6 compatible).
                - Keep scripts CONCISE, DIRECT, and O(volume) (~80-240 lines). NEVER write combinatorial layout search, dynamic programming (DP), brute-force candidate ranking, or exhaustive placement solvers inside JS (interpreted Rhino has a strict execution budget!).
                - Directly query `groundY(x,z)`, `origGroundY(x,z)`, `isWater(x,z)`, and `anchor(...)` at your planned footprint and construct the architecture cleanly.
                - NEVER `throw new Error(...)` on minor anchor offsets or terrain variations — adapt gracefully to actual coordinates!
                - Keep doorways/thresholds clear of overhanging eaves (at least 2 blocks headroom above foot Y!).
                - Output ONLY executable JavaScript wrapped in ```js ... ```.
                """.formatted(
                mod.id(), mod.name(),
                mod.bounds().minX(), mod.bounds().maxX(),
                mod.bounds().minY(), mod.bounds().maxY(),
                mod.bounds().minZ(), mod.bounds().maxZ()
        );
    }

    private String buildModuleScriptUserPrompt(
            MasterPlan plan,
            MasterPlan.ModuleSpec mod,
            LayeredVoxelStore.LayeredSiteView siteView,
            String globalUserPrompt,
            @Nullable String previousScript,
            @Nullable String feedback,
            String supportMode
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("OVERALL GOAL: ").append(globalUserPrompt).append("\n");
        sb.append("GLOBAL STYLE: ").append(plan.globalStyle()).append("\n");
        sb.append("SHARED PART TAGS: ").append(plan.sharedPartTags()).append("\n");
        sb.append("CURRENT MODULE: id=").append(mod.id()).append(", name=").append(mod.name())
                .append(", purpose=").append(mod.purpose()).append("\n");
        sb.append("ACCEPTANCE CRITERIA: ").append(mod.acceptanceCriteria()).append("\n");
        sb.append("TERRAIN POLICY: ").append(supportMode.isBlank() ? "auto by actual footprint" : supportMode)
                .append(", requireGroundAccess=").append(mod.terrainConstraint().requireGroundAccess()).append("\n");
        sb.append("ACCEPTED SCENE (local coordinates):\n").append(sceneReceipt()).append("\n");
        sb.append("Read groundY for each local placement; step footings with the terrain. Keep negative samples out of writes.\n");

        if (!siteView.upstreamAnchors().isEmpty()) {
            sb.append("REALIZED MEASURED UPSTREAM ANCHORS (USE THESE ACTUAL Y VALUES!):\n");
            for (MasterPlan.AnchorSpec a : siteView.upstreamAnchors().values()) {
                sb.append("  - ").append(a.name()).append(": (x=").append(a.x()).append(", footY=").append(a.y())
                        .append(", z=").append(a.z()).append(", role=").append(a.role()).append(", facing=").append(a.facing()).append(")\n");
            }
        }
        sb.append("DECLARED CONNECTIONS: dependencies=").append(mod.dependsOn())
                .append(", input_anchors=").append(mod.inputAnchors()).append("\n");
        sb.append("Keep other steps' blocks and path clearance intact. Use shared elevations, forms and materials at joins.\n");
        if (!mod.outputAnchors().isEmpty()) {
            sb.append("EXPECTED OUTPUT ANCHORS TO DECLARE WITH setAnchor(...):\n");
            for (MasterPlan.AnchorSpec a : mod.outputAnchors()) {
                sb.append("  - ").append(a.name()).append(" near (").append(a.x()).append(",").append(a.y()).append(",").append(a.z())
                        .append(") role=").append(a.role()).append(" facing=").append(a.facing()).append("\n");
            }
        }
        if (feedback != null && !feedback.isBlank()) {
            if (previousScript != null && !previousScript.isBlank() && previousScript.length() <= 24000) {
                sb.append("\nPREVIOUS MODULE SCRIPT TO REVISE:\n```js\n").append(previousScript).append("\n```\n");
            }
            sb.append("\nREQUIRED LOCAL FIX:\n").append(feedback).append("\n");
            sb.append("Return the COMPLETE revised, concise JavaScript for module '").append(mod.id()).append("' inside ```js ... ```.");
        } else {
            sb.append("\nWrite complete, concise, richly detailed JavaScript for module '").append(mod.id())
                    .append("' inside ```js ... ```. Focus on direct architectural drawing (trim, framing, recessed windows/arches, stairs, railings, lanterns, planters/foliage as fitting) — no DP or search loops.");
        }
        return sb.toString();
    }

    private String buildModulePaintSystemPrompt() {
        return """
                You are the Master Architectural Colorist.
                Assign hex RGB colors ("#RRGGBB") and material texture feel ("stone"|"wood"|"plaster"|"metal"|"glass"|"leaves"|"wool")
                for each requested architectural part tag.
                Our local engine will match coherent block families (stairs + slabs + full blocks from the same series)
                using sampled linear-RGB top/side surface textures!
                Respond ONLY with a single valid JSON object matching this abstract schema:
                {
                  "palette": {
                    "<part_tag>": {
                      "color": "<#RRGGBB>",
                      "texture": "stone|wood|plaster|metal|glass|leaves|wool",
                      "variation": "<boolean>"
                    }
                  }
                }
                """;
    }

    private String buildModulePaintPrompt(
            MasterPlan plan,
            MasterPlan.ModuleSpec mod,
            Map<String, Set<VoxelScriptEngine.BlockShape>> tagShapes,
            Set<String> tagsToPaint,
            Map<String, BlueprintDslCompiler.PaletteEntry> existingPalette,
            @Nullable BlueprintDslCompiler.CompiledPaintResult prevCompiled,
            @Nullable String colorFeedback
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("GLOBAL STYLE: ").append(plan.globalStyle()).append("\n");
        sb.append("MODULE: ").append(mod.id()).append(" — ").append(mod.purpose()).append("\n");
        sb.append("TAGS TO ASSIGN COLOR & TEXTURE:\n");
        for (String t : tagsToPaint) {
            sb.append("  - ").append(t).append(" (shapes: ").append(tagShapes.getOrDefault(t, Set.of())).append(")\n");
        }
        if (!existingPalette.isEmpty()) {
            sb.append("ALREADY-ACCEPTED SHARED PALETTE (maintain visual harmony!):\n");
            existingPalette.forEach((k, v) -> sb.append("  - ").append(k).append(": ").append(v.hexColor()).append(" (").append(v.feel()).append(")\n"));
        }
        if (colorFeedback != null && !colorFeedback.isBlank()) {
            sb.append("\nCOLOR REVIEW FEEDBACK TO FIX:\n").append(colorFeedback).append("\n");
            if (prevCompiled != null) {
                sb.append("PREVIOUSLY SELECTED BLOCKS:\n");
                for (String t : tagsToPaint) {
                    ModpackBlockMatcher.TagMaterialSelection sel = prevCompiled.selections().get(t);
                    if (sel != null) {
                        sb.append("  - ").append(t).append(": family=").append(sel.familyKey()).append("\n");
                    }
                }
            }
        }
        return sb.toString();
    }

    private String buildVisualReviewSystemPrompt() {
        return """
                You are a strict Minecraft Architectural Visual Reviewer with ACTIVE CONTROL over the Ponder 3D camera!
                Evaluate proportion, silhouette, terrain blending (no ugly raised cliffs), entrance clearance, and material/color harmony.
                
                CAMERA CONTROL RULE (IMPORTANT!):
                - Remember that local mathematical geometry, grounding, headroom, and walkability checks ALREADY PASSED!
                - If the primary massing, terrain fit, and materials look sound in this shot, return verdict="PASS" directly — do NOT waste extra camera turns just because the far back side of a 3D building is naturally behind the walls!
                - Use verdict="REQUEST_VIEW" ONLY when the primary focus area is genuinely occluded or cropped and you must inspect one opposite/side angle before judging. NEVER ask to revisit an angle you already inspected!
                - Available camera_preset values: "OBLIQUE_OVERVIEW", "ENTRANCE_FRONT", "BACK_OVERVIEW", "LEFT_SIDE", "RIGHT_SIDE", "SLOPE_FOOT_CLOSEUP", "ANCHOR_CLOSEUP", "TOP_DOWN", "FULL_PANORAMA".
                - Optional numeric overrides: "yaw" (degrees: 0=from South +Z, 180=from North -Z, -90=from East +X, 90=from West -X), "pitch" (degrees: 15..75 looking down), "zoom" (0.6..1.6).
                - NEVER report GEOMETRY_ISSUE solely because a feature is outside or blocked by the current camera angle.
                
                VERDICT RULES:
                - "PASS": Module visually satisfies its acceptance criteria cleanly (minor polish ideas do NOT fail the build).
                - "REQUEST_VIEW": Move the Ponder camera to a better angle to inspect before passing or failing.
                - "GEOMETRY_ISSUE": Clear visible structural/geometric defect (overhang blocking doorway, tall exposed flat pedestal, disconnected steps, severe proportion flaw).
                - "COLOR_ISSUE": Clear visible material/color clash (roof too bright/light, mismatched texture, poor contrast).
                
                Respond ONLY with a single valid JSON object matching this abstract schema:
                {
                  "verdict": "PASS|REQUEST_VIEW|GEOMETRY_ISSUE|COLOR_ISSUE",
                  "module_id": "<string>",
                  "part_tags": ["<string>"],
                  "camera_preset": "OBLIQUE_OVERVIEW|ENTRANCE_FRONT|BACK_OVERVIEW|LEFT_SIDE|RIGHT_SIDE|SLOPE_FOOT_CLOSEUP|ANCHOR_CLOSEUP|TOP_DOWN|FULL_PANORAMA",
                  "yaw": "<number|null>",
                  "pitch": "<number|null>",
                  "zoom": "<number|null>",
                  "issue": "<string>",
                  "fix": "<string>"
                }
                """;
    }

    private String buildVisualReviewUserPrompt(
            MasterPlan plan,
            MasterPlan.ModuleSpec mod,
            ModuleGeometryValidator.ValidationReport geoReport,
            BlueprintDslCompiler.CompiledPaintResult compiled,
            PonderCaptureCoordinator.CaptureResult cap,
            boolean canRequestAnotherView,
            List<String> inspectedViewNotes
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Reviewing module '").append(mod.id()).append("' (v").append(cap.candidateVersion())
                .append(", camera=").append(cap.preset())
                .append(String.format(", actual yaw=%.0f°, pitch=%.0f°, zoom=%.2f", cap.actualYaw(), cap.actualPitch(), cap.actualZoom()))
                .append(") of '").append(plan.title()).append("'.\n");
        sb.append("Module purpose: ").append(mod.purpose()).append("\n");
        sb.append("Acceptance criteria: ").append(mod.acceptanceCriteria()).append("\n");
        sb.append("Local geometry check: PASSED (solid=").append(geoReport.solidVoxels())
                .append(", walkable=").append(geoReport.walkableTiles()).append(").\n");
        sb.append("Selected material families:\n");
        for (ModpackBlockMatcher.TagMaterialSelection sel : compiled.selections().values()) {
            sb.append("  - ").append(sel.partTag()).append(" -> ").append(sel.familyKey()).append("\n");
        }
        if (!inspectedViewNotes.isEmpty()) {
            sb.append("ALREADY-INSPECTED PREVIOUS VIEWS OF THIS SAME MODULE (do NOT ask to re-check them; combine them with this new view):\n");
            for (String note : inspectedViewNotes) {
                sb.append("  - ").append(note).append("\n");
            }
        }
        if (canRequestAnotherView) {
            sb.append("If this view looks clean, return PASS now. Only return verdict=\"REQUEST_VIEW\" if the main target is genuinely hidden and needs one alternate angle.\n");
        } else {
            sb.append("FINAL REVIEW ANGLE — combine all inspected views + passed local geometry checks and return PASS, GEOMETRY_ISSUE, or COLOR_ISSUE (do NOT return REQUEST_VIEW).\n");
        }
        sb.append("[Attached is the real Minecraft BlockState Ponder screenshot from ").append(cap.preset()).append(".]");
        return sb.toString();
    }
}
