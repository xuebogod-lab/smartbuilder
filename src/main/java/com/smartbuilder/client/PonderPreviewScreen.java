package com.smartbuilder.client;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.WorldContextExtractor;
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

    private final SelectionBox outerBox;
    private final SelectionBox innerBox;
    private final WorldContextExtractor.ExtractedContext extractedContext;
    private final OpenAiArchitectClient aiClient;

    // Real world snapshot (outer box, world coordinates -> BlockState)
    private final Map<BlockPos, BlockState> realWorldSnapshot = new HashMap<>();

    // Current AI planned blocks (inner-local coordinates -> BlockState)
    private Map<BlockPos, BlockState> plannedInnerBlocks = new HashMap<>();
    private String currentTitle = "AI Building";

    // Cached renderable surface blocks for 60 FPS Ponder viewport
    private record RenderBlock(int wx, int wy, int wz, BlockState state, boolean isInner, boolean isDiff) {}
    private final List<RenderBlock> cachedRenderBlocks = new ArrayList<>();
    private int currentDiffCount = 0;

    // Camera orbit state
    private float camYaw = 45.0f;
    private float camPitch = 28.0f;
    private float camZoom = 1.0f;
    private float panX = 0.0f;
    private float panY = 0.0f;
    private boolean draggingOrbit = false;
    private boolean draggingPan = false;
    private double lastMouseX;
    private double lastMouseY;

    // Viewport view modes
    private boolean showOuterContext = true;
    private boolean diffOnlyMode = false;
    private int layerSliceMaxY; // inclusive world Y

    // Right panel state
    private boolean showingSettings = false;
    private boolean isThinking = false;
    private boolean pendingCaptureScreenshot = false;
    private String attachedScreenshotBase64 = null;
    private final List<Component> chatLog = new ArrayList<>();

    // Layout bounds
    private int vpX, vpY, vpW, vpH;
    private int panelX, panelY, panelW, panelH;

    // Widgets
    private EditBox promptInput;
    private Button sendButton;
    private Button captureButton;
    private Button demoButton;
    private Button settingsToggleButton;
    private Button createBlueprintButton;
    private Button contextToggleButton;
    private Button diffToggleButton;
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
        this.layerSliceMaxY = outerBox.max().getY();

        Level level = Minecraft.getInstance().level;
        if (level != null) {
            this.extractedContext = WorldContextExtractor.extract(level, outerBox, innerBox);
            snapshotRealWorld(level);
        } else {
            this.extractedContext = new WorldContextExtractor.ExtractedContext("{}", 0, 0, 0, false);
        }
        this.aiClient = new OpenAiArchitectClient(innerBox, extractedContext.jsonSummary());

        chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome",
                outerBox.sizeX(), outerBox.sizeY(), outerBox.sizeZ(),
                innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ()).withStyle(ChatFormatting.AQUA));
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome_hint").withStyle(ChatFormatting.GRAY));

        rebuildRenderCache();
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

    private void rebuildRenderCache() {
        cachedRenderBlocks.clear();
        currentDiffCount = 0;

        // Build combined virtual world map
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

        // Surface culling: keep only blocks with at least one non-opaque neighbor
        for (Map.Entry<BlockPos, BlockState> entry : combined.entrySet()) {
            BlockPos pos = entry.getKey();
            BlockState state = entry.getValue();
            if (state.isAir()) continue;

            boolean isInner = innerBox.contains(pos);
            boolean isDiff = diffFlags.getOrDefault(pos, false);

            if (!showOuterContext && !isInner) continue;
            if (diffOnlyMode && !isDiff) continue;
            if (pos.getY() > layerSliceMaxY) continue;

            if (!isDiff && isCompletelyOccluded(pos, combined)) {
                continue;
            }
            cachedRenderBlocks.add(new RenderBlock(pos.getX(), pos.getY(), pos.getZ(), state, isInner, isDiff));
        }

        if (createBlueprintButton != null) {
            createBlueprintButton.active = currentDiffCount > 0 && !isThinking;
        }
    }

    private boolean isCompletelyOccluded(BlockPos pos, Map<BlockPos, BlockState> map) {
        for (Direction dir : Direction.values()) {
            BlockPos n = pos.relative(dir);
            if (n.getY() > layerSliceMaxY) {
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
        int margin = 10;
        int gap = 8;
        vpX = margin;
        vpY = margin;
        vpW = (int) ((this.width - margin * 2 - gap) * 0.62f);
        vpH = this.height - margin * 2;

        panelX = vpX + vpW + gap;
        panelY = margin;
        panelW = this.width - panelX - margin;
        panelH = vpH;

        // Viewport bottom toolbar
        int barY = vpY + vpH - 24;
        int bx = vpX + 6;
        contextToggleButton = addRenderableWidget(Button.builder(
                contextBtnLabel(),
                b -> {
                    showOuterContext = !showOuterContext;
                    b.setMessage(contextBtnLabel());
                    rebuildRenderCache();
                }).bounds(bx, barY, 76, 20).build());
        bx += 80;

        diffToggleButton = addRenderableWidget(Button.builder(
                diffBtnLabel(),
                b -> {
                    diffOnlyMode = !diffOnlyMode;
                    b.setMessage(diffBtnLabel());
                    rebuildRenderCache();
                }).bounds(bx, barY, 74, 20).build());
        bx += 78;

        layerDownButton = addRenderableWidget(Button.builder(
                Component.literal("Y-"),
                b -> {
                    layerSliceMaxY = Math.max(outerBox.min().getY(), layerSliceMaxY - 1);
                    rebuildRenderCache();
                }).bounds(bx, barY, 24, 20).build());
        bx += 26;

        layerUpButton = addRenderableWidget(Button.builder(
                Component.literal("Y+"),
                b -> {
                    layerSliceMaxY = Math.min(outerBox.max().getY(), layerSliceMaxY + 1);
                    rebuildRenderCache();
                }).bounds(bx, barY, 24, 20).build());
        bx += 26;

        layerAllButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.layer_all"),
                b -> {
                    layerSliceMaxY = outerBox.max().getY();
                    rebuildRenderCache();
                }).bounds(bx, barY, 34, 20).build());
        bx += 38;

        resetViewButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.reset_view"),
                b -> {
                    camYaw = 45.0f;
                    camPitch = 28.0f;
                    camZoom = 1.0f;
                    panX = 0.0f;
                    panY = 0.0f;
                }).bounds(bx, barY, 44, 20).build());

        // Right Panel top settings toggle
        settingsToggleButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.api_settings"),
                b -> {
                    showingSettings = !showingSettings;
                    updatePanelVisibility();
                }).bounds(panelX + panelW - 64, panelY + 4, 60, 18).build());

        // Chat / Prompt controls
        int bottomY = panelY + panelH - 24;
        createBlueprintButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.create_blueprint"),
                b -> createBlueprintAndClose()
        ).bounds(panelX + 6, bottomY, panelW - 12, 20).build());
        createBlueprintButton.active = currentDiffCount > 0;

        int sendRowY = bottomY - 24;
        int demoW = 38;
        int capW = 62;
        int sendW = Math.max(44, panelW - 12 - demoW - capW - 8);
        sendButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.send"),
                b -> sendPromptToAi()
        ).bounds(panelX + 6, sendRowY, sendW, 20).build());

        captureButton = addRenderableWidget(Button.builder(
                captureBtnLabel(),
                b -> toggleOrCaptureScreenshot()
        ).bounds(panelX + 6 + sendW + 4, sendRowY, capW, 20).build());

        demoButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.demo"),
                b -> loadDemoBuilding()
        ).bounds(panelX + 6 + sendW + 4 + capW + 4, sendRowY, demoW, 20).build());

        promptInput = addRenderableWidget(new EditBox(
                this.font,
                panelX + 6,
                sendRowY - 24,
                panelW - 12,
                20,
                Component.translatable("screen.smartbuilder.ponder.prompt_hint")
        ));
        promptInput.setMaxLength(512);
        promptInput.setHint(Component.translatable("screen.smartbuilder.ponder.prompt_hint"));

        // API Settings inputs with generous spacing and clear hints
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
                    chatLog.add(Component.translatable("screen.smartbuilder.ponder.settings_saved")
                            .withStyle(ChatFormatting.GREEN));
                    showingSettings = false;
                    updatePanelVisibility();
                }
        ).bounds(sx, sy + 120, sw, 20).build());

        updatePanelVisibility();
    }

    private void updatePanelVisibility() {
        promptInput.visible = !showingSettings;
        sendButton.visible = !showingSettings;
        captureButton.visible = !showingSettings;
        demoButton.visible = !showingSettings;
        createBlueprintButton.visible = !showingSettings;

        endpointInput.visible = showingSettings;
        apiKeyInput.visible = showingSettings;
        modelInput.visible = showingSettings;
        saveSettingsButton.visible = showingSettings;

        settingsToggleButton.setMessage(showingSettings
                ? Component.translatable("screen.smartbuilder.ponder.back_chat")
                : Component.translatable("screen.smartbuilder.ponder.api_settings"));
    }

    private Component contextBtnLabel() {
        return Component.translatable(showOuterContext
                ? "screen.smartbuilder.ponder.context_on"
                : "screen.smartbuilder.ponder.context_off");
    }

    private Component diffBtnLabel() {
        return Component.translatable(diffOnlyMode
                ? "screen.smartbuilder.ponder.diff_on"
                : "screen.smartbuilder.ponder.diff_off");
    }

    private Component captureBtnLabel() {
        return Component.translatable(attachedScreenshotBase64 != null
                ? "screen.smartbuilder.ponder.screenshot_attached"
                : "screen.smartbuilder.ponder.screenshot_capture");
    }

    private void toggleOrCaptureScreenshot() {
        if (attachedScreenshotBase64 != null) {
            attachedScreenshotBase64 = null;
            if (captureButton != null) {
                captureButton.setMessage(captureBtnLabel());
            }
            chatLog.add(Component.translatable("screen.smartbuilder.ponder.screenshot_cleared")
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
            int srcH = Math.min(full.getHeight() - srcY, (int) Math.round((vpH - 48) * guiScale));

            if (srcW <= 4 || srcH <= 4) {
                return;
            }

            int maxDim = 640;
            int dstW = srcW;
            int dstH = srcH;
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
                if (captureButton != null) {
                    captureButton.setMessage(captureBtnLabel());
                }
                chatLog.add(Component.translatable("screen.smartbuilder.ponder.screenshot_captured", dstW, dstH)
                        .withStyle(ChatFormatting.AQUA));
            }
        } catch (Exception e) {
            chatLog.add(Component.literal("Screenshot error: " + e.getMessage()).withStyle(ChatFormatting.RED));
        }
    }

    private void loadDemoBuilding() {
        BlueprintDslCompiler.CompiledPlan demo = BlueprintDslCompiler.buildDemoStructure(
                Minecraft.getInstance().level,
                innerBox,
                extractedContext.suggestedGroundYLocal()
        );
        applyCompiledPlan(demo);
    }

    private void sendPromptToAi() {
        if (isThinking) return;
        String prompt = promptInput.getValue().trim();
        if (prompt.isEmpty()) return;

        promptInput.setValue("");
        String screenshotToSend = attachedScreenshotBase64;
        attachedScreenshotBase64 = null;
        if (captureButton != null) {
            captureButton.setMessage(captureBtnLabel());
        }

        String prefix = screenshotToSend != null ? "[+Img] > " : "> ";
        chatLog.add(Component.literal(prefix + prompt).withStyle(ChatFormatting.WHITE));
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.thinking").withStyle(ChatFormatting.YELLOW));
        isThinking = true;
        sendButton.active = false;
        createBlueprintButton.active = false;

        Level level = Minecraft.getInstance().level;
        aiClient.requestDesign(prompt, screenshotToSend, level).whenComplete((plan, error) -> {
            Minecraft.getInstance().execute(() -> {
                isThinking = false;
                sendButton.active = true;
                if (error != null) {
                    Throwable cause = error.getCause() != null ? error.getCause() : error;
                    chatLog.add(Component.literal("Error: " + cause.getMessage()).withStyle(ChatFormatting.RED));
                } else {
                    applyCompiledPlan(plan);
                }
                createBlueprintButton.active = currentDiffCount > 0;
            });
        });
    }

    private void applyCompiledPlan(BlueprintDslCompiler.CompiledPlan plan) {
        this.currentTitle = plan.title();
        this.plannedInnerBlocks = plan.localBlocks();
        rebuildRenderCache();
        chatLog.add(Component.literal("[" + plan.title() + "] " + plan.summary()).withStyle(ChatFormatting.GREEN));
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.diff_ready", currentDiffCount)
                .withStyle(ChatFormatting.AQUA));
    }

    private void createBlueprintAndClose() {
        Level level = Minecraft.getInstance().level;
        if (level == null || plannedInnerBlocks.isEmpty()) return;

        BlueprintData data = BlueprintDslCompiler.computeDiffBlueprint(
                level, innerBox, currentTitle, plannedInnerBlocks);
        if (data.changes().isEmpty()) {
            chatLog.add(Component.translatable("screen.smartbuilder.ponder.no_diff").withStyle(ChatFormatting.YELLOW));
            return;
        }
        PacketDistributor.sendToServer(new CreateBlueprintPayload(data));
        this.onClose();
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (!showingSettings && promptInput.isFocused() && (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER)) {
            sendPromptToAi();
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
            camYaw += (float) (mouseX - lastMouseX) * 0.7f;
            camPitch = Math.max(-85.0f, Math.min(85.0f, camPitch + (float) (mouseY - lastMouseY) * 0.6f));
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            return true;
        }
        if (draggingPan) {
            panX += (float) (mouseX - lastMouseX);
            panY += (float) (mouseY - lastMouseY);
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (isInsideViewport(mouseX, mouseY)) {
            camZoom = Math.max(0.35f, Math.min(4.0f, camZoom * (scrollY > 0 ? 1.12f : 0.89f)));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    private boolean isInsideViewport(double mx, double my) {
        return mx >= vpX && mx <= vpX + vpW && my >= vpY && my <= vpY + vpH - 26;
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // Only blur the live Minecraft world behind our screen, BEFORE drawing our crisp Ponder UI & 3D scene
        this.renderBlurredBackground(partialTick);
        graphics.fill(0, 0, this.width, this.height, 0xB80D1117);

        // Left 3D Ponder viewport frame
        graphics.fill(vpX, vpY, vpX + vpW, vpY + vpH, 0xF0131A26);
        graphics.renderOutline(vpX, vpY, vpW, vpH, 0xFF3A506B);

        // Render crisp 3D scene inside viewport
        renderPonder3DScene(graphics);

        // Viewport top overlay info (Create Ponder style)
        graphics.fill(vpX + 1, vpY + 1, vpX + vpW - 1, vpY + 22, 0xCC0B1018);
        Component vpHeader = Component.translatable("screen.smartbuilder.ponder.viewport_header",
                currentTitle, currentDiffCount, layerSliceMaxY - outerBox.min().getY() + 1, outerBox.sizeY());
        graphics.drawString(this.font, vpHeader, vpX + 8, vpY + 7, 0xFFE6F1FF, false);
        graphics.drawString(this.font,
                Component.translatable("screen.smartbuilder.ponder.mouse_hint"),
                vpX + 8, vpY + vpH - 36, 0xFF9EB4CC, false);

        // Right AI Panel frame
        graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, 0xF0171E2C);
        graphics.renderOutline(panelX, panelY, panelW, panelH, 0xFF3A506B);
        graphics.drawString(this.font,
                Component.translatable(showingSettings
                        ? "screen.smartbuilder.ponder.settings_panel_title"
                        : "screen.smartbuilder.ponder.ai_panel_title"),
                panelX + 8, panelY + 9, 0xFF7CE8FF, false);

        if (showingSettings) {
            renderSettingsLabels(graphics);
        } else {
            renderChatHistory(graphics);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // Screen.render() calls renderBackground() first and then renders all widgets crisply on top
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
        int chatBottom = panelY + panelH - 78;
        int maxWidth = panelW - 16;

        graphics.fill(panelX + 5, chatTop, panelX + panelW - 5, chatBottom, 0x880B1018);

        List<FormattedCharSequence> lines = new ArrayList<>();
        for (Component msg : chatLog) {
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
        graphics.enableScissor(vpX + 1, vpY + 22, vpX + vpW - 1, vpY + vpH - 26);

        SelectionBox focusBox = showOuterContext ? outerBox : innerBox;
        double centerX = (focusBox.min().getX() + focusBox.max().getX() + 1) * 0.5;
        double centerY = (focusBox.min().getY() + focusBox.max().getY() + 1) * 0.5;
        double centerZ = (focusBox.min().getZ() + focusBox.max().getZ() + 1) * 0.5;

        float maxDim = Math.max(1, Math.max(focusBox.sizeX(), Math.max(focusBox.sizeY(), focusBox.sizeZ())));
        float baseScale = (Math.min(vpW, vpH - 50) * 0.55f) / maxDim;
        float scale = baseScale * camZoom;

        PoseStack poseStack = graphics.pose();
        poseStack.pushPose();
        poseStack.translate(vpX + vpW * 0.5f + panX, vpY + (vpH - 20) * 0.52f + panY, 450.0f);
        poseStack.scale(scale, -scale, scale);
        poseStack.mulPose(Axis.XP.rotationDegrees(camPitch));
        poseStack.mulPose(Axis.YP.rotationDegrees(camYaw));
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

        // Draw outer (cyan) and inner (green) boundary wireframes inside Ponder stage
        VertexConsumer lineConsumer = bufferSource.getBuffer(RenderType.lines());
        if (showOuterContext) {
            AABB outerAabb = new AABB(
                    outerBox.min().getX(), outerBox.min().getY(), outerBox.min().getZ(),
                    outerBox.max().getX() + 1, outerBox.max().getY() + 1, outerBox.max().getZ() + 1
            );
            LevelRenderer.renderLineBox(poseStack, lineConsumer, outerAabb, 0.2f, 0.85f, 1.0f, 0.6f);
        }

        AABB innerAabb = new AABB(
                innerBox.min().getX(), innerBox.min().getY(), innerBox.min().getZ(),
                innerBox.max().getX() + 1, innerBox.max().getY() + 1, innerBox.max().getZ() + 1
        ).inflate(0.01);
        LevelRenderer.renderLineBox(poseStack, lineConsumer, innerAabb, 0.25f, 1.0f, 0.35f, 0.95f);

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
