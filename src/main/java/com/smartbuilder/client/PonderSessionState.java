package com.smartbuilder.client;

import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.MasterArchitectAgent;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.SmartBuilderDebugLog;
import com.smartbuilder.ai.VoxelScriptEngine;
import com.smartbuilder.ai.WorldContextExtractor;
import com.smartbuilder.ai.master.PonderCaptureCoordinator;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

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
            int aiHistorySize
    ) {}

    private static @Nullable PonderSessionState activeSession;

    public final SelectionBox outerBox;
    public final SelectionBox innerBox;
    public final boolean soloMode;
    public final boolean masterMode;
    public final WorldContextExtractor.ExtractedContext extractedContext;
    public final OpenAiArchitectClient aiClient;

    public final List<Component> chatLog = new ArrayList<>();
    public final Deque<UndoSnapshot> undoStack = new ArrayDeque<>();
    public String currentTitle = "AI Architecture";

    @Nullable
    public VoxelScriptEngine.ScriptResult currentShape = null;
    public Map<String, BlueprintDslCompiler.PaletteEntry> currentPalette = new LinkedHashMap<>();
    @Nullable
    public Map<BlockPos, BlockState> compiledMasterBlocks = null;
    @Nullable
    public volatile PonderCaptureCoordinator.CaptureRequest pendingAgentCapture = null;
    @Nullable
    private MasterArchitectAgent.ActiveTask activeMasterTask = null;
    @Nullable
    private String activeMasterTaskId = null;
    private long masterRunGeneration;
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

    private PonderSessionState(SelectionBox outerBox, SelectionBox innerBox, boolean soloMode, boolean masterMode, @Nullable Level level) {
        this.outerBox = outerBox;
        this.innerBox = innerBox;
        this.soloMode = soloMode;
        this.masterMode = masterMode;
        this.showOuterContext = !soloMode;
        this.layerSliceMaxY = outerBox.max().getY();
        if (!soloMode && level != null) {
            this.extractedContext = WorldContextExtractor.extract(level, outerBox, innerBox);
        } else {
            this.extractedContext = new WorldContextExtractor.ExtractedContext("{}", 0, 0, 0, false);
        }
        this.aiClient = new OpenAiArchitectClient(innerBox, soloMode, masterMode, extractedContext.jsonSummary());
        SmartBuilderDebugLog.logInfo("New Ponder session started (" + (masterMode ? "MASTER-AGENT/" : "LITE/")
                + (soloMode ? "SOLO" : "DUAL") + "). Outer="
                + outerBox.sizeX() + "x" + outerBox.sizeY() + "x" + outerBox.sizeZ()
                + ", Inner=" + innerBox.sizeX() + "x" + innerBox.sizeY() + "x" + innerBox.sizeZ());
        addWelcomeMessages();
    }

    public static PonderSessionState getOrCreate(SelectionBox outerBox, SelectionBox innerBox, boolean soloMode, boolean masterMode, @Nullable Level level) {
        if (activeSession != null
                && activeSession.soloMode == soloMode
                && activeSession.masterMode == masterMode
                && activeSession.outerBox.equals(outerBox)
                && activeSession.innerBox.equals(innerBox)) {
            return activeSession;
        }
        activeSession = new PonderSessionState(outerBox, innerBox, soloMode, masterMode, level);
        return activeSession;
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
        Minecraft.getInstance().execute(() -> {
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

        String prefix = masterMode
                ? (screenshotBase64 != null ? "[大师+图] > " : "[大师] > ")
                : (screenshotBase64 != null ? "[造型+图] > " : "[造型] > ");
        lastLineWasStream = false;
        chatLog.add(Component.literal(prefix + prompt).withStyle(ChatFormatting.WHITE));
        isThinking = true;
        activeModuleStatus = masterMode ? "总设计师规划中..." : "";
        notifyUiRefresh();

        Level level = Minecraft.getInstance().level;
        if (masterMode) {
            if (activeMasterTask != null) {
                activeMasterTask.cancel();
            }
            final long generation = ++masterRunGeneration;
            notifyGameChat("已启动大师建筑 Agent，正在踏勘并决定第一项施工。", ChatFormatting.LIGHT_PURPLE);

            PonderCaptureCoordinator.CaptureGateway gateway = new PonderCaptureCoordinator.CaptureGateway() {
                @Override
                public CompletableFuture<PonderCaptureCoordinator.CaptureResult> capture(
                        String taskId, String moduleId, int candidateVersion,
                        PonderCaptureCoordinator.CameraPreset preset, SelectionBox worldFocusBox,
                        @Nullable BlockPos worldTargetAnchor, String anchorFacing,
                        boolean includeSurroundingTerrain, Map<BlockPos, BlockState> previewInnerBlocks
                ) {
                    return captureWithOverrides(taskId, moduleId, candidateVersion, preset, worldFocusBox,
                            worldTargetAnchor, anchorFacing, includeSurroundingTerrain, previewInnerBlocks,
                            null, null, null);
                }

                @Override
                public CompletableFuture<PonderCaptureCoordinator.CaptureResult> captureWithOverrides(
                        String taskId, String moduleId, int candidateVersion,
                        PonderCaptureCoordinator.CameraPreset preset, SelectionBox worldFocusBox,
                        @Nullable BlockPos worldTargetAnchor, String anchorFacing,
                        boolean includeSurroundingTerrain, Map<BlockPos, BlockState> previewInnerBlocks,
                        @Nullable Float customYaw, @Nullable Float customPitch, @Nullable Float customZoom
                ) {
                    CompletableFuture<PonderCaptureCoordinator.CaptureResult> fut = new CompletableFuture<>();
                    Minecraft.getInstance().execute(() -> {
                        if (fut.isDone()) return;
                        if (!taskId.equals(activeMasterTaskId)) {
                            fut.complete(new PonderCaptureCoordinator.CaptureResult(
                                    moduleId, candidateVersion, preset, 45f, 28f, 1f, null, "任务已过期/取消"));
                            return;
                        }
                        if (!(Minecraft.getInstance().screen instanceof PonderPreviewScreen)) {
                            fut.complete(new PonderCaptureCoordinator.CaptureResult(
                                    moduleId, candidateVersion, preset, 45f, 28f, 1f, null, "Ponder 窗口未打开"));
                            return;
                        }
                        if (!previewRenderEnabled) {
                            fut.complete(new PonderCaptureCoordinator.CaptureResult(
                                    moduleId, candidateVersion, preset, 45f, 28f, 1f, null, "3D 预览渲染已关闭（专注对话模式）"));
                            return;
                        }
                        compiledMasterBlocks = new HashMap<>(previewInnerBlocks);
                        whiteboxMode = false;
                        String camTag = preset.name()
                                + (customYaw != null ? String.format(" y=%.0f", customYaw) : "")
                                + (customPitch != null ? String.format(" p=%.0f", customPitch) : "");
                        activeModuleStatus = "AI 控镜取景: " + moduleId + " v" + candidateVersion + " (" + camTag + ")";
                        pendingAgentCapture = new PonderCaptureCoordinator.CaptureRequest(
                                taskId, moduleId, candidateVersion, preset, worldFocusBox,
                                worldTargetAnchor, anchorFacing, includeSurroundingTerrain,
                                previewInnerBlocks, customYaw, customPitch, customZoom, fut
                        );
                        notifyUiRefresh();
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
                        if (generation != masterRunGeneration || !isThinking) return;
                        activeModuleStatus = statusLabel;
                        currentShape = compositeVoxels;
                        currentPalette = new LinkedHashMap<>(palette);
                        compiledMasterBlocks = new HashMap<>(compositeCompiledBlocks);
                        whiteboxMode = compositeCompiledBlocks.isEmpty();
                        notifyUiRefresh();
                    });
                }
            };

            MasterArchitectAgent.ActiveTask task = MasterArchitectAgent.launchMasterTask(
                    aiClient,
                    prompt,
                    screenshotBase64,
                    innerBox,
                    soloMode,
                    level,
                    paletteScope,
                    Minecraft.getInstance().player,
                    gateway,
                    message -> Minecraft.getInstance().execute(() -> {
                        if (generation == masterRunGeneration && isThinking) handleProgressCallback(message);
                    })
            );
            activeMasterTask = task;
            activeMasterTaskId = task.taskId();
            final String launchedTaskId = task.taskId();

            task.future().whenComplete((plan, error) -> Minecraft.getInstance().execute(() -> {
                if (!launchedTaskId.equals(activeMasterTaskId)) {
                    return; // Discard late results from cancelled/superseded task!
                }
                isThinking = false;
                lastLineWasStream = false;
                pendingAgentCapture = null;
                activeModuleStatus = "";
                activeMasterTask = null;
                if (error != null) {
                    Throwable cause = error.getCause() != null ? error.getCause() : error;
                    SmartBuilderDebugLog.logError("Master Agent error", cause);
                    String errText = "大师建筑 Agent 失败: " + cause.getMessage();
                    chatLog.add(Component.literal(errText).withStyle(ChatFormatting.RED));
                    notifyGameChat(errText, ChatFormatting.RED);
                } else {
                    applyShapePlan(plan);
                }
                notifyUiRefresh();
            }));
            return;
        }

        notifyGameChat("已开始后台生成造型（可随时关闭界面继续游玩，完成后将通知你）", ChatFormatting.GRAY);
        aiClient.requestShapeScript(prompt, screenshotBase64, level, this::handleProgressCallback)
                .whenComplete((plan, error) -> Minecraft.getInstance().execute(() -> {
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
        compiledMasterBlocks = plan.compiledBlocks() != null ? new HashMap<>(plan.compiledBlocks()) : null;
        if (plan.optionalPalette() != null && !plan.optionalPalette().isEmpty()) {
            currentPalette = new LinkedHashMap<>(plan.optionalPalette());
            whiteboxMode = false;
        } else if (compiledMasterBlocks != null && !compiledMasterBlocks.isEmpty()) {
            whiteboxMode = false;
        } else if (currentPalette.isEmpty()) {
            whiteboxMode = true;
        }

        chatLog.add(Component.literal("[" + plan.title() + "] " + plan.summary()).withStyle(ChatFormatting.GREEN));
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
        if (isThinking || currentShape == null) return;

        String label = styleHint.isEmpty() ? "自动配色涂装" : styleHint;
        String prefix = screenshotBase64 != null ? "[涂装+图] > " : "[涂装] > ";
        lastLineWasStream = false;
        chatLog.add(Component.literal(prefix + label).withStyle(ChatFormatting.WHITE));
        isThinking = true;
        notifyUiRefresh();

        notifyGameChat("已开始后台 AI 涂装（可关闭界面继续游玩）", ChatFormatting.GRAY);

        aiClient.requestColorPainting(styleHint, currentShape.tagShapes(), screenshotBase64, this::handleProgressCallback)
                .whenComplete((paintPlan, error) -> Minecraft.getInstance().execute(() -> {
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

    public void pushUndoSnapshot() {
        if (undoStack.size() >= 20) {
            undoStack.removeLast();
        }
        undoStack.push(new UndoSnapshot(
                currentTitle,
                currentShape,
                new LinkedHashMap<>(currentPalette),
                whiteboxMode,
                aiClient.getHistorySize()
        ));
    }

    public boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public boolean undo() {
        if (undoStack.isEmpty()) {
            return false;
        }
        UndoSnapshot snap = undoStack.pop();
        this.currentTitle = snap.title();
        this.currentShape = snap.shape();
        this.currentPalette = new LinkedHashMap<>(snap.palette());
        this.compiledMasterBlocks = null;
        this.whiteboxMode = snap.whiteboxMode();
        this.aiClient.rollbackHistoryTo(snap.aiHistorySize());
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.undone").withStyle(ChatFormatting.YELLOW));
        SmartBuilderDebugLog.logInfo("Undo performed. Remaining undo steps: " + undoStack.size());
        return true;
    }

    public void clearAll() {
        masterRunGeneration++;
        if (activeMasterTask != null) {
            activeMasterTask.cancel();
            activeMasterTask = null;
        }
        activeMasterTaskId = null;
        if (pendingAgentCapture != null) {
            pendingAgentCapture.future().complete(new PonderCaptureCoordinator.CaptureResult(
                    pendingAgentCapture.moduleId(), pendingAgentCapture.candidateVersion(),
                    pendingAgentCapture.preset(), 45f, 28f, 1f, null, "会话已清空"));
            pendingAgentCapture = null;
        }
        pushUndoSnapshot();
        isThinking = false;
        lastLineWasStream = false;
        activeModuleStatus = "";
        currentShape = null;
        compiledMasterBlocks = null;
        currentPalette.clear();
        currentTitle = "AI Architecture";
        whiteboxMode = true;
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
