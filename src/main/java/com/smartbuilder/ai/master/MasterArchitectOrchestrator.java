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
import com.smartbuilder.ai.mcp.McpJson;
import com.smartbuilder.ai.mcp.SiteMapRenderer;
import com.smartbuilder.ai.mcp.SpatialAudit;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Executes one architectural decision at a time against the current accepted scene. */
public final class MasterArchitectOrchestrator {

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
            @Nullable Path workRoot,
            Supplier<Set<Block>> acquiredBlocks
    ) {
        public Options(AgentBudgetTracker.Config budgetConfig, ModpackBlockMatcher.Scope paletteScope,
                       boolean enableVisualReview, long captureTimeoutMs, @Nullable Player player, @Nullable Path workRoot) {
            this(budgetConfig, paletteScope, enableVisualReview, captureTimeoutMs, player, workRoot, Set::of);
        }

        public Options(AgentBudgetTracker.Config budgetConfig, ModpackBlockMatcher.Scope paletteScope,
                       boolean enableVisualReview, long captureTimeoutMs, @Nullable Player player) {
            this(budgetConfig, paletteScope, enableVisualReview, captureTimeoutMs, player, null);
        }
    }

    public record CameraFocus(BlockPos localCenter, int radius) {}

    public record ToolStepResult(
            boolean ok,
            boolean finished,
            String receipt,
            String playerStatus,
            @Nullable String imageBase64,
            int sceneVersion,
            List<String> acceptedSteps,
            int totalBlocks,
            String title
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
    @Nullable private final WorldReference world;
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
    private final String turnId = UUID.randomUUID().toString();
    @Nullable private final MasterProjectArchive.Checkpoint turnStart;
    @Nullable private volatile MasterProjectArchive.Snapshot checkpoint;
    private final String projectId;
    private String originalBrief;
    private MasterPlan currentPlan;
    private final Map<String, MasterProjectArchive.LayerRef> activeLayerFiles = new LinkedHashMap<>();
    private final LinkedHashMap<String, MasterProjectArchive.Draft> drafts = new LinkedHashMap<>();
    private final Map<String, MasterProjectArchive.DraftRef> draftFiles = new LinkedHashMap<>();
    private final List<MasterProjectArchive.LayerRef> layerFiles = new ArrayList<>();
    private final List<MasterProjectArchive.Shot> shots = new ArrayList<>();
    private final List<MasterProjectArchive.Turn> priorTurns = new ArrayList<>();
    private String currentRequest;
    private final int startingVersion;
    private final int startingLayerVersion;
    private int sceneVersion;
    private String layoutNotes = "";
    private boolean unresolvedFinish;
    @Nullable private String nextImage;
    @Nullable private String referenceImage;
    private boolean nextOverview;
    private final ArchitectWorkshop workshop = new ArchitectWorkshop();
    private final DirectorMemory memory = new DirectorMemory();
    private final List<String> acceptedOrder = new ArrayList<>();
    private final Map<String, String> pendingReasons = new LinkedHashMap<>();
    private final List<OpenAiArchitectClient.ChatMessage> restoredConversation = new ArrayList<>();
    private String restoredSystemPromptHash = "";
    private String activeSystemPromptHash = "";
    private int lastReportedPlanVersion = -1;
    private int lastReportedSceneVersion = -1;
    private String lastReportedLibrariesSignature = "";
    private int interactiveTurn = 0;
    private int mcpShotSeq = 0;
    private boolean bypassViewDedup = false;
    private String cachedSiteSummary = "";
    private boolean interactiveInitialized = false;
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
        this(innerBox, terrain, llm, captureGateway, options, progress, archive, prior, projectId, null);
    }

    public MasterArchitectOrchestrator(
            SelectionBox innerBox, TerrainSnapshot terrain, LlmGateway llm,
            PonderCaptureCoordinator.CaptureGateway captureGateway, Options options, @Nullable Consumer<String> progress,
            @Nullable MasterProjectArchive archive, @Nullable MasterProjectArchive.Snapshot prior, String projectId,
            @Nullable WorldReference world
    ) {
        this.world = world;
        this.taskId = "ma-" + UUID.randomUUID().toString().substring(0, 8);
        this.innerBox = innerBox;
        this.terrain = terrain;
        this.llm = llm;
        this.captureGateway = captureGateway;
        this.options = options;
        this.budget = new AgentBudgetTracker(this.taskId, options.budgetConfig());
        this.archive = archive;
        this.checkpoint = prior;
        this.turnStart = prior == null ? null : prior.checkpoint();
        this.projectId = prior == null ? projectId : prior.projectId();
        this.store = prior == null ? new LayeredVoxelStore(terrain) : prior.restoreStore(terrain);
        this.currentPlan = new MasterPlan(0, "大师建筑", "", "", Map.of(), List.of());
        if (prior != null) {
            var saved = prior.manifest();
            workshop.libraries.putAll(saved.libraries());
            workshop.imports.putAll(saved.imports());
            workshop.bindings.putAll(saved.bindings());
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
            prior.drafts().forEach(draft -> drafts.put(draft.layer().moduleId(), draft));
            saved.drafts().forEach(ref -> draftFiles.put(ref.layer().stepId(), ref));
            layerFiles.addAll(saved.layerHistory());
            shots.addAll(saved.shots());
            priorTurns.addAll(saved.turns());
            restoredConversation.addAll(saved.conversation());
            restoredSystemPromptHash = saved.systemPromptHash();
        }
        this.startingVersion = sceneVersion;
        this.startingLayerVersion = prior == null ? 0 : prior.manifest().layerHistory().stream()
                .mapToInt(MasterProjectArchive.LayerRef::version).max().orElse(0);
        this.progress = progress;
        this.workspace = new AgentWorkspace(options.workRoot(), taskId);
    }

    public String taskId() { return taskId; }
    public String projectId() { return projectId; }
    public SelectionBox innerBox() { return innerBox; }
    public TerrainSnapshot terrain() { return terrain; }
    @Nullable public WorldReference worldReference() { return world; }
    @Nullable public Path workspaceDirectory() { return workspace.directory(); }
    public int sceneVersion() { return sceneVersion; }
    public List<String> acceptedSteps() { return List.copyOf(acceptedOrder); }
    public String title() { return currentPlan.title(); }
    public boolean hasWorldReference() { return world != null; }
    public boolean hasReferenceImage() { return referenceImage != null; }
    public String currentRequest() { return currentRequest == null ? "" : currentRequest; }
    @Nullable public MasterProjectArchive.Snapshot checkpoint() { return checkpoint; }
    public AgentBudgetTracker budget() { return budget; }
    public LayeredVoxelStore store() { return store; }

    public synchronized void initializeInteractiveSession(@Nullable String initialRequest, @Nullable String initialScreenshotBase64) {
        if (initialRequest != null && !initialRequest.isBlank()) {
            currentRequest = initialRequest.trim();
            if (originalBrief == null || originalBrief.isBlank()) originalBrief = currentRequest;
            workspace.write("request.txt", currentRequest);
        } else if (currentRequest == null || currentRequest.isBlank()) {
            currentRequest = originalBrief == null || originalBrief.isBlank()
                    ? "Interactive local Agent session" : originalBrief;
        }
        if (originalBrief == null || originalBrief.isBlank()) {
            originalBrief = currentRequest;
        }
        if (initialScreenshotBase64 != null && !initialScreenshotBase64.isBlank()) {
            referenceImage = initialScreenshotBase64;
        }
        cachedSiteSummary = terrain.summarizeRegionJson(0, 0, innerBox.sizeX() - 1, innerBox.sizeZ() - 1, 10)
                + (world != null ? world.summary() : "");
        interactiveInitialized = true;
    }

    public synchronized void updateInteractiveRequest(String request, @Nullable String screenshotBase64) {
        if (request != null && !request.isBlank()) {
            currentRequest = request.trim();
            if (originalBrief == null || originalBrief.isBlank()) originalBrief = currentRequest;
            workspace.write("request.txt", currentRequest);
        }
        if (screenshotBase64 != null && !screenshotBase64.isBlank()) {
            referenceImage = screenshotBase64;
        }
    }

    public synchronized String interactiveGuide() {
        return buildDecisionPrompt();
    }

    public synchronized String mcpGuide() {
        return """
                === SMARTBUILDER AGENT-NATIVE MCP v2 ===
                You control a live layered voxel scene inside Minecraft (local coordinates 0..SX-1, 0..SY-1, 0..SZ-1).
                Workflow & tools:
                - Orient fast: smartbuilder_query(action:"site_map") returns a compact ASCII feature & elevation map, step bounds, and anchors.
                - Inspect layers & collisions: smartbuilder_query(action:"audit") lists the bottom->top layer stack, cross-layer overwrites, and anchor obstructions.
                - Safe trial before big ground/road passes: pass dry_run:true to smartbuilder_build(action:"build"|"revise") to see Overlap check, Anchor check, bounds, and material fallbacks WITHOUT modifying the scene.
                - Layer stacking control: use insert_before / insert_after on build, smartbuilder_build(action:"reorder_steps", order:[...]) to put terrain/terraces under buildings, or smartbuilder_build(action:"remove_step", step_id:"...") to delete obsolete steps.
                - Atomic multi-step edits: smartbuilder_build(action:"edit_scene", changes:[{step_id, script|file+edits, use, palette, exact}]).
                - Visual review: capture defaults to FALSE on MCP build/revise to save context & time. Inspect milestones with smartbuilder_view(mode:"anchor_closeups") for eye-level 2x2 doorway/stair closeups (prioritizes flagged anchors), or mode:"ponder" with cameras:[...]. Pass inline_image:false to save shots to disk without embedding base64.
                - Every build/revise receipt reports objective Overlap check & Anchor check facts (advisory only — you decide what to fix).
                - Walkable/doorway anchors use PLAYER FOOT Y. Keep >=2 blocks headroom above foot Y.
                - Finish with smartbuilder_finish(summary) when satisfied.

                """ + drawingApi();
    }

    public synchronized ToolStepResult executeMcpAction(JsonObject rawAction) {
        if (!interactiveInitialized) {
            initializeInteractiveSession(currentRequest, referenceImage);
        }
        JsonObject action = McpJson.sanitizeObject(rawAction);
        nextImage = null;
        nextOverview = false;
        String tool = text(action, "action", "");
        boolean isConstruction = "build".equals(tool) || "revise".equals(tool) || "repaint".equals(tool)
                || "edit_scene".equals(tool) || "restore_version".equals(tool)
                || "remove_step".equals(tool) || "reorder_steps".equals(tool);
        boolean dryRun = Boolean.TRUE.equals(booleanValue(action, "dry_run"));
        if (isConstruction && !dryRun) {
            interactiveTurn++;
        }
        int turn = Math.max(1, interactiveTurn);
        // Default capture=false for MCP construction actions to eliminate wasted intermediate screenshots.
        if (("build".equals(tool) || "revise".equals(tool) || "repaint".equals(tool)
                || "edit_scene".equals(tool) || "restore_version".equals(tool))
                && !action.has("capture")) {
            action.addProperty("capture", false);
        }
        boolean wantForceView = Boolean.TRUE.equals(booleanValue(action, "refresh"))
                || Boolean.TRUE.equals(booleanValue(action, "force"));
        boolean inlineImage = !Boolean.FALSE.equals(booleanValue(action, "inline_image"));

        boolean ok = true;
        boolean finished = false;
        String receipt;
        String playerStatus;
        try {
            if ("site_map".equals(tool)) {
                receipt = SiteMapRenderer.render(innerBox, terrain, world, store, action);
                playerStatus = "本地 Agent 已生成场地俯视图。";
            } else if ("audit".equals(tool)) {
                receipt = SpatialAudit.formatSceneAudit(store, innerBox, terrain, world);
                playerStatus = "本地 Agent 已执行空间覆盖与锚点体检。";
            } else if ("remove_step".equals(tool)) {
                receipt = removeStep(action);
                playerStatus = "本地 Agent 已移除步骤「" + actionStepId(action) + "」。";
            } else if ("reorder_steps".equals(tool)) {
                receipt = reorderSteps(action);
                playerStatus = "本地 Agent 已重排图层顺序。";
            } else if ("anchor_closeups".equals(tool)) {
                boolean prev = bypassViewDedup;
                bypassViewDedup = wantForceView;
                try {
                    receipt = captureAnchorCloseups(action);
                } finally {
                    bypassViewDedup = prev;
                }
                playerStatus = nextImage != null ? "已拍摄入口/锚点近景拼图。" : "当前没有可拍摄的入口锚点。";
            } else if (dryRun && ("build".equals(tool) || "revise".equals(tool))) {
                receipt = dryRunEdit(action, tool, turn);
                playerStatus = "本地 Agent 试跑完成（未改动场景）。";
            } else if ("build".equals(tool) || "revise".equals(tool)) {
                if (action.has("plan") && action.get("plan").isJsonObject()) {
                    applyPlanUpdate(action.getAsJsonObject("plan"));
                }
                int priorScene = sceneVersion;
                receipt = runMcpBuildOrRevise(action, tool, turn);
                playerStatus = sceneVersion != priorScene
                        ? "本地 Agent 已交付步骤（场景 v" + sceneVersion + "）。"
                        : "本地 Agent 已执行施工工具。";
            } else if ("edit_scene".equals(tool)) {
                if (action.has("plan") && action.get("plan").isJsonObject()) {
                    applyPlanUpdate(action.getAsJsonObject("plan"));
                }
                receipt = editScene(action, turn) + "\n"
                        + SpatialAudit.auditCompositeOverlaps(store).formatLine() + "\n"
                        + SpatialAudit.auditAnchors(innerBox, terrain, world,
                        store.getAcceptedAnchorsSnapshot(), store.compositeCompiledBlocks(false)).formatLine();
                playerStatus = "本地 Agent 已合并关联建筑修改，正在更新预览。";
            } else if ("view".equals(tool)) {
                boolean prev = bypassViewDedup;
                bypassViewDedup = wantForceView;
                try {
                    receipt = views(action);
                } finally {
                    bypassViewDedup = prev;
                }
                playerStatus = nextImage != null ? "已拍摄场景，正在检查。" : "当前视角无法截图。";
            } else {
                // Delegate remaining standard actions (finish, repaint, restore_version, query, batch, write_library, projection, reference)
                ToolStepResult delegated = executeInteractiveAction(action);
                String finalReceipt = delegated.receipt();
                String finalImg = delegated.imageBase64();
                if (finalImg != null && !finalImg.isBlank()) {
                    Path saved = saveMcpImage(finalImg);
                    if (saved != null) {
                        finalReceipt += "\nSaved image: " + saved;
                    }
                    if (!inlineImage) {
                        finalImg = null;
                    }
                }
                return new ToolStepResult(delegated.ok(), delegated.finished(), finalReceipt,
                        delegated.playerStatus(), finalImg, delegated.sceneVersion(),
                        delegated.acceptedSteps(), delegated.totalBlocks(), delegated.title());
            }
        } catch (RuntimeException ex) {
            ok = false;
            receipt = "Tool rejected: " + abbreviated(ex.getMessage(), 1800);
            playerStatus = "本地 Agent 指令未执行，已保留原场景：" + abbreviated(ex.getMessage(), 110);
        }
        String rawImg = nextImage;
        boolean overview = nextOverview;
        nextImage = null;
        nextOverview = false;
        String encodedImg = null;
        if (rawImg != null && !rawImg.isBlank()) {
            encodedImg = rawImg.equals(referenceImage) ? rawImg : PonderUpload.encode(rawImg, !overview);
            Path saved = saveMcpImage(encodedImg);
            if (saved != null) {
                receipt += "\nSaved image: " + saved;
            }
            if (!inlineImage) {
                encodedImg = null;
            }
        }
        workspace.write("mcp-%03d-%s.txt".formatted(turn, tool.isEmpty() ? "unknown" : tool), receipt);
        report("[本地Agent] " + playerStatus);
        int totalBlocks = store.compositeCompiledBlocks(false).size();
        return new ToolStepResult(ok, finished, receipt, playerStatus, encodedImg, sceneVersion,
                List.copyOf(acceptedOrder), totalBlocks, currentPlan.title());
    }

    @Nullable
    private Path saveMcpImage(String base64) {
        try {
            byte[] bytes = java.util.Base64.getDecoder().decode(base64);
            String ext = base64.startsWith("/9j/") ? "jpg" : "png";
            return workspace.writeBinary("mcp-shot-%03d.%s".formatted(++mcpShotSeq, ext), bytes);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String runMcpBuildOrRevise(JsonObject action, String tool, int turn) {
        String id = targetId(action);
        int version = startingLayerVersion + turn * 32 + 1;
        String insertBefore = text(action, "insert_before", "");
        String insertAfter = text(action, "insert_after", "");
        boolean building = "build".equals(tool);
        String receipt;
        try {
            stageSource(action, id, version);
            receipt = construct(action, tool, turn);
        } catch (RuntimeException error) {
            throw editError(id, error);
        }
        if (building && (!insertBefore.isEmpty() || !insertAfter.isEmpty())) {
            String target = !insertBefore.isEmpty() ? insertBefore : insertAfter;
            if (acceptedOrder.contains(target) && !target.equals(id)) {
                List<String> reordered = new ArrayList<>();
                for (String s : acceptedOrder) {
                    if (s.equals(id)) continue;
                    if (!insertBefore.isEmpty() && s.equals(target)) {
                        reordered.add(id);
                    }
                    reordered.add(s);
                    if (insertBefore.isEmpty() && s.equals(target)) {
                        reordered.add(id);
                    }
                }
                applyLayerOrder(reordered);
                sceneVersion++;
                observations.clear();
                saveProject(null, "Placed " + id + (insertBefore.isEmpty() ? " after " : " before ") + target, false);
                publishCurrentPreview();
                receipt += "\nLayer order updated (bottom -> top): " + acceptedOrder;
            }
        }
        LayeredVoxelStore.ModuleLayer committed = store.getAcceptedLayer(id);
        if (committed != null) {
            receipt += "\n" + SpatialAudit.auditCandidateOverlaps(store, id, committed.voxels()).formatLine();
        }
        receipt += "\n" + SpatialAudit.auditAnchors(innerBox, terrain, world,
                store.getAcceptedAnchorsSnapshot(), store.compositeCompiledBlocks(false)).formatLine();
        return receipt;
    }

    private String dryRunEdit(JsonObject action, String tool, int turn) {
        String id = targetId(action);
        boolean building = "build".equals(tool);
        JsonObject specification = action.has("step") ? action.getAsJsonObject("step")
                : action.has("module") ? action.getAsJsonObject("module") : null;
        if (specification != null) specification.addProperty("id", id);
        var draft = drafts.get(id);
        MasterPlan.ModuleSpec prior = draft == null ? acceptedSpecs.get(id) : draft.spec();
        if (building && specification == null) {
            specification = new JsonObject();
            specification.addProperty("id", id);
        }
        String supportMode = draft == null ? declaredSupportModes.getOrDefault(id, "") : draft.supportMode();
        MasterPlan.ModuleSpec module = prior;
        if (specification != null) {
            JsonObject constraint = specification.has("terrain_constraint")
                    ? specification.getAsJsonObject("terrain_constraint") : new JsonObject();
            supportMode = text(constraint, "support_mode", supportMode);
            module = parseStep(specification, constraint, supportMode, prior);
        }
        if (module == null) throw new IllegalArgumentException("Unknown step: " + id);

        if (action.has("edits")) {
            action.addProperty("script", source(id, action).replaceLines(action));
            action.remove("edits");
        } else if (!action.has("script") && action.has("file")) {
            var srcDraft = source(id, action);
            action.addProperty("script", srcDraft.source());
        }
        if (!action.has("script")) {
            throw new IllegalArgumentException("dry_run requires script, or file and edits.");
        }
        int version = startingLayerVersion + turn * 32 + 1;
        var base = draft == null ? store.getAcceptedLayer(id) : draft.layer();
        PreparedEdit edit = prepareEdit(store, action, module, base, supportMode, version, false);
        var overlap = SpatialAudit.auditCandidateOverlaps(store, id, edit.layer().voxels());

        LayeredVoxelStore sim = new LayeredVoxelStore(terrain);
        for (LayeredVoxelStore.ModuleLayer l : store.getAcceptedLayersSnapshot().values()) {
            sim.commitCandidate(l);
        }
        sim.commitCandidate(edit.layer());
        var anchorAudit = SpatialAudit.auditAnchors(innerBox, terrain, world,
                sim.getAcceptedAnchorsSnapshot(), sim.compositeCompiledBlocks(false));
        MasterPlan.ModuleBounds b = LayeredVoxelStore.computeLayerBounds(edit.layer().voxels());
        return "[DRY RUN — scene unchanged] " + id
                + " blocks=" + edit.layer().voxels().size()
                + " bounds=" + b.toShortString()
                + " clipped=" + edit.clipped()
                + "\n" + overlap.formatLine()
                + "\n" + anchorAudit.formatLine()
                + "\n" + abbreviated(edit.paint().report(), 2000);
    }

    private String removeStep(JsonObject action) {
        String id = targetId(action);
        boolean existed = acceptedOrder.contains(id) || store.getAcceptedLayer(id) != null || drafts.containsKey(id);
        if (!existed) {
            throw new IllegalArgumentException("Unknown step: " + id);
        }
        store.removeAcceptedLayer(id);
        acceptedOrder.remove(id);
        acceptedSpecs.remove(id);
        declaredSupportModes.remove(id);
        moduleReviews.remove(id);
        pendingReasons.remove(id);
        activeLayerFiles.remove(id);
        drafts.remove(id);
        draftFiles.remove(id);
        memory.changed(id);
        sceneVersion++;
        observations.clear();
        workspace.write("layout-modules.json", AgentWorkspace.json(acceptedSpecs));
        if (archive != null) {
            saveProject(null, "Removed step " + id, false);
        }
        publishCurrentPreview();
        return "Removed step '" + id + "'. Remaining order (bottom -> top): " + acceptedOrder
                + "\n" + SpatialAudit.auditAnchors(innerBox, terrain, world,
                store.getAcceptedAnchorsSnapshot(), store.compositeCompiledBlocks(false)).formatLine();
    }

    private String reorderSteps(JsonObject action) {
        JsonArray arr = McpJson.optArray(action, "order");
        if (arr == null || arr.isEmpty()) {
            throw new IllegalArgumentException("reorder_steps requires a non-empty 'order' array of step IDs.");
        }
        List<String> requested = new ArrayList<>();
        for (JsonElement el : arr) {
            if (el.isJsonPrimitive()) {
                String id = el.getAsString().trim();
                if (!id.isEmpty()) requested.add(id);
            }
        }
        List<String> newOrder = applyLayerOrder(requested);
        sceneVersion++;
        observations.clear();
        workspace.write("layout-modules.json", AgentWorkspace.json(acceptedSpecs));
        if (archive != null) {
            saveProject(null, "Reordered steps " + newOrder, false);
        }
        publishCurrentPreview();
        return "Reordered steps (bottom -> top): " + newOrder + "\n"
                + SpatialAudit.formatSceneAudit(store, innerBox, terrain, world);
    }

    private List<String> applyLayerOrder(List<String> requested) {
        List<String> newOrder = store.reorderAcceptedLayers(requested);
        acceptedOrder.clear();
        acceptedOrder.addAll(newOrder);
        Map<String, MasterPlan.ModuleSpec> newSpecs = new LinkedHashMap<>();
        Map<String, MasterProjectArchive.LayerRef> newActive = new LinkedHashMap<>();
        for (String id : newOrder) {
            if (acceptedSpecs.containsKey(id)) newSpecs.put(id, acceptedSpecs.get(id));
            if (activeLayerFiles.containsKey(id)) newActive.put(id, activeLayerFiles.get(id));
        }
        acceptedSpecs.clear();
        acceptedSpecs.putAll(newSpecs);
        activeLayerFiles.clear();
        activeLayerFiles.putAll(newActive);
        return newOrder;
    }

    private String captureAnchorCloseups(JsonObject action) {
        Map<String, MasterPlan.AnchorSpec> allAnchors = store.getAcceptedAnchorsSnapshot();
        if (allAnchors.isEmpty()) {
            return "No declared anchors to photograph.";
        }
        Map<BlockPos, BlockState> composite = store.compositeCompiledBlocks(false);
        SpatialAudit.AnchorAuditReport audit = SpatialAudit.auditAnchors(innerBox, terrain, world, allAnchors, composite);
        List<MasterPlan.AnchorSpec> selected = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        JsonArray requestedNames = McpJson.optArray(action, "anchors");
        if (requestedNames != null && !requestedNames.isEmpty()) {
            for (JsonElement el : requestedNames) {
                if (selected.size() >= 4) break;
                if (!el.isJsonPrimitive()) continue;
                String name = el.getAsString().trim();
                MasterPlan.AnchorSpec spec = allAnchors.get(name);
                if (spec != null && seen.add(name)) {
                    selected.add(spec);
                }
            }
        } else {
            for (SpatialAudit.AnchorIssue issue : audit.issues()) {
                if (selected.size() >= 4) break;
                if (seen.add(issue.anchor().name())) {
                    selected.add(issue.anchor());
                }
            }
            for (MasterPlan.AnchorSpec a : allAnchors.values()) {
                if (selected.size() >= 4) break;
                String role = a.role() == null ? "" : a.role().toLowerCase(Locale.ROOT);
                if (role.contains("landmark") || role.contains("roof") || role.contains("chimney")) continue;
                if (seen.add(a.name())) {
                    selected.add(a);
                }
            }
            if (selected.isEmpty()) {
                for (MasterPlan.AnchorSpec a : allAnchors.values()) {
                    if (selected.size() >= 4) break;
                    if (seen.add(a.name())) selected.add(a);
                }
            }
        }
        if (selected.isEmpty()) {
            return "No matching anchors found. Available: " + allAnchors.keySet();
        }

        JsonArray cameras = new JsonArray();
        StringBuilder captions = new StringBuilder();
        captions.append(audit.formatLine()).append('\n');
        for (int i = 0; i < selected.size(); i++) {
            MasterPlan.AnchorSpec a = selected.get(i);
            String facing = a.facing() == null ? "south" : a.facing().toLowerCase(Locale.ROOT);
            double dx = 0, dz = 1;
            switch (facing) {
                case "north" -> { dx = 0; dz = -1; }
                case "south" -> { dx = 0; dz = 1; }
                case "east" -> { dx = 1; dz = 0; }
                case "west" -> { dx = -1; dz = 0; }
                default -> { dx = 0; dz = 1; }
            }
            double side = (i % 2 == 0) ? 2.0 : -2.0;
            double lx = -dz * side;
            double lz = dx * side;
            double eyeX = a.x() + 0.5 + dx * 6.5 + lx;
            double eyeY = a.y() + 3.0;
            double eyeZ = a.z() + 0.5 + dz * 6.5 + lz;
            double lookX = a.x() + 0.5;
            double lookY = a.y() + 1.2;
            double lookZ = a.z() + 0.5;

            JsonObject cam = new JsonObject();
            JsonArray pos = new JsonArray();
            pos.add(eyeX); pos.add(eyeY); pos.add(eyeZ);
            JsonArray look = new JsonArray();
            look.add(lookX); look.add(lookY); look.add(lookZ);
            cam.add("position", pos);
            cam.add("look_at", look);
            cam.addProperty("fov", 58.0);
            cam.addProperty("include_terrain", true);
            cameras.add(cam);
            captions.append("Anchor ").append(i + 1).append(": ").append(a.name())
                    .append(" (").append(a.x()).append(',').append(a.y()).append(',').append(a.z())
                    .append(' ').append(facing).append(")\n");
        }
        JsonObject synth = new JsonObject();
        synth.add("cameras", cameras);
        return captions + views(synth);
    }

    public synchronized String interactiveSiteSummary() {
        if (!interactiveInitialized || cachedSiteSummary.isEmpty()) {
            cachedSiteSummary = terrain.summarizeRegionJson(0, 0, innerBox.sizeX() - 1, innerBox.sizeZ() - 1, 10)
                    + (world != null ? world.summary() : "");
            interactiveInitialized = true;
        }
        return cachedSiteSummary;
    }

    public synchronized String interactiveSceneSummary() {
        String draftsJson = AgentWorkspace.json(drafts.values().stream().map(draft -> Map.of(
                "id", draft.layer().moduleId(), "version", draft.layer().version(),
                "purpose", draft.spec().purpose(), "blocks", draft.layer().voxels().size())).toList());
        return "TASK ID: " + taskId
                + "\nPROJECT CONVERSATION: " + projectId
                + "\nSELECTION BOUNDS (local 0..size-1): SX=" + innerBox.sizeX()
                + " SY=" + innerBox.sizeY() + " SZ=" + innerBox.sizeZ()
                + "\nWORLD REFERENCE MODE: " + (world != null)
                + "\nPLAYER REFERENCE IMAGE AVAILABLE: " + (referenceImage != null)
                + "\nCURRENT REQUEST: " + currentRequest()
                + "\nORIGINAL BRIEF: " + abbreviated(originalBrief == null ? "" : originalBrief, 1500)
                + "\nCURRENT PLAN:\n" + AgentWorkspace.json(currentPlan)
                + "\nLAYOUT NOTES: " + layoutNotes
                + "\nACCEPTED SCENE (version " + sceneVersion + "):\n" + sceneReceipt()
                + "\nUNACCEPTED DRAFTS: " + draftsJson
                + "\nPENDING FIXES: " + AgentWorkspace.json(pendingReasons)
                + "\nSHARED JS LIBRARIES: " + workshop.libraries.keySet() + " imports: " + workshop.imports
                + "\nDEFAULT MATERIAL SCOPE: " + options.paletteScope()
                + "\nPROJECT FILE TOOLS AVAILABLE: " + (archive != null);
    }

    public synchronized ToolStepResult executeInteractiveAction(JsonObject rawAction) {
        if (!interactiveInitialized) {
            initializeInteractiveSession(currentRequest, referenceImage);
        }
        JsonObject action = rawAction == null ? new JsonObject() : rawAction.deepCopy();
        nextImage = null;
        nextOverview = false;
        String tool = text(action, "action", "");
        if ("build".equals(tool) || "revise".equals(tool) || "repaint".equals(tool)
                || "edit_scene".equals(tool) || "restore_version".equals(tool)) {
            interactiveTurn++;
        }
        int turn = Math.max(1, interactiveTurn);
        boolean ok = true;
        boolean finished = false;
        String receipt;
        String playerStatus;
        try {
            if (!Set.of("build", "revise", "repaint", "terrain", "inspect", "view", "list_files", "read_file", "finish",
                    "write_library", "read_script", "find_materials", "survey", "world", "batch", "edit_scene",
                    "projection", "reference", "versions", "compare_version", "restore_version").contains(tool)) {
                throw new IllegalArgumentException("Unknown tool: " + tool);
            }
            if (action.has("plan") && action.get("plan").isJsonObject()) {
                applyPlanUpdate(action.getAsJsonObject("plan"));
            }
            if ("finish".equals(tool)) {
                if (acceptedOrder.isEmpty() && drafts.isEmpty()) throw new IllegalArgumentException("No construction yet.");
                boolean wantPanorama = Boolean.TRUE.equals(booleanValue(action, "panorama"));
                if (wantPanorama && options.enableVisualReview() && !acceptedOrder.isEmpty()) {
                    receipt = captureScene("", PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA,
                            null, null, null, null, true, false, ReviewView.DEFAULT);
                    playerStatus = "已拍摄完成全景供检查。";
                } else {
                    String remaining = text(action, "remaining", "");
                    boolean partial = Boolean.TRUE.equals(booleanValue(action, "partial"));
                    if (!partial && remaining.isBlank() && !drafts.containsKey("architect")
                            && pendingReasons.size() == 1) pendingReasons.remove("architect");
                    if ((!pendingReasons.isEmpty() || !remaining.isBlank()) && !partial) {
                        throw new IllegalArgumentException("Pending work exists. Resolve it, or explicitly finish with partial=true and a reason.");
                    }
                    if (!remaining.isBlank()) pendingReasons.put("architect", remaining);
                    if (partial && pendingReasons.isEmpty()) throw new IllegalArgumentException("Describe the unfinished work in remaining.");
                    unresolvedFinish = partial;
                    String finalSummary = text(action, "summary", currentPlan.summary());
                    if (sceneVersion > startingVersion || pendingReasons.isEmpty() || !drafts.isEmpty()) {
                        saveProject(null, finalSummary, true);
                    }
                    workspace.write("turn-%03d-result.txt".formatted(turn), "finish: " + finalSummary);
                    MasterRunResult finalRes = buildFinalResult(currentPlan.title(), buildSummaryText(finalSummary));
                    finished = true;
                    receipt = "Finished: " + finalSummary + "\nAccepted steps (" + finalRes.acceptedModuleIds().size()
                            + "): " + finalRes.acceptedModuleIds() + "\nTotal compiled blocks: " + finalRes.compiledBlocks().size();
                    playerStatus = "本地 Agent 已完成构建：" + currentPlan.title();
                }
            } else if ("edit_scene".equals(tool)) {
                receipt = editScene(action, turn);
                playerStatus = "本地 Agent 已合并关联建筑修改，正在更新预览。";
            } else if ("build".equals(tool) || "revise".equals(tool) || "repaint".equals(tool) || "restore_version".equals(tool)) {
                int priorScene = sceneVersion;
                receipt = runConstructionTool(action, tool, turn);
                playerStatus = sceneVersion != priorScene
                        ? "本地 Agent 已交付步骤（场景 v" + sceneVersion + "）。"
                        : "本地 Agent 已执行施工工具。";
            } else {
                receipt = dispatchNonConstructionTool(action, tool);
                playerStatus = describeNonConstructionStatus(tool, action, receipt);
            }
        } catch (RuntimeException ex) {
            ok = false;
            receipt = "Tool rejected: " + abbreviated(ex.getMessage(), 1800);
            playerStatus = "本地 Agent 指令未执行，已保留原场景：" + abbreviated(ex.getMessage(), 110);
        }
        String rawImg = nextImage;
        boolean overview = nextOverview;
        nextImage = null;
        nextOverview = false;
        String encodedImg = null;
        if (rawImg != null && !rawImg.isBlank()) {
            encodedImg = rawImg.equals(referenceImage) ? rawImg : PonderUpload.encode(rawImg, !overview);
        }
        workspace.write("mcp-%03d-%s.txt".formatted(turn, tool.isEmpty() ? "unknown" : tool), receipt);
        report("[本地Agent] " + playerStatus);
        int totalBlocks = store.compositeCompiledBlocks(false).size();
        return new ToolStepResult(ok, finished, receipt, playerStatus, encodedImg, sceneVersion,
                List.copyOf(acceptedOrder), totalBlocks, currentPlan.title());
    }

    private void applyPlanUpdate(JsonObject rawPlan) {
        JsonObject planJson = rawPlan.deepCopy();
        int version = currentPlan.planVersion() + 1;
        MasterPlan updated = MasterPlan.parse(planJson.toString(), version);
        currentPlan = new MasterPlan(version, text(planJson, "title", currentPlan.title()),
                text(planJson, "summary", currentPlan.summary()),
                text(planJson, "global_style", currentPlan.globalStyle()),
                planJson.has("shared_part_tags") ? updated.sharedPartTags() : currentPlan.sharedPartTags(), List.of());
        layoutNotes = text(planJson, "layout", layoutNotes);
        workspace.write("layout.json", AgentWorkspace.json(Map.of("plan", currentPlan, "layout", layoutNotes)));
    }

    private String dispatchNonConstructionTool(JsonObject action, String tool) {
        return switch (tool) {
            case "write_library" -> {
                String note = workshop.writeLibrary(action);
                memory.changed("lib/" + text(action, "name", ""));
                if (!acceptedOrder.isEmpty()) saveProject(null, note, false);
                yield note;
            }
            case "batch" -> batch(action);
            case "view" -> views(action);
            case "projection" -> projection(action);
            case "reference" -> {
                if (referenceImage == null) throw new IllegalArgumentException("No reference attached to this request.");
                nextImage = referenceImage;
                yield "Attached the original player reference for this request.";
            }
            default -> query(action);
        };
    }

    private String describeNonConstructionStatus(String tool, JsonObject action, String receipt) {
        return switch (tool) {
            case "terrain" -> describeTerrainSurvey(action, receipt);
            case "inspect" -> "已查看施工步骤「" + actionStepId(action) + "」。";
            case "projection" -> "已生成方块正投影视图。";
            case "reference" -> "已重新调取本轮参考图。";
            case "view" -> nextImage != null ? "已拍摄场景，正在检查。" : "当前视角无法截图。";
            case "write_library" -> "已保存共享函数库「" + text(action, "name", "") + "」。";
            default -> queryLabel(action);
        };
    }

    public void cancelAndRollback() throws IOException {
        cancel();
        if (archive != null) archive.rollbackTurn(turnId, turnStart);
    }

    public void cancel() {
        budget.cancel();
    }

    public MasterRunResult run(String userPrompt, @Nullable String initialScreenshotBase64) {
        currentRequest = userPrompt;
        if (originalBrief == null) originalBrief = userPrompt;
        report("[大师Agent " + taskId + "] " + (acceptedOrder.isEmpty() && drafts.isEmpty()
                ? "踏勘选区，拟定总图和第一项施工任务…" : "已恢复项目施工步骤，正在处理本轮修改…"));
        workspace.write("request.txt", userPrompt);
        String siteSummary = terrain.summarizeRegionJson(0, 0, innerBox.sizeX() - 1, innerBox.sizeZ() - 1, 10);
        String receipt = acceptedOrder.isEmpty() && drafts.isEmpty() ? "No construction yet. Set the layout and choose a first action."
                : "Restored the project. Continue any unfinished draft using its existing step ID.";
        referenceImage = initialScreenshotBase64 == null || initialScreenshotBase64.isBlank() ? null : initialScreenshotBase64;
        nextImage = referenceImage;
        if (world != null) {
            siteSummary += world.summary();
            if (referenceImage == null && options.enableVisualReview()) {
                report("[世界参考] 正在查看原有场景…");
                var original = requestCaptureWithTimeout("original", sceneVersion,
                        PonderCaptureCoordinator.CameraPreset.OBLIQUE_OVERVIEW, world.outer(), null, "south",
                        true, Map.of(), null, null, null, ReviewView.DEFAULT);
                if (original.isSuccess()) nextImage = PonderUpload.encode(original.pngBase64(), false);
                else receipt += " Original view unavailable. Use world queries for the site.";
            }
        }
        String systemPrompt = buildDecisionPrompt();
        activeSystemPromptHash = promptDigest(systemPrompt);
        if (!restoredConversation.isEmpty() && activeSystemPromptHash.equals(restoredSystemPromptHash)) {
            memory.loadTranscript(restoredConversation);
        }
        if (!acceptedOrder.isEmpty() && acceptedOrder.size() <= 5 && drafts.isEmpty()
                && acceptedOrder.stream().mapToInt(id -> store.getAcceptedLayer(id).script().length()).sum() <= 6000) {
            for (String id : acceptedOrder) {
                JsonObject read = new JsonObject();
                read.addProperty("action", "read_script");
                read.addProperty("step_id", id);
                query(read);
            }
        }
        int panoramaAttemptedVersion = -1;
        boolean panoramaCaptured = false;
        for (int turn = 1; !stoppedEarly; turn++) {
            boolean compacted = turn > 1 && memory.needsCompaction();
            if (compacted) {
                memory.compactTranscript();
                SmartBuilderDebugLog.logInfo("[MasterAgent " + taskId + "] Compacted append-only transcript at turn " + turn
                        + " to keep context bounded.");
            }
            boolean fullContext = (turn == 1) || compacted;
            String libsSignature = workshop.libraries.keySet() + " imports: " + workshop.imports;
            String draftsJson = AgentWorkspace.json(drafts.values().stream().map(draft -> Map.of(
                    "id", draft.layer().moduleId(), "version", draft.layer().version(), "purpose", draft.spec().purpose(),
                    "blocks", draft.layer().voxels().size())).toList());
            String context;
            if (fullContext) {
                boolean includeSite = !memory.hasTranscript() || world != null;
                context = "TASK ID: " + taskId + "\nPROJECT CONVERSATION: " + projectId
                        + (originalBrief.equals(userPrompt) ? "" : "\nORIGINAL BRIEF:\n" + abbreviated(originalBrief, 3500))
                        + "\nACCEPTED PREVIOUS TURNS:\n" + AgentWorkspace.json(recentTurnExcerpts())
                        + (turn == 1 && nextImage != null ? (referenceImage == null ? "\nAttached image: original world, no project edits."
                                : "\nAttached image: player reference, not an automatic site capture.") : "")
                        + "\nPLAYER REQUEST (current turn):\n" + userPrompt
                        + (includeSite ? "\nSITE (ground Y, not foot Y):\n" + siteSummary : "")
                        + "\nCURRENT PLAN:\n" + AgentWorkspace.json(currentPlan) + "\nLAYOUT NOTES: " + layoutNotes
                        + "\nACCEPTED SCENE (version " + sceneVersion + "):\n" + sceneReceipt()
                        + "\nUNACCEPTED DRAFTS: " + draftsJson
                        + "\nPENDING FIXES: " + AgentWorkspace.json(pendingReasons)
                        + "\nSHARED JS LIBRARIES: " + libsSignature
                        + "\nDEFAULT MATERIAL SCOPE: " + options.paletteScope()
                        + memory.context(receipt) + "\nLAST TOOL RESULT: " + receipt + "\nBUDGET: " + budget.summaryLine()
                        + "\nCalls left including this one: " + budget.getRemainingApiCalls()
                        + (budget.getRemainingApiCalls() <= 3 ? " Wrap up now. Prefer finish over optional refinements." : "")
                        + "\nAutomatic Ponder feedback (explicit view still available): " + options.enableVisualReview()
                        + "\nCurrent player reference available: " + (referenceImage != null)
                        + "\nProject file tools available: " + (archive != null);
            } else {
                StringBuilder delta = new StringBuilder();
                delta.append("TASK ID: ").append(taskId)
                        .append("\nPROJECT CONVERSATION: ").append(projectId);
                if (world != null) {
                    delta.append("\nWORLD REFERENCE: active (original world frozen at this player turn; use world/view tools).");
                }
                if (currentPlan.planVersion() != lastReportedPlanVersion) {
                    delta.append("\nCURRENT PLAN:\n").append(AgentWorkspace.json(currentPlan))
                            .append("\nLAYOUT NOTES: ").append(layoutNotes);
                }
                if (sceneVersion != lastReportedSceneVersion) {
                    delta.append("\nACCEPTED SCENE (version ").append(sceneVersion).append("):\n").append(sceneReceipt());
                } else {
                    delta.append("\nACCEPTED SCENE (version ").append(sceneVersion).append("): unchanged.");
                }
                if (!drafts.isEmpty()) {
                    delta.append("\nUNACCEPTED DRAFTS: ").append(draftsJson);
                }
                if (!pendingReasons.isEmpty()) {
                    delta.append("\nPENDING FIXES: ").append(AgentWorkspace.json(pendingReasons));
                }
                if (!libsSignature.equals(lastReportedLibrariesSignature)) {
                    delta.append("\nSHARED JS LIBRARIES: ").append(libsSignature);
                }
                delta.append(memory.deltaContext(receipt))
                        .append("\nLAST TOOL RESULT: ").append(receipt)
                        .append("\nBUDGET: ").append(budget.summaryLine())
                        .append("\nCalls left including this one: ").append(budget.getRemainingApiCalls());
                if (budget.getRemainingApiCalls() <= 3) {
                    delta.append(" Wrap up now. Prefer finish over optional refinements.");
                }
                context = delta.toString();
            }
            lastReportedPlanVersion = currentPlan.planVersion();
            lastReportedSceneVersion = sceneVersion;
            lastReportedLibrariesSignature = libsSignature;
            var messages = new ArrayList<OpenAiArchitectClient.ChatMessage>();
            messages.add(new OpenAiArchitectClient.ChatMessage("system", systemPrompt));
            memory.appendHistory(messages);
            String decisionImage = turn == 1 ? nextImage : PonderUpload.encode(nextImage, !nextOverview);
            nextOverview = false;
            var attempt = callLlmBudgeted("architect", "DECIDE", turn, messages, context, decisionImage);
            nextImage = null;
            if (attempt == null) break;
            var result = attempt.result();
            memory.remember(attempt.sentUserText(), result.content());
            String playerStatus;
            try {
                String header = BlueprintDslCompiler.extractJsonObject(result.content());
                JsonObject action = JsonParser.parseString(header).getAsJsonObject();
                String tail = result.content().substring(result.content().indexOf(header) + header.length());
                // Providers sometimes wrap the JSON itself in a fence, then emit unlabelled JS.
                if (result.content().substring(0, result.content().indexOf(header)).contains("```")) {
                    tail = tail.stripLeading().replaceFirst("^```\\s*", "");
                }
                var code = SCRIPT_FENCE.matcher(tail);
                if (!action.has("script") && code.find()) action.addProperty("script", code.group(1).strip());
                if (!action.has("script") && tail.contains("```")) {
                    throw new IllegalArgumentException("Incomplete JS block. Resubmit complete fenced JS or smaller edits.");
                }
                String tool = text(action, "action", "");
                if (!Set.of("build", "revise", "repaint", "terrain", "inspect", "view", "list_files", "read_file", "finish",
                        "write_library", "read_script", "find_materials", "survey", "world", "batch", "edit_scene", "projection", "reference", "versions", "compare_version", "restore_version").contains(tool)) {
                    throw new IllegalArgumentException("Unknown tool: " + tool);
                }
                if (action.has("plan")) {
                    applyPlanUpdate(action.getAsJsonObject("plan"));
                }
                if ("finish".equals(tool)) {
                    if (acceptedOrder.isEmpty() && drafts.isEmpty()) throw new IllegalArgumentException("No construction yet.");
                    playerStatus = "正在检查已建场景的全景和连接。";
                    if (options.enableVisualReview() && !acceptedOrder.isEmpty() && panoramaAttemptedVersion != sceneVersion
                            && budget.getRemainingApiCalls() > 0 && !Boolean.FALSE.equals(booleanValue(action, "panorama"))) {
                        panoramaAttemptedVersion = sceneVersion;
                        receipt = captureScene("", PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA, null, null, null, null, true, false, ReviewView.DEFAULT);
                        panoramaCaptured = nextImage != null;
                        receipt += " Review the current composite for seams, circulation, scale and terrain integration, then choose a targeted repair or finish again.";
                    } else {
                        if (options.enableVisualReview() && !acceptedOrder.isEmpty() && !panoramaCaptured && !Boolean.FALSE.equals(booleanValue(action, "panorama"))) {
                            report("[大师Agent] 全景截图不可用，按已通过的本地检查交付。");
                        }
                        String remaining = text(action, "remaining", "");
                        boolean partial = Boolean.TRUE.equals(booleanValue(action, "partial"));
                        // A previous turn's overall progress note is not a failed step. A later finish can supersede it.
                        if (!partial && remaining.isBlank() && !drafts.containsKey("architect")
                                && pendingReasons.size() == 1) pendingReasons.remove("architect");
                        if ((!pendingReasons.isEmpty() || !remaining.isBlank()) && !partial) {
                            throw new IllegalArgumentException("Pending work exists. Resolve it, or explicitly finish with partial=true and a reason.");
                        }
                        if (!remaining.isBlank()) pendingReasons.put("architect", remaining);
                        if (partial && pendingReasons.isEmpty()) throw new IllegalArgumentException("Describe the unfinished work in remaining.");
                        unresolvedFinish = partial;
                        String finalSummary = text(action, "summary", currentPlan.summary());
                        if (sceneVersion > startingVersion || pendingReasons.isEmpty() || !drafts.isEmpty()) saveProject(null, finalSummary, true);
                        workspace.write("turn-%03d-result.txt".formatted(turn), "finish: " + finalSummary);
                        return buildFinalResult(currentPlan.title(), buildSummaryText(finalSummary));
                    }
                } else if ("edit_scene".equals(tool)) {
                    receipt = editScene(action, turn);
                    playerStatus = "已合并关联建筑修改，正在更新预览。";
                } else if ("build".equals(tool) || "revise".equals(tool) || "repaint".equals(tool) || "restore_version".equals(tool)) {
                    int priorScene = sceneVersion;
                    receipt = runConstructionTool(action, tool, turn);
                    playerStatus = sceneVersion != priorScene
                            ? "本步已交付，正在规划下一步。"
                            : "正在根据本步结果规划下一步。";
                } else {
                    receipt = dispatchNonConstructionTool(action, tool);
                    playerStatus = describeNonConstructionStatus(tool, action, receipt);
                    if (!tool.equals("write_library")) {
                        memory.observed(playerStatus.replaceFirst("。$", ""));
                        playerStatus = memory.status();
                    }
                }
            } catch (RuntimeException ex) {
                receipt = "Tool rejected: " + abbreviated(ex.getMessage(), 1800);
                playerStatus = "指令未执行，已保留原场景：" + abbreviated(ex.getMessage(), 110);
            }
            workspace.write("turn-%03d-result.txt".formatted(turn), receipt);
            if (!stoppedEarly) report("[大师Agent] " + playerStatus);
        }
        return buildFinalResult(currentPlan.title(), buildSummaryText(currentPlan.summary()));
    }

    private String runConstructionTool(JsonObject action, String tool, int turn) {
        String id = targetId(action);
        int version = startingLayerVersion + turn * 32 + 1;
        try {
            if (tool.equals("build") || tool.equals("revise")) stageSource(action, id, version);
            return construct(action, tool, turn);
        } catch (RuntimeException error) {
            throw editError(id, error);
        }
    }

    private String targetId(JsonObject action) {
        var step = action.has("step") ? action.getAsJsonObject("step") : action.getAsJsonObject("module");
        String id = step == null ? actionStepId(action) : text(step, "id", actionStepId(action));
        if (!id.matches("[a-z][a-z0-9_]{0,39}")) throw new IllegalArgumentException("Invalid step id");
        return id;
    }

    private void stageSource(JsonObject action, String id, int version) {
        if (action.has("edits")) {
            action.addProperty("script", source(id, action).replaceLines(action));
            action.remove("edits");
        } else if (!action.has("script") && action.has("file")) {
            var draft = source(id, action);
            if (!draft.filename().equals(text(action, "file", ""))) throw new IllegalArgumentException("Stale file; current: " + draft.filename());
            action.addProperty("script", draft.source());
        }
        if (!action.has("script")) return;
        String script = text(action, "script", "");
        if (script.isBlank() || script.length() > 100000) throw new IllegalArgumentException("Supply 1..100000 characters of JS");
        String name = scriptFilename(id, version);
        workspace.write(name, script);
        workshop.failed.put(id, new GeometryDraft(name, script));
    }

    private IllegalArgumentException editError(String id, RuntimeException cause) {
        var draft = workshop.failed.get(id);
        String note = id + ": " + (draft == null ? "" : "Saved " + draft.filename() + "; reuse file or patch edits. ")
                + abbreviated(cause.getMessage(), 1400);
        memory.failed(id, note);
        return new IllegalArgumentException(note, cause);
    }

    private String construct(JsonObject action, String tool, int turn) {
        boolean building = "build".equals(tool);
        boolean repaint = "repaint".equals(tool);
        boolean restore = "restore_version".equals(tool);
        JsonObject specification = action.has("step") ? action.getAsJsonObject("step")
                : action.has("module") ? action.getAsJsonObject("module") : null;
        String id = targetId(action);
        if (specification != null) specification.addProperty("id", id);
        var draft = drafts.get(id);
        MasterPlan.ModuleSpec prior = draft == null ? acceptedSpecs.get(id) : draft.spec();
        if (building != (prior == null)) throw new IllegalArgumentException(building
                ? "Step already exists. Continue it with revise or repaint." : "Unknown step: " + id);
        if (building && specification == null) throw new IllegalArgumentException("build requires a step.");
        String supportMode = draft == null ? declaredSupportModes.getOrDefault(id, "") : draft.supportMode();
        MasterPlan.ModuleSpec module = prior;
        if (specification != null && !repaint && !restore) {
            JsonObject constraint = specification.has("terrain_constraint")
                    ? specification.getAsJsonObject("terrain_constraint") : new JsonObject();
            supportMode = text(constraint, "support_mode", supportMode);
            module = parseStep(specification, constraint, supportMode, prior);
        }
        if (repaint && !action.has("palette") && !action.has("exact")) {
            throw new IllegalArgumentException("repaint requires palette or exact.");
        }
        if (!repaint && !restore && !action.has("script")) {
            throw new IllegalArgumentException(building
                    ? "build requires executable JS in script or a fenced js block."
                    : "revise requires executable JS in script, or file and edits.");
        }
        int startVersion = startingLayerVersion + turn * 32;
        var base = draft == null ? store.getAcceptedLayer(id) : draft.layer();
        PreparedEdit edit;
        if (restore) {
            var ref = versionRef(id, action);
            supportMode = ref.support() == null ? supportMode : ref.support();
            edit = restoreEdit(ref, startVersion + 1, module, supportMode);
            module = edit.spec();
        } else {
            edit = prepareEdit(store, action, module, base, supportMode, startVersion + 1, repaint);
        }
        String feedback = commitEdit(edit) + connectionNotes();
        var layer = store.getAcceptedLayer(id);
        declaredSupportModes.put(id, supportMode);
        if (!acceptedOrder.contains(id)) acceptedOrder.add(id);
        drafts.remove(id);
        draftFiles.remove(id);
        pendingReasons.remove(id);
        memory.changed(id);
        sceneVersion++;
        observations.clear();
        workspace.write("layout-modules.json", AgentWorkspace.json(acceptedSpecs));
        if (archive != null && !saveProject(layer, "Accepted " + id + " v" + layer.version(), false)) {
            return "The new step could not be saved. The previous checkpoint was retained.";
        }
        publishCurrentPreview();
        if (options.enableVisualReview() && budget.getRemainingApiCalls() > 0
                && !Boolean.FALSE.equals(booleanValue(action, "capture"))) {
            try {
                var shot = action.deepCopy();
                shot.addProperty("step_id", id);
                if (!shot.has("camera_preset")) shot.addProperty("camera_preset", module.defaultCameraPreset());
                feedback += "\n" + editPreview(shot);
            } catch (RuntimeException e) {
                feedback += "\nSaved; optional capture unavailable: " + e.getMessage();
            }
        }
        if (world != null) feedback += world.changes(layer.compiledBlocks()).note();
        return "Accepted " + id + " v" + layer.version() + ", blocks=" + layer.voxels().size() + "\n" + feedback
                + ", measured anchors=" + AgentWorkspace.json(layer.measuredAnchors())
                + ", review=" + moduleReviews.getOrDefault(id, "review status unavailable");
    }

    private record PreparedEdit(LayeredVoxelStore.ModuleLayer layer, MasterPlan.ModuleSpec spec, List<String> uses,
                                ArchitectWorkshop.Paint paint, int clipped) {}

    private PreparedEdit prepareEdit(LayeredVoxelStore scene, JsonObject action, MasterPlan.ModuleSpec spec, @Nullable LayeredVoxelStore.ModuleLayer base,
                        String support, int version, boolean repaint) {
        String id = spec.id();
        String name = scriptFilename(id, version);
        String script;
        Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels;
        Map<String, MasterPlan.AnchorSpec> anchors;
        var uses = workshop.uses(id, action);
        int clipped = 0;
        if (repaint) {
            if (action.has("script") || action.has("edits") || action.has("use")) throw new IllegalArgumentException("Use revise to edit code");
            script = base.script();
            voxels = base.voxels();
            anchors = base.measuredAnchors();
        } else {
            script = text(action, "script", "");
            if (script.isBlank() || script.length() > 100000) throw new IllegalArgumentException("Supply script or edits. Max 100000 characters.");
            report("[施工 " + id + "] 正在执行设计脚本并匹配方块…");
            var upstream = scene.createReadOnlyUpstreamView(id);
            String executable = workshop.executable(script, uses);
            try {
                var exec = RhinoModuleExecutor.execute(executable, spec.withGeometry(MasterPlan.siteBounds(innerBox), spec.terrainConstraint()), innerBox, upstream, world);
                if (exec.voxels().isEmpty()) throw new IllegalArgumentException(exec.emptyReason());
                voxels = exec.voxels();
                anchors = collectAnchors(spec, exec, upstream);
                clipped = exec.outOfInnerBoxCount();
            } catch (RuntimeException failure) {
                long extra = executable.substring(0, executable.length() - script.length()).lines().count();
                throw new IllegalArgumentException("Previous scene preserved. Failed file " + name + " (library prefix " + extra
                        + " lines). Retry " + (base == null ? "build with same step" : "revise") + " using file and edits or script. " + failure.getMessage());
            }
        }
        var palette = new LinkedHashMap<>(scene.getSharedPaletteSnapshot());
        if (base != null) palette.putAll(base.palette());
        var paint = workshop.paint(id, action, voxels, repaint ? base.compiledBlocks() : Map.of(), palette,
                options.paletteScope(), options.acquiredBlocks().get());
        var layer = new LayeredVoxelStore.ModuleLayer(id, version, script, voxels, anchors, palette, paint.blocks(),
                LayeredVoxelStore.computeGeometryFingerprint(voxels), LayeredVoxelStore.computeMaterialFingerprint(paint.blocks()));
        var measured = realizedStep(spec, voxels, support);
        if (budget.isCancelled() || budget.remainingTimeMs() <= 0) throw new IllegalStateException("Task cancelled or expired");
        measured = new MasterPlan.ModuleSpec(id, measured.name(), measured.purpose(), measured.bounds(), measured.dependsOn(),
                measured.inputAnchors(), List.copyOf(anchors.values()), measured.terrainConstraint(), measured.acceptanceCriteria(), measured.defaultCameraPreset());
        return new PreparedEdit(layer, measured, uses, paint, clipped);
    }

    private String commitEdit(PreparedEdit edit) {
        var layer = edit.layer();
        var id = layer.moduleId();
        var base = store.getAcceptedLayer(id);
        var drift = store.commitCandidate(layer);
        acceptedSpecs.put(id, edit.spec());
        workshop.failed.remove(id);
        workshop.imports.put(id, edit.uses());
        workshop.bindings.put(id, edit.paint().pins());
        moduleReviews.put(id, "Director edit; optional visual feedback");
        var name = scriptFilename(id, layer.version());
        workspace.write(name, layer.script());
        workspace.write(id + "-v" + layer.version() + "-palette.json", AgentWorkspace.json(layer.palette()));
        report("[施工 " + id + "] 已提交 " + layer.voxels().size() + " 格，正在更新预览。");
        return name + " " + workshop.changes(base, layer) + " clipped=" + edit.clipped() + " anchor drift=" + drift + "\n" + abbreviated(edit.paint().report(), 2600);
    }

    private String connectionNotes() {
        var anchors = store.getAcceptedAnchorsSnapshot();
        var missing = new ArrayList<String>();
        for (var step : acceptedSpecs.values()) {
            for (String name : step.inputAnchors()) if (!anchors.containsKey(name)) missing.add(step.id() + ":" + name);
            for (String dep : step.dependsOn()) if (!acceptedSpecs.containsKey(dep)) missing.add(step.id() + ":" + dep);
        }
        return missing.isEmpty() ? "" : "\nAdvisory only: unresolved connections " + missing;
    }

    /** Run related revisions on a private overlay. A failed script never publishes a partial scene. */
    private String editScene(JsonObject action, int turn) {
        var changes = action.getAsJsonArray("changes");
        if (changes.size() < 1 || changes.size() > 5) throw new IllegalArgumentException("Supply 1..5 revisions");
        var preview = new LayeredVoxelStore(terrain);
        store.getAcceptedLayersSnapshot().values().forEach(preview::commitCandidate);
        preview.mergeSharedPalette(store.getSharedPaletteSnapshot());
        var edits = new LinkedHashMap<String, PreparedEdit>();
        int version = startingLayerVersion + turn * 32 + 1;
        try {
            for (var item : changes) {
                var change = item.getAsJsonObject();
                String id = targetId(change);
                if (edits.containsKey(id) || !acceptedSpecs.containsKey(id) || drafts.containsKey(id)) {
                    throw new IllegalArgumentException("Use distinct accepted layers: " + id);
                }
                var spec = acceptedSpecs.get(id);
                stageSource(change, id, version);
                var support = declaredSupportModes.getOrDefault(id, "");
                if (change.has("step")) {
                    var fields = change.getAsJsonObject("step");
                    fields.addProperty("id", id);
                    spec = parseStep(fields, new JsonObject(), support, spec);
                }
                var edit = prepareEdit(preview, change, spec, preview.getAcceptedLayer(id), support, version++, false);
                edits.put(id, edit);
                preview.commitCandidate(edit.layer());
            }
        } catch (RuntimeException ex) {
            String saved = workshop.failed.values().stream().map(GeometryDraft::filename).toList().toString();
            String message = "Scene unchanged; staged files " + saved + ". Retry changes with file or edits. " + ex.getMessage();
            memory.failed("edit_scene", message);
            throw new IllegalArgumentException(message, ex);
        }
        var refs = new ArrayList<MasterProjectArchive.LayerRef>();
        if (archive != null) {
            try {
                for (var edit : edits.values()) refs.add(archive.writeLayer(projectId, edit.layer()).withSource(
                        edit.uses(), edit.paint().pins(), declaredSupportModes.getOrDefault(edit.layer().moduleId(), ""), edit.spec()));
            } catch (IOException e) { throw new IllegalStateException("Cannot save revisions", e); }
        }
        if (budget.isCancelled() || budget.remainingTimeMs() <= 0) throw new IllegalStateException("Task cancelled or expired");
        var feedback = new StringBuilder("Accepted revisions: ");
        for (var edit : edits.values()) {
            String id = edit.layer().moduleId();
            feedback.append(abbreviated(commitEdit(edit), 950)).append('\n');
            if (world != null) feedback.append(world.changes(edit.layer().compiledBlocks()).note());
            pendingReasons.remove(id);
            memory.changed(id);
        }
        memory.changed("edit_scene");
        layerFiles.addAll(refs);
        refs.forEach(ref -> activeLayerFiles.put(ref.stepId(), ref));
        sceneVersion++;
        observations.clear();
        workspace.write("layout-modules.json", AgentWorkspace.json(acceptedSpecs));
        if (!saveProject(null, "Revised " + edits.keySet(), false)) return "Previous checkpoint retained";
        publishCurrentPreview();
        if (options.enableVisualReview() && !Boolean.FALSE.equals(booleanValue(action, "capture")) && budget.getRemainingApiCalls() > 0) {
            try { feedback.append(editPreview(action)); }
            catch (RuntimeException e) { feedback.append("Optional view unavailable"); }
        }
        return feedback + connectionNotes();
    }

    private GeometryDraft source(String id, JsonObject request) {
        if (request.has("name")) return workshop.library(text(request, "name", ""));
        var bad = workshop.failed.get(id);
        if (bad != null && text(request, "file", bad.filename()).equals(bad.filename())) return bad;
        var layer = drafts.containsKey(id) ? drafts.get(id).layer() : store.getAcceptedLayer(id);
        if (layer == null) throw new IllegalArgumentException("No script for " + id);
        return new GeometryDraft(scriptFilename(id, layer.version()), layer.script());
    }

    private String versions(JsonObject action) {
        String id = targetId(action);
        var current = store.getAcceptedLayer(id);
        if (archive == null || current == null) throw new IllegalArgumentException("No archived accepted step " + id);
        var versions = new ArrayList<Integer>();
        for (var ref : layerFiles) if (ref.stepId().equals(id) && !ref.draft()) versions.add(ref.version());
        java.util.Collections.reverse(versions);
        int start = Math.max(0, Math.min(versions.size(), action.has("offset") ? action.get("offset").getAsInt() : 0));
        int end = Math.min(versions.size(), start + 40);
        return id + " current=" + current.version() + " versions=" + versions.subList(start,end)
                + (end < versions.size() ? " next_offset=" + end : "");
    }

    private MasterProjectArchive.LayerRef versionRef(String id, JsonObject action) {
        if (archive == null || store.getAcceptedLayer(id) == null || !action.has("version"))
            throw new IllegalArgumentException("Provide step_id and a saved version number from versions");
        int version = Integer.parseInt(action.get("version").getAsString().replaceFirst("^v", ""));
        return layerFiles.stream().filter(ref -> !ref.draft() && ref.stepId().equals(id) && ref.version() == version)
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown version for " + id));
    }

    private LayeredVoxelStore.ModuleLayer historical(MasterProjectArchive.LayerRef ref) {
        try { return archive.loadLayer(projectId, ref); }
        catch (IOException ex) { throw new IllegalArgumentException("Cannot read archived version: " + ex.getMessage()); }
    }

    private String compareVersion(JsonObject action) {
        String id = targetId(action);
        var old = historical(versionRef(id, action));
        var current = store.getAcceptedLayer(id);
        return "v" + old.version() + " -> current v" + current.version() + " " + ArchitectWorkshop.difference(old, current);
    }

    private PreparedEdit restoreEdit(MasterProjectArchive.LayerRef ref, int version, MasterPlan.ModuleSpec fallback, String support) {
        var saved = historical(ref);
        var layer = new LayeredVoxelStore.ModuleLayer(ref.stepId(), version, saved.script(), saved.voxels(),
                saved.measuredAnchors(), saved.palette(), saved.compiledBlocks(), saved.geometryFingerprint(), saved.materialFingerprint());
        var spec = ref.spec() == null ? realizedStep(fallback, saved.voxels(), support) : ref.spec();
        var pins = ref.pins() == null ? Map.<String,String>of() : ref.pins();
        var uses = ref.imports() == null ? workshop.imports.getOrDefault(ref.stepId(), List.of()) : ref.imports();
        return new PreparedEdit(layer, spec, uses, new ArchitectWorkshop.Paint(layer.compiledBlocks(), pins,
                "Restored saved blocks and script from v" + ref.version() + (ref.pins() == null ? " (legacy: historical pins unknown)" : "")), 0);
    }

    private String queryLabel(JsonObject request) {
        return switch (text(request, "action", "")) {
            case "read_script" -> "读取脚本「" + text(request, "name", actionStepId(request)) + "」";
            case "list_files" -> "列出项目文件";
            case "read_file" -> "读取文件 " + abbreviated(text(request, "path", ""), 48);
            case "terrain" -> "踏勘地形";
            case "world" -> "读取世界方块与剖面";
            case "survey" -> "检查建筑高度与净空";
            case "inspect" -> "检查「" + actionStepId(request) + "」";
            case "versions" -> "列出历史版本";
            case "compare_version" -> "比较版本差异";
            case "find_materials" -> "查询材料 " + text(request, "query", "");
            case "batch" -> request.getAsJsonArray("queries").asList().stream()
                    .map(q -> q.isJsonObject() && !"batch".equals(text(q.getAsJsonObject(), "action", ""))
                            ? queryLabel(q.getAsJsonObject()) : "无效查询").distinct().collect(java.util.stream.Collectors.joining("、"));
            default -> "项目查询";
        };
    }

    private String query(JsonObject action) {
        String tool = text(action, "action", "");
        if (tool.equals("read_file") && text(action, "path", "").endsWith(".png")) return projectFileTool(tool, action);
        // Acquired blocks and the current resource-pack samples change independently of scene edits.
        if (tool.equals("find_materials")) return memory.materials(action, executeQuery(action));
        return memory.query(action, () -> executeQuery(action));
    }

    private String executeQuery(JsonObject action) {
        String tool = text(action, "action", "");
        return switch (tool) {
            case "terrain" -> inspectTerrain(action);
            case "inspect" -> inspectModule(actionStepId(action));
            case "list_files", "read_file" -> projectFileTool(tool, action);
            case "read_script" -> source(actionStepId(action), action).readPage(action);
            case "versions" -> versions(action);
            case "compare_version" -> compareVersion(action);
            case "find_materials" -> ArchitectWorkshop.find(action, options.paletteScope(), options.acquiredBlocks().get());
            case "world" -> {
                if (world == null) throw new IllegalArgumentException("World reference mode is off");
                yield world.query(action);
            }
            case "survey" -> SiteSurvey.describe(action, innerBox, terrain, store.compositeCompiledBlocks(false), world);
            case "site_map" -> SiteMapRenderer.render(innerBox, terrain, world, store, action);
            case "audit" -> SpatialAudit.formatSceneAudit(store, innerBox, terrain, world);
            default -> throw new IllegalArgumentException("Not a read-only tool: " + tool);
        };
    }

    private String batch(JsonObject action) {
        var requests = action.getAsJsonArray("queries");
        if (requests.isEmpty() || requests.size() > 5) throw new IllegalArgumentException("Use 1..5 queries");
        StringBuilder results = new StringBuilder();
        for (var request : requests) {
            try {
                results.append(query(request.getAsJsonObject())).append('\n');
            } catch (RuntimeException error) {
                results.append("Query error: ").append(error.getMessage()).append('\n');
            }
            if (results.length() > 18000) return abbreviated(results.toString(), 18000) + " [batch truncated]";
        }
        return results.toString();
    }

    private static String actionStepId(JsonObject action) {
        return text(action, "step_id", text(action, "module_id", ""));
    }

    private MasterPlan.ModuleSpec parseStep(JsonObject spec, JsonObject constraint, String mode,
                                            @Nullable MasterPlan.ModuleSpec prior) {
        Boolean groundAccess = booleanValue(constraint, "require_ground_access");
        boolean requireAccess = groundAccess != null ? groundAccess
                : prior == null || prior.terrainConstraint().requireGroundAccess();
        var terrainPolicy = new MasterPlan.TerrainConstraint(mode, 0, 0, 0, 0,
                "floating_special".equals(mode), requireAccess);
        var step = MasterPlan.parseAdaptiveStep(spec, innerBox, terrainPolicy);
        if (prior != null) {
            step = new MasterPlan.ModuleSpec(step.id(), text(spec, "name", prior.name()), text(spec, "purpose", prior.purpose()),
                    step.bounds(), spec.has("depends_on") ? step.dependsOn() : prior.dependsOn(),
                    spec.has("input_anchors") ? step.inputAnchors() : prior.inputAnchors(),
                    spec.has("output_anchors") ? step.outputAnchors() : prior.outputAnchors(), terrainPolicy,
                    spec.has("acceptance_criteria") ? step.acceptanceCriteria() : prior.acceptanceCriteria(),
                    text(spec, "camera_preset", prior.defaultCameraPreset()));
        }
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
        if (voxels.isEmpty()) return step;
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
        var draft = drafts.get(id);
        if (draft != null) {
            var layer = draft.layer();
            if (!observations.add("inspect-draft/" + id + "/" + layer.version())) {
                throw new IllegalArgumentException("This draft version was already inspected.");
            }
            return "UNACCEPTED DRAFT " + id + " v" + layer.version()
                    + "\n" + AgentWorkspace.json(draft.spec())
                    + "\nMeasured anchors: " + AgentWorkspace.json(layer.measuredAnchors())
                    + "\nSCRIPT EXCERPT (full script available to revise):\n" + abbreviated(layer.script(), 4500);
        }
        var layer = store.getAcceptedLayer(id);
        if (layer == null) throw new IllegalArgumentException("Unknown step: " + id);
        if (store.getAcceptedLayer(id) == null) throw new IllegalArgumentException("Unknown step: " + id);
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
                "review", moduleReviews.getOrDefault(id, "review status unavailable")));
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
                List.copyOf(layerFiles), List.copyOf(shots), turns, summary).withDrafts(List.copyOf(draftFiles.values()))
                .withSources(workshop.libraries, workshop.imports, workshop.bindings)
                .withConversation(memory.transcriptSnapshot(), activeSystemPromptHash);
    }

    private static String promptDigest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean saveProject(@Nullable LayeredVoxelStore.ModuleLayer layer, String summary, boolean finishing) {
        if (archive == null) return true;
        if (budget.isCancelled()) return false;
        try {
            if (layer != null) {
                String id = layer.moduleId();
                var ref = archive.writeLayer(projectId, layer).withSource(workshop.imports.getOrDefault(id, List.of()),
                        workshop.bindings.getOrDefault(id, Map.of()), declaredSupportModes.getOrDefault(id, ""), acceptedSpecs.get(id));
                layerFiles.add(ref);
                activeLayerFiles.put(ref.stepId(), ref);
            }
            List<MasterProjectArchive.Turn> turns = new ArrayList<>(priorTurns);
            if (sceneVersion > startingVersion || finishing) turns.add(new MasterProjectArchive.Turn(currentRequest, summary));
            var manifest = projectManifest(List.copyOf(turns), summary);
            var previous = checkpoint;
            if (budget.isCancelled()) return false;
            var saved = archive.save(previous == null ? null : previous.checkpoint(), manifest, terrain, () -> !budget.isCancelled(), turnId);
            checkpoint = new MasterProjectArchive.Snapshot(saved, manifest, terrain, store.getAcceptedLayersSnapshot(),
                    List.copyOf(drafts.values()));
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
            var saved = archive.save(previous.checkpoint(), manifest, terrain, () -> !budget.isCancelled(), turnId);
            checkpoint = new MasterProjectArchive.Snapshot(saved, manifest, terrain, previous.layers(), previous.drafts());
            return true;
        } catch (IOException e) {
            shots.remove(shots.size() - 1);
            SmartBuilderDebugLog.logError("Could not index a Ponder view for " + projectId, e);
            return false;
        }
    }

    private String editPreview(JsonObject action) {
        return Boolean.TRUE.equals(booleanValue(action, "projection")) ? projection(action) : views(action);
    }

    private String projection(JsonObject action) {
        List<VoxelProjection.Face> faces;
        try {
            faces = action.has("faces") ? action.getAsJsonArray("faces").asList().stream()
                    .map(f -> VoxelProjection.Face.valueOf(f.getAsString().toUpperCase(Locale.ROOT))).toList()
                    : List.of(VoxelProjection.Face.SOUTH, VoxelProjection.Face.EAST, VoxelProjection.Face.NORTH, VoxelProjection.Face.TOP);
        } catch (RuntimeException badFace) {
            throw new IllegalArgumentException("Use faces from south, east, north, west, top");
        }
        boolean compare = Boolean.TRUE.equals(booleanValue(action, "compare_reference"));
        String note = "Accepted scene v" + sceneVersion + " orthographic views in row order: " + faces
                + ". Approximate full cubes, nearest non-air color, no terrain or lighting.";
        if (faces.isEmpty() || faces.size() > 4) throw new IllegalArgumentException("Choose 1..4 faces");
        try {
            nextImage = VoxelProjection.encode(store.compositeCompiledBlocks(false), faces);
        } catch (IOException e) {
            throw new IllegalArgumentException("Projection unavailable: " + e.getMessage(), e);
        }
        nextOverview = false;
        if (compare && referenceImage != null) {
            try {
                nextImage = joinViews(List.of(referenceImage, nextImage));
                note = "Left: player reference. Right: " + note;
            } catch (IOException | IllegalArgumentException e) {
                note += " Reference comparison unavailable.";
            }
        } else if (compare) note += " No reference attached to this request.";
        return note;
    }

    private String views(JsonObject action) {
        var cameras = action.has("cameras") ? action.getAsJsonArray("cameras").asList() : List.<JsonElement>of(action);
        if (cameras.isEmpty() || cameras.size() > 4) throw new IllegalArgumentException("Use 1..4 cameras");
        var captions = new ArrayList<String>();
        var frames = new ArrayList<String>();
        boolean firstOverview = false;
        for (var element : cameras) {
            if (budget.isCancelled() || budget.remainingTimeMs() <= 0) break;
            nextImage = null;
            try {
                var camera = element.getAsJsonObject();
                String caption = captureScene(text(camera, "step_id", actionStepId(action)),
                        PonderCaptureCoordinator.CameraPreset.parse(text(camera, "camera_preset", "")),
                        parseOptionalFloat(camera, "yaw"), parseOptionalFloat(camera, "pitch"), parseOptionalFloat(camera, "zoom"), parseCameraFocus(camera), false,
                        Boolean.TRUE.equals(booleanValue(camera, "original")), ReviewView.parse(camera));
                if (nextImage != null) {
                    if (frames.isEmpty()) firstOverview = nextOverview;
                    frames.add(nextImage);
                    caption = "Panel " + frames.size() + ": " + caption;
                }
                captions.add(caption);
            } catch (RuntimeException error) {
                if (cameras.size() == 1) throw error;
                captions.add("Skipped camera: " + error.getMessage());
            }
        }
        nextImage = frames.isEmpty() ? null : frames.get(0);
        nextOverview = firstOverview;
        if (frames.size() > 1) {
            try {
                nextImage = joinViews(frames);
                nextOverview = false;
                captions.add("Panels shown left to right, then top to bottom.");
            } catch (IOException | IllegalArgumentException ex) {
                captions.add("Could not combine screenshots. Only the first view is attached.");
            }
        }
        return String.join("\n", captions);
    }

    static String joinViews(List<String> images) throws IOException {
        if (images.size() < 2 || images.size() > 4) throw new IllegalArgumentException("Use 2..4 panels");
        var sheet = new java.awt.image.BufferedImage(2048, images.size() <= 2 ? 768 : 1536, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = sheet.createGraphics();
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            for (int i = 0; i < images.size(); i++) {
                var bytes = java.util.Base64.getDecoder().decode(images.get(i));
                var frame = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                if (frame == null) throw new IOException("Invalid Ponder image");
                double scale = Math.min(1024.0 / frame.getWidth(), 768.0 / frame.getHeight());
                int width = (int) (scale * frame.getWidth()), height = (int) (scale * frame.getHeight());
                g.drawImage(frame, i % 2 * 1024 + (1024 - width) / 2, i / 2 * 768 + (768 - height) / 2, width, height, null);
            }
        } finally {
            g.dispose();
        }
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(sheet, "png", out);
        return java.util.Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private String captureScene(String id, PonderCaptureCoordinator.CameraPreset preset,
                                @Nullable Float yaw, @Nullable Float pitch, @Nullable Float zoom,
                                @Nullable CameraFocus focus, boolean finalReview, boolean original, ReviewView view) {
        if (acceptedOrder.isEmpty() && id.isBlank()) original = true;
        if (original && !view.terrain()) throw new IllegalArgumentException("Original view requires terrain");
        if (original) id = "";
        var draft = finalReview ? null : drafts.get(id);
        var layer = draft == null ? store.getAcceptedLayer(id) : draft.layer();
        if (!id.isBlank() && layer == null) throw new IllegalArgumentException("Unknown step: " + id);
        String key = (original ? "original/" : finalReview ? "finish-view/" : "view/") + id + "/" + preset + "/" + yaw + "/" + pitch + "/" + zoom + "/" + focus + "/" + view;
        if (!bypassViewDedup && observations.contains(key)) return "This view was already requested for the current scene. Change the angle or decide the next action.";
        store.setActiveCandidate(draft == null ? null : draft.layer());
        Map<BlockPos, BlockState> blocks = original ? Map.of() : store.compositeCompiledBlocks(draft != null);
        store.setActiveCandidate(null);
        var spec = draft == null ? acceptedSpecs.get(id) : draft.spec();
        var cap = requestCaptureWithTimeout(original ? "original" : layer == null ? "panorama" : id, layer == null ? sceneVersion : layer.version(), preset,
                focus != null ? focusWorldBox(focus) : world != null && layer == null && (original || blocks.isEmpty())
                        ? world.outer() : layer == null ? computeCompositeWorldBox(blocks) : computeRealizedWorldBox(spec, layer.voxels()),
                focus != null || layer == null ? null : findPrimaryAnchorWorldPos(spec, layer.measuredAnchors()),
                layer == null ? "south" : findPrimaryAnchorFacing(spec, layer.measuredAnchors()),
                view.terrain(), blocks, yaw, pitch, zoom, view);
        if (!drafts.isEmpty()) publishCurrentPreview();
        if (!cap.isSuccess()) return "Ponder capture unavailable: " + cap.failureReason();
        observations.add(key);
        nextImage = cap.pngBase64();
        nextOverview = !finalReview && view.equals(ReviewView.DEFAULT) && focus == null && zoom == null && switch (preset) {
            case OBLIQUE_OVERVIEW, BACK_OVERVIEW, TOP_DOWN -> true;
            default -> false;
        };
        var archived = archiveView(cap);
        if (archived != null && checkpoint != null && !saveShotIndex()) {
            return "Attached the new Ponder view. It could not be archived.";
        }
        return "Attached Ponder view of " + (original ? "original world" : draft == null ? "accepted scene v" + sceneVersion : "unaccepted draft v" + layer.version())
                + " target=" + id + " preset=" + cap.preset()
                + (archived == null ? "" : " file=captures/" + archived.id() + ".png")
                + (view.eye() != null ? " perspective eye=" + view.eye() + " look_at=" + view.target() + " fov=" + view.fov()
                        : " actual yaw=" + cap.actualYaw() + " pitch=" + cap.actualPitch() + " zoom=" + cap.actualZoom());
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

    private Map<String, MasterPlan.AnchorSpec> collectAnchors(MasterPlan.ModuleSpec module,
                                                           RhinoModuleExecutor.ModuleExecResult exec,
                                                           LayeredVoxelStore.LayeredSiteView siteView) {
        Map<String, MasterPlan.AnchorSpec> anchors = new LinkedHashMap<>();
        for (var anchor : module.outputAnchors()) anchors.put(anchor.name(), anchor);
        anchors.putAll(exec.declaredAnchors());
        for (var anchor : anchors.values()) {
            if (siteView.upstreamAnchors().containsKey(anchor.name())) {
                throw new IllegalArgumentException("锚点名称已由其他步骤占用：" + anchor.name());
            }
            if (!terrain.inXZ(anchor.x(), anchor.z()) || anchor.y() < 0 || anchor.y() >= innerBox.sizeY()) {
                throw new IllegalArgumentException("锚点超出选区：" + anchor.name() + " " + anchor.toLocalPos().toShortString());
            }
        }
        return anchors;
    }

    private record LlmCallAttempt(OpenAiArchitectClient.LlmCallResult result, String sentUserText) {}

    @Nullable
    private LlmCallAttempt callLlmBudgeted(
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
        int connectionRetries = 0;
        int httpRetries = 0;
        int emptyRetries = 0;
        while (true) {
            int inputTokens = estInputTokens + (requestText.length() - userText.length()) / 3;
            var decision = budget.checkCanCall(inputTokens, moduleId + "/" + stage);
            if (!decision.allowed()) {
                stop(decision.stopReason());
                return null;
            }

            long started = System.nanoTime();
            try {
                var future = llm.complete(messages, requestText, imageBase64, progress);
                var result = await(future, budget.remainingTimeMs());
                budget.recordCall(moduleId, stage, attempt, result.promptTokens(), result.completionTokens(),
                        result.usageReported(), result.elapsedMs(), result.cachedPromptTokens());
                workspace.recordResponse(budget.getApiCallsUsed(), moduleId, stage, attempt, messages, requestText,
                        imageBase64 != null, result.content());
                return new LlmCallAttempt(result, requestText);
            } catch (Exception error) {
                Throwable cause = error;
                while ((cause instanceof java.util.concurrent.ExecutionException
                        || cause instanceof java.util.concurrent.CompletionException) && cause.getCause() != null) {
                    cause = cause.getCause();
                }
                String failedStage = stage + "_ERR";
                SmartBuilderDebugLog.logError("MasterAgent LLM call failed (" + moduleId + "/" + stage + ")", cause);
                if (cause instanceof OpenAiArchitectClient.ConnectionFailure failure) {
                    if (failure.requestStarted()) {
                        budget.recordCall(moduleId, failedStage, attempt, inputTokens, 0, false, 0);
                        workspace.recordResponse(budget.getApiCallsUsed(), moduleId, failedStage, attempt, messages, requestText,
                                imageBase64 != null, cause.toString());
                    }
                    if (connectionRetries < ModelRetryPolicy.MAX_RETRIES && !budget.isCancelled() && budget.remainingTimeMs() > 0) {
                        int retry = ++connectionRetries;
                        report("[大师Agent] 模型连接中断，正在重连 " + retry + "/" + ModelRetryPolicy.MAX_RETRIES + "（" + stage + "）。");
                        if (!waitForRetry(Math.min(2_000L, 250L * retry), null)) {
                            stop(budget.isCancelled() ? "任务已被用户取消" : "达到整项任务截止时间");
                            return null;
                        }
                        continue;
                    }
                    // Handshake failures never reached the model. Keep a final failure record without charging tokens.
                    if (!failure.requestStarted()) budget.recordCall(moduleId, failedStage, attempt, 0, 0, false, 0);
                } else if (cause instanceof OpenAiArchitectClient.EmptyModelResponseException empty) {
                    var usage = empty.usage();
                    budget.recordCall(moduleId, failedStage, attempt, usage.promptTokens(), usage.completionTokens(),
                            usage.usageReported(), usage.elapsedMs(), usage.cachedPromptTokens());
                } else {
                    // A rejected HTTP request consumes an attempt, not a successful model generation.
                    budget.recordCall(moduleId, failedStage, attempt,
                            cause instanceof OpenAiArchitectClient.HttpFailure ? 0 : inputTokens, 0, false,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                }
                if (!(cause instanceof OpenAiArchitectClient.ConnectionFailure failure && failure.requestStarted())) {
                    workspace.recordResponse(budget.getApiCallsUsed(), moduleId, failedStage, attempt, messages, requestText,
                            imageBase64 != null, cause.toString());
                }
                if (cause instanceof OpenAiArchitectClient.HttpFailure http && !budget.isCancelled()) {
                    int retry = httpRetries + 1;
                    long delay = ModelRetryPolicy.httpDelayMs(http, retry, System.currentTimeMillis());
                    if (delay >= 0) {
                        var remaining = budget.checkCanCall(inputTokens, moduleId + "/" + stage);
                        if (!remaining.allowed()) {
                            stop("HTTP " + http.status() + "：" + remaining.stopReason());
                            return null;
                        }
                        if (delay >= budget.remainingTimeMs()) {
                            stop("HTTP " + http.status() + "：重试等待时间超过任务剩余时间，已保留施工进度。");
                            return null;
                        }
                        httpRetries = retry;
                        String label = "HTTP " + http.status() + (http.status() == 429 ? " 上游限流" : " 服务暂不可用")
                                + "，重试 " + retry + "/" + ModelRetryPolicy.MAX_RETRIES;
                        SmartBuilderDebugLog.logInfo("[MasterAgent " + budget.taskId() + "] " + label + " delayMs=" + delay);
                        if (!waitForRetry(delay, label)) {
                            stop(budget.isCancelled() ? "任务已被用户取消" : "达到整项任务截止时间");
                            return null;
                        }
                        continue;
                    }
                }
                if (emptyRetries < ModelRetryPolicy.MAX_EMPTY_RETRIES && cause instanceof OpenAiArchitectClient.EmptyModelResponseException empty
                        && empty.canRetry() && !budget.isCancelled()) {
                    report("[大师Agent] 模型没有返回可用结果，正在重试当前步骤 " + (++emptyRetries) + "/" + ModelRetryPolicy.MAX_EMPTY_RETRIES + "。");
                    requestText = userText + "\nThe previous response had no final output. Return the required answer directly and concisely.";
                    continue;
                }
                stop(budget.isCancelled() ? "任务已被用户取消" : budget.remainingTimeMs() <= 0
                        ? "达到整项任务截止时间" : cause instanceof OpenAiArchitectClient.ConnectionFailure
                        ? "模型连接失败，已尝试重连 " + connectionRetries + " 次（" + stage + "）：" + cause.getMessage()
                        : "模型请求失败" + (httpRetries == 0 ? "" : "（已重试 " + httpRetries + " 次）") + ": " + cause.getMessage());
                return null;
            }
        }
    }

    private boolean waitForRetry(long waitMs, @Nullable String label) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        long shown = -1;
        while (!budget.isCancelled() && budget.remainingTimeMs() > 0) {
            long left = end - System.nanoTime();
            if (left <= 0) return true;
            long seconds = TimeUnit.NANOSECONDS.toSeconds(left - 1) + 1;
            if (label != null && seconds != shown) {
                shown = seconds;
                report("[STREAM]" + label + "，" + seconds + " 秒后继续当前步骤（已完成 " + acceptedOrder.size() + " 项）。");
            }
            long slice = Math.min(100L, Math.min(budget.remainingTimeMs(), TimeUnit.NANOSECONDS.toMillis(left) + 1));
            try {
                Thread.sleep(slice);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                budget.cancel();
                return false;
            }
        }
        return false;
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
            @Nullable Float customZoom, ReviewView view
    ) {
        try {
            if (budget.isCancelled() || budget.remainingTimeMs() <= 0) throw new TimeoutException();
            var capture = await(captureGateway.captureView(
                            taskId, moduleId, candidateVersion, preset,
                            worldFocusBox, worldTargetAnchor, anchorFacing, includeTerrain, compositeBlocks,
                            customYaw, customPitch, customZoom, view), Math.min(budget.remainingTimeMs(), options.captureTimeoutMs()));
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

    @Nullable
    private static CameraFocus parseCameraFocus(JsonObject reply) {
        if (!(reply.get("focus") instanceof JsonObject focus)) return null;
        try {
            int radius = focus.has("radius") ? integer(focus, "radius") : 12;
            return new CameraFocus(new BlockPos(integer(focus, "x"), integer(focus, "y"), integer(focus, "z")),
                    net.minecraft.util.Mth.clamp(radius, 4, 32));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private SelectionBox focusWorldBox(CameraFocus focus) {
        BlockPos pos = focus.localCenter();
        if (world != null && world.local().contains(pos)) {
            BlockPos center = innerBox.min().offset(pos);
            int r = focus.radius();
            return new SelectionBox(center.offset(-r,-r,-r), center.offset(r,r,r));
        }
        BlockPos center = innerBox.min().offset(net.minecraft.util.Mth.clamp(pos.getX(), 0, innerBox.sizeX() - 1),
                net.minecraft.util.Mth.clamp(pos.getY(), 0, innerBox.sizeY() - 1), net.minecraft.util.Mth.clamp(pos.getZ(), 0, innerBox.sizeZ() - 1));
        int radius = focus.radius();
        return new SelectionBox(center.offset(-radius, -radius, -radius), center.offset(radius, radius, radius));
    }

    @Nullable
    private static Float parseOptionalFloat(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            float value = obj.get(key).getAsFloat();
            return Float.isFinite(value) ? value : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String buildSummaryText(String summary) {
        StringBuilder sb = new StringBuilder();
        if (!drafts.isEmpty()) sb.append("已保留待验收草稿 ").append(drafts.keySet()).append("，可继续修改。\n");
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
            accepted = checkpoint == null ? new LayeredVoxelStore(terrain) : checkpoint.restoreStore(terrain);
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

        // Keep the draft on screen. Returned and exported blocks come from the accepted checkpoint.
        if (!drafts.isEmpty()) {
            publishCurrentPreview();
        } else if (!budget.isCancelled() && !compiledBlocks.isEmpty()) {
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

    private void publishCurrentPreview() {
        if (budget.isCancelled()) return;
        var latest = drafts.isEmpty() ? null : new ArrayList<>(drafts.values()).get(drafts.size() - 1).layer();
        store.setActiveCandidate(latest);
        try {
            String label = latest == null ? "[预览] 已验收场景"
                    : "[预览] 待验收草稿 " + latest.moduleId() + " v" + latest.version();
            captureGateway.publishLivePreview(label, store.compositeCompiledBlocks(latest != null),
                    store.toCompositeScriptResult(latest != null), store.getSharedPaletteSnapshot());
        } finally {
            store.setActiveCandidate(null);
        }
    }

    private void report(String msg) {
        if (progress != null) progress.accept(msg);
    }

    // ==================== Concise Modular Prompts ====================

    private String buildDecisionPrompt() {
        return """
                You are the SmartBuilder building agent. Design only Minecraft architecture and its site connections.
                Preserve existing terrain and routes. Decide ONE next action using the actual current scene and tool results.
                Choose when to plan, inspect, build, compare or restore. Update the design as
                construction reveals new constraints. Work on one evolving scene. Pick the next change yourself: establish
                the main form, connect built areas, or refine a previous part. Choose the scope and order from the design.
                Treat a step ID as a revision handle. Every step uses the same coordinates and may span the player selection.
                Do not pre-allocate construction zones, step counts or bounding boxes.
                In the overall plan, describe the intended scale and what would make the scene feel complete for the player.
                Distinguish facing from width: east/west-facing gates span Z. For monumental structures favor the long axis for width unless the player or site suggests otherwise.
                Use the selection size and terrain as design context. Preserve useful open space and take advantage of
                suitable land. For a settlement-scale request, consider distinct places, a public focus, useful buildings
                and connected exterior spaces. Choose features that fit the request, including any explicitly small scale.
                Judge completion against the player request. Use the views, version history and material changes as needed.
                Return one JSON action, optionally followed by its fenced JS. Optional plan on any action: {"title":"...","summary":"...","global_style":"...",
                "layout":"...","shared_part_tags":{"tag":"purpose"}}. It contains no predefined module list.

                %s

                Step fields: id (snake_case), name and purpose. Include only relevant optional fields: depends_on [step ids],
                input_anchors [existing anchor names], output_anchors [{name,x,y,z,role,facing}], camera_preset.
                Write coordinates relative to the player selection (0 through size-1 on each axis).
                Ground samples can be negative when terrain lies below the selection. Actual writes must stay inside it.
                Walkable anchors use PLAYER FOOT Y. Use the same anchor coordinates on both sides of a connection.
                Consult terrain for difficult sites.
                Write executable code at your chosen position. Do not delegate the design through instructions.
                Use revise for targeted script edits and repaint for material changes. If work is still incomplete when
                finishing, use partial=true and explain why.
                Finish when the whole design meets the player's request. Use inspection or targeted views when useful.
                """.formatted(MasterArchitectSkill.planningTools()) + drawingApi();
    }

    private String worldTools() {
        return world == null ? "" : """
                WORLD REFERENCE: Design around the actual 3D site, matching existing shapes, openings and paths.
                Preserve existing blocks unless the player asks to change them. Only emit your changes. A heightmap
                can mistake roofs for ground. The original world is frozen at this player turn, before project edits.
                Reads can reach the outer bounds including negative coordinates. Write only in the inner box.
                - {"action":"world","x":0,"y":1,"z":0} gives block ID and properties. Also works in batch.
                - world with min_x,min_y,min_z,max_x,max_y,max_z instead gives XYZ slices (<=2048 cells and <=64
                  per axis, larger boxes return counts). Set one min=max for a section. ? is unknown, never assume air.
                - view works before building. Set original:true per camera to see only the original world. Otherwise
                  see project over world. Use TOP_DOWN or focus on local features. survey includes world headroom.
                - JS world.getBlock(x,y,z) returns original ID string, world.getState(x,y,z) property object with
                  string values, both null when unknown. world.isAir/isSolid/isFluid(x,y,z) return booleans, all
                  false when unknown. world.getTopY(x,z) highest known nonair Y incl. fluids or null. For additions
                  use world.isAir and check acceptedAt separately. Use these directly instead of repeated queries.
                """;
    }

    private String drawingApi() {
        return """
                Shared coordinates: SX=%d SY=%d SZ=%d. JavaScript runs in a clean Rhino sandbox per execution.
                """.formatted(innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ()) + worldTools() + RHINO_API;
    }

    private static String scriptFilename(String stepId, int version) {
        return stepId + "-v" + version + ".js";
    }

    private static final Pattern SCRIPT_FENCE = Pattern.compile("```(?:javascript|js|(?=\\s))\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);
    private static final String RHINO_API = """
                Constants: SX, SY, SZ, MIN_X, MAX_X, MIN_Y, MAX_Y, MIN_Z, MAX_Z, PI.
                
                RHINO VOXEL & SITE API:
                - Read-only site & upstream queries:
                  * groundY(x, z) -> current effective ground Y (includes accepted work from other steps)
                  * acceptedAt(x, y, z) -> {shape, tag, stepId, isAir, facing, axis, topHalf, openOrHanging} of another accepted step's edit, or null if none
                  * acceptedStepAt(x, y, z) -> owning stepId string of another accepted step at (x,y,z), or null
                  * listSteps() -> array of accepted upstream step IDs in bottom->top stack order
                  * stepBounds(stepId) -> {stepId, minX, maxX, minY, maxY, minZ, maxZ} of an accepted upstream step, or null
                  * listAnchors() -> array of {name, x, y, z, role, facing} across upstream + current step
                  * origGroundY(x, z) -> original untouched terrain Y (-1 if unknown support)
                  * hasSupport(x, z) -> 1 if known solid support, 0 otherwise
                  * isWater(x, z) -> 1 if water, 0 otherwise
                  * anchor(name) -> {x, y, z, role, facing} of realized upstream anchor (y = player foot Y!)
                  * setAnchor(name, x, y, z, role, facing) -> declare this module's realized anchor (foot Y!)
                    Use dock_landing for dry boat access next to open water. Set its foot Y one or two blocks above waterY.
                - Bulk terrain writes:
                  * fillColumn(x,z,bottom,top,tag) fills an inclusive vertical material band, clipped to the build bounds.
                    It skips all edits from other accepted steps, including AIR clearance. bottom > top is a no-op.
                    Use one call per material band instead of a per-Y loop calling acceptedAt() or set().
                - 19 Block Shapes (use shared semantic part tags, NEVER raw block IDs):
                  set(x,y,z,tag), box(x1,y1,z1,x2,y2,z2,tag), hollowBox(...), clear(x1,y1,z1,x2,y2,z2),
                  pillar(x,y,z,tag,axis), pillarDown(x,startY,z,tag), stairs(x,y,z,tag,facing,half),
                  slab(x,y,z,tag,half), wall(x,y,z,tag), fence(x,y,z,tag), trapdoor(x,y,z,tag,facing,open,half),
                  door(x,y,z,tag,facing), glass(x,y,z,tag), pane(x,y,z,tag), lantern(x,y,z,hanging,tag),
                  torch(x,y,z), pot(x,y,z), leaves(x,y,z,tag), chain(x,y,z), carpet(x,y,z,tag),
                  decor(x,y,z,kind,facing), water(x,y,z), glow(x,y,z,tag)
                  Frame each pane row with full-block jambs at both ends, on the same plane and at every pane Y level.
                  Place slabs, shutters and thin trim outside the jamb positions. Use glass(...) if a pane cannot connect on both sides.
                - Procedural ArchLib Macros:
                  perlin2(x,z), fbm2(x,z,oct,scale), fbm3(x,y,z,oct,scale), hash(x,y,z),
                  ellipsoid(cx,cy,cz,rx,ry,rz,tag,hollow) draws a solid or one-block shell in native code.
                  Use for organic volumes instead of JS triple loops. It overwrites like box; hollow leaves the interior untouched.
                  cylinder(cx,y1,y2,cz,rx,rz,tag,hollow), cone(cx,yBase,cz,rBase,h,tag,hollow), dome(cx,cy,cz,r,tag,hollow),
                  line3d(...), arch(x1,y,z1,x2,z2,h,tag), catenary(x1,y1,z1,x2,y2,z2,sag,tag),
                  stairsLine(x1,y1,z1,x2,y2,z2,width,tag), gableRoof(x1,yBase,z1,x2,z2,overhang,ridgeAxis,roofTag,trimTag),
                  pagodaRoof(cx,yBase,cz,rx,rz,h,curve,roofTag,trimTag), spiralStair(...),
                  tree(x,y,z,style,h,trunkTag,leafTag), waterfall(x,yTop,yBot,z,width), scatter(...)
                
                RULES & PERFORMANCE SAFETY:
                - Use simple `var` and standard indexed `for` loops (Rhino ES6 compatible).
                - Prefer O(volume) construction. Avoid brute-force layout searches and unbounded loops.
                - Directly query `groundY(x,z)`, `origGroundY(x,z)`, `isWater(x,z)`, and `anchor(...)` at your planned footprint and construct the architecture cleanly.
                - NEVER `throw new Error(...)` on minor anchor offsets or terrain variations — adapt gracefully to actual coordinates!
                - Keep doorways/thresholds clear of overhanging eaves (at least 2 blocks headroom above foot Y!).
                """;
}
