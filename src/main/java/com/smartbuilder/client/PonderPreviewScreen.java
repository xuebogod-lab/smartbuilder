package com.smartbuilder.client;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.SmartBuilderDebugLog;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.SelectionBox;
import com.smartbuilder.network.CreateBlueprintPayload;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class PonderPreviewScreen extends Screen {

    private final PonderSessionState session;
    private final SelectionBox outerBox;
    private final SelectionBox innerBox;

    // Live real world snapshot (refreshed each time screen opens)
    private final Map<BlockPos, BlockState> realWorldSnapshot = new HashMap<>();

    // Compiled preview blocks (either Whitebox or Painted)
    private Map<BlockPos, BlockState> plannedInnerBlocks = new HashMap<>();

    // Cached surface blocks for 60 FPS Ponder viewport
    private record RenderBlock(int wx, int wy, int wz, BlockState state, boolean isInner, boolean isDiff) {}
    private final List<RenderBlock> cachedRenderBlocks = new ArrayList<>();
    private int currentDiffCount = 0;

    // Mouse drag state
    private boolean draggingOrbit = false;
    private boolean draggingPan = false;
    private double lastMouseX;
    private double lastMouseY;

    // Transient UI state
    private boolean showingSettings = false;
    private boolean isThinking = false;
    private boolean pendingCaptureScreenshot = false;
    private String attachedScreenshotBase64 = null;

    // Layout bounds
    private int vpX, vpY, vpW, vpH;
    private int panelX, panelY, panelW, panelH;

    // Widgets
    private EditBox promptInput;
    private Button sendShapeButton;
    private Button paintButton;
    private Button captureButton;
    private Button demoButton;
    private Button undoButton;
    private Button clearSessionButton;
    private Button settingsToggleButton;
    private Button createBlueprintButton;

    // Viewport toolbar widgets
    private Button contextToggleButton;
    private Button diffToggleButton;
    private Button stageViewToggleButton;
    private Button scopeToggleButton;
    private Button layerDownButton;
    private Button layerUpButton;
    private Button layerAllButton;
    private Button resetViewButton;

    // Settings widgets
    private EditBox endpointInput;
    private EditBox apiKeyInput;
    private EditBox modelInput;
    private Button saveSettingsButton;

    public PonderPreviewScreen(SelectionBox outerBox, SelectionBox innerBox) {
        super(Component.translatable("screen.smartbuilder.ponder.title"));
        this.outerBox = outerBox;
        this.innerBox = innerBox;

        Level level = Minecraft.getInstance().level;
        this.session = PonderSessionState.getOrCreate(outerBox, innerBox, level);
        if (level != null) {
            snapshotRealWorld(level);
        }
        rebuildPreviewBlocksFromSession();
    }

    private void snapshotRealWorld(Level level) {
        realWorldSnapshot.clear();
        for (int x = outerBox.min().getX(); x <= outerBox.max().getX(); x++) {
            for (int y = outerBox.min().getY(); y <= outerBox.max().getY(); y++) {
                for (int z = outerBox.min().getZ(); z <= outerBox.max().getZ(); z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (!state.isAir()) {
                        realWorldSnapshot.put(pos, state);
                    }
                }
            }
        }
    }

    private void rebuildPreviewBlocksFromSession() {
        if (session.currentShape == null) {
            plannedInnerBlocks = new HashMap<>();
        } else if (session.whiteboxMode || session.currentPalette.isEmpty()) {
            plannedInnerBlocks = BlueprintDslCompiler.renderWhitebox(session.currentShape.voxels());
        } else {
            plannedInnerBlocks = BlueprintDslCompiler.renderPainted(
                    session.currentShape.voxels(),
                    session.currentPalette,
                    session.paletteScope,
                    Minecraft.getInstance().player
            );
        }
        rebuildRenderCache();
    }

    private void rebuildRenderCache() {
        cachedRenderBlocks.clear();
        currentDiffCount = 0;

        Map<BlockPos, BlockState> combined = new HashMap<>(realWorldSnapshot);
        Map<BlockPos, Boolean> diffFlags = new HashMap<>();

        for (Map.Entry<BlockPos, BlockState> entry : plannedInnerBlocks.entrySet()) {
            BlockPos local = entry.getKey();
            BlockPos worldPos = innerBox.min().offset(local.getX(), local.getY(), local.getZ());
            BlockState planned = entry.getValue();
            BlockState real = realWorldSnapshot.get(worldPos);
            boolean isDifferent = (real == null ? !planned.isAir() : !planned.equals(real));
            if (isDifferent) {
                currentDiffCount++;
                diffFlags.put(worldPos, true);
            }
            if (planned.isAir()) {
                combined.remove(worldPos);
            } else {
                combined.put(worldPos, planned);
            }
        }

        for (Map.Entry<BlockPos, BlockState> entry : combined.entrySet()) {
            BlockPos pos = entry.getKey();
            BlockState state = entry.getValue();
            if (state.isAir()) continue;

            boolean isInner = innerBox.contains(pos);
            boolean isDiff = diffFlags.getOrDefault(pos, false);

            if (!session.showOuterContext && !isInner) continue;
            if (session.diffOnlyMode && !isDiff) continue;
            if (pos.getY() > session.layerSliceMaxY) continue;

            if (!isDiff && isCompletelyOccluded(pos, combined)) {
                continue;
            }
            cachedRenderBlocks.add(new RenderBlock(pos.getX(), pos.getY(), pos.getZ(), state, isInner, isDiff));
        }

        updateActionButtonsActive();
    }

    private void updateActionButtonsActive() {
        if (sendShapeButton != null) sendShapeButton.active = !isThinking;
        if (paintButton != null) paintButton.active = !isThinking && session.currentShape != null;
        if (undoButton != null) undoButton.active = !isThinking && session.canUndo();
        if (createBlueprintButton != null) createBlueprintButton.active = !isThinking && currentDiffCount > 0;
        if (stageViewToggleButton != null) {
            stageViewToggleButton.setMessage(stageViewBtnLabel());
            stageViewToggleButton.active = session.currentShape != null && !session.currentPalette.isEmpty();
        }
        if (scopeToggleButton != null) {
            scopeToggleButton.setMessage(scopeBtnLabel());
        }
    }

    private boolean isCompletelyOccluded(BlockPos pos, Map<BlockPos, BlockState> map) {
        for (Direction dir : Direction.values()) {
            BlockPos n = pos.relative(dir);
            if (n.getY() > session.layerSliceMaxY) {
                return false;
            }
            BlockState neighbor = map.get(n);
            if (neighbor == null || !neighbor.canOcclude()) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected void init() {
        int margin = 8;
        int gap = 8;
        vpX = margin;
        vpY = margin;
        vpW = (int) ((this.width - margin * 2 - gap) * 0.60f);
        vpH = this.height - margin * 2;

        panelX = vpX + vpW + gap;
        panelY = margin;
        panelW = this.width - panelX - margin;
        panelH = vpH;

        // Viewport bottom toolbar: dynamically fit all 4 buttons strictly inside vpW
        int barY2 = vpY + vpH - 22;
        int barY1 = vpY + vpH - 43;

        int innerVpW = vpW - 12;
        int btnGap = 3;
        int b4W = (innerVpW - btnGap * 3) / 4;
        int bx = vpX + 6;
        contextToggleButton = addRenderableWidget(Button.builder(
                contextBtnLabel(),
                b -> {
                    session.showOuterContext = !session.showOuterContext;
                    b.setMessage(contextBtnLabel());
                    rebuildRenderCache();
                }).bounds(bx, barY2, b4W, 18).build());
        bx += b4W + btnGap;

        diffToggleButton = addRenderableWidget(Button.builder(
                diffBtnLabel(),
                b -> {
                    session.diffOnlyMode = !session.diffOnlyMode;
                    b.setMessage(diffBtnLabel());
                    rebuildRenderCache();
                }).bounds(bx, barY2, b4W, 18).build());
        bx += b4W + btnGap;

        stageViewToggleButton = addRenderableWidget(Button.builder(
                stageViewBtnLabel(),
                b -> {
                    session.whiteboxMode = !session.whiteboxMode;
                    rebuildPreviewBlocksFromSession();
                }).bounds(bx, barY2, b4W, 18).build());
        bx += b4W + btnGap;

        int lastW = (vpX + vpW - 6) - bx;
        scopeToggleButton = addRenderableWidget(Button.builder(
                scopeBtnLabel(),
                b -> {
                    session.paletteScope = session.paletteScope.next();
                    rebuildPreviewBlocksFromSession();
                }).bounds(bx, barY2, lastW, 18).build());

        // Row above bottom bar: slice & reset view
        int rx = vpX + 6;
        layerDownButton = addRenderableWidget(Button.builder(
                Component.literal("Y-"),
                b -> {
                    session.layerSliceMaxY = Math.max(outerBox.min().getY(), session.layerSliceMaxY - 1);
                    rebuildRenderCache();
                }).bounds(rx, barY1, 24, 18).build());
        rx += 26;

        layerUpButton = addRenderableWidget(Button.builder(
                Component.literal("Y+"),
                b -> {
                    session.layerSliceMaxY = Math.min(outerBox.max().getY(), session.layerSliceMaxY + 1);
                    rebuildRenderCache();
                }).bounds(rx, barY1, 24, 18).build());
        rx += 26;

        layerAllButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.layer_all"),
                b -> {
                    session.layerSliceMaxY = outerBox.max().getY();
                    rebuildRenderCache();
                }).bounds(rx, barY1, 32, 18).build());
        rx += 35;

        resetViewButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.reset_view"),
                b -> {
                    session.camYaw = 45.0f;
                    session.camPitch = 28.0f;
                    session.camZoom = 1.0f;
                    session.panX = 0.0f;
                    session.panY = 0.0f;
                }).bounds(rx, barY1, 46, 18).build());

        // Right Panel top row: [撤销] [清空] [API 配置] cleanly on one row (no blue title text)
        int topGap = 3;
        int apiBtnW = 50;
        int remW = panelW - 12 - apiBtnW - topGap * 2;
        int undoW = remW / 2;
        int clearW = remW - undoW;

        undoButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.undo"),
                b -> {
                    if (session.undo()) {
                        rebuildPreviewBlocksFromSession();
                    }
                }).bounds(panelX + 6, panelY + 5, undoW, 18).build());

        clearSessionButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.clear_all"),
                b -> {
                    isThinking = false;
                    session.clearAll();
                    attachedScreenshotBase64 = null;
                    if (captureButton != null) captureButton.setMessage(captureBtnLabel());
                    rebuildPreviewBlocksFromSession();
                }).bounds(panelX + 6 + undoW + topGap, panelY + 5, clearW, 18).build());

        settingsToggleButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.api_settings"),
                b -> {
                    showingSettings = !showingSettings;
                    updatePanelVisibility();
                }).bounds(panelX + panelW - 6 - apiBtnW, panelY + 5, apiBtnW, 18).build());

        // Right Panel bottom controls
        int bottomY = panelY + panelH - 22;
        createBlueprintButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.create_blueprint"),
                b -> createBlueprintAndClose()
        ).bounds(panelX + 6, bottomY, panelW - 12, 18).build());

        // Action row 2: [截取演示图] [演示]
        int row2Y = bottomY - 21;
        int halfW = (panelW - 16) / 2;
        captureButton = addRenderableWidget(Button.builder(
                captureBtnLabel(),
                b -> toggleOrCaptureScreenshot()
        ).bounds(panelX + 6, row2Y, halfW, 18).build());

        demoButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.demo"),
                b -> loadDemoBuilding()
        ).bounds(panelX + 10 + halfW, row2Y, panelW - 16 - halfW, 18).build());

        // Action row 1: [阶段1: 造型/修改] [阶段2: AI涂装]
        int row1Y = row2Y - 21;
        sendShapeButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.send_shape"),
                b -> sendShapePromptToAi()
        ).bounds(panelX + 6, row1Y, halfW, 18).build());

        paintButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.send_paint"),
                b -> sendPaintPromptToAi()
        ).bounds(panelX + 10 + halfW, row1Y, panelW - 16 - halfW, 18).build());

        // Prompt input box
        promptInput = addRenderableWidget(new EditBox(
                this.font,
                panelX + 6,
                row1Y - 22,
                panelW - 12,
                19,
                Component.translatable("screen.smartbuilder.ponder.prompt_hint")
        ));
        promptInput.setMaxLength(512);
        promptInput.setHint(Component.translatable("screen.smartbuilder.ponder.prompt_hint"));

        // API Settings inputs
        int sx = panelX + 8;
        int sw = panelW - 16;
        int sy = panelY + 46;
        endpointInput = addRenderableWidget(new EditBox(this.font, sx, sy, sw, 20,
                Component.translatable("screen.smartbuilder.ponder.label_endpoint")));
        endpointInput.setMaxLength(256);
        endpointInput.setValue(SmartBuilderConfig.CLIENT.apiEndpoint.get());
        endpointInput.setHint(Component.translatable("screen.smartbuilder.ponder.hint_endpoint"));

        apiKeyInput = addRenderableWidget(new EditBox(this.font, sx, sy + 44, sw, 20,
                Component.translatable("screen.smartbuilder.ponder.label_apikey")));
        apiKeyInput.setMaxLength(256);
        apiKeyInput.setValue(SmartBuilderConfig.CLIENT.apiKey.get());
        apiKeyInput.setHint(Component.translatable("screen.smartbuilder.ponder.hint_apikey"));

        modelInput = addRenderableWidget(new EditBox(this.font, sx, sy + 88, sw, 20,
                Component.translatable("screen.smartbuilder.ponder.label_model")));
        modelInput.setMaxLength(128);
        modelInput.setValue(SmartBuilderConfig.CLIENT.modelName.get());
        modelInput.setHint(Component.translatable("screen.smartbuilder.ponder.hint_model"));

        saveSettingsButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.save_settings"),
                b -> {
                    SmartBuilderConfig.CLIENT.apiEndpoint.set(endpointInput.getValue().trim());
                    SmartBuilderConfig.CLIENT.apiKey.set(apiKeyInput.getValue().trim());
                    SmartBuilderConfig.CLIENT.modelName.set(modelInput.getValue().trim());
                    SmartBuilderConfig.CLIENT_SPEC.save();
                    session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.settings_saved")
                            .withStyle(ChatFormatting.GREEN));
                    showingSettings = false;
                    updatePanelVisibility();
                }
        ).bounds(sx, sy + 120, sw, 20).build());

        updatePanelVisibility();
        updateActionButtonsActive();
    }

    private void updatePanelVisibility() {
        promptInput.visible = !showingSettings;
        sendShapeButton.visible = !showingSettings;
        paintButton.visible = !showingSettings;
        captureButton.visible = !showingSettings;
        demoButton.visible = !showingSettings;
        createBlueprintButton.visible = !showingSettings;
        clearSessionButton.visible = !showingSettings;
        undoButton.visible = !showingSettings;

        endpointInput.visible = showingSettings;
        apiKeyInput.visible = showingSettings;
        modelInput.visible = showingSettings;
        saveSettingsButton.visible = showingSettings;

        settingsToggleButton.setMessage(showingSettings
                ? Component.translatable("screen.smartbuilder.ponder.back_chat")
                : Component.translatable("screen.smartbuilder.ponder.api_settings"));
    }

    private Component contextBtnLabel() {
        return Component.translatable(session.showOuterContext
                ? "screen.smartbuilder.ponder.context_on"
                : "screen.smartbuilder.ponder.context_off");
    }

    private Component diffBtnLabel() {
        return Component.translatable(session.diffOnlyMode
                ? "screen.smartbuilder.ponder.diff_on"
                : "screen.smartbuilder.ponder.diff_off");
    }

    private Component stageViewBtnLabel() {
        return Component.translatable(session.whiteboxMode
                ? "screen.smartbuilder.ponder.view_whitebox"
                : "screen.smartbuilder.ponder.view_painted");
    }

    private Component scopeBtnLabel() {
        return switch (session.paletteScope) {
            case ALL_MODS -> Component.translatable("screen.smartbuilder.ponder.scope_all_mods");
            case VANILLA_ONLY -> Component.translatable("screen.smartbuilder.ponder.scope_vanilla");
            case INVENTORY_ONLY -> Component.translatable("screen.smartbuilder.ponder.scope_inventory");
        };
    }

    private Component captureBtnLabel() {
        return Component.translatable(attachedScreenshotBase64 != null
                ? "screen.smartbuilder.ponder.screenshot_attached"
                : "screen.smartbuilder.ponder.screenshot_capture");
    }

    private void toggleOrCaptureScreenshot() {
        if (attachedScreenshotBase64 != null) {
            attachedScreenshotBase64 = null;
            if (captureButton != null) captureButton.setMessage(captureBtnLabel());
            session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.screenshot_cleared")
                    .withStyle(ChatFormatting.GRAY));
        } else {
            pendingCaptureScreenshot = true;
        }
    }

    private void performViewportScreenshotCapture() {
        Minecraft mc = Minecraft.getInstance();
        try (NativeImage full = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
            double guiScale = mc.getWindow().getGuiScale();
            int srcX = Math.max(0, (int) Math.round((vpX + 1) * guiScale));
            int srcY = Math.max(0, (int) Math.round((vpY + 22) * guiScale));
            int srcW = Math.min(full.getWidth() - srcX, (int) Math.round((vpW - 2) * guiScale));
            int srcH = Math.min(full.getHeight() - srcY, (int) Math.round((vpH - 68) * guiScale));

            if (srcW <= 4 || srcH <= 4) return;

            int maxDim = 640;
            int dstW = srcW, dstH = srcH;
            if (dstW > maxDim || dstH > maxDim) {
                double ratio = Math.min((double) maxDim / dstW, (double) maxDim / dstH);
                dstW = Math.max(1, (int) Math.round(dstW * ratio));
                dstH = Math.max(1, (int) Math.round(dstH * ratio));
            }

            try (NativeImage cropped = new NativeImage(dstW, dstH, false)) {
                for (int y = 0; y < dstH; y++) {
                    int sy = srcY + (int) ((long) y * srcH / dstH);
                    for (int x = 0; x < dstW; x++) {
                        int sx = srcX + (int) ((long) x * srcW / dstW);
                        cropped.setPixelRGBA(x, y, full.getPixelRGBA(sx, sy));
                    }
                }
                byte[] pngBytes = cropped.asByteArray();
                attachedScreenshotBase64 = Base64.getEncoder().encodeToString(pngBytes);
                if (captureButton != null) captureButton.setMessage(captureBtnLabel());
                session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.screenshot_captured", dstW, dstH)
                        .withStyle(ChatFormatting.AQUA));
            }
        } catch (Exception e) {
            session.chatLog.add(Component.literal("Screenshot error: " + e.getMessage()).withStyle(ChatFormatting.RED));
        }
    }

    private void loadDemoBuilding() {
        session.pushUndoSnapshot();
        BlueprintDslCompiler.DemoBundle demo = BlueprintDslCompiler.buildDemoStructure(
                Minecraft.getInstance().level,
                innerBox,
                session.extractedContext.suggestedGroundYLocal()
        );
        session.currentTitle = demo.title();
        session.currentShape = demo.shapeResult();
        session.currentPalette = demo.defaultPalette();
        session.whiteboxMode = false;
        rebuildPreviewBlocksFromSession();

        session.chatLog.add(Component.literal("[" + demo.title() + "] " + demo.summary()).withStyle(ChatFormatting.GREEN));
        session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.diff_ready", currentDiffCount)
                .withStyle(ChatFormatting.AQUA));
    }

    private boolean lastLineWasStream = false;

    private void appendStepLog(String msg) {
        Minecraft.getInstance().execute(() -> {
            if (msg.startsWith("[STREAM]")) {
                String clean = msg.substring("[STREAM]".length());
                Component line = Component.literal(clean).withStyle(ChatFormatting.YELLOW);
                if (lastLineWasStream && !session.chatLog.isEmpty()) {
                    session.chatLog.set(session.chatLog.size() - 1, line);
                } else {
                    session.chatLog.add(line);
                    lastLineWasStream = true;
                }
            } else {
                lastLineWasStream = false;
                session.chatLog.add(Component.literal(msg).withStyle(ChatFormatting.YELLOW));
            }
        });
    }

    private void sendShapePromptToAi() {
        if (isThinking) return;
        String prompt = promptInput.getValue().trim();
        if (prompt.isEmpty()) return;

        promptInput.setValue("");
        String screenshotToSend = consumeScreenshot();

        String prefix = screenshotToSend != null ? "[造型+图] > " : "[造型] > ";
        session.chatLog.add(Component.literal(prefix + prompt).withStyle(ChatFormatting.WHITE));
        isThinking = true;
        updateActionButtonsActive();

        Level level = Minecraft.getInstance().level;
        session.aiClient.requestShapeScript(prompt, screenshotToSend, level, this::appendStepLog)
                .whenComplete((plan, error) -> {
                    Minecraft.getInstance().execute(() -> {
                        isThinking = false;
                        if (error != null) {
                            Throwable cause = error.getCause() != null ? error.getCause() : error;
                            SmartBuilderDebugLog.logError("UI received Stage 1 error", cause);
                            session.chatLog.add(Component.literal("错误: " + cause.getMessage()).withStyle(ChatFormatting.RED));
                            session.chatLog.add(Component.literal("详情已记录至: " + SmartBuilderDebugLog.getLogFilePath().getFileName())
                                    .withStyle(ChatFormatting.DARK_RED));
                        } else {
                            applyShapePlan(plan);
                        }
                        updateActionButtonsActive();
                    });
                });
    }

    private void sendPaintPromptToAi() {
        if (isThinking || session.currentShape == null) return;
        String styleHint = promptInput.getValue().trim();
        promptInput.setValue("");
        String screenshotToSend = consumeScreenshot();

        String label = styleHint.isEmpty() ? "自动配色涂装" : styleHint;
        String prefix = screenshotToSend != null ? "[涂装+图] > " : "[涂装] > ";
        session.chatLog.add(Component.literal(prefix + label).withStyle(ChatFormatting.WHITE));
        isThinking = true;
        updateActionButtonsActive();

        session.aiClient.requestColorPainting(styleHint, session.currentShape.tagShapes(), screenshotToSend, this::appendStepLog)
                .whenComplete((paintPlan, error) -> {
                    Minecraft.getInstance().execute(() -> {
                        isThinking = false;
                        if (error != null) {
                            Throwable cause = error.getCause() != null ? error.getCause() : error;
                            SmartBuilderDebugLog.logError("UI received Stage 2 error", cause);
                            session.chatLog.add(Component.literal("涂装错误: " + cause.getMessage()).withStyle(ChatFormatting.RED));
                        } else {
                            session.pushUndoSnapshot();
                            session.currentPalette = paintPlan.palette();
                            session.whiteboxMode = false;
                            rebuildPreviewBlocksFromSession();
                            session.chatLog.add(Component.literal("[涂装完成] " + paintPlan.summary()).withStyle(ChatFormatting.GREEN));
                            session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.diff_ready", currentDiffCount)
                                    .withStyle(ChatFormatting.AQUA));
                        }
                        updateActionButtonsActive();
                    });
                });
    }

    private String consumeScreenshot() {
        String s = attachedScreenshotBase64;
        attachedScreenshotBase64 = null;
        if (captureButton != null) captureButton.setMessage(captureBtnLabel());
        return s;
    }

    private void applyShapePlan(OpenAiArchitectClient.ShapePlan plan) {
        if (plan.scriptResult().voxels().isEmpty()) {
            session.chatLog.add(Component.literal("警告：AI 脚本执行后生成了 0 个有效方块！（越界丢弃 "
                    + plan.scriptResult().outOfBoundsCount() + " 个，未知函数 "
                    + plan.scriptResult().unknownFunctions() + "）").withStyle(ChatFormatting.RED));
            session.chatLog.add(Component.literal("原始脚本已写入日志：" + SmartBuilderDebugLog.getLogFilePath())
                    .withStyle(ChatFormatting.GOLD));
            return;
        }

        session.pushUndoSnapshot();
        session.currentTitle = plan.title();
        session.currentShape = plan.scriptResult();
        if (plan.optionalPalette() != null && !plan.optionalPalette().isEmpty()) {
            session.currentPalette = plan.optionalPalette();
            session.whiteboxMode = false;
        } else if (session.currentPalette.isEmpty()) {
            session.whiteboxMode = true;
        }
        rebuildPreviewBlocksFromSession();

        session.chatLog.add(Component.literal("[" + plan.title() + "] " + plan.summary()).withStyle(ChatFormatting.GREEN));
        if (session.whiteboxMode) {
            session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.whitebox_ready",
                    plan.scriptResult().usedTags().size(), currentDiffCount).withStyle(ChatFormatting.AQUA));
        } else {
            session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.diff_ready", currentDiffCount)
                    .withStyle(ChatFormatting.AQUA));
        }
    }

    private void createBlueprintAndClose() {
        Level level = Minecraft.getInstance().level;
        if (level == null || plannedInnerBlocks.isEmpty()) return;

        BlueprintData data = BlueprintDslCompiler.computeDiffBlueprint(
                level, innerBox, session.currentTitle, plannedInnerBlocks);
        if (data.changes().isEmpty()) {
            session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.no_diff").withStyle(ChatFormatting.YELLOW));
            return;
        }
        PacketDistributor.sendToServer(new CreateBlueprintPayload(data));
        this.onClose();
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (!showingSettings && promptInput.isFocused() && (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER)) {
            sendShapePromptToAi();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }
        if (isInsideViewport(mouseX, mouseY)) {
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            if (button == 0) {
                draggingOrbit = true;
                return true;
            } else if (button == 1) {
                draggingPan = true;
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        draggingOrbit = false;
        draggingPan = false;
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (draggingOrbit) {
            session.camYaw += (float) (mouseX - lastMouseX) * 0.7f;
            session.camPitch = Math.max(-85.0f, Math.min(85.0f, session.camPitch + (float) (mouseY - lastMouseY) * 0.6f));
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            return true;
        }
        if (draggingPan) {
            session.panX += (float) (mouseX - lastMouseX);
            session.panY += (float) (mouseY - lastMouseY);
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (isInsideViewport(mouseX, mouseY)) {
            session.camZoom = Math.max(0.35f, Math.min(4.0f, session.camZoom * (scrollY > 0 ? 1.12f : 0.89f)));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    private boolean isInsideViewport(double mx, double my) {
        return mx >= vpX && mx <= vpX + vpW && my >= vpY && my <= vpY + vpH - 46;
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBlurredBackground(partialTick);
        graphics.fill(0, 0, this.width, this.height, 0xB80D1117);

        // Left 3D Ponder viewport frame
        graphics.fill(vpX, vpY, vpX + vpW, vpY + vpH, 0xF0131A26);
        graphics.renderOutline(vpX, vpY, vpW, vpH, 0xFF3A506B);

        // Render crisp 3D scene inside viewport
        renderPonder3DScene(graphics);

        // Viewport top overlay info + compass legend
        graphics.fill(vpX + 1, vpY + 1, vpX + vpW - 1, vpY + 22, 0xCC0B1018);
        Component vpHeader = Component.translatable("screen.smartbuilder.ponder.viewport_header",
                "SmartBuilder", currentDiffCount, session.layerSliceMaxY - outerBox.min().getY() + 1, outerBox.sizeY());
        graphics.drawString(this.font, vpHeader, vpX + 8, vpY + 7, 0xFFE6F1FF, false);

        // Compass legend for player & multimodal AI screenshot
        graphics.drawString(this.font,
                Component.translatable("screen.smartbuilder.ponder.compass_legend"),
                vpX + 8, vpY + 26, 0xFFAEC5DE, false);

        graphics.drawString(this.font,
                Component.translatable("screen.smartbuilder.ponder.mouse_hint"),
                vpX + 8, vpY + vpH - 56, 0xFF9EB4CC, false);

        // Right AI Panel frame (top blue title removed for cleaner layout)
        graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, 0xF0171E2C);
        graphics.renderOutline(panelX, panelY, panelW, panelH, 0xFF3A506B);

        if (showingSettings) {
            renderSettingsLabels(graphics);
        } else {
            renderChatHistory(graphics);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);

        if (pendingCaptureScreenshot) {
            pendingCaptureScreenshot = false;
            performViewportScreenshotCapture();
        }
    }

    private void renderSettingsLabels(GuiGraphics graphics) {
        int sx = panelX + 8;
        int sy = panelY + 34;
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.ponder.label_endpoint"), sx, sy, 0xFFE2ECF8, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.ponder.label_apikey"), sx, sy + 44, 0xFFE2ECF8, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.ponder.label_model"), sx, sy + 88, 0xFFE2ECF8, false);
    }

    private void renderChatHistory(GuiGraphics graphics) {
        int chatTop = panelY + 28;
        int chatBottom = panelY + panelH - 90;
        int maxWidth = panelW - 16;

        graphics.fill(panelX + 5, chatTop, panelX + panelW - 5, chatBottom, 0x880B1018);

        List<FormattedCharSequence> lines = new ArrayList<>();
        for (Component msg : session.chatLog) {
            lines.addAll(this.font.split(msg, maxWidth));
        }

        int lineHeight = 10;
        int maxVisible = Math.max(1, (chatBottom - chatTop - 8) / lineHeight);
        int startIdx = Math.max(0, lines.size() - maxVisible);

        int y = chatTop + 4;
        for (int i = startIdx; i < lines.size(); i++) {
            graphics.drawString(this.font, lines.get(i), panelX + 9, y, 0xFFE6EDF3, false);
            y += lineHeight;
        }
    }

    private void renderPonder3DScene(GuiGraphics graphics) {
        graphics.enableScissor(vpX + 1, vpY + 22, vpX + vpW - 1, vpY + vpH - 46);

        SelectionBox focusBox = session.showOuterContext ? outerBox : innerBox;
        double centerX = (focusBox.min().getX() + focusBox.max().getX() + 1) * 0.5;
        double centerY = (focusBox.min().getY() + focusBox.max().getY() + 1) * 0.5;
        double centerZ = (focusBox.min().getZ() + focusBox.max().getZ() + 1) * 0.5;

        float maxDim = Math.max(1, Math.max(focusBox.sizeX(), Math.max(focusBox.sizeY(), focusBox.sizeZ())));
        float baseScale = (Math.min(vpW, vpH - 72) * 0.54f) / maxDim;
        float scale = baseScale * session.camZoom;

        PoseStack poseStack = graphics.pose();
        poseStack.pushPose();
        poseStack.translate(vpX + vpW * 0.5f + session.panX, vpY + (vpH - 36) * 0.52f + session.panY, 450.0f);
        poseStack.scale(scale, -scale, scale);
        poseStack.mulPose(Axis.XP.rotationDegrees(session.camPitch));
        poseStack.mulPose(Axis.YP.rotationDegrees(session.camYaw));
        poseStack.translate(-centerX, -centerY, -centerZ);

        RenderSystem.enableDepthTest();
        Lighting.setupFor3DItems();

        MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        BlockRenderDispatcher dispatcher = Minecraft.getInstance().getBlockRenderer();

        for (RenderBlock rb : cachedRenderBlocks) {
            poseStack.pushPose();
            poseStack.translate(rb.wx(), rb.wy(), rb.wz());
            dispatcher.renderSingleBlock(
                    rb.state(),
                    poseStack,
                    bufferSource,
                    LightTexture.FULL_BRIGHT,
                    OverlayTexture.NO_OVERLAY
            );
            poseStack.popPose();
        }

        // Draw outer (cyan) and inner (green) wireframes + RGB orientation axes at inner origin
        VertexConsumer lineConsumer = bufferSource.getBuffer(RenderType.lines());
        if (session.showOuterContext) {
            AABB outerAabb = new AABB(
                    outerBox.min().getX(), outerBox.min().getY(), outerBox.min().getZ(),
                    outerBox.max().getX() + 1, outerBox.max().getY() + 1, outerBox.max().getZ() + 1
            );
            LevelRenderer.renderLineBox(poseStack, lineConsumer, outerAabb, 0.2f, 0.85f, 1.0f, 0.55f);
        }

        AABB innerAabb = new AABB(
                innerBox.min().getX(), innerBox.min().getY(), innerBox.min().getZ(),
                innerBox.max().getX() + 1, innerBox.max().getY() + 1, innerBox.max().getZ() + 1
        ).inflate(0.01);
        LevelRenderer.renderLineBox(poseStack, lineConsumer, innerAabb, 0.25f, 1.0f, 0.35f, 0.95f);

        // X (Red = East), Y (Yellow = Up), Z (Blue = South) compass guide lines at inner origin
        float ox = innerBox.min().getX();
        float oy = innerBox.min().getY();
        float oz = innerBox.min().getZ();
        float axLen = Math.max(3.0f, Math.min(8.0f, maxDim * 0.4f));
        PoseStack.Pose last = poseStack.last();
        // +X Red (East)
        lineConsumer.addVertex(last, ox, oy, oz).setColor(1.0f, 0.2f, 0.2f, 1.0f).setNormal(last, 1, 0, 0);
        lineConsumer.addVertex(last, ox + axLen, oy, oz).setColor(1.0f, 0.2f, 0.2f, 1.0f).setNormal(last, 1, 0, 0);
        // +Y Yellow (Up)
        lineConsumer.addVertex(last, ox, oy, oz).setColor(1.0f, 0.9f, 0.2f, 1.0f).setNormal(last, 0, 1, 0);
        lineConsumer.addVertex(last, ox, oy + axLen, oz).setColor(1.0f, 0.9f, 0.2f, 1.0f).setNormal(last, 0, 1, 0);
        // +Z Blue (South)
        lineConsumer.addVertex(last, ox, oy, oz).setColor(0.25f, 0.55f, 1.0f, 1.0f).setNormal(last, 0, 0, 1);
        lineConsumer.addVertex(last, ox, oy, oz + axLen).setColor(0.25f, 0.55f, 1.0f, 1.0f).setNormal(last, 0, 0, 1);

        bufferSource.endBatch();

        Lighting.setupForFlatItems();
        poseStack.popPose();
        graphics.disableScissor();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
