package com.smartbuilder.client;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.LitematicExporter;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.SmartBuilderDebugLog;
import com.smartbuilder.ai.master.PonderCaptureCoordinator;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.SelectionBox;
import com.smartbuilder.item.MasterBuilderWandItem;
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
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class PonderPreviewScreen extends Screen {

    private final PonderSessionState session;
    private final SelectionBox outerBox;
    private final SelectionBox innerBox;
    @Nullable
    private final InteractionHand masterWandHand;
    @Nullable
    private final MasterWandData masterWandData;

    // Live real world snapshot (lazily captured when 3D rendering is enabled)
    private final Map<BlockPos, BlockState> realWorldSnapshot = new HashMap<>();
    private boolean realWorldSnapshotLoaded = false;
    private String savedPromptDraft = "";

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
    private boolean pendingCaptureScreenshot = false;
    private boolean renderedAgentCaptureThisFrame = false;
    @Nullable
    private PonderCaptureCoordinator.CameraPose activeAgentCapturePose = null;
    private String attachedScreenshotBase64 = null;
    private int chatScrollLines = 0;
    private int maxChatScroll = 0;

    // Layout bounds
    private int vpX, vpY, vpW, vpH;
    private int panelX, panelY, panelW, panelH;

    // Widgets
    private EditBox promptInput;
    private Button sendShapeButton;
    private Button paintButton;
    private Button captureButton;
    private Button undoButton;
    private Button clearSessionButton;
    private Button settingsToggleButton;
    private Button createBlueprintButton;
    private Button exportLitematicButton;

    // Viewport toolbar widgets
    private Button contextToggleButton;
    private Button diffToggleButton;
    private Button stageViewToggleButton;
    private Button scopeToggleButton;
    private Button layerDownButton;
    private Button layerUpButton;
    private Button layerAllButton;
    private Button resetViewButton;
    private Button renderToggleButton;

    // Settings widgets & combo-box dropdown state
    private enum SettingsDropdown { NONE, MODEL, REASONING }

    private EditBox endpointInput;
    private EditBox apiKeyInput;
    private Button fetchModelsButton;
    private EditBox modelInput;
    private Button modelDropdownButton;
    private EditBox reasoningInput;
    private Button reasoningDropdownButton;
    private Button saveSettingsButton;

    private SettingsDropdown activeDropdown = SettingsDropdown.NONE;
    private int dropdownScroll = 0;
    private boolean filterModelDropdown = false;
    private boolean fetchingModels = false;
    private String modelsStatusText = "";
    private int modelsStatusColor = 0xFF9EB4CC;
    @Nullable
    private OpenAiArchitectClient.ProviderCatalog cachedProviderCatalog = null;

    public PonderPreviewScreen(SelectionBox outerBox, SelectionBox innerBox, boolean soloMode, boolean masterMode) {
        this(outerBox, innerBox, soloMode, masterMode, null, null);
    }

    public PonderPreviewScreen(
            SelectionBox outerBox,
            SelectionBox innerBox,
            boolean soloMode,
            boolean masterMode,
            @Nullable InteractionHand masterWandHand,
            @Nullable MasterWandData masterWandData
    ) {
        super(Component.translatable(masterMode
                ? "screen.smartbuilder.ponder.title_master"
                : "screen.smartbuilder.ponder.title"));
        this.outerBox = outerBox;
        this.innerBox = innerBox;
        this.masterWandHand = masterWandHand;
        this.masterWandData = masterWandData;

        Level level = Minecraft.getInstance().level;
        this.session = PonderSessionState.getOrCreate(outerBox, innerBox, soloMode, masterMode, level);
        if (session.previewRenderEnabled) {
            ensureRealWorldSnapshot();
        }
        rebuildPreviewBlocksFromSession();
    }

    boolean usesSession(PonderSessionState state) {
        return session == state;
    }

    private boolean isMasterTabbed() {
        return masterWandHand != null && masterWandData != null;
    }

    private void ensureRealWorldSnapshot() {
        if (realWorldSnapshotLoaded) return;
        Level level = Minecraft.getInstance().level;
        if (level != null) {
            snapshotRealWorld(level);
            realWorldSnapshotLoaded = true;
        }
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
        if (!session.whiteboxMode && session.compiledMasterBlocks != null && !session.compiledMasterBlocks.isEmpty()) {
            plannedInnerBlocks = new HashMap<>(session.compiledMasterBlocks);
        } else if (session.currentShape == null) {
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

        // Low-load Chat Focus Mode: skip heavy outer-box scan & 3D occlusion mesh entirely!
        if (!session.previewRenderEnabled) {
            Level level = Minecraft.getInstance().level;
            for (Map.Entry<BlockPos, BlockState> entry : plannedInnerBlocks.entrySet()) {
                BlockPos local = entry.getKey();
                BlockPos worldPos = innerBox.min().offset(local.getX(), local.getY(), local.getZ());
                BlockState planned = entry.getValue();
                BlockState real = realWorldSnapshotLoaded
                        ? realWorldSnapshot.get(worldPos)
                        : (level != null ? level.getBlockState(worldPos) : null);
                boolean isDifferent = (real == null || real.isAir())
                        ? !planned.isAir()
                        : !planned.equals(real);
                if (isDifferent) {
                    currentDiffCount++;
                }
            }
            updateActionButtonsActive();
            return;
        }

        ensureRealWorldSnapshot();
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
        boolean busy = session.isThinking;
        if (sendShapeButton != null) sendShapeButton.active = !busy;
        if (paintButton != null) paintButton.active = !busy && session.currentShape != null;
        if (undoButton != null) undoButton.active = !busy && session.canUndo();
        if (clearSessionButton != null) clearSessionButton.active = session.canClear();
        boolean canExport = !busy && (session.acceptedBlocksForDraftPreview == null
                ? currentDiffCount > 0 : !session.acceptedBlocksForDraftPreview.isEmpty());
        if (createBlueprintButton != null) createBlueprintButton.active = canExport;
        if (exportLitematicButton != null) exportLitematicButton.active = canExport;
        if (stageViewToggleButton != null) {
            stageViewToggleButton.setMessage(stageViewBtnLabel());
            stageViewToggleButton.active = session.currentShape != null && !session.currentPalette.isEmpty();
        }
        if (scopeToggleButton != null) {
            scopeToggleButton.setMessage(scopeBtnLabel());
        }
        if (renderToggleButton != null) {
            renderToggleButton.setMessage(renderToggleBtnLabel());
        }
        if (captureButton != null) {
            captureButton.active = session.previewRenderEnabled || attachedScreenshotBase64 != null;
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
        int topTabsH = isMasterTabbed() ? 24 : 0;
        boolean renderOn = session.previewRenderEnabled;

        if (renderOn) {
            vpX = margin;
            vpY = margin + topTabsH;
            vpW = (int) ((this.width - margin * 2 - gap) * 0.60f);
            vpH = this.height - margin * 2 - topTabsH;

            panelX = vpX + vpW + gap;
            panelY = vpY;
            panelW = this.width - panelX - margin;
            panelH = vpH;
        } else {
            // Chat Focus Mode: collapse 3D viewport completely & center a wide conversation panel
            vpX = 0;
            vpY = 0;
            vpW = 0;
            vpH = 0;

            panelW = Math.min(this.width - margin * 2, Math.max(320, (int) (this.width * 0.82f)));
            panelX = (this.width - panelW) / 2;
            panelY = margin + topTabsH;
            panelH = this.height - margin * 2 - topTabsH;
        }

        if (isMasterTabbed()) {
            int tabsX = renderOn ? margin : panelX;
            int tabW = Math.min(148, (panelW - 4) / 2);
            if (renderOn) tabW = 148;
            addRenderableWidget(Button.builder(
                    Component.translatable("screen.smartbuilder.master_wand.tab_bounds"),
                    b -> {
                        MasterWandData latest = masterWandData;
                        Minecraft mc = Minecraft.getInstance();
                        if (mc.player != null) {
                            ItemStack held = mc.player.getItemInHand(masterWandHand);
                            if (held.getItem() instanceof MasterBuilderWandItem) {
                                latest = MasterBuilderWandItem.getData(held);
                            }
                        }
                        mc.setScreen(new MasterWandConfigScreen(masterWandHand, latest));
                    }
            ).bounds(tabsX, margin, tabW, 20).build());

            Button tabPage2 = addRenderableWidget(Button.builder(
                    Component.translatable("screen.smartbuilder.master_wand.tab_preview"),
                    b -> {}
            ).bounds(tabsX + tabW + 4, margin, tabW, 20).build());
            tabPage2.active = false; // Currently on Page 2
        }

        contextToggleButton = null;
        diffToggleButton = null;
        stageViewToggleButton = null;
        scopeToggleButton = null;
        layerDownButton = null;
        layerUpButton = null;
        layerAllButton = null;
        resetViewButton = null;

        if (renderOn) {
            // Viewport bottom toolbar: dynamically fit all 4 buttons strictly inside vpW
            int barY2 = vpY + vpH - 22;
            int barY1 = vpY + vpH - 43;

            int innerVpW = vpW - 12;
            int btnGap = 3;
            int buttonCount = session.masterMode ? 3 : 4;
            int buttonWidth = (innerVpW - btnGap * (buttonCount - 1)) / buttonCount;
            int bx = vpX + 6;
            contextToggleButton = addRenderableWidget(Button.builder(
                    contextBtnLabel(),
                    b -> {
                        session.showOuterContext = !session.showOuterContext;
                        b.setMessage(contextBtnLabel());
                        rebuildRenderCache();
                    }).bounds(bx, barY2, buttonWidth, 18).build());
            if (session.soloMode) {
                contextToggleButton.active = false;
            }
            bx += buttonWidth + btnGap;

            diffToggleButton = addRenderableWidget(Button.builder(
                    diffBtnLabel(),
                    b -> {
                        session.diffOnlyMode = !session.diffOnlyMode;
                        b.setMessage(diffBtnLabel());
                        rebuildRenderCache();
                    }).bounds(bx, barY2, buttonWidth, 18).build());
            bx += buttonWidth + btnGap;

            stageViewToggleButton = addRenderableWidget(Button.builder(
                    stageViewBtnLabel(),
                    b -> {
                        session.whiteboxMode = !session.whiteboxMode;
                        rebuildPreviewBlocksFromSession();
                    }).bounds(bx, barY2, buttonWidth, 18).build());
            bx += buttonWidth + btnGap;

            if (!session.masterMode) {
                int lastWidth = vpX + vpW - 6 - bx;
                scopeToggleButton = addRenderableWidget(Button.builder(
                        scopeBtnLabel(),
                        b -> {
                            session.paletteScope = session.paletteScope.next();
                            session.compiledMasterBlocks = null;
                            rebuildPreviewBlocksFromSession();
                        }).bounds(bx, barY2, lastWidth, 18).build());
            }

            // Row above bottom bar: slice, reset view, and 3D Render ON/OFF switch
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

            int renderBtnW = Math.min(72, Math.max(52, (vpX + vpW - 6) - (rx + 49)));
            renderToggleButton = addRenderableWidget(Button.builder(
                    renderToggleBtnLabel(),
                    b -> togglePreviewRender()
            ).bounds(vpX + vpW - 6 - renderBtnW, barY1, renderBtnW, 18).build());
        }

        // Right / Focused Panel top row: [3D渲染: 关 (when collapsed)] [撤销] [清空] [API 配置]
        int topGap = 3;
        int apiBtnW = 50;
        int curTopX = panelX + 6;
        if (!renderOn) {
            int renderBtnW = 76;
            renderToggleButton = addRenderableWidget(Button.builder(
                    renderToggleBtnLabel(),
                    b -> togglePreviewRender()
            ).bounds(curTopX, panelY + 5, renderBtnW, 18).build());
            curTopX += renderBtnW + topGap;
        }
        int remW = (panelX + panelW - 6 - apiBtnW - topGap) - curTopX;
        int undoW = Math.max(32, remW / 2);
        int clearW = Math.max(32, remW - undoW - topGap);

        undoButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.undo"),
                b -> {
                    if (session.undo()) {
                        rebuildPreviewBlocksFromSession();
                    }
                }).bounds(curTopX, panelY + 5, undoW, 18).build());

        clearSessionButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.clear_all"),
                b -> {
                    session.clearAll();
                    chatScrollLines = 0;
                    attachedScreenshotBase64 = null;
                    if (captureButton != null) captureButton.setMessage(captureBtnLabel());
                    rebuildPreviewBlocksFromSession();
                }).bounds(curTopX + undoW + topGap, panelY + 5, clearW, 18).build());

        settingsToggleButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.api_settings"),
                b -> {
                    showingSettings = !showingSettings;
                    updatePanelVisibility();
                }).bounds(panelX + panelW - 6 - apiBtnW, panelY + 5, apiBtnW, 18).build());

        // Right Panel bottom row: [生成大炮蓝图] and [导出投影] side by side
        int bottomY = panelY + panelH - 22;
        int halfW = (panelW - 16) / 2;
        int rightHalfW = panelW - 16 - halfW;
        createBlueprintButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.create_blueprint"),
                b -> createBlueprintAndClose()
        ).bounds(panelX + 6, bottomY, halfW, 18).build());

        exportLitematicButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.export_litematic"),
                b -> exportLitematicSchematic()
        ).bounds(panelX + 10 + halfW, bottomY, rightHalfW, 18).build());

        // Action row 2: full-width [截取演示图] button
        int row2Y = bottomY - 21;
        captureButton = addRenderableWidget(Button.builder(
                captureBtnLabel(),
                b -> toggleOrCaptureScreenshot()
        ).bounds(panelX + 6, row2Y, panelW - 12, 18).build());

        // Action row 1: Master Mode uses a single unified "Send" button (painting is automated);
        // Lite Mode retains 2-step [Shape / Edit] + [AI Paint].
        int row1Y = row2Y - 21;
        if (session.masterMode) {
            sendShapeButton = addRenderableWidget(Button.builder(
                    Component.translatable("screen.smartbuilder.ponder.master_send"),
                    b -> sendShapePromptToAi()
            ).bounds(panelX + 6, row1Y, panelW - 12, 18).build());
            paintButton = null;
        } else {
            sendShapeButton = addRenderableWidget(Button.builder(
                    Component.translatable("screen.smartbuilder.ponder.send_shape"),
                    b -> sendShapePromptToAi()
            ).bounds(panelX + 6, row1Y, halfW, 18).build());

            paintButton = addRenderableWidget(Button.builder(
                    Component.translatable("screen.smartbuilder.ponder.send_paint"),
                    b -> sendPaintPromptToAi()
            ).bounds(panelX + 10 + halfW, row1Y, panelW - 16 - halfW, 18).build());
        }

        // Prompt input box
        Component promptHint = Component.translatable(session.masterMode
                ? "screen.smartbuilder.ponder.master_prompt_hint"
                : "screen.smartbuilder.ponder.prompt_hint");
        promptInput = addRenderableWidget(new EditBox(
                this.font,
                panelX + 6,
                row1Y - 22,
                panelW - 12,
                19,
                promptHint
        ));
        promptInput.setMaxLength(512);
        promptInput.setHint(promptHint);
        if (!savedPromptDraft.isEmpty()) {
            promptInput.setValue(savedPromptDraft);
            savedPromptDraft = "";
        }

        // API Settings inputs (compact layout + provider model fetcher + editable combo-boxes)
        int sx = panelX + 8;
        int sw = panelW - 16;
        int sy = panelY + 26;
        int dropBtnW = 20;
        int comboW = Math.max(40, sw - dropBtnW - 2);

        endpointInput = addRenderableWidget(new EditBox(this.font, sx, sy + 10, sw, 16,
                Component.translatable("screen.smartbuilder.ponder.label_endpoint")));
        endpointInput.setMaxLength(256);
        endpointInput.setValue(SmartBuilderConfig.CLIENT.apiEndpoint.get());
        endpointInput.setHint(Component.translatable("screen.smartbuilder.ponder.hint_endpoint"));

        apiKeyInput = addRenderableWidget(new EditBox(this.font, sx, sy + 40, sw, 16,
                Component.translatable("screen.smartbuilder.ponder.label_apikey")));
        apiKeyInput.setMaxLength(256);
        apiKeyInput.setValue(SmartBuilderConfig.CLIENT.apiKey.get());
        apiKeyInput.setHint(Component.translatable("screen.smartbuilder.ponder.hint_apikey"));

        cachedProviderCatalog = OpenAiArchitectClient.getCachedCatalog(endpointInput.getValue());
        if (cachedProviderCatalog != null && !cachedProviderCatalog.models().isEmpty()) {
            modelsStatusText = Component.translatable("screen.smartbuilder.ponder.models_loaded",
                    cachedProviderCatalog.models().size()).getString();
            modelsStatusColor = 0xFF7CE8A4;
        }

        fetchModelsButton = addRenderableWidget(Button.builder(
                fetchModelsBtnLabel(),
                b -> triggerFetchProviderModels(false)
        ).bounds(sx, sy + 60, sw, 17).build());

        modelInput = addRenderableWidget(new EditBox(this.font, sx, sy + 91, comboW, 16,
                Component.translatable("screen.smartbuilder.ponder.label_model")));
        modelInput.setMaxLength(128);
        modelInput.setValue(SmartBuilderConfig.CLIENT.modelName.get());
        modelInput.setHint(Component.translatable("screen.smartbuilder.ponder.hint_model"));
        modelInput.setResponder(v -> {
            if (activeDropdown == SettingsDropdown.MODEL) {
                filterModelDropdown = true;
                dropdownScroll = 0;
            }
        });

        modelDropdownButton = addRenderableWidget(Button.builder(
                Component.literal("▾"),
                b -> toggleSettingsDropdown(SettingsDropdown.MODEL)
        ).bounds(sx + comboW + 2, sy + 91, dropBtnW, 16).build());

        reasoningInput = addRenderableWidget(new EditBox(this.font, sx, sy + 121, comboW, 16,
                Component.translatable("screen.smartbuilder.ponder.label_reasoning")));
        reasoningInput.setMaxLength(64);
        reasoningInput.setValue(SmartBuilderConfig.CLIENT.reasoningEffort.get());
        reasoningInput.setHint(Component.translatable("screen.smartbuilder.ponder.hint_reasoning"));

        reasoningDropdownButton = addRenderableWidget(Button.builder(
                Component.literal("▾"),
                b -> toggleSettingsDropdown(SettingsDropdown.REASONING)
        ).bounds(sx + comboW + 2, sy + 121, dropBtnW, 16).build());

        saveSettingsButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.save_settings"),
                b -> {
                    SmartBuilderConfig.CLIENT.apiEndpoint.set(endpointInput.getValue().trim());
                    SmartBuilderConfig.CLIENT.apiKey.set(apiKeyInput.getValue().trim());
                    SmartBuilderConfig.CLIENT.modelName.set(modelInput.getValue().trim());
                    SmartBuilderConfig.CLIENT.reasoningEffort.set(reasoningInput.getValue().trim());
                    SmartBuilderConfig.CLIENT_SPEC.save();
                    session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.settings_saved")
                            .withStyle(ChatFormatting.GREEN));
                    activeDropdown = SettingsDropdown.NONE;
                    showingSettings = false;
                    updatePanelVisibility();
                }
        ).bounds(sx, sy + 154, sw, 18).build());

        updatePanelVisibility();
        updateActionButtonsActive();
        session.setUiRefreshListener(this::rebuildPreviewBlocksFromSession);
    }

    @Override
    public void removed() {
        session.setUiRefreshListener(null);
        super.removed();
    }

    private void updatePanelVisibility() {
        promptInput.visible = !showingSettings;
        sendShapeButton.visible = !showingSettings;
        if (paintButton != null) {
            paintButton.visible = !showingSettings && !session.masterMode;
        }
        captureButton.visible = !showingSettings;
        createBlueprintButton.visible = !showingSettings;
        exportLitematicButton.visible = !showingSettings;
        clearSessionButton.visible = !showingSettings;
        undoButton.visible = !showingSettings;
        if (renderToggleButton != null && !session.previewRenderEnabled) {
            renderToggleButton.visible = !showingSettings;
        }

        endpointInput.visible = showingSettings;
        apiKeyInput.visible = showingSettings;
        fetchModelsButton.visible = showingSettings;
        modelInput.visible = showingSettings;
        modelDropdownButton.visible = showingSettings;
        reasoningInput.visible = showingSettings;
        reasoningDropdownButton.visible = showingSettings;
        saveSettingsButton.visible = showingSettings;
        if (!showingSettings) {
            activeDropdown = SettingsDropdown.NONE;
        }
        updateDropdownButtonArrows();

        settingsToggleButton.setMessage(showingSettings
                ? Component.translatable("screen.smartbuilder.ponder.back_chat")
                : Component.translatable("screen.smartbuilder.ponder.api_settings"));
    }

    private Component fetchModelsBtnLabel() {
        if (fetchingModels) {
            return Component.translatable("screen.smartbuilder.ponder.fetching_models");
        }
        if (cachedProviderCatalog != null && !cachedProviderCatalog.models().isEmpty()) {
            return Component.translatable("screen.smartbuilder.ponder.refresh_models",
                    cachedProviderCatalog.models().size());
        }
        return Component.translatable("screen.smartbuilder.ponder.fetch_models");
    }

    private void updateDropdownButtonArrows() {
        if (modelDropdownButton != null) {
            modelDropdownButton.setMessage(Component.literal(activeDropdown == SettingsDropdown.MODEL ? "▴" : "▾"));
        }
        if (reasoningDropdownButton != null) {
            reasoningDropdownButton.setMessage(Component.literal(activeDropdown == SettingsDropdown.REASONING ? "▴" : "▾"));
        }
    }

    private void toggleSettingsDropdown(SettingsDropdown target) {
        if (activeDropdown == target) {
            activeDropdown = SettingsDropdown.NONE;
            updateDropdownButtonArrows();
            return;
        }
        if (target == SettingsDropdown.MODEL
                && (cachedProviderCatalog == null || cachedProviderCatalog.models().isEmpty())
                && !fetchingModels) {
            triggerFetchProviderModels(true);
            return;
        }
        activeDropdown = target;
        dropdownScroll = 0;
        filterModelDropdown = false;
        updateDropdownButtonArrows();
    }

    private void triggerFetchProviderModels(boolean openModelDropdownOnSuccess) {
        if (fetchingModels) return;
        String ep = endpointInput != null ? endpointInput.getValue().trim() : "";
        String key = apiKeyInput != null ? apiKeyInput.getValue().trim() : "";
        if (ep.isEmpty()) {
            modelsStatusText = Component.translatable("screen.smartbuilder.ponder.models_empty_endpoint").getString();
            modelsStatusColor = 0xFFFF7070;
            return;
        }

        fetchingModels = true;
        modelsStatusText = Component.translatable("screen.smartbuilder.ponder.fetching_models").getString();
        modelsStatusColor = 0xFFF5D76E;
        if (fetchModelsButton != null) {
            fetchModelsButton.active = false;
            fetchModelsButton.setMessage(fetchModelsBtnLabel());
        }

        OpenAiArchitectClient.fetchProviderModels(ep, key).whenComplete((catalog, err) ->
                Minecraft.getInstance().execute(() -> {
                    fetchingModels = false;
                    if (fetchModelsButton != null) {
                        fetchModelsButton.active = true;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        modelsStatusText = Component.translatable("screen.smartbuilder.ponder.models_fetch_failed",
                                cause.getMessage() != null ? cause.getMessage() : "Error").getString();
                        modelsStatusColor = 0xFFFF7070;
                    } else if (catalog.models().isEmpty()) {
                        cachedProviderCatalog = catalog;
                        modelsStatusText = Component.translatable("screen.smartbuilder.ponder.models_none_found").getString();
                        modelsStatusColor = 0xFFF5D76E;
                    } else {
                        cachedProviderCatalog = catalog;
                        modelsStatusText = Component.translatable("screen.smartbuilder.ponder.models_loaded",
                                catalog.models().size()).getString();
                        modelsStatusColor = 0xFF7CE8A4;
                        if (openModelDropdownOnSuccess && showingSettings) {
                            activeDropdown = SettingsDropdown.MODEL;
                            dropdownScroll = 0;
                            filterModelDropdown = false;
                        }
                    }
                    if (fetchModelsButton != null) {
                        fetchModelsButton.setMessage(fetchModelsBtnLabel());
                    }
                    updateDropdownButtonArrows();
                })
        );
    }

    private List<String> getActiveDropdownItems() {
        if (activeDropdown == SettingsDropdown.MODEL) {
            if (cachedProviderCatalog == null || cachedProviderCatalog.models().isEmpty()) {
                return List.of();
            }
            String filter = (filterModelDropdown && modelInput != null)
                    ? modelInput.getValue().trim().toLowerCase(java.util.Locale.ROOT) : "";
            List<String> out = new ArrayList<>();
            for (OpenAiArchitectClient.ProviderModelInfo info : cachedProviderCatalog.models()) {
                if (filter.isEmpty() || info.id().toLowerCase(java.util.Locale.ROOT).contains(filter)) {
                    out.add(info.id());
                }
            }
            return out;
        }
        if (activeDropdown == SettingsDropdown.REASONING) {
            String curModel = modelInput != null ? modelInput.getValue().trim() : "";
            return OpenAiArchitectClient.getReasoningOptionsForModel(cachedProviderCatalog, curModel);
        }
        return List.of();
    }

    private record DropdownRect(int x, int y, int w, int h, int itemH, int visibleRows) {
        boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    @Nullable
    private DropdownRect computeActiveDropdownRect(int itemCount) {
        if (!showingSettings || activeDropdown == SettingsDropdown.NONE) return null;
        EditBox anchor = activeDropdown == SettingsDropdown.MODEL ? modelInput : reasoningInput;
        if (anchor == null) return null;

        int x = panelX + 8;
        int w = panelW - 16;
        int itemH = 13;
        int desiredRows = Math.max(1, Math.min(7, itemCount));
        int desiredH = desiredRows * itemH + 4;

        int belowY = anchor.getY() + anchor.getHeight() + 1;
        int spaceBelow = (panelY + panelH - 4) - belowY;
        int spaceAbove = (anchor.getY() - 1) - (panelY + 24);

        boolean openDown = spaceBelow >= desiredH || spaceBelow >= spaceAbove;
        int availH = Math.max(itemH + 4, openDown ? spaceBelow : spaceAbove);
        int visibleRows = Math.max(1, Math.min(desiredRows, (availH - 4) / itemH));
        int h = visibleRows * itemH + 4;
        int y = openDown ? belowY : (anchor.getY() - 1 - h);
        return new DropdownRect(x, y, w, h, itemH, visibleRows);
    }

    private Component renderToggleBtnLabel() {
        return Component.translatable(session.previewRenderEnabled
                ? "screen.smartbuilder.ponder.render_on"
                : "screen.smartbuilder.ponder.render_off");
    }

    private void togglePreviewRender() {
        if (promptInput != null) {
            savedPromptDraft = promptInput.getValue();
        }
        session.previewRenderEnabled = !session.previewRenderEnabled;
        draggingOrbit = false;
        draggingPan = false;
        rebuildRenderCache();
        this.rebuildWidgets();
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
            case SURVIVAL -> Component.translatable("screen.smartbuilder.ponder.scope_survival");
            case ALL_VANILLA -> Component.translatable("screen.smartbuilder.ponder.scope_all_vanilla");
            case ALL_MODPACK -> Component.translatable("screen.smartbuilder.ponder.scope_all_modpack");
            case NATURAL, ACQUIRED -> throw new IllegalStateException("Automatic palette scope is not a manual option");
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
        String encoded = captureViewportPngBase64(640);
        if (encoded != null) {
            attachedScreenshotBase64 = encoded;
            if (captureButton != null) captureButton.setMessage(captureBtnLabel());
            session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.screenshot_captured", 640, 480)
                    .withStyle(ChatFormatting.AQUA));
        }
    }

    @Nullable
    private String captureViewportPngBase64(int maxDim) {
        Minecraft mc = Minecraft.getInstance();
        try (NativeImage full = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
            double guiScale = mc.getWindow().getGuiScale();
            int srcX = Math.max(0, (int) Math.round((vpX + 1) * guiScale));
            int srcY = Math.max(0, (int) Math.round((vpY + 22) * guiScale));
            int srcW = Math.min(full.getWidth() - srcX, (int) Math.round((vpW - 2) * guiScale));
            int srcH = Math.min(full.getHeight() - srcY, (int) Math.round((vpH - 68) * guiScale));

            if (srcW <= 4 || srcH <= 4) return null;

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
                return Base64.getEncoder().encodeToString(pngBytes);
            }
        } catch (Exception e) {
            SmartBuilderDebugLog.logError("Ponder screenshot capture failed", e);
            return null;
        }
    }

    private void sendShapePromptToAi() {
        if (session.isThinking) return;
        String prompt = promptInput.getValue().trim();
        if (prompt.isEmpty()) return;

        promptInput.setValue("");
        chatScrollLines = 0;
        String screenshotToSend = consumeScreenshot();
        session.startShapeRequest(prompt, screenshotToSend);
    }

    private void sendPaintPromptToAi() {
        if (session.isThinking || session.currentShape == null) return;
        String styleHint = promptInput.getValue().trim();
        promptInput.setValue("");
        chatScrollLines = 0;
        String screenshotToSend = consumeScreenshot();
        session.startPaintRequest(styleHint, screenshotToSend);
    }

    private String consumeScreenshot() {
        String s = attachedScreenshotBase64;
        attachedScreenshotBase64 = null;
        if (captureButton != null) captureButton.setMessage(captureBtnLabel());
        return s;
    }

    private Map<BlockPos, BlockState> blocksForExport() {
        return session.acceptedBlocksForDraftPreview == null ? plannedInnerBlocks : session.acceptedBlocksForDraftPreview;
    }

    private void createBlueprintAndClose() {
        Level level = Minecraft.getInstance().level;
        var blocks = blocksForExport();
        if (session.isThinking || level == null || blocks.isEmpty()) return;

        BlueprintData data = BlueprintDslCompiler.computeDiffBlueprint(
                level, innerBox, session.currentTitle, blocks);
        if (data.changes().isEmpty()) {
            session.chatLog.add(Component.translatable("screen.smartbuilder.ponder.no_diff").withStyle(ChatFormatting.YELLOW));
            return;
        }
        PacketDistributor.sendToServer(new CreateBlueprintPayload(data));
        this.onClose();
    }

    private void exportLitematicSchematic() {
        var blocks = blocksForExport();
        if (session.isThinking || blocks.isEmpty()) return;
        try {
            LitematicExporter.ExportResult result = LitematicExporter.exportToSchematicsFolder(
                    session.currentTitle, innerBox, blocks);
            Component okMsg = Component.translatable("screen.smartbuilder.ponder.litematic_exported",
                    result.filePath().getFileName().toString(), result.totalBlocks()).withStyle(ChatFormatting.GREEN);
            session.chatLog.add(okMsg);
            chatScrollLines = 0;

            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                mc.player.displayClientMessage(
                        Component.literal("[SmartBuilder] ").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD)
                                .append(okMsg)
                                .append(Component.literal(" (" + result.filePath() + ")").withStyle(ChatFormatting.GRAY)),
                        false
                );
            }
        } catch (Exception e) {
            SmartBuilderDebugLog.logError("Failed to export .litematic", e);
            session.chatLog.add(Component.literal("导出投影失败: " + e.getMessage()).withStyle(ChatFormatting.RED));
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (showingSettings && activeDropdown != SettingsDropdown.NONE && keyCode == GLFW.GLFW_KEY_ESCAPE) {
            activeDropdown = SettingsDropdown.NONE;
            updateDropdownButtonArrows();
            return true;
        }
        if (!showingSettings && promptInput.isFocused() && (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER)) {
            sendShapePromptToAi();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (showingSettings && activeDropdown != SettingsDropdown.NONE && button == 0) {
            List<String> items = getActiveDropdownItems();
            DropdownRect rect = computeActiveDropdownRect(Math.max(1, items.size()));
            if (rect != null && rect.contains(mouseX, mouseY)) {
                int maxScroll = Math.max(0, items.size() - rect.visibleRows());
                dropdownScroll = Math.max(0, Math.min(dropdownScroll, maxScroll));
                int relY = (int) mouseY - (rect.y() + 2);
                int row = relY / rect.itemH();
                int idx = dropdownScroll + row;
                if (idx >= 0 && idx < items.size()) {
                    String chosen = items.get(idx);
                    if (activeDropdown == SettingsDropdown.MODEL) {
                        modelInput.setValue(chosen);
                        modelInput.moveCursorToStart(false);
                        // Notify if the chosen model exposes provider-specific reasoning efforts
                        if (cachedProviderCatalog != null) {
                            OpenAiArchitectClient.ProviderModelInfo info = cachedProviderCatalog.findModel(chosen);
                            if (info != null && !info.reasoningEfforts().isEmpty()) {
                                modelsStatusText = Component.translatable("screen.smartbuilder.ponder.reasoning_provider_opts",
                                        String.join("/", info.reasoningEfforts())).getString();
                                modelsStatusColor = 0xFF7CE8FF;
                            }
                        }
                    } else if (activeDropdown == SettingsDropdown.REASONING) {
                        reasoningInput.setValue(chosen);
                    }
                }
                activeDropdown = SettingsDropdown.NONE;
                updateDropdownButtonArrows();
                return true;
            }
            // Click outside dropdown -> close it unless clicking its own toggle button (which toggles cleanly)
            boolean onModelToggle = modelDropdownButton != null && modelDropdownButton.isMouseOver(mouseX, mouseY);
            boolean onReasonToggle = reasoningDropdownButton != null && reasoningDropdownButton.isMouseOver(mouseX, mouseY);
            boolean onModelBox = activeDropdown == SettingsDropdown.MODEL && modelInput != null && modelInput.isMouseOver(mouseX, mouseY);
            boolean onReasonBox = activeDropdown == SettingsDropdown.REASONING && reasoningInput != null && reasoningInput.isMouseOver(mouseX, mouseY);
            if (!onModelToggle && !onReasonToggle && !onModelBox && !onReasonBox) {
                activeDropdown = SettingsDropdown.NONE;
                updateDropdownButtonArrows();
            }
        }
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
        if (showingSettings && activeDropdown != SettingsDropdown.NONE) {
            List<String> items = getActiveDropdownItems();
            DropdownRect rect = computeActiveDropdownRect(Math.max(1, items.size()));
            if (rect != null && rect.contains(mouseX, mouseY)) {
                int maxScroll = Math.max(0, items.size() - rect.visibleRows());
                int delta = scrollY > 0 ? -1 : 1;
                dropdownScroll = Math.max(0, Math.min(maxScroll, dropdownScroll + delta));
                return true;
            }
        }
        if (isInsideViewport(mouseX, mouseY)) {
            session.camZoom = Math.max(0.35f, Math.min(4.0f, session.camZoom * (scrollY > 0 ? 1.12f : 0.89f)));
            return true;
        }
        if (!showingSettings && isInsideChatBox(mouseX, mouseY)) {
            int delta = scrollY > 0 ? 2 : -2;
            chatScrollLines = Math.max(0, Math.min(maxChatScroll, chatScrollLines + delta));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    private boolean isInsideViewport(double mx, double my) {
        return session.previewRenderEnabled && vpW > 0
                && mx >= vpX && mx <= vpX + vpW && my >= vpY && my <= vpY + vpH - 46;
    }

    private int getChatTopY() {
        return session.previewRenderEnabled ? (panelY + 28) : (panelY + 42);
    }

    private boolean isInsideChatBox(double mx, double my) {
        int chatTop = getChatTopY();
        int chatBottom = panelY + panelH - 90;
        return mx >= panelX + 5 && mx <= panelX + panelW - 5 && my >= chatTop && my <= chatBottom;
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBlurredBackground(partialTick);
        graphics.fill(0, 0, this.width, this.height, 0xB80D1117);

        if (session.previewRenderEnabled && vpW > 0) {
            // Left 3D Ponder viewport frame
            graphics.fill(vpX, vpY, vpX + vpW, vpY + vpH, 0xF0131A26);
            graphics.renderOutline(vpX, vpY, vpW, vpH, 0xFF3A506B);

            // Render crisp 3D scene inside viewport
            renderPonder3DScene(graphics);

            // Viewport top overlay info + compass legend
            graphics.fill(vpX + 1, vpY + 1, vpX + vpW - 1, vpY + 22, 0xCC0B1018);
            String headerLabel = (session.activeModuleStatus != null && !session.activeModuleStatus.isBlank())
                    ? session.activeModuleStatus : "SmartBuilder";
            Component vpHeader = Component.translatable("screen.smartbuilder.ponder.viewport_header",
                    headerLabel, currentDiffCount, session.layerSliceMaxY - outerBox.min().getY() + 1, outerBox.sizeY());
            graphics.drawString(this.font, vpHeader, vpX + 8, vpY + 7, 0xFFE6F1FF, false);

            if (!renderedAgentCaptureThisFrame) {
                graphics.drawString(this.font,
                        Component.translatable("screen.smartbuilder.ponder.compass_legend"),
                        vpX + 8, vpY + 26, 0xFFAEC5DE, false);
                graphics.drawString(this.font,
                        Component.translatable("screen.smartbuilder.ponder.mouse_hint"),
                        vpX + 8, vpY + vpH - 56, 0xFF9EB4CC, false);
            }
        }

        // Right / Centered Chat-Focus AI Panel frame
        graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, 0xF0171E2C);
        graphics.renderOutline(panelX, panelY, panelW, panelH, 0xFF3A506B);

        if (showingSettings) {
            renderSettingsLabels(graphics);
        } else {
            if (!session.previewRenderEnabled) {
                graphics.fill(panelX + 5, panelY + 26, panelX + panelW - 5, panelY + 40, 0xCC132030);
                String statusSuffix = (session.activeModuleStatus != null && !session.activeModuleStatus.isBlank())
                        ? " | " + session.activeModuleStatus : "";
                String banner = Component.translatable("screen.smartbuilder.ponder.chat_focus_banner",
                        innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ(), currentDiffCount).getString() + statusSuffix;
                String clipped = this.font.plainSubstrByWidth(banner, panelW - 18);
                graphics.drawString(this.font, clipped, panelX + 9, panelY + 29, 0xFF9ED5FF, false);
            }
            renderChatHistory(graphics);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderedAgentCaptureThisFrame = false;
        activeAgentCapturePose = null;

        super.render(graphics, mouseX, mouseY, partialTick);

        if (showingSettings && activeDropdown != SettingsDropdown.NONE) {
            renderSettingsDropdownOverlay(graphics, mouseX, mouseY);
        }

        if (pendingCaptureScreenshot) {
            pendingCaptureScreenshot = false;
            performViewportScreenshotCapture();
        }

        // Complete version-bound Master Architect Agent capture after its framed 3D scene has rendered!
        PonderCaptureCoordinator.CaptureRequest req = session.pendingAgentCapture;
        if (req != null && renderedAgentCaptureThisFrame && activeAgentCapturePose != null) {
            session.pendingAgentCapture = null;
            String base64 = captureViewportPngBase64(1280);
            if (base64 != null) {
                req.future().complete(new PonderCaptureCoordinator.CaptureResult(
                        req.moduleId(), req.candidateVersion(), req.preset(),
                        activeAgentCapturePose.yaw(), activeAgentCapturePose.pitch(), activeAgentCapturePose.zoom(),
                        base64, null
                ));
            } else {
                req.future().complete(new PonderCaptureCoordinator.CaptureResult(
                        req.moduleId(), req.candidateVersion(), req.preset(),
                        activeAgentCapturePose.yaw(), activeAgentCapturePose.pitch(), activeAgentCapturePose.zoom(),
                        null, "Framebuffer crop returned empty PNG"
                ));
            }
        }
    }

    private void renderSettingsLabels(GuiGraphics graphics) {
        int sx = panelX + 8;
        int sw = panelW - 16;
        int sy = panelY + 26;

        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.ponder.settings_panel_title"),
                sx, panelY + 9, 0xFFF5D76E, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.ponder.label_endpoint"),
                sx, sy, 0xFFE2ECF8, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.ponder.label_apikey"),
                sx, sy + 30, 0xFFE2ECF8, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.ponder.label_model"),
                sx, sy + 81, 0xFFE2ECF8, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.ponder.label_reasoning"),
                sx, sy + 111, 0xFFE2ECF8, false);

        if (modelsStatusText != null && !modelsStatusText.isEmpty()) {
            String clipped = this.font.plainSubstrByWidth(modelsStatusText, sw);
            graphics.drawString(this.font, clipped, sx, sy + 141, modelsStatusColor, false);
        }
    }

    private void renderSettingsDropdownOverlay(GuiGraphics graphics, int mouseX, int mouseY) {
        List<String> items = getActiveDropdownItems();
        DropdownRect rect = computeActiveDropdownRect(Math.max(1, items.size()));
        if (rect == null) return;

        int maxScroll = Math.max(0, items.size() - rect.visibleRows());
        dropdownScroll = Math.max(0, Math.min(dropdownScroll, maxScroll));

        String currentVal = activeDropdown == SettingsDropdown.MODEL
                ? (modelInput != null ? modelInput.getValue().trim() : "")
                : (reasoningInput != null ? reasoningInput.getValue().trim() : "");

        graphics.pose().pushPose();
        graphics.pose().translate(0.0f, 0.0f, 400.0f);

        // Solid dark backdrop + bright cyan/purple outline
        graphics.fill(rect.x(), rect.y(), rect.x() + rect.w(), rect.y() + rect.h(), 0xFA0E1522);
        graphics.renderOutline(rect.x(), rect.y(), rect.w(), rect.h(), 0xFF6BB5FF);

        if (items.isEmpty()) {
            Component emptyLabel = Component.translatable("screen.smartbuilder.ponder.dropdown_no_match");
            graphics.drawString(this.font, emptyLabel, rect.x() + 5, rect.y() + 4, 0xFF9EB4CC, false);
        } else {
            int scrollbarW = maxScroll > 0 ? 5 : 0;
            int textMaxW = rect.w() - 10 - scrollbarW;

            for (int r = 0; r < rect.visibleRows(); r++) {
                int idx = dropdownScroll + r;
                if (idx >= items.size()) break;
                String rawVal = items.get(idx);
                int rowY = rect.y() + 2 + r * rect.itemH();
                boolean hovered = mouseX >= rect.x() + 1 && mouseX <= rect.x() + rect.w() - 1 - scrollbarW
                        && mouseY >= rowY && mouseY < rowY + rect.itemH();
                boolean selected = rawVal.equalsIgnoreCase(currentVal);

                if (hovered) {
                    graphics.fill(rect.x() + 1, rowY, rect.x() + rect.w() - 1 - scrollbarW, rowY + rect.itemH(), 0xFF284366);
                } else if (selected) {
                    graphics.fill(rect.x() + 1, rowY, rect.x() + rect.w() - 1 - scrollbarW, rowY + rect.itemH(), 0xFF1C2D45);
                }

                String display = formatDropdownItemLabel(activeDropdown, rawVal);
                if (selected) {
                    display = "✓ " + display;
                }
                String clipped = this.font.plainSubstrByWidth(display, textMaxW);
                int color = hovered ? 0xFFFFFFFF : (selected ? 0xFF7CE8FF : 0xFFD9E6F2);
                graphics.drawString(this.font, clipped, rect.x() + 5, rowY + 3, color, false);
            }

            if (maxScroll > 0) {
                int trackX = rect.x() + rect.w() - 4;
                int trackTop = rect.y() + 2;
                int trackH = rect.h() - 4;
                graphics.fill(trackX, trackTop, trackX + 2, trackTop + trackH, 0x663A506B);
                int thumbH = Math.max(10, (int) (trackH * ((float) rect.visibleRows() / items.size())));
                float ratio = (float) dropdownScroll / maxScroll;
                int thumbY = trackTop + (int) ((trackH - thumbH) * ratio);
                graphics.fill(trackX, thumbY, trackX + 2, thumbY + thumbH, 0xDD7CE8FF);
            }
        }

        graphics.pose().popPose();
    }

    private String formatDropdownItemLabel(SettingsDropdown kind, String rawVal) {
        if (kind == SettingsDropdown.REASONING) {
            if (rawVal.isEmpty()) {
                return Component.translatable("screen.smartbuilder.ponder.reasoning_default").getString();
            }
            return switch (rawVal.toLowerCase(java.util.Locale.ROOT)) {
                case "none" -> Component.translatable("screen.smartbuilder.ponder.reasoning_none").getString();
                case "minimal" -> Component.translatable("screen.smartbuilder.ponder.reasoning_minimal").getString();
                case "low" -> Component.translatable("screen.smartbuilder.ponder.reasoning_low").getString();
                case "medium" -> Component.translatable("screen.smartbuilder.ponder.reasoning_medium").getString();
                case "high" -> Component.translatable("screen.smartbuilder.ponder.reasoning_high").getString();
                case "xhigh" -> Component.translatable("screen.smartbuilder.ponder.reasoning_xhigh").getString();
                default -> rawVal;
            };
        }
        return rawVal;
    }

    private void renderChatHistory(GuiGraphics graphics) {
        int chatTop = getChatTopY();
        int chatBottom = panelY + panelH - 90;
        int maxWidth = panelW - 20;

        graphics.fill(panelX + 5, chatTop, panelX + panelW - 5, chatBottom, 0x880B1018);

        List<FormattedCharSequence> lines = new ArrayList<>();
        for (Component msg : session.chatLog) {
            lines.addAll(this.font.split(msg, maxWidth));
        }

        int lineHeight = 10;
        int maxVisible = Math.max(1, (chatBottom - chatTop - 8) / lineHeight);
        maxChatScroll = Math.max(0, lines.size() - maxVisible);
        chatScrollLines = Math.max(0, Math.min(chatScrollLines, maxChatScroll));

        int endIdx = lines.size() - chatScrollLines;
        int startIdx = Math.max(0, endIdx - maxVisible);

        int y = chatTop + 4;
        for (int i = startIdx; i < endIdx; i++) {
            graphics.drawString(this.font, lines.get(i), panelX + 9, y, 0xFFE6EDF3, false);
            y += lineHeight;
        }

        // Draw subtle scrollbar indicator when chat exceeds visible height
        if (maxChatScroll > 0) {
            int trackX = panelX + panelW - 9;
            int trackTop = chatTop + 3;
            int trackBottom = chatBottom - 3;
            int trackH = Math.max(10, trackBottom - trackTop);
            graphics.fill(trackX, trackTop, trackX + 3, trackBottom, 0x553A506B);

            int thumbH = Math.max(14, (int) (trackH * ((float) maxVisible / lines.size())));
            float scrollRatio = 1.0f - ((float) chatScrollLines / maxChatScroll); // 0 = top, 1 = bottom
            int thumbY = trackTop + (int) ((trackH - thumbH) * scrollRatio);
            graphics.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, 0xCC7CE8FF);
        }
    }

    private void renderPonder3DScene(GuiGraphics graphics) {
        graphics.enableScissor(vpX + 1, vpY + 22, vpX + vpW - 1, vpY + vpH - 46);

        SelectionBox focusBox = session.showOuterContext ? outerBox : innerBox;
        double centerX = (focusBox.min().getX() + focusBox.max().getX() + 1) * 0.5;
        double centerY = (focusBox.min().getY() + focusBox.max().getY() + 1) * 0.5;
        double centerZ = (focusBox.min().getZ() + focusBox.max().getZ() + 1) * 0.5;
        float maxDim = Math.max(1, Math.max(focusBox.sizeX(), Math.max(focusBox.sizeY(), focusBox.sizeZ())));
        float yaw = session.camYaw;
        float pitch = session.camPitch;
        float zoom = session.camZoom;
        float panX = session.panX;
        float panY = session.panY;

        // If Master Architect Agent requested a targeted per-module screenshot, temporarily frame that module & crop distant terrain!
        PonderCaptureCoordinator.CaptureRequest agentReq = session.pendingAgentCapture;
        SelectionBox captureFrame = focusBox;
        int clipMinX = Integer.MIN_VALUE, clipMaxX = Integer.MAX_VALUE;
        int clipMinY = Integer.MIN_VALUE, clipMaxY = Integer.MAX_VALUE;
        int clipMinZ = Integer.MIN_VALUE, clipMaxZ = Integer.MAX_VALUE;
        if (agentReq != null && agentReq.future().isDone()) {
            session.pendingAgentCapture = null;
            agentReq = null;
        }
        if (agentReq != null) {
            PonderCaptureCoordinator.CameraPose pose = PonderCaptureCoordinator.computePose(
                    agentReq.preset(), agentReq.worldFocusBox(), agentReq.worldTargetAnchor(), agentReq.anchorFacing(),
                    agentReq.customYaw(), agentReq.customPitch(), agentReq.customZoom());
            centerX = pose.focusWorldX();
            centerY = pose.focusWorldY();
            centerZ = pose.focusWorldZ();
            maxDim = pose.focusMaxDim();
            yaw = pose.yaw();
            pitch = pose.pitch();
            zoom = pose.zoom();
            panX = 0.0f;
            panY = 0.0f;
            activeAgentCapturePose = pose;
            renderedAgentCaptureThisFrame = true;

            // Crop out distant hills/cliffs/other buildings so orthographic camera never clips or gets occluded!
            int padXZ = agentReq.preset() == PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA ? 14 : 8;
            int padY = agentReq.preset() == PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA ? 10 : 6;
            captureFrame = PonderCaptureCoordinator.framingBox(agentReq.preset(), agentReq.worldFocusBox(), agentReq.worldTargetAnchor());
            SelectionBox fb = captureFrame;
            clipMinX = fb.min().getX() - padXZ;
            clipMaxX = fb.max().getX() + padXZ;
            clipMinY = fb.min().getY() - padY;
            clipMaxY = fb.max().getY() + padY;
            clipMinZ = fb.min().getZ() - padXZ;
            clipMaxZ = fb.max().getZ() + padXZ;
        }

        float baseScale = (Math.min(vpW, vpH - 72) * 0.54f) / maxDim;
        float scale = baseScale * zoom;
        float viewportCenterY = vpY + (vpH - 36) * 0.52f;
        if (agentReq != null) {
            // Match the crop's center and fit the rotated subject into its actual pixel area.
            int captureHeight = Math.max(1, vpH - 68);
            viewportCenterY = vpY + 22 + captureHeight * 0.5f;
            scale = fitAgentCapture(captureFrame, centerX, centerY, centerZ,
                    yaw, pitch, Math.max(1, vpW - 2), captureHeight) * zoom;
        }

        PoseStack poseStack = graphics.pose();
        poseStack.pushPose();
        poseStack.translate(vpX + vpW * 0.5f + panX, viewportCenterY + panY, 450.0f);
        poseStack.scale(scale, -scale, scale);
        poseStack.mulPose(Axis.XP.rotationDegrees(pitch));
        poseStack.mulPose(Axis.YP.rotationDegrees(yaw));
        poseStack.translate(-centerX, -centerY, -centerZ);

        RenderSystem.enableDepthTest();
        Lighting.setupFor3DItems();

        MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        BlockRenderDispatcher dispatcher = Minecraft.getInstance().getBlockRenderer();

        for (RenderBlock rb : cachedRenderBlocks) {
            if (agentReq != null) {
                if (rb.wx() < clipMinX || rb.wx() > clipMaxX
                        || rb.wy() < clipMinY || rb.wy() > clipMaxY
                        || rb.wz() < clipMinZ || rb.wz() > clipMaxZ) {
                    continue;
                }
            }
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
        // Flush opaque/cutout blocks first so translucent inner boundary walls depth-sort accurately
        bufferSource.endBatch();

        // Draw translucent inner-ring boundary walls & selection wireframes during interactive player viewing
        // (skipped during automated AI vision screenshot capture so reviews see clean untinted architecture)
        if (agentReq == null) {
            AABB innerAabb = new AABB(
                    innerBox.min().getX(), innerBox.min().getY(), innerBox.min().getZ(),
                    innerBox.max().getX() + 1, innerBox.max().getY() + 1, innerBox.max().getZ() + 1
            ).inflate(0.01);

            float ir = session.masterMode ? 1.0f : 0.25f;
            float ig = session.masterMode ? 0.82f : 1.0f;
            float ib = session.masterMode ? 0.18f : 0.35f;

            VertexConsumer wallQuads = bufferSource.getBuffer(RenderType.debugStructureQuads());
            SelectionRenderer.renderTranslucentWalls(poseStack, wallQuads, innerAabb, ir, ig, ib, 0.11f, 0.05f);
            bufferSource.endBatch(RenderType.debugStructureQuads());

            // Draw outer (cyan/purple) and inner (gold/green) wireframes + RGB orientation axes at inner origin
            VertexConsumer lineConsumer = bufferSource.getBuffer(RenderType.lines());
            if (session.showOuterContext) {
                AABB outerAabb = new AABB(
                        outerBox.min().getX(), outerBox.min().getY(), outerBox.min().getZ(),
                        outerBox.max().getX() + 1, outerBox.max().getY() + 1, outerBox.max().getZ() + 1
                );
                if (session.masterMode) {
                    LevelRenderer.renderLineBox(poseStack, lineConsumer, outerAabb, 0.85f, 0.35f, 1.0f, 0.55f);
                } else {
                    LevelRenderer.renderLineBox(poseStack, lineConsumer, outerAabb, 0.2f, 0.85f, 1.0f, 0.55f);
                }
            }

            LevelRenderer.renderLineBox(poseStack, lineConsumer, innerAabb, ir, ig, ib, 0.95f);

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
        }

        Lighting.setupForFlatItems();
        poseStack.popPose();
        graphics.disableScissor();
    }

    private static float fitAgentCapture(SelectionBox box, double cx, double cy, double cz,
                                         float yaw, float pitch, int width, int height) {
        Quaternionf rotation = Axis.XP.rotationDegrees(pitch).mul(Axis.YP.rotationDegrees(yaw));
        float halfWidth = 0.5f;
        float halfHeight = 0.5f;
        Vector3f corner = new Vector3f();
        for (int x : new int[]{box.min().getX(), box.max().getX() + 1}) {
            for (int y : new int[]{box.min().getY(), box.max().getY() + 1}) {
                for (int z : new int[]{box.min().getZ(), box.max().getZ() + 1}) {
                    corner.set((float) (x - cx), (float) (y - cy), (float) (z - cz)).rotate(rotation);
                    halfWidth = Math.max(halfWidth, Math.abs(corner.x()));
                    halfHeight = Math.max(halfHeight, Math.abs(corner.y()));
                }
            }
        }
        return Math.min(width / (2 * halfWidth), height / (2 * halfHeight)) * 0.83f;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
