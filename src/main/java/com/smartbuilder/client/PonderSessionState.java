package com.smartbuilder.client;

import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.MasterArchitectAgent;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.SmartBuilderDebugLog;
import com.smartbuilder.ai.VoxelScriptEngine;
import com.smartbuilder.ai.VoxelTableEditor;
import com.smartbuilder.ai.WorldContextExtractor;
import com.smartbuilder.ai.master.AgentBudgetTracker;
import com.smartbuilder.ai.master.MasterArchitectOrchestrator;
import com.smartbuilder.ai.master.MasterProjectArchive;
import com.smartbuilder.ai.master.TerrainSnapshot;
import com.smartbuilder.ai.master.WorldReference;
import com.smartbuilder.ai.master.PonderCaptureCoordinator;
import com.smartbuilder.ai.master.ReviewView;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.stats.Stats;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Persists the active 3D Ponder preview, AI conversation, undo history,
 * AND background AI generation tasks so players can close the UI, keep playing,
 * receive step-by-step in-game chat notifications, and reopen the wand when done.
 */
public class PonderSessionState {

    public record UndoSnapshot(
            String title,
            @Nullable VoxelScriptEngine.ScriptResult shape,
            Map<String, BlueprintDslCompiler.PaletteEntry> palette,
            boolean whiteboxMode,
            int aiHistorySize,
            @Nullable Map<BlockPos, BlockState> compiled,
            @Nullable MasterProjectArchive.Snapshot project
    ) {}

    private static @Nullable PonderSessionState activeSession;

    public final SelectionBox outerBox;
    public final SelectionBox innerBox;
    public final boolean soloMode;
    public final boolean worldReference;
    @Nullable WorldReference referenceSnapshot;
    public final boolean masterMode;
    public final WorldContextExtractor.ExtractedContext extractedContext;
    public OpenAiArchitectClient aiClient;
    @Nullable private UndoSnapshot pendingTurn;
    @Nullable private final Level sessionLevel;
    @Nullable private final MasterProjectArchive projectArchive;
    @Nullable private MasterProjectArchive.Snapshot acceptedProject;
    private boolean loadingProject;
    private boolean projectLoadFailed;

    public final List<Component> chatLog = new ArrayList<>();
    public final Deque<UndoSnapshot> undoStack = new ArrayDeque<>();
    public String currentTitle = "AI Architecture";

    @Nullable
    public VoxelScriptEngine.ScriptResult currentShape = null;
    public Map<String, BlueprintDslCompiler.PaletteEntry> currentPalette = new LinkedHashMap<>();
    @Nullable
    public Map<BlockPos, BlockState> compiledMasterBlocks = null;
    @Nullable
    Map<BlockPos, BlockState> acceptedBlocksForDraftPreview;
    @Nullable
    public volatile PonderCaptureCoordinator.CaptureRequest pendingAgentCapture = null;
    private final Map<BlockPos, BlockState> realWorldSnapshot = new HashMap<>();
    private boolean realWorldSnapshotLoaded = false;
    @Nullable private WorldReference displayedReference = null;
    @Nullable
    private MasterArchitectAgent.ActiveTask activeMasterTask = null;
    @Nullable
    private String activeMasterTaskId = null;
    private volatile @Nullable String pendingLocalAgentRequest = null;
    private volatile @Nullable String pendingLocalAgentImage = null;
    private volatile @Nullable MasterArchitectOrchestrator mcpOrchestrator = null;
    private volatile @Nullable String activeMcpTaskId = null;
    private boolean mcpUndoPushedForTurn = false;
    private long masterRunGeneration;
    private long voxelRevision;
    public String activeModuleStatus = "";

    public boolean whiteboxMode = true;
    public ModpackBlockMatcher.Scope paletteScope = ModpackBlockMatcher.Scope.SURVIVAL;
    public boolean isThinking = false;
    private boolean lastLineWasStream = false;

    @Nullable
    private Runnable uiRefreshListener = null;

    // Persisted camera state
    public float camYaw = 45.0f;
    public float camPitch = 28.0f;
    public float camZoom = 1.0f;
    public float panX = 0.0f;
    public float panY = 0.0f;
    public boolean showOuterContext = true;
    public boolean diffOnlyMode = false;
    public boolean previewRenderEnabled = true;
    public int layerSliceMaxY;

    private static Set<Block> collectAcquiredBlocks(@Nullable LocalPlayer player) {
        if (player == null) return Set.of();
        Set<Block> acquired = new HashSet<>();
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (inventory.getItem(slot).getItem() instanceof BlockItem item) acquired.add(item.getBlock());
        }
        var stats = player.getStats();
        for (Block block : BuiltInRegistries.BLOCK) {
            var item = block.asItem();
            if (item != Items.AIR && (stats.getValue(Stats.ITEM_PICKED_UP, item) > 0
                    || stats.getValue(Stats.ITEM_CRAFTED, item) > 0)) {
                acquired.add(block);
            }
        }
        return Set.copyOf(acquired);
    }

    private PonderSessionState(SelectionBox outerBox, SelectionBox innerBox, boolean soloMode, boolean masterMode, boolean worldReference, @Nullable Level level) {
        this.outerBox = outerBox;
        this.innerBox = innerBox;
        this.soloMode = soloMode;
        this.masterMode = masterMode;
        this.worldReference = worldReference;
        this.sessionLevel = level;
        this.projectArchive = masterMode ? createProjectArchive(level, outerBox, innerBox, soloMode, worldReference) : null;
        this.showOuterContext = !soloMode;
        this.layerSliceMaxY = outerBox.max().getY();
        if (!soloMode && !masterMode && level != null) {
            this.extractedContext = WorldContextExtractor.extract(level, outerBox, innerBox);
        } else {
            this.extractedContext = new WorldContextExtractor.ExtractedContext("{}", 0, 0, 0, false);
        }
        this.aiClient = new OpenAiArchitectClient(innerBox, soloMode, masterMode, extractedContext.jsonSummary());
        SmartBuilderDebugLog.logInfo("New Ponder session started (" + (masterMode ? "MASTER-AGENT/" : "LITE/")
                + (worldReference ? "WORLD" : soloMode ? "SOLO" : "DUAL") + "). Outer="
                + outerBox.sizeX() + "x" + outerBox.sizeY() + "x" + outerBox.sizeZ()
                + ", Inner=" + innerBox.sizeX() + "x" + innerBox.sizeY() + "x" + innerBox.sizeZ());
        addWelcomeMessages();
    }

    @Nullable
    private static MasterProjectArchive createProjectArchive(@Nullable Level level, SelectionBox outerBox,
                                                              SelectionBox innerBox, boolean soloMode, boolean worldReference) {
        if (level == null) return null;
        Minecraft minecraft = Minecraft.getInstance();
        String worldId;
        var local = minecraft.getSingleplayerServer();
        var remote = minecraft.getCurrentServer();
        if (local != null) {
            worldId = "save:" + local.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        } else if (remote != null) {
            worldId = "server:" + remote.ip;
        } else {
            return null;
        }
        var site = new MasterProjectArchive.Site(worldId, level.dimension().location().toString(), outerBox, innerBox, soloMode);
        return new MasterProjectArchive(FMLPaths.GAMEDIR.get().resolve("smartbuilder").resolve(worldReference ? "world-projects" : "projects"), site);
    }

    private void restoreProject() {
        loadingProject = true;
        isThinking = true;
        activeModuleStatus = "正在读取大师建筑项目…";
        MasterArchitectAgent.loadProject(projectArchive).whenComplete((snapshot, error) -> Minecraft.getInstance().execute(() -> {
            if (activeSession != this || Minecraft.getInstance().level != sessionLevel) return;
            loadingProject = false;
            isThinking = false;
            activeModuleStatus = "";
            if (error != null) {
                projectLoadFailed = true;
                reportProjectError("读取项目失败", error);
            } else {
                projectLoadFailed = false;
                showProject(snapshot);
                if (snapshot != null) {
                    chatLog.add(Component.literal("[已恢复建筑项目] " + snapshot.title() + " · 场景 v"
                            + snapshot.checkpoint().sceneVersion()).withStyle(ChatFormatting.GREEN));
                    for (var turn : snapshot.latestTurns(4)) {
                        chatLog.add(Component.literal("[大师] > " + turn.request()).withStyle(ChatFormatting.WHITE));
                        chatLog.add(Component.literal(turn.acceptedSummary()).withStyle(ChatFormatting.GREEN));
                    }
                }
            }
            notifyUiRefresh();
        }));
    }

    private void showProject(@Nullable MasterProjectArchive.Snapshot snapshot) {
        acceptedProject = snapshot;
        activeModuleStatus = "";
        acceptedBlocksForDraftPreview = null;
        if (snapshot == null) {
            currentTitle = "AI Architecture";
            currentShape = null;
            currentPalette = new LinkedHashMap<>();
            compiledMasterBlocks = null;
            whiteboxMode = true;
            return;
        }
        var store = snapshot.restoreStore();
        currentTitle = snapshot.title();
        boolean showingDraft = !snapshot.drafts().isEmpty();
        if (showingDraft) {
            var layer = snapshot.drafts().get(snapshot.drafts().size() - 1).layer();
            acceptedBlocksForDraftPreview = store.compositeCompiledBlocks(false);
            store.setActiveCandidate(layer);
            activeModuleStatus = "待验收草稿 " + layer.moduleId() + " v" + layer.version();
        }
        currentShape = store.toCompositeScriptResult(showingDraft);
        currentPalette = store.getSharedPaletteSnapshot();
        compiledMasterBlocks = store.compositeCompiledBlocks(showingDraft);
        whiteboxMode = false;
    }

    private void reportProjectError(String prefix, Throwable error) {
        Throwable cause = error.getCause() != null ? error.getCause() : error;
        SmartBuilderDebugLog.logError(prefix, cause);
        chatLog.add(Component.literal(prefix + "：" + cause.getMessage()).withStyle(ChatFormatting.RED));
    }

    public static PonderSessionState getOrCreate(SelectionBox outerBox, SelectionBox innerBox, boolean soloMode, boolean masterMode, boolean worldReference, @Nullable Level level) {
        if (activeSession != null
                && activeSession.sessionLevel == level
                && activeSession.soloMode == soloMode
                && activeSession.masterMode == masterMode
                && activeSession.worldReference == worldReference
                && activeSession.outerBox.equals(outerBox)
                && activeSession.innerBox.equals(innerBox)
                && !activeSession.projectLoadFailed) {
            return activeSession;
        }
        if (activeSession != null) {
            activeSession.retireOrdinaryClient();
            activeSession.cancelMasterRun();
        }
        activeSession = new PonderSessionState(outerBox, innerBox, soloMode, masterMode, worldReference, level);
        if (activeSession.projectArchive != null) activeSession.restoreProject();
        return activeSession;
    }

    public static @Nullable PonderSessionState getActiveSession() {
        return activeSession;
    }

    public boolean hasActiveWorld() {
        return sessionLevel != null && Minecraft.getInstance().level == sessionLevel;
    }

    @Nullable
    public String pendingLocalAgentRequest() {
        return pendingLocalAgentRequest;
    }

    @Nullable
    public String pendingLocalAgentImage() {
        return pendingLocalAgentImage;
    }

    public void submitLocalAgentBrief(String prompt, @Nullable String screenshotBase64) {
        String trimmed = prompt == null ? "" : prompt.trim();
        pendingLocalAgentRequest = trimmed;
        pendingLocalAgentImage = (screenshotBase64 == null || screenshotBase64.isBlank()) ? null : screenshotBase64;
        MasterArchitectOrchestrator orch = mcpOrchestrator;
        if (orch != null) {
            orch.updateInteractiveRequest(trimmed, pendingLocalAgentImage);
        }
        String prefix = pendingLocalAgentImage != null ? "[本地Agent+图] > " : "[本地Agent] > ";
        chatLog.add(Component.literal(prefix + trimmed).withStyle(ChatFormatting.WHITE));
        chatLog.add(Component.literal("已提交给本地 Agent (MCP)，请在 Antigravity 中对话开始施工。")
                .withStyle(ChatFormatting.GREEN));
        notifyUiRefresh();
    }

    public synchronized void resetMcpOrchestrator() {
        MasterArchitectOrchestrator old = mcpOrchestrator;
        if (old != null) {
            old.cancel();
        }
        mcpOrchestrator = null;
        activeMcpTaskId = null;
        mcpUndoPushedForTurn = false;
    }

    public synchronized MasterArchitectOrchestrator ensureMcpOrchestrator() {
        if (mcpOrchestrator != null && hasActiveWorld()) {
            return mcpOrchestrator;
        }
        resetMcpOrchestrator();
        Minecraft mc = Minecraft.getInstance();
        Level level = sessionLevel;
        if (level == null || mc.level != level) {
            throw new IllegalStateException("世界已切换或未进入存档，请重新用建筑杖框选范围。");
        }
        final MasterProjectArchive.Snapshot prior = acceptedProject;
        TerrainSnapshot capturedTerrain;
        WorldReference capturedRef;
        try {
            var captureData = mc.submit(() -> {
                if (mc.level != level) {
                    throw new IllegalStateException("世界已切换，请重新框选。");
                }
                WorldReference ref = worldReference ? WorldReference.capture(level, outerBox, innerBox) : null;
                TerrainSnapshot terr = (prior == null || ref != null)
                        ? TerrainSnapshot.capture(level, innerBox, soloMode)
                        : prior.terrain();
                return new Object[]{terr, ref};
            }).get(5, TimeUnit.SECONDS);
            capturedTerrain = (TerrainSnapshot) captureData[0];
            capturedRef = (WorldReference) captureData[1];
            referenceSnapshot = capturedRef;
        } catch (Exception e) {
            throw new IllegalStateException("无法读取游戏内选区地形: " + e.getMessage(), e);
        }

        String projectId = prior == null ? MasterProjectArchive.newProjectId() : prior.projectId();
        AgentBudgetTracker.Config budgetCfg = new AgentBudgetTracker.Config(10_000, 100_000_000, 24L * 3600_000L);
        boolean visualReview = SmartBuilderConfig.CLIENT_SPEC.isLoaded()
                ? SmartBuilderConfig.CLIENT.masterAgentEnableVisualReview.get()
                : true;
        LocalPlayer palettePlayer = mc.player;
        Set<Block> initialAcquired = Set.of();
        try {
            initialAcquired = mc.submit(() -> mc.player != null ? collectAcquiredBlocks(mc.player) : Set.<Block>of())
                    .completeOnTimeout(Set.of(), 2, TimeUnit.SECONDS).join();
        } catch (Exception ignored) {
        }
        final Set<Block> fallbackAcquired = initialAcquired;
        MasterArchitectOrchestrator.Options opts = new MasterArchitectOrchestrator.Options(
                budgetCfg,
                ModpackBlockMatcher.Scope.ALL_VANILLA,
                visualReview,
                8_000L,
                palettePlayer,
                FMLPaths.GAMEDIR.get().resolve("smartbuilder").resolve("work"),
                () -> mc.submit(() -> mc.player == palettePlayer ? collectAcquiredBlocks(palettePlayer) : fallbackAcquired)
                        .completeOnTimeout(fallbackAcquired, 2, TimeUnit.SECONDS).join()
        );

        final MasterArchitectOrchestrator[] holder = new MasterArchitectOrchestrator[1];
        PonderCaptureCoordinator.CaptureGateway gateway = new PonderCaptureCoordinator.CaptureGateway() {
            @Override
            public CompletableFuture<PonderCaptureCoordinator.CaptureResult> capture(
                    String taskId, String moduleId, int candidateVersion,
                    PonderCaptureCoordinator.CameraPreset preset, SelectionBox worldFocusBox,
                    @Nullable BlockPos worldTargetAnchor, String anchorFacing,
                    boolean includeSurroundingTerrain, Map<BlockPos, BlockState> previewInnerBlocks
            ) {
                return captureView(taskId, moduleId, candidateVersion, preset, worldFocusBox,
                        worldTargetAnchor, anchorFacing, includeSurroundingTerrain, previewInnerBlocks,
                        null, null, null, ReviewView.DEFAULT);
            }

            @Override
            public CompletableFuture<PonderCaptureCoordinator.CaptureResult> captureView(
                    String taskId, String moduleId, int candidateVersion,
                    PonderCaptureCoordinator.CameraPreset preset, SelectionBox worldFocusBox,
                    @Nullable BlockPos worldTargetAnchor, String anchorFacing,
                    boolean includeSurroundingTerrain, Map<BlockPos, BlockState> previewInnerBlocks,
                    @Nullable Float customYaw, @Nullable Float customPitch, @Nullable Float customZoom, ReviewView view
            ) {
                CompletableFuture<PonderCaptureCoordinator.CaptureResult> fut = new CompletableFuture<>();
                mc.execute(() -> {
                    if (fut.isDone()) return;
                    if (!taskId.equals(activeMcpTaskId) || mc.level != sessionLevel) {
                        fut.complete(new PonderCaptureCoordinator.CaptureResult(
                                moduleId, candidateVersion, preset, 45f, 28f, 1f, null, "MCP 会话已过期/取消"));
                        return;
                    }
                    String camTag = preset.name()
                            + (customYaw != null ? String.format(" y=%.0f", customYaw) : "")
                            + (customPitch != null ? String.format(" p=%.0f", customPitch) : "");
                    activeModuleStatus = "本地 Agent 取景: " + moduleId + " v" + candidateVersion + " (" + camTag + ")";
                    pendingAgentCapture = new PonderCaptureCoordinator.CaptureRequest(
                            taskId, moduleId, candidateVersion, preset, worldFocusBox,
                            worldTargetAnchor, anchorFacing, includeSurroundingTerrain,
                            previewInnerBlocks, customYaw, customPitch, customZoom, view, fut
                    );
                });
                return fut;
            }

            @Override
            public void publishLivePreview(
                    String statusLabel,
                    Map<BlockPos, BlockState> compositeCompiledBlocks,
                    VoxelScriptEngine.ScriptResult compositeVoxels,
                    Map<String, BlueprintDslCompiler.PaletteEntry> palette
            ) {
                mc.execute(() -> {
                    if (activeSession != PonderSessionState.this || mc.level != sessionLevel) return;
                    MasterArchitectOrchestrator current = holder[0];
                    if (current != null && current != mcpOrchestrator) return;
                    if (!mcpUndoPushedForTurn) {
                        pushUndoSnapshot(takeUndoSnapshot());
                        mcpUndoPushedForTurn = true;
                    }
                    activeModuleStatus = statusLabel;
                    currentShape = compositeVoxels;
                    currentPalette = new LinkedHashMap<>(palette);
                    compiledMasterBlocks = new HashMap<>(compositeCompiledBlocks);
                    whiteboxMode = compositeCompiledBlocks.isEmpty();
                    if (current != null && current.checkpoint() != null) {
                        acceptedProject = current.checkpoint();
                        currentTitle = current.title();
                    }
                    voxelRevision++;
                    notifyUiRefresh();
                });
            }
        };

        MasterArchitectOrchestrator.LlmGateway unusedLlm = (messages, userText, img, cb) ->
                CompletableFuture.failedFuture(new IllegalStateException("Local MCP mode does not call direct LLM API"));

        MasterArchitectOrchestrator orch = new MasterArchitectOrchestrator(
                innerBox,
                capturedTerrain,
                unusedLlm,
                gateway,
                opts,
                this::handleProgressCallback,
                projectArchive,
                prior,
                projectId,
                capturedRef
        );
        holder[0] = orch;
        orch.initializeInteractiveSession(pendingLocalAgentRequest, pendingLocalAgentImage);
        mcpOrchestrator = orch;
        activeMcpTaskId = orch.taskId();
        mcpUndoPushedForTurn = false;
        return orch;
    }

    public void onMcpBuildFinished(MasterArchitectOrchestrator.ToolStepResult result) {
        Minecraft.getInstance().execute(() -> {
            if (activeSession != this || Minecraft.getInstance().level != sessionLevel) return;
            mcpUndoPushedForTurn = false;
            currentTitle = result.title();
            MasterArchitectOrchestrator orch = mcpOrchestrator;
            if (projectArchive != null && orch != null && orch.checkpoint() != null) {
                showProject(orch.checkpoint());
            }
            activeModuleStatus = "";
            String msg = "本地 Agent 构建完成：「" + result.title() + "」(" + result.totalBlocks() + " 格方块)";
            chatLog.add(Component.literal(msg).withStyle(ChatFormatting.GREEN));
            notifyGameChat(msg, ChatFormatting.GREEN);
            playCompletionDing();
            notifyUiRefresh();
        });
    }

    public static void clearActiveSession() {
        PonderSessionState session = activeSession;
        if (session == null) {
            return;
        }
        activeSession = null;
        session.uiRefreshListener = null;
        session.pendingTurn = null;
        session.aiClient.cancelRequests();
        session.cancelMasterRun();
        session.resetMcpOrchestrator();
        session.isThinking = false;
        session.loadingProject = false;
        session.lastLineWasStream = false;
        session.activeModuleStatus = "";
        session.undoStack.clear();
        session.chatLog.clear();
        session.currentPalette.clear();
        session.currentShape = null;
        session.compiledMasterBlocks = null;
        session.acceptedBlocksForDraftPreview = null;
        session.acceptedProject = null;
        SmartBuilderDebugLog.logInfo("Ponder session cleared on world disconnect.");
    }

    public boolean isRealWorldSnapshotLoaded() {
        return realWorldSnapshotLoaded;
    }

    public Map<BlockPos, BlockState> getCachedRealWorldSnapshot() {
        return realWorldSnapshot;
    }

    public Map<BlockPos, BlockState> ensureRealWorldSnapshot(@Nullable Level level) {
        if (referenceSnapshot != null && referenceSnapshot != displayedReference) {
            displayedReference = referenceSnapshot;
            realWorldSnapshot.clear();
            int ox = innerBox.min().getX(), oy = innerBox.min().getY(), oz = innerBox.min().getZ();
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int x = outerBox.min().getX(); x <= outerBox.max().getX(); x++) {
                for (int y = outerBox.min().getY(); y <= outerBox.max().getY(); y++) {
                    for (int z = outerBox.min().getZ(); z <= outerBox.max().getZ(); z++) {
                        BlockState state = displayedReference.at(x - ox, y - oy, z - oz);
                        if (state != null && !state.isAir()) {
                            realWorldSnapshot.put(cursor.set(x, y, z).immutable(), state);
                        }
                    }
                }
            }
            realWorldSnapshotLoaded = true;
            return realWorldSnapshot;
        }
        if (realWorldSnapshotLoaded || level == null) {
            return realWorldSnapshot;
        }
        captureWorldChunked(level);
        realWorldSnapshotLoaded = true;
        return realWorldSnapshot;
    }

    private void captureWorldChunked(Level level) {
        realWorldSnapshot.clear();
        int minX = outerBox.min().getX(), maxX = outerBox.max().getX();
        int minY = outerBox.min().getY(), maxY = outerBox.max().getY();
        int minZ = outerBox.min().getZ(), maxZ = outerBox.max().getZ();
        int cx0 = minX >> 4, cz0 = minZ >> 4;
        int cxCount = (maxX >> 4) - cx0 + 1;
        int czCount = (maxZ >> 4) - cz0 + 1;
        LevelChunk[][] chunks = new LevelChunk[cxCount][czCount];
        var source = level.getChunkSource();
        for (int cx = 0; cx < cxCount; cx++) {
            for (int cz = 0; cz < czCount; cz++) {
                chunks[cx][cz] = source.getChunkNow(cx0 + cx, cz0 + cz);
            }
        }
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int cx = 0; cx < cxCount; cx++) {
            int xStart = Math.max(minX, (cx0 + cx) << 4);
            int xEnd = Math.min(maxX, xStart + 15 - (xStart & 15));
            for (int cz = 0; cz < czCount; cz++) {
                LevelChunk chunk = chunks[cx][cz];
                if (chunk == null) continue;
                int zStart = Math.max(minZ, (cz0 + cz) << 4);
                int zEnd = Math.min(maxZ, zStart + 15 - (zStart & 15));
                for (int x = xStart; x <= xEnd; x++) {
                    for (int z = zStart; z <= zEnd; z++) {
                        for (int y = minY; y <= maxY; y++) {
                            cursor.set(x, y, z);
                            if (!level.isInWorldBounds(cursor)) continue;
                            BlockState state = chunk.getBlockState(cursor);
                            if (!state.isAir()) {
                                realWorldSnapshot.put(cursor.immutable(), state);
                            }
                        }
                    }
                }
            }
        }
    }

    public static void processActivePendingCapture() {
        PonderSessionState session = activeSession;
        if (session != null && session.pendingAgentCapture != null) {
            session.processPendingAgentCapture();
        }
    }

    public void processPendingAgentCapture() {
        var request = pendingAgentCapture;
        if (request == null) return;
        pendingAgentCapture = null;
        if (request.future().isDone()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != sessionLevel) {
            request.future().complete(new PonderCaptureCoordinator.CaptureResult(
                    request.moduleId(), request.candidateVersion(), request.preset(),
                    45f, 28f, 1f, null, "世界已切换，无法截图"));
            return;
        }
        var camera = PonderCaptureCoordinator.computePose(request.preset(), request.worldFocusBox(),
                request.worldTargetAnchor(), request.anchorFacing(),
                request.customYaw(), request.customPitch(), request.customZoom());
        String image = null;
        String failure = null;
        try {
            Map<BlockPos, BlockState> terrain = request.includeSurroundingTerrain()
                    ? ensureRealWorldSnapshot(mc.level) : Map.of();
            image = PonderReviewRenderer.capture(request, camera, innerBox, terrain);
        } catch (Exception error) {
            SmartBuilderDebugLog.logError("Ponder review render failed", error);
            failure = "Ponder 高清截图失败：" + error.getMessage();
        }
        request.future().complete(new PonderCaptureCoordinator.CaptureResult(
                request.moduleId(), request.candidateVersion(), request.preset(),
                camera.yaw(), camera.pitch(), camera.zoom(), image, failure));
    }

    public void setUiRefreshListener(@Nullable Runnable listener) {
        this.uiRefreshListener = listener;
    }

    private void notifyUiRefresh() {
        if (uiRefreshListener != null) {
            uiRefreshListener.run();
        }
    }

    private void notifyGameChat(String text, ChatFormatting color) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            Component msg = Component.literal("[SmartBuilder] ").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD)
                    .append(Component.literal(text).withStyle(color));
            mc.player.displayClientMessage(msg, false);
        }
    }

    private void notifyGameActionBarIfClosed(String text) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && !(mc.screen instanceof PonderPreviewScreen)) {
            mc.player.displayClientMessage(
                    Component.literal("[SmartBuilder] " + text).withStyle(ChatFormatting.YELLOW),
                    true
            );
        }
    }

    private void playCompletionDing() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.7f, 1.2f);
        }
    }

    private void handleProgressCallback(String msg) {
        handleProgressCallback(msg, null);
    }

    private void handleProgressCallback(String msg, @Nullable Long revision) {
        Minecraft.getInstance().execute(() -> {
            if (revision != null && !isCurrentVoxelRevision(revision)) return;
            if (msg.startsWith("[STREAM]")) {
                String clean = msg.substring("[STREAM]".length());
                Component line = Component.literal(clean).withStyle(ChatFormatting.YELLOW);
                if (lastLineWasStream && !chatLog.isEmpty()) {
                    chatLog.set(chatLog.size() - 1, line);
                } else {
                    chatLog.add(line);
                    lastLineWasStream = true;
                }
                notifyGameActionBarIfClosed(clean);
            } else {
                lastLineWasStream = false;
                chatLog.add(Component.literal(msg).withStyle(ChatFormatting.YELLOW));
                notifyGameChat(msg, ChatFormatting.YELLOW);
            }
        });
    }

    public void startShapeRequest(String prompt, @Nullable String screenshotBase64) {
        if (isThinking) return;
        if (projectLoadFailed) {
            chatLog.add(Component.literal("项目读取失败。请重新进入此选区重试，或清空会话开启新项目。").withStyle(ChatFormatting.RED));
            notifyUiRefresh();
            return;
        }

        if (worldReference) {
            if (sessionLevel == null || Minecraft.getInstance().level != sessionLevel) {
                chatLog.add(Component.literal("世界已切换，请重新选择范围。").withStyle(ChatFormatting.RED));
                notifyUiRefresh();
                return;
            }
            referenceSnapshot = WorldReference.capture(sessionLevel, outerBox, innerBox);
        }
        String prefix = masterMode
                ? (screenshotBase64 != null ? "[大师+图] > " : "[大师] > ")
                : (screenshotBase64 != null ? "[造型+图] > " : "[造型] > ");
        pendingTurn = takeUndoSnapshot();
        resetMcpOrchestrator();
        lastLineWasStream = false;
        chatLog.add(Component.literal(prefix + prompt).withStyle(ChatFormatting.WHITE));
        isThinking = true;
        activeModuleStatus = masterMode ? "总设计师规划中..." : "";
        notifyUiRefresh();

        Level level = Minecraft.getInstance().level;
        if (masterMode) {
            var before = acceptedProject;
            var undoBefore = pendingTurn;
            final long generation = ++masterRunGeneration;
            notifyGameChat(before == null ? "已启动大师建筑 Agent，正在踏勘选区。"
                    : "正在继续「" + before.title() + "」的修改。", ChatFormatting.LIGHT_PURPLE);

            PonderCaptureCoordinator.CaptureGateway gateway = new PonderCaptureCoordinator.CaptureGateway() {
                @Override
                public CompletableFuture<PonderCaptureCoordinator.CaptureResult> capture(
                        String taskId, String moduleId, int candidateVersion,
                        PonderCaptureCoordinator.CameraPreset preset, SelectionBox worldFocusBox,
                        @Nullable BlockPos worldTargetAnchor, String anchorFacing,
                        boolean includeSurroundingTerrain, Map<BlockPos, BlockState> previewInnerBlocks
                ) {
                    return captureView(taskId, moduleId, candidateVersion, preset, worldFocusBox,
                            worldTargetAnchor, anchorFacing, includeSurroundingTerrain, previewInnerBlocks,
                            null, null, null, ReviewView.DEFAULT);
                }

                @Override
                public CompletableFuture<PonderCaptureCoordinator.CaptureResult> captureView(
                        String taskId, String moduleId, int candidateVersion,
                        PonderCaptureCoordinator.CameraPreset preset, SelectionBox worldFocusBox,
                        @Nullable BlockPos worldTargetAnchor, String anchorFacing,
                        boolean includeSurroundingTerrain, Map<BlockPos, BlockState> previewInnerBlocks,
                        @Nullable Float customYaw, @Nullable Float customPitch, @Nullable Float customZoom, ReviewView view
                ) {
                    CompletableFuture<PonderCaptureCoordinator.CaptureResult> fut = new CompletableFuture<>();
                    Minecraft.getInstance().execute(() -> {
                        if (fut.isDone()) return;
                        if (!taskId.equals(activeMasterTaskId) || Minecraft.getInstance().level != sessionLevel) {
                            fut.complete(new PonderCaptureCoordinator.CaptureResult(
                                    moduleId, candidateVersion, preset, 45f, 28f, 1f, null, "任务已过期/取消"));
                            return;
                        }
                        String camTag = preset.name()
                                + (customYaw != null ? String.format(" y=%.0f", customYaw) : "")
                                + (customPitch != null ? String.format(" p=%.0f", customPitch) : "");
                        activeModuleStatus = "AI 控镜取景: " + moduleId + " v" + candidateVersion + " (" + camTag + ")";
                        pendingAgentCapture = new PonderCaptureCoordinator.CaptureRequest(
                                taskId, moduleId, candidateVersion, preset, worldFocusBox,
                                worldTargetAnchor, anchorFacing, includeSurroundingTerrain,
                                previewInnerBlocks, customYaw, customPitch, customZoom, view, fut
                        );
                    });
                    return fut;
                }

                @Override
                public void publishLivePreview(
                        String statusLabel,
                        Map<BlockPos, BlockState> compositeCompiledBlocks,
                        VoxelScriptEngine.ScriptResult compositeVoxels,
                        Map<String, BlueprintDslCompiler.PaletteEntry> palette
                ) {
                    Minecraft.getInstance().execute(() -> {
                        if (generation != masterRunGeneration || !isThinking || Minecraft.getInstance().level != sessionLevel) return;
                        activeModuleStatus = statusLabel;
                        currentShape = compositeVoxels;
                        currentPalette = new LinkedHashMap<>(palette);
                        compiledMasterBlocks = new HashMap<>(compositeCompiledBlocks);
                        whiteboxMode = compositeCompiledBlocks.isEmpty();
                        notifyUiRefresh();
                    });
                }
            };

            Minecraft minecraft = Minecraft.getInstance();
            LocalPlayer palettePlayer = minecraft.player;
            Set<Block> initialAcquired = collectAcquiredBlocks(palettePlayer);
            if (palettePlayer != null) {
                palettePlayer.connection.send(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.REQUEST_STATS));
            }

            MasterArchitectAgent.ActiveTask task = MasterArchitectAgent.launchMasterTask(
                    aiClient,
                    prompt,
                    screenshotBase64,
                    innerBox,
                    soloMode,
                    level,
                    palettePlayer,
                    gateway,
                    message -> Minecraft.getInstance().execute(() -> {
                        if (generation == masterRunGeneration && isThinking) handleProgressCallback(message, voxelRevision);
                    }),
                    projectArchive,
                    before, referenceSnapshot,
                    () -> minecraft.submit(() -> minecraft.player == palettePlayer
                            ? collectAcquiredBlocks(palettePlayer) : initialAcquired)
                            .completeOnTimeout(initialAcquired, 2, TimeUnit.SECONDS).join()
            );
            activeMasterTask = task;
            activeMasterTaskId = task.taskId();
            final String launchedTaskId = task.taskId();

            task.future().whenComplete((plan, error) -> Minecraft.getInstance().execute(() -> {
                if (!launchedTaskId.equals(activeMasterTaskId) || Minecraft.getInstance().level != sessionLevel) {
                    return; // Discard late results from cancelled/superseded task!
                }
                isThinking = false;
                lastLineWasStream = false;
                pendingAgentCapture = null;
                activeModuleStatus = "";
                activeMasterTask = null;
                activeMasterTaskId = null;
                var saved = task.orchestrator().checkpoint();
                pendingTurn = null;
                if (projectArchive != null) {
                    // All intermediate saves and camera updates share this request's undo target.
                    if (saved != null && (before == null || !saved.checkpoint().equals(before.checkpoint()))) {
                        pushUndoSnapshot(undoBefore);
                    }
                    showProject(saved);
                }
                if (error != null) {
                    Throwable cause = error.getCause() != null ? error.getCause() : error;
                    SmartBuilderDebugLog.logError("Master Agent error", cause);
                    String errText = "大师建筑 Agent 失败: " + cause.getMessage();
                    chatLog.add(Component.literal(errText).withStyle(ChatFormatting.RED));
                    notifyGameChat(errText, ChatFormatting.RED);
                } else if (projectArchive == null) {
                    restoreLocal(undoBefore);
                    applyShapePlan(plan);
                } else if (saved != null && !saved.drafts().isEmpty()) {
                    chatLog.add(Component.literal(plan.summary()).withStyle(ChatFormatting.YELLOW));
                    notifyGameChat("建筑草稿已保存。可打开预览继续修改。", ChatFormatting.YELLOW);
                } else if (saved != null) {
                    announceShapePlan(plan);
                } else {
                    chatLog.add(Component.literal(plan.summary()).withStyle(ChatFormatting.YELLOW));
                }
                if (error == null && referenceSnapshot != null && compiledMasterBlocks != null) {
                    var impact = referenceSnapshot.changes(compiledMasterBlocks);
                    if (impact.replacements() + impact.unknown() > 0) {
                        chatLog.add(Component.translatable("screen.smartbuilder.master_wand.impact",
                                impact.replacements(), impact.unknown()).withStyle(ChatFormatting.GOLD));
                    }
                }
                notifyUiRefresh();
            }));
            return;
        }

        if (currentShape != null) {
            startVoxelEdit(prompt, screenshotBase64, currentShape, voxelRevision);
            return;
        }
        long revision = voxelRevision;
        notifyGameChat("已开始后台生成造型（可随时关闭界面继续游玩，完成后将通知你）", ChatFormatting.GRAY);
        aiClient.requestShapeScript(prompt, screenshotBase64, level, msg -> handleProgressCallback(msg, revision))
                .whenComplete((plan, error) -> Minecraft.getInstance().execute(() -> {
                    if (!isCurrentVoxelRevision(revision)) return;
                    pendingTurn = null;
                    isThinking = false;
                    lastLineWasStream = false;
                    if (error != null) {
                        Throwable cause = error.getCause() != null ? error.getCause() : error;
                        SmartBuilderDebugLog.logError("Stage 1 error", cause);
                        String errText = "造型生成失败: " + cause.getMessage();
                        chatLog.add(Component.literal(errText).withStyle(ChatFormatting.RED));
                        notifyGameChat(errText, ChatFormatting.RED);
                    } else {
                        applyShapePlan(plan);
                    }
                    notifyUiRefresh();
                }));
    }

    private boolean isCurrentVoxelRevision(long revision) {
        return activeSession == this && Minecraft.getInstance().level == sessionLevel && voxelRevision == revision;
    }

    private void startVoxelEdit(String prompt, @Nullable String screenshotBase64,
                                VoxelScriptEngine.ScriptResult base, long revision) {
        notifyGameChat("正在修改当前预览的方块…", ChatFormatting.GRAY);
        aiClient.requestVoxelEdit(prompt, base, revision, screenshotBase64, msg -> handleProgressCallback(msg, revision))
                .whenComplete((edit, error) -> Minecraft.getInstance().execute(() -> {
                    if (!isCurrentVoxelRevision(revision)) return;
                    pendingTurn = null;
                    isThinking = false;
                    lastLineWasStream = false;
                    if (error != null) {
                        Throwable cause = error.getCause() != null ? error.getCause() : error;
                        SmartBuilderDebugLog.logError("Voxel table edit failed", cause);
                        String message = "方块修改失败，已保留当前预览。" + cause.getMessage();
                        chatLog.add(Component.literal(message).withStyle(ChatFormatting.RED));
                        notifyGameChat(message, ChatFormatting.RED);
                    } else {
                        applyVoxelEdit(edit);
                    }
                    notifyUiRefresh();
                }));
    }

    private void applyVoxelEdit(VoxelTableEditor.EditResult edit) {
        if (edit.changedEntries() == 0) {
            String detail = edit.summary().isBlank() ? "" : " " + edit.summary();
            chatLog.add(Component.literal("方块表没有变化。" + detail).withStyle(ChatFormatting.YELLOW));
            return;
        }
        pushUndoSnapshot();
        currentShape = edit.shape();
        voxelRevision++;
        String message = "已修改 " + edit.changedEntries() + " 个方块条目。";
        chatLog.add(Component.literal(message + " " + edit.summary()).withStyle(ChatFormatting.GREEN));
        notifyGameChat(message, ChatFormatting.GREEN);
        playCompletionDing();
    }

    private void applyShapePlan(OpenAiArchitectClient.ShapePlan plan) {
        if (plan.scriptResult().voxels().isEmpty()
                && (plan.compiledBlocks() == null || plan.compiledBlocks().isEmpty())) {
            String warn;
            if (masterMode && plan.summary() != null && !plan.summary().isBlank()) {
                warn = "大师建筑 Agent 未能生成方块：" + plan.summary();
            } else {
                warn = "警告：AI 脚本执行后生成了 0 个有效方块（越界丢弃 "
                        + plan.scriptResult().outOfBoundsCount() + " 个，未知函数 "
                        + plan.scriptResult().unknownFunctions() + "）";
            }
            chatLog.add(Component.literal(warn).withStyle(ChatFormatting.RED));
            notifyGameChat(warn, ChatFormatting.RED);
            return;
        }

        pushUndoSnapshot();
        currentTitle = plan.title();
        currentShape = plan.scriptResult();
        voxelRevision++;
        compiledMasterBlocks = plan.compiledBlocks() != null ? new HashMap<>(plan.compiledBlocks()) : null;
        if (plan.optionalPalette() != null && !plan.optionalPalette().isEmpty()) {
            currentPalette = new LinkedHashMap<>(plan.optionalPalette());
            whiteboxMode = false;
        } else if (compiledMasterBlocks != null && !compiledMasterBlocks.isEmpty()) {
            whiteboxMode = false;
        } else if (currentPalette.isEmpty()) {
            whiteboxMode = true;
        }

        announceShapePlan(plan);
    }

    private void announceShapePlan(OpenAiArchitectClient.ShapePlan plan) {
        boolean partial = masterMode && plan.partial();
        chatLog.add(Component.literal("[" + currentTitle + "] " + plan.summary()).withStyle(partial ? ChatFormatting.YELLOW : ChatFormatting.GREEN));
        if (partial) {
            notifyGameChat("大师建筑「" + plan.title() + "」部分完成，已保留现有成果。请在预览中查看未完成项并继续修改。", ChatFormatting.YELLOW);
            return;
        }
        if (whiteboxMode) {
            chatLog.add(Component.translatable("screen.smartbuilder.ponder.whitebox_ready",
                    plan.scriptResult().usedTags().size(), plan.scriptResult().voxels().size())
                    .withStyle(ChatFormatting.AQUA));
        }
        notifyGameChat((masterMode ? "大师建筑「" : "白模「") + plan.title() + "」已就绪（共 "
                + plan.scriptResult().voxels().size() + " 个体素）！打开预览即可确认并生成蓝图。", ChatFormatting.GREEN);
        playCompletionDing();
    }

    public void startPaintRequest(String styleHint, @Nullable String screenshotBase64) {
        if (masterMode || isThinking || currentShape == null) return;

        pendingTurn = takeUndoSnapshot();
        String label = styleHint.isEmpty() ? "自动配色涂装" : styleHint;
        String prefix = screenshotBase64 != null ? "[涂装+图] > " : "[涂装] > ";
        lastLineWasStream = false;
        chatLog.add(Component.literal(prefix + label).withStyle(ChatFormatting.WHITE));
        isThinking = true;
        notifyUiRefresh();

        notifyGameChat("已开始后台 AI 涂装（可关闭界面继续游玩）", ChatFormatting.GRAY);

        long revision = voxelRevision;
        aiClient.requestColorPainting(styleHint, currentShape.tagShapes(), screenshotBase64, msg -> handleProgressCallback(msg, revision))
                .whenComplete((paintPlan, error) -> Minecraft.getInstance().execute(() -> {
                    if (!isCurrentVoxelRevision(revision)) return;
                    pendingTurn = null;
                    isThinking = false;
                    lastLineWasStream = false;
                    if (error != null) {
                        Throwable cause = error.getCause() != null ? error.getCause() : error;
                        SmartBuilderDebugLog.logError("Stage 2 paint error", cause);
                        String errText = "涂装失败: " + cause.getMessage();
                        chatLog.add(Component.literal(errText).withStyle(ChatFormatting.RED));
                        notifyGameChat(errText, ChatFormatting.RED);
                    } else {
                        pushUndoSnapshot();
                        currentPalette = paintPlan.palette();
                        compiledMasterBlocks = null; // Re-compile from updated palette
                        whiteboxMode = false;
                        chatLog.add(Component.literal("[涂装完成] " + paintPlan.summary()).withStyle(ChatFormatting.GREEN));
                        notifyGameChat("AI 涂装已完成（" + paintPlan.palette().size()
                                + " 个部位已匹配当前整合包方块）！右键建筑权杖查看成果并生成蓝图。", ChatFormatting.GREEN);
                        playCompletionDing();
                    }
                    notifyUiRefresh();
                }));
    }

    private UndoSnapshot takeUndoSnapshot() {
        return new UndoSnapshot(currentTitle, currentShape, new LinkedHashMap<>(currentPalette),
                whiteboxMode, aiClient.getHistorySize(), projectArchive == null ? compiledMasterBlocks : null, acceptedProject);
    }

    public void pushUndoSnapshot() {
        pushUndoSnapshot(takeUndoSnapshot());
    }

    private void pushUndoSnapshot(UndoSnapshot snapshot) {
        // Keep large projects on disk beyond the most recent change.
        if (projectArchive != null && snapshot.project() != null && snapshot.project().checkpoint().turnId() != null) {
            undoStack.clear();
        }
        if (undoStack.size() >= 20) undoStack.removeLast();
        undoStack.push(snapshot);
    }

    public boolean canUndo() {
        if (loadingProject || projectLoadFailed) return false;
        if (isThinking) return pendingTurn != null;
        return !undoStack.isEmpty() || (acceptedProject != null && (acceptedProject.checkpoint().turnId() != null
                || (acceptedProject.drafts().isEmpty() && acceptedProject.latestTurns(2).size() == 2)));
    }

    public boolean undo() {
        if (!canUndo()) return false;
        if (isThinking) return stopAndUndo();
        if (undoStack.isEmpty()) {
            undoArchivedTurn();
            return true;
        }
        UndoSnapshot snap = undoStack.peek();
        if (projectArchive != null) {
            try {
                projectArchive.moveHead(acceptedProject == null ? null : acceptedProject.checkpoint(),
                        snap.project() == null ? null : snap.project().checkpoint());
            } catch (IOException e) {
                reportProjectError("项目撤销失败", e);
                notifyUiRefresh();
                return false;
            }
            showProject(snap.project());
        } else {
            restoreLocal(snap);
        }
        undoStack.pop();
        resetMcpOrchestrator();
        whiteboxMode = snap.whiteboxMode();
        aiClient.rollbackHistoryTo(snap.aiHistorySize());
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.undone").withStyle(ChatFormatting.YELLOW));
        return true;
    }

    private void restoreLocal(UndoSnapshot snap) {
        currentTitle = snap.title();
        currentShape = snap.shape();
        voxelRevision++;
        currentPalette = new LinkedHashMap<>(snap.palette());
        compiledMasterBlocks = snap.compiled();
        whiteboxMode = snap.whiteboxMode();
    }

    private void retireOrdinaryClient() {
        if (!masterMode && isThinking) {
            aiClient.cancelRequests();
            aiClient = new OpenAiArchitectClient(innerBox, soloMode, false, extractedContext.jsonSummary());
        }
    }

    private boolean stopAndUndo() {
        var snap = pendingTurn;
        var task = activeMasterTask;
        pendingTurn = null;
        voxelRevision++;
        retireOrdinaryClient();
        cancelMasterRun();
        resetMcpOrchestrator();
        isThinking = false;
        lastLineWasStream = false;
        activeModuleStatus = "";
        try {
            if (task != null) task.orchestrator().cancelAndRollback();
            if (projectArchive != null) showProject(snap.project());
            else restoreLocal(snap);
            whiteboxMode = snap.whiteboxMode();
            aiClient.rollbackHistoryTo(snap.aiHistorySize());
            chatLog.add(Component.translatable("screen.smartbuilder.ponder.cancelled_undo").withStyle(ChatFormatting.YELLOW));
            return true;
        } catch (IOException ex) {
            reportProjectError("已停止生成，但版本回退失败，重新读取当前项目", ex);
            undoStack.clear();
            restoreProject();
            notifyUiRefresh();
            return false;
        }
    }

    private void undoArchivedTurn() {
        var head = acceptedProject.checkpoint();
        loadingProject = isThinking = true;
        activeModuleStatus = "正在读取上一轮…";
        CompletableFuture.supplyAsync(() -> {
            try {
                return projectArchive.loadPrevious(head);
            } catch (IOException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }).whenComplete((previous, error) -> Minecraft.getInstance().execute(() -> {
            if (activeSession != this || Minecraft.getInstance().level != sessionLevel) return;
            loadingProject = isThinking = false;
            activeModuleStatus = "";
            try {
                if (error != null) throw new IOException("无法读取上一轮", error);
                projectArchive.moveHead(head, previous == null ? null : previous.checkpoint());
                resetMcpOrchestrator();
                showProject(previous);
                chatLog.add(Component.translatable("screen.smartbuilder.ponder.undone").withStyle(ChatFormatting.YELLOW));
            } catch (IOException e) {
                reportProjectError("项目撤销失败", e.getCause() == null ? e : e.getCause());
            }
            notifyUiRefresh();
        }));
    }

    private void cancelMasterRun() {
        masterRunGeneration++;
        if (activeMasterTask != null) {
            activeMasterTask.cancel();
            activeMasterTask = null;
        }
        activeMasterTaskId = null;
        if (pendingAgentCapture != null) {
            pendingAgentCapture.future().complete(new PonderCaptureCoordinator.CaptureResult(
                    pendingAgentCapture.moduleId(), pendingAgentCapture.candidateVersion(),
                    pendingAgentCapture.preset(), 45f, 28f, 1f, null, "会话已结束"));
            pendingAgentCapture = null;
        }
    }

    public boolean canClear() {
        return !loadingProject;
    }

    public void clearAll() {
        if (!canClear()) return;
        pendingTurn = null;
        retireOrdinaryClient();
        voxelRevision++;
        var running = activeMasterTask;
        cancelMasterRun();
        resetMcpOrchestrator();
        isThinking = false;
        lastLineWasStream = false;
        activeModuleStatus = "";
        if (projectArchive != null) {
            try {
                var saved = running == null ? acceptedProject : running.orchestrator().checkpoint();
                var detached = projectArchive.clearHead();
                if (detached == null) {
                    saved = null;
                } else if (saved == null || !detached.equals(saved.checkpoint())) {
                    saved = projectArchive.load(detached);
                }
                showProject(saved);
            } catch (IOException e) {
                reportProjectError("清空项目失败", e);
                restoreProject();
                notifyUiRefresh();
                return;
            }
        }
        pushUndoSnapshot();
        if (projectLoadFailed) undoStack.clear();
        projectLoadFailed = false;
        showProject(null);
        chatLog.clear();
        aiClient.resetHistory();
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.cleared").withStyle(ChatFormatting.YELLOW));
        addWelcomeMessages();
        SmartBuilderDebugLog.logInfo("Session cleared by user.");
    }

    private void addWelcomeMessages() {
        if (masterMode) {
            chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome_master")
                    .withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD));
        }
        if (worldReference) chatLog.add(Component.translatable("screen.smartbuilder.master_wand.reference_welcome")
                .withStyle(ChatFormatting.GOLD));
        if (soloMode) {
            chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome_solo",
                    innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ()).withStyle(ChatFormatting.GOLD));
        } else {
            chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome",
                    outerBox.sizeX(), outerBox.sizeY(), outerBox.sizeZ(),
                    innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ()).withStyle(ChatFormatting.AQUA));
        }
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome_hint").withStyle(ChatFormatting.GRAY));
        chatLog.add(Component.literal("调试日志: " + SmartBuilderDebugLog.getLogFilePath().toString())
                .withStyle(ChatFormatting.DARK_GRAY));
    }
}
