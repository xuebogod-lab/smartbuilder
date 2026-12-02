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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Modular Master Architect Agent Orchestrator implementing Sections 1–6 of the specification:
 *
 * Chief Architect Plan (DAG + terrain constraints)
 *  -> Serial Module Loop:
 *       Module JS -> Rhino Sandboxed Execution -> Local Geometry/Terrain/Walkability Validation
 *       -> Module Palette & Real Block Family Compilation
 *       -> Version-Bound Ponder Targeted Screenshot & Multimodal Visual Review
 *       -> Targeted Geometry / Color Rework (with No-Progress & Budget Stop Rules)
 *       -> Commit Layer & Propagate Drifted Anchors
 *  -> Full Panorama & Seam Acceptance
 *  -> Single-Source-of-Truth Compiled BlockState Output for Preview & Diff Blueprint.
 */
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
            @Nullable Player player
    ) {}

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
        this.taskId = "ma-" + UUID.randomUUID().toString().substring(0, 8);
        this.innerBox = innerBox;
        this.terrain = terrain;
        this.llm = llm;
        this.captureGateway = captureGateway;
        this.options = options;
        this.budget = new AgentBudgetTracker(this.taskId, options.budgetConfig());
        this.store = new LayeredVoxelStore(terrain);
        this.progress = progress;
    }

    public String taskId() { return taskId; }
    public AgentBudgetTracker budget() { return budget; }
    public LayeredVoxelStore store() { return store; }

    public void cancel() {
        budget.cancel();
    }

    /**
     * Executes the complete modular Master Architect pipeline synchronously on the caller's background worker thread.
     */
    public MasterRunResult run(String userPrompt, @Nullable String initialScreenshotBase64) {
        report("[大师Agent " + taskId + "] 启动总设计师规划（预算 " + options.budgetConfig().maxApiCalls() + " 次调用）...");

        // 1. Chief Architect Planning (DAG + Terrain Constraints)
        MasterPlan plan = requestAndValidateMasterPlan(userPrompt, initialScreenshotBase64);
        if (plan == null) {
            return buildFinalResult("Master Architecture", "总图规划未能通过校验或达到预算上限：" + earlyStopReason);
        }

        MasterPlan.ValidationResult validation = MasterPlan.validateAndToposort(plan, innerBox);
        List<MasterPlan.ModuleSpec> orderedModules = validation.sortedModules();
        Map<String, MasterPlan.ModuleSpec> moduleById = new LinkedHashMap<>();
        for (MasterPlan.ModuleSpec m : orderedModules) {
            moduleById.put(m.id(), m);
        }

        report("[大师Agent] 总图「" + plan.title() + "」通过校验，共 " + orderedModules.size() + " 个模块："
                + orderedModules.stream().map(MasterPlan.ModuleSpec::id).toList());

        // 2. Serial Topological Module Execution Queue (supports downstream re-queue on anchor drift!)
        Deque<String> queue = new ArrayDeque<>();
        Set<String> inQueue = new LinkedHashSet<>();
        for (MasterPlan.ModuleSpec m : orderedModules) {
            queue.addLast(m.id());
            inQueue.add(m.id());
        }

        Map<String, Integer> moduleVersions = new HashMap<>();
        int maxQueueSteps = Math.max(orderedModules.size() * 3, 12);
        int queueSteps = 0;

        while (!queue.isEmpty() && queueSteps < maxQueueSteps) {
            if (budget.isCancelled()) {
                stoppedEarly = true;
                earlyStopReason = "任务已被用户取消";
                break;
            }
            String modId = queue.pollFirst();
            inQueue.remove(modId);
            MasterPlan.ModuleSpec mod = moduleById.get(modId);
            if (mod == null) continue;
            queueSteps++;

            int nextVer = moduleVersions.getOrDefault(modId, 0) + 1;
            moduleVersions.put(modId, nextVer);

            Set<String> driftedAnchors = new LinkedHashSet<>();
            boolean ok = processSingleModule(plan, mod, nextVer, userPrompt, driftedAnchors);
            if (!ok) {
                if (stoppedEarly) {
                    // Mark remaining unaccepted modules as pending due to budget/timeout
                    pendingReasons.putIfAbsent(modId, earlyStopReason);
                    while (!queue.isEmpty()) {
                        String rem = queue.pollFirst();
                        pendingReasons.putIfAbsent(rem, "前置任务达到上限而跳过: " + earlyStopReason);
                    }
                    break;
                }
                continue;
            }

            // Module accepted! Check if any already-accepted downstream modules depend on drifted anchors -> re-queue them
            LayeredVoxelStore.ModuleLayer accepted = store.getAcceptedLayer(modId);
            if (accepted != null && !acceptedOrder.contains(modId)) {
                acceptedOrder.add(modId);
            }
            pendingReasons.remove(modId);

            if (!driftedAnchors.isEmpty()) {
                for (MasterPlan.ModuleSpec downstream : orderedModules) {
                    if (downstream.id().equals(modId) || inQueue.contains(downstream.id())) continue;
                    boolean alreadyAccepted = store.getAcceptedLayer(downstream.id()) != null;
                    if (!alreadyAccepted) continue; // Not built yet -> will naturally read new anchor when its turn comes
                    boolean impacted = downstream.dependsOn().contains(modId);
                    if (!impacted) {
                        for (String inA : downstream.inputAnchors()) {
                            if (driftedAnchors.contains(inA)) {
                                impacted = true;
                                break;
                            }
                        }
                    }
                    if (impacted && budget.canRetryGeo(downstream.id())) {
                        report("[大师Agent] 因锚点 " + driftedAnchors + " 偏移，重新排队联动修订下游模块 " + downstream.id());
                        queue.addLast(downstream.id());
                        inQueue.add(downstream.id());
                    }
                }
            }
        }

        // 3. Full Panorama & Cross-Module Seam Acceptance
        if (!stoppedEarly && !budget.isCancelled() && !acceptedOrder.isEmpty() && options.enableVisualReview()) {
            runPanoramaReview(plan, moduleById, moduleVersions, userPrompt);
        }

        String summary = buildSummaryText(plan);
        return buildFinalResult(plan.title(), summary);
    }

    // ==================== Stage 1: Chief Architect Planning ====================

    @Nullable
    private MasterPlan requestAndValidateMasterPlan(String userPrompt, @Nullable String initialScreenshot) {
        String terrainJson = terrain.summarizeRegionJson(0, 0, innerBox.sizeX() - 1, innerBox.sizeZ() - 1, 10);
        String sysPrompt = buildChiefArchitectPrompt();
        String userText = "PLAYER REQUEST:\n" + userPrompt
                + "\n\nSITE TERRAIN SUMMARY (local coordinates 0..SX-1, 0..SZ-1):\n" + terrainJson
                + "\n\nDecompose this build into 2 to 5 clean, well-bounded architectural modules with explicit dependencies, "
                + "real walkable anchors (player foot Y!), slope-aware terrain constraints, and shared part tags. Respond ONLY with valid JSON.";

        List<OpenAiArchitectClient.ChatMessage> msgs = new ArrayList<>();
        msgs.add(new OpenAiArchitectClient.ChatMessage("system", sysPrompt));

        for (int attempt = 1; attempt <= 2; attempt++) {
            OpenAiArchitectClient.LlmCallResult res = callLlmBudgeted("chief_architect", "PLAN", attempt, msgs, userText,
                    attempt == 1 ? initialScreenshot : null);
            if (res == null) return null;

            try {
                SmartBuilderDebugLog.logSection("CHIEF ARCHITECT PLAN (attempt=" + attempt + ")", res.content());
                MasterPlan plan = MasterPlan.parse(res.content(), attempt, innerBox, terrain);
                MasterPlan.ValidationResult val = MasterPlan.validateAndToposort(plan, innerBox);
                if (val.valid()) {
                    return plan;
                }
                report("[大师Agent] 总图校验发现问题，正在自动修正: " + val.errors());
                msgs.add(new OpenAiArchitectClient.ChatMessage("user", userText));
                msgs.add(new OpenAiArchitectClient.ChatMessage("assistant", res.content()));
                userText = "MasterPlan validation failed:\n- " + String.join("\n- ", val.errors())
                        + "\nFix all invalid bounds, unknown references, or dependency cycles and return the corrected JSON MasterPlan.";
            } catch (Throwable parseErr) {
                report("[大师Agent] 总图 JSON 解析失败，正在重试: " + parseErr.getMessage());
                msgs.add(new OpenAiArchitectClient.ChatMessage("user", userText));
                msgs.add(new OpenAiArchitectClient.ChatMessage("assistant", res.content()));
                userText = "Your MasterPlan JSON could not be parsed (" + parseErr.getMessage()
                        + "). Return ONLY a single valid JSON object matching the schema.";
            }
        }
        stoppedEarly = true;
        earlyStopReason = "总图规划连续两次校验失败";
        return null;
    }

    // ==================== Stage 2: Per-Module Execution -> Paint -> Ponder Review ====================

    private boolean processSingleModule(
            MasterPlan plan,
            MasterPlan.ModuleSpec mod,
            int startVersion,
            String globalUserPrompt,
            Set<String> outDriftedAnchors
    ) {
        report("[模块 " + mod.id() + "] 开始营造「" + mod.name() + "」（范围 " + mod.bounds().toShortString() + "）...");

        LayeredVoxelStore.LayeredSiteView siteView = store.createReadOnlyUpstreamView(mod.id());
        int version = startVersion;

        // Track existing script/palette if this module is being re-worked
        LayeredVoxelStore.ModuleLayer priorAccepted = store.getAcceptedLayer(mod.id());
        String currentScript = priorAccepted != null ? priorAccepted.script() : null;
        RhinoModuleExecutor.ModuleExecResult currentExec = null;
        ModuleGeometryValidator.ValidationReport currentGeoReport = null;
        long currentGeoHash = 0L;

        Map<String, BlueprintDslCompiler.PaletteEntry> modulePalette = new LinkedHashMap<>(store.getSharedPaletteSnapshot());
        if (priorAccepted != null) {
            modulePalette.putAll(priorAccepted.palette());
        }
        BlueprintDslCompiler.CompiledPaintResult compiledPaint = null;
        long currentMatHash = 0L;

        String pendingGeoFeedback = null;
        String pendingColorFeedback = null;
        List<String> colorFeedbackTags = List.of();
        PonderCaptureCoordinator.CameraPreset activePreset = PonderCaptureCoordinator.CameraPreset.parse(mod.defaultCameraPreset());
        Float activeOverrideYaw = null;
        Float activeOverridePitch = null;
        Float activeOverrideZoom = null;
        int viewAdjustments = 0;
        List<String> inspectedViewNotes = new ArrayList<>();
        boolean needGeoPass = true;
        boolean needPaintPass = true;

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

                    String scriptPrompt = buildModuleScriptUserPrompt(plan, mod, siteView, globalUserPrompt, currentScript, pendingGeoFeedback);
                    List<OpenAiArchitectClient.ChatMessage> msgs = List.of(
                            new OpenAiArchitectClient.ChatMessage("system", buildModuleScriptSystemPrompt(mod))
                    );

                    OpenAiArchitectClient.LlmCallResult res = callLlmBudgeted(
                            mod.id(), isRepair ? "GEO_REPAIR" : "SCRIPT", geoAttempt, msgs, scriptPrompt, null);
                    if (res == null) {
                        pendingReasons.put(mod.id(), earlyStopReason);
                        return false;
                    }

                    String extractedCode = extractJsCode(res.content());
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

                    try {
                        currentExec = RhinoModuleExecutor.execute(currentScript, mod, innerBox, siteView);
                    } catch (Throwable jsErr) {
                        SmartBuilderDebugLog.logError("Module " + mod.id() + " Rhino error", jsErr);
                        SmartBuilderDebugLog.logSection("MODULE " + mod.id() + " FAILED JS",
                                currentScript.length() > 3500 ? currentScript.substring(0, 3500) + "\n...[truncated]" : currentScript);
                        String rawErr = jsErr.getMessage() != null ? jsErr.getMessage() : jsErr.getClass().getSimpleName();
                        String errSig = "JS_ERR:" + rawErr;
                        if (budget.recordAndCheckGeoNoProgress(mod.id(), currentScript.hashCode(), errSig)) {
                            pendingReasons.put(mod.id(), "脚本错误无进展，停止自动重试: " + errSig);
                            report("[模块 " + mod.id() + "] 检测到脚本错误重复无进展，终止自动重试。");
                            return false;
                        }
                        boolean isLimitErr = rawErr.contains("instruction limit") || rawErr.contains("time limit");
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
                            report("[模块 " + mod.id() + "] 脚本运行报错且耗尽修复上限: " + jsErr.getMessage());
                            return false;
                        }
                        budget.consumeGeoRetry(mod.id());
                        report("[模块 " + mod.id() + "] 脚本运行报错（" + jsErr.getMessage() + "），正在自动修复重试...");
                        continue;
                    }

                    currentGeoReport = ModuleGeometryValidator.validate(mod, currentExec, innerBox, siteView);
                    currentGeoHash = LayeredVoxelStore.computeGeometryFingerprint(currentExec.voxels());
                    report("[模块 " + mod.id() + "] " + currentGeoReport.toChineseHudSummary(mod.id()));

                    if (currentGeoReport.passed()) {
                        geoPassed = true;
                        pendingGeoFeedback = null;
                    } else {
                        boolean noProgress = budget.recordAndCheckGeoNoProgress(mod.id(), currentGeoHash, currentGeoReport.errorSignature());
                        if (noProgress) {
                            pendingReasons.put(mod.id(), "几何修订无进展（体素或报错完全重复），停止重试: " + currentGeoReport.errorSignature());
                            report("[模块 " + mod.id() + "] 修订后体素/错误无变化，触发无进展停止规则。");
                            return false;
                        }
                        pendingGeoFeedback = currentGeoReport.toRepairPrompt(mod);
                        if (!budget.canRetryGeo(mod.id())) {
                            pendingReasons.put(mod.id(), "局部几何验收未通过且耗尽重试: " + currentGeoReport.errorSignature());
                            report("[模块 " + mod.id() + "] 几何未通过且耗尽重试，记录原因并跳过提交。");
                            return false;
                        }
                        budget.consumeGeoRetry(mod.id());
                        report("[模块 " + mod.id() + "] 几何未通过，发送坐标诊断进行局部修复...");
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
                        modulePalette.putAll(parsedPal);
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
                        report("[模块 " + mod.id() + "] 配色返工后实际方块未发生变化，停止无进展重试并接受当前版本。");
                        pendingColorFeedback = null;
                        break;
                    }
                }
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
                    report("[模块 " + mod.id() + "] Ponder 截图跳过（" + cap.failureReason() + "），依据本地几何检查通过并提交模块。");
                    break;
                }

                String reviewPrompt = buildVisualReviewUserPrompt(
                        plan, mod, currentGeoReport, compiledPaint, cap, viewAdjustments < 1, inspectedViewNotes);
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

            report("[模块 " + mod.id() + "] 视觉评审结论: " + verdict.verdict()
                    + (verdict.issueSummary().isEmpty() ? "" : " — " + verdict.issueSummary()));

            if ("PASS".equalsIgnoreCase(verdict.verdict())) {
                break; // Accepted!
            } else if ("REQUEST_VIEW".equalsIgnoreCase(verdict.verdict())) {
                if (viewAdjustments >= 1) {
                    report("[模块 " + mod.id() + "] 已完成多角度核验，依据本地几何通过并提交当前模块。");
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
                report("[模块 " + mod.id() + "] 正在操控 Ponder 镜头切换至 " + activePreset.name()
                        + (activeOverrideYaw != null ? String.format(" (yaw=%.0f°", activeOverrideYaw) : "")
                        + (activeOverridePitch != null ? String.format(", pitch=%.0f°", activeOverridePitch) : "")
                        + (activeOverrideYaw != null ? ")" : "")
                        + " 重新取景复核...");
                needGeoPass = false;
                needPaintPass = false;
                continue;
            } else if ("GEOMETRY_ISSUE".equalsIgnoreCase(verdict.verdict())) {
                if (!budget.canRetryGeo(mod.id())) {
                    report("[模块 " + mod.id() + "] 视觉发现几何问题但已达几何修复上限，保留当前已通过本地校验版本并记录建议。");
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
                    report("[模块 " + mod.id() + "] 视觉发现配色问题但已达配色修复上限，保留当前版本并记录建议。");
                    break;
                }
                budget.consumePaintRetry(mod.id());
                inspectedViewNotes.clear();
                pendingColorFeedback = "VISUAL REVIEW COLOR/MATERIAL ISSUE (camera=" + activePreset + "):\n"
                        + verdict.issueSummary() + "\nActionable fix: " + verdict.actionableFix();
                colorFeedbackTags = verdict.targetPartTags();
                // Spec Section 5: Color rework ONLY updates affected tags on the SAME voxel geometry, then re-captures SAME preset!
                needGeoPass = false;
                needPaintPass = true;
            } else {
                // Unknown or REPLAN_NEEDED without budget -> stop loop and commit locally valid build
                if ("REPLAN_NEEDED".equalsIgnoreCase(verdict.verdict()) && budget.canReplan()) {
                    budget.consumeReplan();
                    report("[模块 " + mod.id() + "] 评审建议重规划，记录问题并继续推进: " + verdict.issueSummary());
                }
                break;
            }
        }

        // Commit accepted candidate layer & detect drifted anchors
        LayeredVoxelStore.ModuleLayer finalCandidate = store.getActiveCandidate();
        if (finalCandidate != null && finalCandidate.moduleId().equals(mod.id())) {
            Set<String> drifted = store.commitCandidate(finalCandidate);
            outDriftedAnchors.addAll(drifted);
            if (!drifted.isEmpty()) {
                report("[模块 " + mod.id() + "] 已提交（实测锚点偏移: " + drifted + "，下游模块将自动读取新实测标高）");
            } else {
                report("[模块 " + mod.id() + "] 已验收提交（" + finalCandidate.voxels().size() + " 格）");
            }
            return true;
        }
        return false;
    }

    // ==================== Stage 3: Full Panorama & Seam Acceptance ====================

    private void runPanoramaReview(
            MasterPlan plan,
            Map<String, MasterPlan.ModuleSpec> moduleById,
            Map<String, Integer> moduleVersions,
            String globalUserPrompt
    ) {
        AgentBudgetTracker.BudgetDecision dec = budget.checkCanCall(1800, "PANORAMA_REVIEW");
        if (!dec.allowed()) {
            report("[大师Agent] 跳过全景评审（" + dec.stopReason() + "），保留全部已验收模块。");
            return;
        }

        Map<BlockPos, BlockState> compositeBlocks = store.compositeCompiledBlocks(false);
        SelectionBox panoramaWorldBox = computeCompositeWorldBox(compositeBlocks);
        PonderCaptureCoordinator.CaptureResult cap = requestCaptureWithTimeout(
                "panorama", plan.planVersion(), PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA,
                panoramaWorldBox, null, "south", true, compositeBlocks, null, null, null);
        if (!cap.isSuccess()) {
            report("[大师Agent] 全景截图跳过（" + cap.failureReason() + "），直接交付已验收模块。");
            return;
        }

        String prompt = "Inspect this FULL PANORAMA of '" + plan.title() + "' (" + acceptedOrder.size()
                + " accepted modules: " + acceptedOrder + ").\n"
                + "Check overall silhouette, cross-module seams, scale harmony, and terrain blending.\n"
                + "Respond ONLY with JSON: {\"verdict\":\"PASS\"|\"GEOMETRY_ISSUE\"|\"COLOR_ISSUE\", \"module_id\":\"...\", \"part_tags\":[...], \"issue\":\"...\", \"fix\":\"...\"}";
        List<OpenAiArchitectClient.ChatMessage> msgs = List.of(
                new OpenAiArchitectClient.ChatMessage("system", buildVisualReviewSystemPrompt())
        );

        OpenAiArchitectClient.LlmCallResult res = callLlmBudgeted("panorama", "PANORAMA_REVIEW", 1, msgs, prompt, cap.pngBase64());
        if (res == null) return;

        VisualReviewVerdict verdict = parseVisualReviewVerdict(res.content(), "");
        report("[大师Agent] 全景验收结论: " + verdict.verdict()
                + (verdict.issueSummary().isEmpty() ? "" : " — " + verdict.issueSummary()));

        if (!"PASS".equalsIgnoreCase(verdict.verdict()) && moduleById.containsKey(verdict.targetModuleId())) {
            String targetId = verdict.targetModuleId();
            MasterPlan.ModuleSpec targetMod = moduleById.get(targetId);
            if ("GEOMETRY_ISSUE".equalsIgnoreCase(verdict.verdict()) && budget.canRetryGeo(targetId)) {
                report("[大师Agent] 全景定位到模块 " + targetId + " 接缝/几何问题，执行定向修订...");
                int nextV = moduleVersions.getOrDefault(targetId, 1) + 1;
                moduleVersions.put(targetId, nextV);
                processSingleModule(plan, targetMod, nextV,
                        globalUserPrompt + "\n[Panorama seam fix required: " + verdict.actionableFix() + "]",
                        new LinkedHashSet<>());
            } else if ("COLOR_ISSUE".equalsIgnoreCase(verdict.verdict()) && budget.canRetryPaint(targetId)) {
                report("[大师Agent] 全景定位到模块 " + targetId + " 配色不协调，执行定向重涂...");
                int nextV = moduleVersions.getOrDefault(targetId, 1) + 1;
                moduleVersions.put(targetId, nextV);
                processSingleModule(plan, targetMod, nextV,
                        globalUserPrompt + "\n[Panorama palette fix required: " + verdict.actionableFix() + "]",
                        new LinkedHashSet<>());
            }
        }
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

        AgentBudgetTracker.BudgetDecision dec = budget.checkCanCall(estInputTokens, moduleId + "/" + stage);
        if (!dec.allowed()) {
            stoppedEarly = true;
            earlyStopReason = dec.stopReason();
            report("[大师Agent] 停止自动调用：" + dec.stopReason());
            return null;
        }

        try {
            OpenAiArchitectClient.LlmCallResult result = llm.complete(messages, userText, imageBase64, progress).join();
            budget.recordCall(moduleId, stage, attempt, result.promptTokens(), result.completionTokens(),
                    result.usageReported(), result.elapsedMs());
            return result;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            SmartBuilderDebugLog.logError("MasterAgent LLM call failed (" + moduleId + "/" + stage + ")", cause);
            budget.recordCall(moduleId, stage + "_ERR", attempt, estInputTokens, 0, false, 0);
            stoppedEarly = true;
            earlyStopReason = "模型请求失败: " + cause.getMessage();
            return null;
        }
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
            return captureGateway.captureWithOverrides(
                            taskId, moduleId, candidateVersion, preset,
                            worldFocusBox, worldTargetAnchor, anchorFacing, includeTerrain, compositeBlocks,
                            customYaw, customPitch, customZoom)
                    .get(Math.max(500L, options.captureTimeoutMs()), TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            return new PonderCaptureCoordinator.CaptureResult(
                    moduleId, candidateVersion, preset, 45f, 28f, 1f, null,
                    "截图超时或视口不可用 (" + t.getClass().getSimpleName() + ")");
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
            String verdict = obj.has("verdict") ? obj.get("verdict").getAsString().trim().toUpperCase(Locale.ROOT) : "PASS";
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
            return new VisualReviewVerdict("PASS", defaultModuleId, List.of(), "评审 JSON 解析回退 PASS", "", "", null, null, null);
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

    private String buildSummaryText(MasterPlan plan) {
        StringBuilder sb = new StringBuilder();
        sb.append(plan.summary()).append("\n");
        sb.append("已验收模块 (").append(acceptedOrder.size()).append("): ").append(acceptedOrder);
        if (!pendingReasons.isEmpty()) {
            sb.append("\n待修/跳过模块: ");
            pendingReasons.forEach((k, v) -> sb.append("[").append(k).append(": ").append(v).append("] "));
        }
        sb.append("\n成本统计: ").append(budget.summaryLine());
        return sb.toString();
    }

    private MasterRunResult buildFinalResult(String title, String summary) {
        VoxelScriptEngine.ScriptResult compositeVoxels = store.toCompositeScriptResult(false);
        Map<BlockPos, BlockState> compiledBlocks = store.compositeCompiledBlocks(false);
        Map<String, BlueprintDslCompiler.PaletteEntry> sharedPal = store.getSharedPaletteSnapshot();

        StringBuilder allScripts = new StringBuilder();
        for (LayeredVoxelStore.ModuleLayer layer : store.getAcceptedLayersSnapshot().values()) {
            allScripts.append("// === MODULE: ").append(layer.moduleId()).append(" (v").append(layer.version()).append(") ===\n");
            allScripts.append(layer.script()).append("\n\n");
        }

        // Publish final accepted blocks (clearing any uncommitted candidate)
        captureGateway.publishLivePreview("大师建筑完成", compiledBlocks, compositeVoxels, sharedPal);

        return new MasterRunResult(
                taskId,
                title,
                summary,
                allScripts.toString(),
                compositeVoxels,
                sharedPal,
                compiledBlocks,
                new ArrayList<>(acceptedOrder),
                new LinkedHashMap<>(pendingReasons),
                stoppedEarly,
                budget.summaryLine(),
                budget.getCallLog()
        );
    }

    private void report(String msg) {
        if (progress != null) progress.accept(msg);
    }

    // ==================== Concise Modular Prompts ====================

    private String buildChiefArchitectPrompt() {
        int sx = innerBox.sizeX();
        int sy = innerBox.sizeY();
        int sz = innerBox.sizeZ();
        return """
                You are the Chief Architect of SmartBuilder (Master Mode).
                Analyze the player's request and the real site terrain summary inside innerBox [0..%d, 0..%d, 0..%d] (size %dx%dx%d).
                Decompose the build into 2 to 6 cohesive architectural modules tailored freely to the player's request, style, and terrain.
                Scale the layout naturally to make meaningful, well-proportioned use of the usable site rather than cramping everything into a tiny corner.
                
                TERRAIN ADAPTATION RULES:
                - On flat ground (slope_span <= 2): use low ground-hugging bases (support_mode="flat_grounded") and connect thresholds directly to natural ground/paths.
                - On sloped ground (slope_span >= 3): step platforms naturally along the terrain contour (support_mode="sloped_terraced") instead of creating tall flat cliff pedestals or deep fill burial.
                - Use "stilts_or_bridge" or "floating_special" only when the design explicitly calls for stilts, bridges, or floating structures.
                - Walkable anchors (role: "threshold"|"entrance"|"road"|"terrace"|"bridge_head") MUST specify the player's FOOT Y coordinate.
                - Choose the clearest initial camera_preset for each module.
                
                Respond ONLY with a single valid JSON object conforming strictly to this abstract schema (no example values are implied — invent all ids, tags, styles, and coordinates freely for the request):
                {
                  "title": "<string>",
                  "summary": "<string in user's language>",
                  "global_style": "<string>",
                  "shared_part_tags": {
                    "<semantic_part_tag>": "<role/material description>"
                  },
                  "modules": [
                    {
                      "id": "<unique_snake_case_id>",
                      "name": "<string>",
                      "purpose": "<string>",
                      "bounds": {
                        "min_x": "<int in 0..%d>",
                        "min_y": "<int in 0..%d>",
                        "min_z": "<int in 0..%d>",
                        "max_x": "<int in 0..%d>",
                        "max_y": "<int in 0..%d>",
                        "max_z": "<int in 0..%d>"
                      },
                      "depends_on": ["<upstream_module_id>"],
                      "input_anchors": ["<upstream_anchor_name>"],
                      "output_anchors": [
                        {
                          "name": "<string>",
                          "x": "<int>",
                          "y": "<int: player foot Y>",
                          "z": "<int>",
                          "role": "<string>",
                          "facing": "north|south|east|west"
                        }
                      ],
                      "terrain_constraint": {
                        "support_mode": "flat_grounded|sloped_terraced|stilts_or_bridge|floating_special",
                        "max_cut_depth": "<int>",
                        "max_fill_thickness": "<int>",
                        "max_exposed_wall_height": "<int>",
                        "max_exposed_wall_run": "<int>",
                        "allow_floating": "<boolean>",
                        "require_ground_access": "<boolean>"
                      },
                      "acceptance_criteria": ["<string>"],
                      "camera_preset": "OBLIQUE_OVERVIEW|ENTRANCE_FRONT|BACK_OVERVIEW|LEFT_SIDE|RIGHT_SIDE|SLOPE_FOOT_CLOSEUP|ANCHOR_CLOSEUP|TOP_DOWN"
                    }
                  ]
                }
                """.formatted(
                sx - 1, sy - 1, sz - 1, sx, sy, sz,
                sx - 1, sy - 1, sz - 1, sx - 1, sy - 1, sz - 1
        );
    }

    private String buildModuleScriptSystemPrompt(MasterPlan.ModuleSpec mod) {
        return """
                You are a Minecraft Procedural Voxel Architect writing JavaScript for ONE module: '%s' (%s).
                You MUST write ONLY inside allowed module bounds: X in [%d..%d], Y in [%d..%d], Z in [%d..%d].
                Constants: SX, SY, SZ, MIN_X, MAX_X, MIN_Y, MAX_Y, MIN_Z, MAX_Z, PI.
                
                RHINO VOXEL & SITE API:
                - Read-only site & upstream queries:
                  * groundY(x, z) -> current effective ground Y (includes accepted upstream modules!)
                  * origGroundY(x, z) -> original untouched terrain Y (-1 if unknown support)
                  * hasSupport(x, z) -> 1 if known solid support, 0 otherwise
                  * isWater(x, z) -> 1 if water, 0 otherwise
                  * anchor(name) -> {x, y, z, role, facing} of realized upstream anchor (y = player foot Y!)
                  * setAnchor(name, x, y, z, role, facing) -> declare this module's realized anchor (foot Y!)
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
            @Nullable String feedback
    ) {
        MasterPlan.ModuleBounds b = mod.bounds();
        String localTerrain = terrain.summarizeRegionJson(
                Math.max(0, b.minX() - 2), Math.max(0, b.minZ() - 2),
                Math.min(innerBox.sizeX() - 1, b.maxX() + 2), Math.min(innerBox.sizeZ() - 1, b.maxZ() + 2),
                8
        );
        StringBuilder sb = new StringBuilder();
        sb.append("OVERALL GOAL: ").append(globalUserPrompt).append("\n");
        sb.append("GLOBAL STYLE: ").append(plan.globalStyle()).append("\n");
        sb.append("SHARED PART TAGS: ").append(plan.sharedPartTags()).append("\n");
        sb.append("CURRENT MODULE: id=").append(mod.id()).append(", name=").append(mod.name())
                .append(", purpose=").append(mod.purpose()).append("\n");
        sb.append("ACCEPTANCE CRITERIA: ").append(mod.acceptanceCriteria()).append("\n");
        sb.append("TERRAIN CONSTRAINTS: mode=").append(mod.terrainConstraint().supportMode())
                .append(", maxExposedWallHeight=").append(mod.terrainConstraint().maxExposedWallHeight())
                .append(", maxFillThickness=").append(mod.terrainConstraint().maxFillThickness())
                .append(", allowFloating=").append(mod.terrainConstraint().allowFloating()).append("\n");
        sb.append("LOCAL TERRAIN SUMMARY:\n").append(localTerrain).append("\n");

        if (!siteView.upstreamAnchors().isEmpty()) {
            sb.append("REALIZED MEASURED UPSTREAM ANCHORS (USE THESE ACTUAL Y VALUES!):\n");
            for (MasterPlan.AnchorSpec a : siteView.upstreamAnchors().values()) {
                sb.append("  - ").append(a.name()).append(": (x=").append(a.x()).append(", footY=").append(a.y())
                        .append(", z=").append(a.z()).append(", role=").append(a.role()).append(", facing=").append(a.facing()).append(")\n");
            }
        }
        if (!mod.outputAnchors().isEmpty()) {
            sb.append("EXPECTED OUTPUT ANCHORS TO DECLARE WITH setAnchor(...):\n");
            for (MasterPlan.AnchorSpec a : mod.outputAnchors()) {
                sb.append("  - ").append(a.name()).append(" near (").append(a.x()).append(",").append(a.y()).append(",").append(a.z())
                        .append(") role=").append(a.role()).append(" facing=").append(a.facing()).append("\n");
            }
        }
        if (feedback != null && !feedback.isBlank()) {
            if (previousScript != null && !previousScript.isBlank() && previousScript.length() <= 10000) {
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
