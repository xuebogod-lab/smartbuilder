package com.smartbuilder.block;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.BlueprintMaterialEditor;
import com.smartbuilder.data.BlueprintMaterialEditor.MaterialSlotSummary;
import com.smartbuilder.data.MaterialSlotRule;
import com.smartbuilder.data.MaterialSlotRule.SlotMode;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.network.EditorTableActionPayload;
import com.smartbuilder.network.SaveBlueprintEditPayload;
import com.smartbuilder.platform.PlatformBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class BlueprintEditorTableScreen extends AbstractContainerScreen<BlueprintEditorTableMenu> {

    public record MaterialDropZone(String originalBlockId, Rect2i area) {}

    private record RenderVoxel(int dx, int dy, int dz, BlockState state) {}

    private record CardHit(int row, int col, int index, MaterialSlotSummary slot, Rect2i rect) {}

    private static final String LANG = "screen.smartbuilder.editor_table.";
    private static final int TABLE_W = 192;
    private static final int TABLE_H = 188;
    private static final int CARD_HEIGHT = 33;
    private static final int CHIP_W = 19;
    private static final int CHIP_H = 17;
    private static final int CHIP_STRIDE = 21;
    private static final int MAX_LOCAL_UNDO = 40;

    // Mode & layout bounds
    // Editor layout:
    //   Left column  : top = compact 3D preview, bottom = Player Inventory (3x9 + hotbar)
    //   Right column : full-height scrollable Material Slot cards (1-col or 2-col grid)
    private boolean editorMode = false;
    private int edX, edY, edW, edH;
    private int leftColX, leftColW;
    private int vpX, vpY, vpW, vpH;
    private int invBoxX, invBoxY, invBoxW, invBoxH;
    private int invScreenX, invScreenY;
    private int rightX, rightY, rightW, rightH;
    private int listTop, listBottom, visibleRows, slotCols;

    // Blueprint & staged material slot rules
    private BlueprintData baseBlueprint = BlueprintData.EMPTY;
    private int trackedRevision = Integer.MIN_VALUE;
    private ItemStack trackedStack = ItemStack.EMPTY;
    private final Map<String, MaterialSlotRule> workingRules = new LinkedHashMap<>();
    private final Deque<Map<String, MaterialSlotRule>> localUndo = new ArrayDeque<>();
    private final Deque<Map<String, MaterialSlotRule>> localRedo = new ArrayDeque<>();
    private List<MaterialSlotSummary> allSlots = List.of();
    private List<MaterialSlotSummary> filteredSlots = List.of();
    private List<RenderVoxel> renderVoxels = List.of();

    // Scroll, search & feedback
    private String searchQuery = "";
    private int firstSlotRow = 0;
    private double scrollRemainder = 0;
    private String statusBanner = "";
    private int statusColor = 0xFF9EB4CC;
    private long statusExpireMs = 0;

    // 3D viewport camera
    private float camYaw = 45.0f;
    private float camPitch = 28.0f;
    private float camZoom = 1.0f;
    private float panX = 0.0f;
    private float panY = 0.0f;
    private int layerSliceMaxY = 0;
    private boolean orbiting = false;
    private boolean panning = false;

    // Inventory click-drag ghost sample (dragging directly from a backpack slot to add into a slot card)
    private boolean draggingInventorySample = false;
    private ItemStack draggedSampleStack = ItemStack.EMPTY;
    @Nullable
    private Slot dragSourceSlot = null;
    private double dragStartX = 0;
    private double dragStartY = 0;

    // Table mode widgets
    private Button tableEditBtn;
    private Button tableSaveBtn;
    private Button tableRollbackBtn;
    private Button tableResetBtn;

    // Editor mode widgets
    private EditBox searchBox;
    private Button layerDownBtn;
    private Button layerAllBtn;
    private Button layerUpBtn;
    private Button resetViewBtn;
    private Button editorUndoBtn;
    private Button editorRedoBtn;
    private Button editorResetBtn;
    private Button editorSaveBtn;
    private Button editorBackBtn;

    public BlueprintEditorTableScreen(BlueprintEditorTableMenu menu, Inventory playerInventory, Component title) {
        super(menu, playerInventory, title);
        this.imageWidth = TABLE_W;
        this.imageHeight = TABLE_H;
    }

    public boolean isEditorMode() {
        return editorMode;
    }

    public List<Rect2i> getExtraGuiAreas() {
        if (!editorMode) {
            return List.of();
        }
        return List.of(new Rect2i(edX, edY, edW, edH));
    }

    public List<MaterialDropZone> getVisibleMaterialDropZones() {
        if (!editorMode || filteredSlots.isEmpty() || visibleRows <= 0) {
            return List.of();
        }
        List<MaterialDropZone> zones = new ArrayList<>();
        for (int r = 0; r < visibleRows; r++) {
            for (int c = 0; c < slotCols; c++) {
                int idx = (firstSlotRow + r) * slotCols + c;
                if (idx >= filteredSlots.size()) break;
                MaterialSlotSummary slot = filteredSlots.get(idx);
                zones.add(new MaterialDropZone(slot.originalId(), cardRect(r, c)));
            }
        }
        return zones;
    }

    public void applyJeiDrop(String originalBlockId, ItemStack droppedStack) {
        addItemToSlot(originalBlockId, droppedStack);
    }

    @Override
    protected void init() {
        super.init();
        syncBlueprintFromSlot(true);
        computeLayout();
        rebuildWidgetsForMode();
        refreshButtons();
    }

    private void computeLayout() {
        menu.setEditorMode(editorMode);
        if (!editorMode) {
            this.imageWidth = TABLE_W;
            this.imageHeight = TABLE_H;
            this.leftPos = (this.width - TABLE_W) / 2;
            this.topPos = (this.height - TABLE_H) / 2;
            return;
        }

        boolean jeiLoaded = PlatformBridge.isModLoaded("jei");
        int jeiReserve = jeiLoaded && this.width >= 540 ? 170 : 0;
        edY = 4;
        edH = Math.max(228, this.height - 8);
        if (jeiReserve > 0) {
            edX = 4;
            edW = Math.max(368, this.width - jeiReserve - 8);
        } else {
            edW = Math.min(Math.max(368, this.width - 12), 920);
            edX = (this.width - edW) / 2;
        }

        int bottomBarH = 22;

        // Left column: compact 3D preview on top + Player Inventory tucked cleanly into bottom-left
        leftColX = edX + 5;
        leftColW = Mth.clamp((int) (edW * 0.41f), 174, 290);

        invBoxW = leftColW;
        invBoxH = 88; // 10px subtle hint + 76px inventory/hotbar + 2px padding
        invBoxX = leftColX;
        invBoxY = edY + edH - bottomBarH - invBoxH - 2;

        invScreenX = invBoxX + (invBoxW - 162) / 2;
        invScreenY = invBoxY + 11;

        vpX = leftColX;
        vpY = edY + 21;
        vpW = leftColW;
        vpH = Math.max(84, invBoxY - vpY - 4);

        // Right column: 100% dedicated to Material Slots from top to bottom!
        rightX = leftColX + leftColW + 5;
        rightY = edY + 5;
        rightW = Math.max(176, (edX + edW - 5) - rightX);
        rightH = edH - bottomBarH - 7;

        // Align AbstractContainerScreen leftPos/topPos so Menu slots 1..36 land inside bottom-left invScreenX/invScreenY
        this.leftPos = invScreenX - BlueprintEditorTableMenu.INV_START_X;
        this.topPos = invScreenY - BlueprintEditorTableMenu.INV_START_Y;
        this.imageWidth = (edX + edW) - this.leftPos;
        this.imageHeight = (edY + edH) - this.topPos;

        listTop = rightY + 32;
        listBottom = rightY + rightH - 3;
        slotCols = rightW >= 320 ? 2 : 1;
        visibleRows = Math.max(1, (listBottom - listTop) / CARD_HEIGHT);
        clampSlotScroll();
    }

    private void rebuildWidgetsForMode() {
        clearWidgets();
        searchBox = null;

        if (!editorMode) {
            int bx = leftPos + 7;
            int by = topPos + 74;
            tableEditBtn = addRenderableWidget(Button.builder(
                    Component.translatable(LANG + "btn_edit"), b -> enterEditorMode())
                    .bounds(bx, by, 56, 18).build());
            tableSaveBtn = addRenderableWidget(Button.builder(
                    Component.translatable(LANG + "btn_save"), b -> sendSaveToServer())
                    .bounds(bx + 59, by, 38, 18).build());
            tableRollbackBtn = addRenderableWidget(Button.builder(
                    Component.translatable(LANG + "btn_rollback"), b -> performRollback())
                    .bounds(bx + 100, by, 38, 18).build());
            tableResetBtn = addRenderableWidget(Button.builder(
                    Component.translatable(LANG + "btn_reset"), b -> resetAllEdits())
                    .bounds(bx + 141, by, 37, 18).build());
            return;
        }

        // Left top bar: compact viewport controls aligned to left column right edge
        int topBtnY = edY + 4;
        int resetW = 30;
        int layerW = 14;
        int allW = 26;
        int rightEdge = vpX + vpW;
        resetViewBtn = addRenderableWidget(Button.builder(
                Component.translatable(LANG + "btn_reset"), b -> resetCamera())
                .bounds(rightEdge - resetW, topBtnY, resetW, 15).build());
        layerUpBtn = addRenderableWidget(Button.builder(
                Component.literal("+"), b -> adjustLayerSlice(1))
                .bounds(rightEdge - resetW - 2 - layerW, topBtnY, layerW, 15).build());
        layerAllBtn = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.layer_all"), b -> setFullLayerSlice())
                .bounds(rightEdge - resetW - 2 - layerW - 2 - allW, topBtnY, allW, 15).build());
        layerDownBtn = addRenderableWidget(Button.builder(
                Component.literal("-"), b -> adjustLayerSlice(-1))
                .bounds(rightEdge - resetW - 2 - layerW - 2 - allW - 2 - layerW, topBtnY, layerW, 15).build());

        // Right panel compact search box
        searchBox = addRenderableWidget(new EditBox(
                this.font, rightX + 4, rightY + 15, rightW - 8, 14,
                Component.translatable(LANG + "search_hint")));
        searchBox.setHint(Component.translatable(LANG + "search_hint"));
        searchBox.setMaxLength(64);
        searchBox.setValue(searchQuery);
        searchBox.setResponder(val -> {
            searchQuery = val == null ? "" : val;
            rebuildFilteredSlots();
        });

        // Bottom action bar
        int barY = edY + edH - 20;
        int leftBtnsX = edX + 5;
        editorUndoBtn = addRenderableWidget(Button.builder(
                Component.translatable(LANG + "btn_undo"), b -> undoLocal())
                .bounds(leftBtnsX, barY, 40, 16).build());
        editorRedoBtn = addRenderableWidget(Button.builder(
                Component.translatable(LANG + "btn_redo"), b -> redoLocal())
                .bounds(leftBtnsX + 43, barY, 40, 16).build());
        editorResetBtn = addRenderableWidget(Button.builder(
                Component.translatable(LANG + "btn_reset"), b -> resetAllEdits())
                .bounds(leftBtnsX + 86, barY, 40, 16).build());

        int backW = 60;
        int saveW = 48;
        editorBackBtn = addRenderableWidget(Button.builder(
                Component.translatable(LANG + "btn_back"), b -> exitEditorMode())
                .bounds(edX + edW - 5 - backW, barY, backW, 16).build());
        editorSaveBtn = addRenderableWidget(Button.builder(
                Component.translatable(LANG + "btn_save"), b -> sendSaveToServer())
                .bounds(edX + edW - 5 - backW - 4 - saveW, barY, saveW, 16).build());
    }

    private void enterEditorMode() {
        if (baseBlueprint.changes().isEmpty()) {
            return;
        }
        editorMode = true;
        draggingInventorySample = false;
        draggedSampleStack = ItemStack.EMPTY;
        dragSourceSlot = null;
        resetCamera();
        computeLayout();
        rebuildWidgetsForMode();
        refreshButtons();
    }

    private void exitEditorMode() {
        editorMode = false;
        draggingInventorySample = false;
        draggedSampleStack = ItemStack.EMPTY;
        dragSourceSlot = null;
        orbiting = false;
        panning = false;
        computeLayout();
        rebuildWidgetsForMode();
        refreshButtons();
    }

    private void resetCamera() {
        camYaw = 45.0f;
        camPitch = 28.0f;
        camZoom = 1.0f;
        panX = 0.0f;
        panY = 0.0f;
        layerSliceMaxY = Math.max(0, baseBlueprint.sizeY() - 1);
    }

    private void adjustLayerSlice(int delta) {
        int maxY = Math.max(0, baseBlueprint.sizeY() - 1);
        layerSliceMaxY = Mth.clamp(layerSliceMaxY + delta, 0, maxY);
    }

    private void setFullLayerSlice() {
        layerSliceMaxY = Math.max(0, baseBlueprint.sizeY() - 1);
    }

    private void syncBlueprintFromSlot(boolean force) {
        ItemStack currentStack = menu.getBlueprintStack();
        int rev = menu.getEditRevision();
        boolean stackRefChanged = currentStack != trackedStack;
        boolean revChanged = rev != trackedRevision;
        if (!force && !stackRefChanged && !revChanged) {
            return;
        }

        trackedStack = currentStack;
        trackedRevision = rev;

        BlueprintData loaded = (currentStack.isEmpty() || !(currentStack.getItem() instanceof BlueprintItem))
                ? BlueprintData.EMPTY
                : BlueprintItem.getBlueprint(currentStack);

        if (!loaded.equals(baseBlueprint) || revChanged) {
            baseBlueprint = loaded;
            workingRules.clear();
            workingRules.putAll(BlueprintMaterialEditor.sanitizeRules(baseBlueprint.materialRules()));
            localUndo.clear();
            localRedo.clear();
            layerSliceMaxY = Math.max(0, baseBlueprint.sizeY() - 1);
            rebuildPreviewAndSlots();
            if (editorMode && baseBlueprint.changes().isEmpty()) {
                exitEditorMode();
            }
        }
    }

    private void rebuildPreviewAndSlots() {
        allSlots = BlueprintMaterialEditor.summarize(baseBlueprint, workingRules);
        rebuildFilteredSlots();

        var plan = BlueprintMaterialEditor.compilePlan(baseBlueprint, workingRules);
        List<BlueprintData.BlockChange> changes = baseBlueprint.changes();
        List<RenderVoxel> voxels = new ArrayList<>(changes.size());
        for (int i = 0; i < changes.size(); i++) {
            BlockState state = plan.resolvePreviewState(i);
            if (state != null && !state.isAir()) {
                BlueprintData.BlockChange c = changes.get(i);
                voxels.add(new RenderVoxel(c.dx(), c.dy(), c.dz(), state));
            }
        }
        renderVoxels = voxels;
    }

    private void rebuildFilteredSlots() {
        String q = searchQuery.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            filteredSlots = allSlots;
        } else {
            List<MaterialSlotSummary> list = new ArrayList<>();
            for (MaterialSlotSummary slot : allSlots) {
                String origName = slot.originalBlock().getName().getString().toLowerCase(Locale.ROOT);
                String origId = slot.originalId().toLowerCase(Locale.ROOT);
                boolean matches = origName.contains(q) || origId.contains(q);
                if (!matches) {
                    for (Block cand : slot.candidates()) {
                        String candName = cand.getName().getString().toLowerCase(Locale.ROOT);
                        String candId = BuiltInRegistries.BLOCK.getKey(cand).toString().toLowerCase(Locale.ROOT);
                        if (candName.contains(q) || candId.contains(q)) {
                            matches = true;
                            break;
                        }
                    }
                }
                if (matches) {
                    list.add(slot);
                }
            }
            filteredSlots = list;
        }
        clampSlotScroll();
    }

    private int totalSlotRows() {
        int cols = Math.max(1, slotCols);
        return (filteredSlots.size() + cols - 1) / cols;
    }

    private void clampSlotScroll() {
        int maxScroll = Math.max(0, totalSlotRows() - Math.max(1, visibleRows));
        firstSlotRow = Mth.clamp(firstSlotRow, 0, maxScroll);
    }

    private MaterialSlotRule currentRuleFor(String originalId) {
        MaterialSlotRule existing = workingRules.get(originalId);
        return existing != null ? existing : MaterialSlotRule.defaultFor(originalId);
    }

    private void pushLocalUndo() {
        if (localUndo.size() >= MAX_LOCAL_UNDO) {
            localUndo.removeLast();
        }
        localUndo.push(new LinkedHashMap<>(workingRules));
        localRedo.clear();
    }

    private void setRuleFor(String originalId, MaterialSlotRule updated, String toast, int toastColor) {
        pushLocalUndo();
        if (updated.isDefaultFor(originalId)) {
            workingRules.remove(originalId);
        } else {
            workingRules.put(originalId, updated);
        }
        rebuildPreviewAndSlots();
        setStatus(toast, toastColor);
        refreshButtons();
    }

    private void addItemToSlot(String originalId, ItemStack stack) {
        Block target = BlueprintMaterialEditor.resolveBlockFromItem(stack);
        if (target == null) {
            setStatus(Component.translatable(LANG + "not_a_block").getString(), 0xFFFF8877);
            return;
        }
        MaterialSlotRule current = currentRuleFor(originalId);
        if (current.candidates().size() >= MaterialSlotRule.MAX_CANDIDATES_PER_SLOT) {
            setStatus(Component.translatable(LANG + "slot_full", MaterialSlotRule.MAX_CANDIDATES_PER_SLOT).getString(), 0xFFFF8877);
            return;
        }
        String targetId = BuiltInRegistries.BLOCK.getKey(target).toString();
        List<String> updated = new ArrayList<>(current.candidates());
        updated.add(targetId);
        setRuleFor(originalId, new MaterialSlotRule(current.mode(), updated),
                Component.translatable(LANG + "added_toast", target.getName()).getString(), 0xFF7CE8A4);
    }

    private void removeChipFromSlot(String originalId, int chipIndex) {
        MaterialSlotRule current = currentRuleFor(originalId);
        if (chipIndex < 0 || chipIndex >= current.candidates().size()) return;
        List<String> updated = new ArrayList<>(current.candidates());
        String removedId = updated.remove(chipIndex);
        Block removedBlock = BlueprintMaterialEditor.resolveBlock(removedId);
        Component name = removedBlock != null ? removedBlock.getName() : Component.literal(removedId);
        String msg = updated.isEmpty()
                ? Component.translatable(LANG + "slot_emptied_toast").getString()
                : Component.translatable(LANG + "removed_chip_toast", name).getString();
        setRuleFor(originalId, new MaterialSlotRule(current.mode(), updated), msg, 0xFFF5D76E);
    }

    private void promoteChipToFront(String originalId, int chipIndex) {
        MaterialSlotRule current = currentRuleFor(originalId);
        if (chipIndex <= 0 || chipIndex >= current.candidates().size()) return;
        List<String> updated = new ArrayList<>(current.candidates());
        String chosen = updated.remove(chipIndex);
        updated.add(0, chosen);
        Block chosenBlock = BlueprintMaterialEditor.resolveBlock(chosen);
        Component name = chosenBlock != null ? chosenBlock.getName() : Component.literal(chosen);
        setRuleFor(originalId, new MaterialSlotRule(current.mode(), updated),
                Component.translatable(LANG + "promoted_toast", name).getString(), 0xFF7CE8FF);
    }

    private void cycleSlotMode(String originalId) {
        MaterialSlotRule current = currentRuleFor(originalId);
        SlotMode nextMode = current.mode().next();
        setRuleFor(originalId, new MaterialSlotRule(nextMode, current.candidates()),
                Component.translatable(LANG + "mode_switched_toast", modeLabel(nextMode)).getString(), modeColor(nextMode));
    }

    private void resetSingleSlot(String originalId) {
        if (!workingRules.containsKey(originalId)) return;
        setRuleFor(originalId, MaterialSlotRule.defaultFor(originalId),
                Component.translatable(LANG + "slot_reset_toast").getString(), 0xFF7CE8A4);
    }

    private void undoLocal() {
        if (localUndo.isEmpty()) return;
        localRedo.push(new LinkedHashMap<>(workingRules));
        workingRules.clear();
        workingRules.putAll(localUndo.pop());
        rebuildPreviewAndSlots();
        setStatus(Component.translatable(LANG + "undone_toast").getString(), 0xFFF5D76E);
        refreshButtons();
    }

    private void redoLocal() {
        if (localRedo.isEmpty()) return;
        localUndo.push(new LinkedHashMap<>(workingRules));
        workingRules.clear();
        workingRules.putAll(localRedo.pop());
        rebuildPreviewAndSlots();
        setStatus(Component.translatable(LANG + "redone_toast").getString(), 0xFF7CE8FF);
        refreshButtons();
    }

    private void resetAllEdits() {
        if (workingRules.isEmpty() && baseBlueprint.materialRules().isEmpty()) return;
        pushLocalUndo();
        workingRules.clear();
        rebuildPreviewAndSlots();
        setStatus(Component.translatable(LANG + "reset_toast").getString(), 0xFFF5D76E);
        refreshButtons();
    }

    private boolean hasUnsavedChanges() {
        Map<String, MaterialSlotRule> normalizedWorking = BlueprintMaterialEditor.sanitizeRules(workingRules);
        Map<String, MaterialSlotRule> normalizedSaved = BlueprintMaterialEditor.sanitizeRules(baseBlueprint.materialRules());
        return !normalizedWorking.equals(normalizedSaved);
    }

    private int countModifiedSlots() {
        int modified = 0;
        for (MaterialSlotSummary s : allSlots) {
            if (s.isModified()) modified++;
        }
        return modified;
    }

    private void sendSaveToServer() {
        if (baseBlueprint.changes().isEmpty() || !hasUnsavedChanges()) {
            return;
        }
        PlatformBridge.sendToServer(new SaveBlueprintEditPayload(
                menu.blockEntity.getBlockPos(),
                menu.containerId,
                new LinkedHashMap<>(BlueprintMaterialEditor.sanitizeRules(workingRules))
        ));
        setStatus(Component.translatable(LANG + "saving_toast").getString(), 0xFF7CE8A4);
    }

    private void performRollback() {
        if (hasUnsavedChanges()) {
            pushLocalUndo();
            workingRules.clear();
            workingRules.putAll(BlueprintMaterialEditor.sanitizeRules(baseBlueprint.materialRules()));
            rebuildPreviewAndSlots();
            setStatus(Component.translatable(LANG + "reverted_unsaved_toast").getString(), 0xFFF5D76E);
            refreshButtons();
            return;
        }
        if (menu.getServerUndoDepth() > 0) {
            PlatformBridge.sendToServer(new EditorTableActionPayload(
                    menu.blockEntity.getBlockPos(),
                    menu.containerId,
                    EditorTableActionPayload.ACTION_ROLLBACK
            ));
        }
    }

    private void setStatus(String message, int color) {
        this.statusBanner = message;
        this.statusColor = color;
        this.statusExpireMs = System.currentTimeMillis() + 3500L;
    }

    private Component modeLabel(SlotMode mode) {
        return Component.translatable(LANG + "mode." + mode.serializedName());
    }

    private Component modeTooltip(SlotMode mode) {
        return Component.translatable(LANG + "mode_desc." + mode.serializedName());
    }

    private int modeColor(SlotMode mode) {
        return switch (mode) {
            case PRIORITY -> 0xFFF5C869;
            case ALTERNATE -> 0xFF66D9FF;
            case RANDOM -> 0xFFD09CFF;
        };
    }

    private int modeBg(SlotMode mode, boolean hovered) {
        return switch (mode) {
            case PRIORITY -> hovered ? 0xFF5A451C : 0xFF3E3016;
            case ALTERNATE -> hovered ? 0xFF1D4F63 : 0xFF153747;
            case RANDOM -> hovered ? 0xFF4B2B6E : 0xFF331E4D;
        };
    }

    private void refreshButtons() {
        boolean hasBlueprint = !baseBlueprint.changes().isEmpty();
        boolean dirty = hasUnsavedChanges();
        boolean anyCustom = !workingRules.isEmpty();
        boolean canRollback = dirty || menu.getServerUndoDepth() > 0;

        if (!editorMode) {
            if (tableEditBtn != null) tableEditBtn.active = hasBlueprint;
            if (tableSaveBtn != null) tableSaveBtn.active = hasBlueprint && dirty;
            if (tableRollbackBtn != null) tableRollbackBtn.active = hasBlueprint && canRollback;
            if (tableResetBtn != null) tableResetBtn.active = hasBlueprint && anyCustom;
        } else {
            if (editorUndoBtn != null) editorUndoBtn.active = !localUndo.isEmpty();
            if (editorRedoBtn != null) editorRedoBtn.active = !localRedo.isEmpty();
            if (editorResetBtn != null) editorResetBtn.active = anyCustom;
            if (editorSaveBtn != null) editorSaveBtn.active = hasBlueprint && dirty;
        }
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        syncBlueprintFromSlot(false);
        refreshButtons();
    }

    private boolean hasSlotScrollbar() {
        return totalSlotRows() > visibleRows;
    }

    private Rect2i cardRect(int row, int col) {
        int listLeft = rightX + 5;
        int listRight = rightX + rightW - (hasSlotScrollbar() ? 10 : 5);
        int totalW = Math.max(40, listRight - listLeft);
        int cols = Math.max(1, slotCols);
        int gap = cols > 1 ? 3 : 0;
        int w = (totalW - gap * (cols - 1)) / cols;
        int x = listLeft + col * (w + gap);
        int y = listTop + row * CARD_HEIGHT;
        return new Rect2i(x, y, w, CARD_HEIGHT - 2);
    }

    private boolean isOverViewport(double mx, double my) {
        return editorMode && mx >= vpX && mx < vpX + vpW && my >= vpY && my < vpY + vpH;
    }

    private boolean isOverSlotList(double mx, double my) {
        return editorMode && mx >= rightX + 4 && mx < rightX + rightW - 4 && my >= listTop && my < listBottom;
    }

    @Nullable
    private CardHit cardAt(double mx, double my) {
        if (!isOverSlotList(mx, my)) return null;
        int row = (int) ((my - listTop) / CARD_HEIGHT);
        if (row < 0 || row >= visibleRows) return null;
        for (int col = 0; col < slotCols; col++) {
            int idx = (firstSlotRow + row) * slotCols + col;
            if (idx >= filteredSlots.size()) break;
            Rect2i rect = cardRect(row, col);
            if (contains(rect, mx, my)) {
                return new CardHit(row, col, idx, filteredSlots.get(idx), rect);
            }
        }
        return null;
    }

    private int maxVisibleChips(int cardW) {
        return Math.max(1, (cardW - 6) / CHIP_STRIDE);
    }

    private Rect2i modePillRect(Rect2i card, boolean showReset) {
        int right = card.getX() + card.getWidth() - 3 - (showReset ? 14 : 0);
        int w = 28;
        int y = card.getY() + 1;
        return new Rect2i(right - w, y, w, 12);
    }

    private Rect2i resetBtnRect(Rect2i card) {
        int right = card.getX() + card.getWidth() - 3;
        int y = card.getY() + 1;
        return new Rect2i(right - 12, y, 12, 12);
    }

    private Rect2i chipRect(Rect2i card, int chipIdx) {
        int x = card.getX() + 3 + chipIdx * CHIP_STRIDE;
        int y = card.getY() + 13;
        return new Rect2i(x, y, CHIP_W, CHIP_H);
    }

    private Rect2i chipRemoveRect(Rect2i chip) {
        return new Rect2i(chip.getX() + chip.getWidth() - 7, chip.getY(), 7, 7);
    }

    private static boolean contains(Rect2i rect, double mx, double my) {
        return mx >= rect.getX() && mx < rect.getX() + rect.getWidth()
                && my >= rect.getY() && my < rect.getY() + rect.getHeight();
    }

    @Nullable
    private Slot findInventorySlotAt(double mx, double my) {
        for (int i = 1; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            int sx = leftPos + slot.x;
            int sy = topPos + slot.y;
            if (mx >= sx - 1 && mx < sx + 17 && my >= sy - 1 && my < sy + 17) {
                return slot;
            }
        }
        return null;
    }

    @Override
    protected boolean hasClickedOutside(double mouseX, double mouseY, int guiLeft, int guiTop, int mouseButton) {
        if (editorMode) {
            return mouseX < edX || mouseY < edY || mouseX >= edX + edW || mouseY >= edY + edH;
        }
        return super.hasClickedOutside(mouseX, mouseY, guiLeft, guiTop, mouseButton);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (editorMode) {
            if (searchBox != null && !searchBox.isMouseOver(mouseX, mouseY)) {
                searchBox.setFocused(false);
            }

            // 1. 3D Viewport orbit / pan
            if (isOverViewport(mouseX, mouseY)) {
                if (button == 0) {
                    orbiting = true;
                    return true;
                } else if (button == 1) {
                    panning = true;
                    return true;
                }
            }

            // 2. Material slot card interactions: mode toggle, slot reset, chip remove/promote, or add carried block
            CardHit hit = cardAt(mouseX, mouseY);
            if (hit != null) {
                MaterialSlotSummary slot = hit.slot();
                Rect2i card = hit.rect();
                boolean showReset = slot.isModified();

                if (button == 0) {
                    if (showReset && contains(resetBtnRect(card), mouseX, mouseY)) {
                        resetSingleSlot(slot.originalId());
                        return true;
                    }
                    if (contains(modePillRect(card, showReset), mouseX, mouseY)) {
                        cycleSlotMode(slot.originalId());
                        return true;
                    }
                    if (!menu.getCarried().isEmpty()) {
                        addItemToSlot(slot.originalId(), menu.getCarried());
                        return true;
                    }
                    int maxChips = maxVisibleChips(card.getWidth());
                    int shown = slot.candidates().size() > maxChips ? Math.max(1, maxChips - 1) : slot.candidates().size();
                    for (int c = 0; c < shown; c++) {
                        Rect2i chip = chipRect(card, c);
                        if (contains(chip, mouseX, mouseY)) {
                            if (contains(chipRemoveRect(chip), mouseX, mouseY)) {
                                removeChipFromSlot(slot.originalId(), c);
                            } else if (c > 0) {
                                promoteChipToFront(slot.originalId(), c);
                            }
                            return true;
                        }
                    }
                } else if (button == 1) {
                    int maxChips = maxVisibleChips(card.getWidth());
                    int shown = slot.candidates().size() > maxChips ? Math.max(1, maxChips - 1) : slot.candidates().size();
                    for (int c = 0; c < shown; c++) {
                        if (contains(chipRect(card, c), mouseX, mouseY)) {
                            removeChipFromSlot(slot.originalId(), c);
                            return true;
                        }
                    }
                    if (showReset) {
                        resetSingleSlot(slot.originalId());
                        return true;
                    }
                }
            }

            // 3. Direct drag-from-inventory ghost sample (keeps inventory untouched when dragged to a slot card!)
            if (button == 0 && menu.getCarried().isEmpty()) {
                Slot invSlot = findInventorySlotAt(mouseX, mouseY);
                if (invSlot != null && invSlot.hasItem() && BlueprintMaterialEditor.resolveBlockFromItem(invSlot.getItem()) != null) {
                    dragSourceSlot = invSlot;
                    draggedSampleStack = invSlot.getItem().copy();
                    dragStartX = mouseX;
                    dragStartY = mouseY;
                    draggingInventorySample = false;
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (editorMode) {
            if (orbiting && button == 0) {
                camYaw = (camYaw + (float) dragX * 0.65f) % 360.0f;
                camPitch = Mth.clamp(camPitch + (float) dragY * 0.65f, -85.0f, 85.0f);
                return true;
            }
            if (panning && button == 1) {
                panX += (float) dragX;
                panY += (float) dragY;
                return true;
            }
            if (button == 0 && dragSourceSlot != null && !draggedSampleStack.isEmpty()) {
                double distSq = (mouseX - dragStartX) * (mouseX - dragStartX) + (mouseY - dragStartY) * (mouseY - dragStartY);
                if (distSq >= 16.0) {
                    draggingInventorySample = true;
                }
                return true;
            }
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (editorMode) {
            if (button == 0 && orbiting) {
                orbiting = false;
                return true;
            }
            if (button == 1 && panning) {
                panning = false;
                return true;
            }
            if (button == 0 && dragSourceSlot != null) {
                ItemStack sample = draggedSampleStack;
                boolean wasDragging = draggingInventorySample;
                dragSourceSlot = null;
                draggedSampleStack = ItemStack.EMPTY;
                draggingInventorySample = false;

                if (wasDragging) {
                    CardHit hovered = cardAt(mouseX, mouseY);
                    if (hovered != null) {
                        addItemToSlot(hovered.slot().originalId(), sample);
                    }
                    return true;
                } else {
                    super.mouseClicked(dragStartX, dragStartY, 0);
                    return super.mouseReleased(mouseX, mouseY, button);
                }
            }
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (editorMode && scrollY != 0) {
            if (isOverViewport(mouseX, mouseY)) {
                float factor = scrollY > 0 ? 1.15f : (1.0f / 1.15f);
                camZoom = Mth.clamp(camZoom * factor, 0.35f, 8.0f);
                return true;
            }
            if (isOverSlotList(mouseX, mouseY)) {
                int maxScroll = Math.max(0, totalSlotRows() - visibleRows);
                if (maxScroll == 0) return true;
                if (Math.signum(scrollRemainder) != Math.signum(scrollY)) scrollRemainder = 0;
                scrollRemainder += scrollY;
                int steps = (int) scrollRemainder;
                scrollRemainder -= steps;
                firstSlotRow = Mth.clamp(firstSlotRow - steps, 0, maxScroll);
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (editorMode) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                if (searchBox != null && searchBox.isFocused()) {
                    searchBox.setFocused(false);
                    return true;
                }
                exitEditorMode();
                return true;
            }
            if (searchBox != null && searchBox.isFocused()) {
                if (searchBox.keyPressed(keyCode, scanCode, modifiers) || searchBox.canConsumeInput()) {
                    return true;
                }
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    protected void renderBg(GuiGraphics graphics, float partialTick, int mouseX, int mouseY) {
        if (!editorMode) {
            renderTableBg(graphics);
        } else {
            renderEditorBg(graphics, mouseX, mouseY);
        }
    }

    private void renderTableBg(GuiGraphics graphics) {
        int x = this.leftPos;
        int y = this.topPos;

        graphics.fill(x, y, x + TABLE_W, y + TABLE_H, 0xFF212833);
        graphics.renderOutline(x, y, TABLE_W, TABLE_H, 0xFFB8924A);

        graphics.fill(x + 42, y + 22, x + TABLE_W - 7, y + 66, 0xFF161C25);
        graphics.renderOutline(x + 42, y + 22, TABLE_W - 49, 44, 0xFF3A4A5E);

        drawSlotBox(graphics, x + BlueprintEditorTableMenu.BLUEPRINT_SLOT_X - 1,
                y + BlueprintEditorTableMenu.BLUEPRINT_SLOT_Y - 1, 0xFF4F93D4);

        drawPlayerInventoryFrames(graphics, x + BlueprintEditorTableMenu.INV_START_X, y + BlueprintEditorTableMenu.INV_START_Y);
    }

    private void renderEditorBg(GuiGraphics graphics, int mouseX, int mouseY) {
        // Outer shell
        graphics.fill(edX, edY, edX + edW, edY + edH, 0xF2151B25);
        graphics.renderOutline(edX, edY, edW, edH, 0xFF4F6B8E);

        // Top-left compact 3D viewport
        graphics.fill(vpX, vpY, vpX + vpW, vpY + vpH, 0xFF101620);
        graphics.renderOutline(vpX, vpY, vpW, vpH, 0xFF3A506B);
        renderBlueprint3D(graphics);

        // Bottom-left Player Inventory panel
        graphics.fill(invBoxX, invBoxY, invBoxX + invBoxW, invBoxY + invBoxH, 0xFF1A212D);
        graphics.renderOutline(invBoxX, invBoxY, invBoxW, invBoxH, 0xFF3A506B);
        drawPlayerInventoryFrames(graphics, invScreenX, invScreenY);

        // Full-height Right panel: dedicated exclusively to Material Slot cards!
        graphics.fill(rightX, rightY, rightX + rightW, rightY + rightH, 0xFF1A212D);
        graphics.renderOutline(rightX, rightY, rightW, rightH, 0xFF3A506B);

        graphics.fill(rightX + 4, listTop, rightX + rightW - 4, listBottom, 0xFF121720);
        graphics.renderOutline(rightX + 4, listTop, rightW - 8, Math.max(10, listBottom - listTop), 0xFF2B384A);

        renderSlotCards(graphics, mouseX, mouseY);
    }

    private void drawPlayerInventoryFrames(GuiGraphics graphics, int startX, int startY) {
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                drawSlotBox(graphics, startX + col * 18 - 1, startY + row * 18 - 1, 0xFF3A4250);
            }
        }
        int hotbarY = startY + (BlueprintEditorTableMenu.HOTBAR_Y - BlueprintEditorTableMenu.INV_START_Y);
        for (int col = 0; col < 9; col++) {
            drawSlotBox(graphics, startX + col * 18 - 1, hotbarY - 1, 0xFF4C576A);
        }
    }

    private void drawSlotBox(GuiGraphics graphics, int sx, int sy, int borderColor) {
        graphics.fill(sx, sy, sx + 18, sy + 18, 0xFF151922);
        graphics.renderOutline(sx, sy, 18, 18, borderColor);
    }

    private void renderSlotCards(GuiGraphics graphics, int mouseX, int mouseY) {
        if (filteredSlots.isEmpty()) {
            Component emptyText = allSlots.isEmpty()
                    ? Component.translatable(LANG + "no_materials")
                    : Component.translatable(LANG + "no_search_match");
            graphics.drawString(font, emptyText, rightX + 10, listTop + 8, 0xFF8FA2B8, false);
            return;
        }

        boolean holdingBlock = draggingInventorySample
                || (!menu.getCarried().isEmpty() && BlueprintMaterialEditor.resolveBlockFromItem(menu.getCarried()) != null);

        for (int r = 0; r < visibleRows; r++) {
            for (int c = 0; c < slotCols; c++) {
                int idx = (firstSlotRow + r) * slotCols + c;
                if (idx >= filteredSlots.size()) break;

                MaterialSlotSummary slot = filteredSlots.get(idx);
                Rect2i card = cardRect(r, c);
                int left = card.getX();
                int top = card.getY();
                int cardW = card.getWidth();
                int cardH = card.getHeight();
                boolean hovered = contains(card, mouseX, mouseY);
                boolean showReset = slot.isModified();

                int bg;
                if (slot.isEmpty()) {
                    bg = hovered ? 0xFF2B2229 : 0xFF1F191E;
                } else if (slot.isModified()) {
                    bg = hovered ? 0xFF1D303A : 0xFF17252E;
                } else {
                    bg = hovered ? 0xFF232F40 : 0xFF181F2B;
                }
                graphics.fill(left, top, left + cardW, top + cardH, bg);

                int border;
                if (hovered && holdingBlock) {
                    border = 0xFF5CE1E6;
                } else if (slot.isEmpty()) {
                    border = 0xAA9E5A5A;
                } else if (slot.isModified()) {
                    border = 0xAA56B6C2;
                } else {
                    border = 0xFF2E3A4C;
                }
                graphics.renderOutline(left, top, cardW, cardH, border);

                // Top line: Slot name + count on left, Mode Pill + optional Reset on right
                Rect2i modeRect = modePillRect(card, showReset);
                int labelMaxW = Math.max(18, modeRect.getX() - left - 5);
                String slotLabel = slot.originalBlock().getName().getString() + " \u00d7" + slot.count();
                int labelColor = slot.isEmpty() ? 0xFFB88888 : 0xFFCFE0F2;
                graphics.drawString(font, font.plainSubstrByWidth(slotLabel, labelMaxW), left + 4, top + 3, labelColor, false);

                // Mode pill
                boolean modeHover = contains(modeRect, mouseX, mouseY);
                graphics.fill(modeRect.getX(), modeRect.getY(),
                        modeRect.getX() + modeRect.getWidth(), modeRect.getY() + modeRect.getHeight(),
                        modeBg(slot.mode(), modeHover));
                graphics.renderOutline(modeRect.getX(), modeRect.getY(), modeRect.getWidth(), modeRect.getHeight(),
                        modeColor(slot.mode()));
                String modeTxt = modeLabel(slot.mode()).getString();
                int mw = font.width(modeTxt);
                graphics.drawString(font, modeTxt, modeRect.getX() + (modeRect.getWidth() - mw) / 2,
                        modeRect.getY() + 2, modeColor(slot.mode()), false);

                // Optional single-slot reset button
                if (showReset) {
                    Rect2i resRect = resetBtnRect(card);
                    boolean resHover = contains(resRect, mouseX, mouseY);
                    graphics.fill(resRect.getX(), resRect.getY(),
                            resRect.getX() + resRect.getWidth(), resRect.getY() + resRect.getHeight(),
                            resHover ? 0xFF2F5E48 : 0xFF1F3B2F);
                    graphics.renderOutline(resRect.getX(), resRect.getY(), resRect.getWidth(), resRect.getHeight(),
                            resHover ? 0xFF7CE8A4 : 0xFF4D8A6B);
                    graphics.drawString(font, "\u21ba", resRect.getX() + 3, resRect.getY() + 2, 0xFFE6FFF0, false);
                }

                // Bottom line: Material chips OR persistent empty placeholder box
                if (slot.isEmpty()) {
                    int emptyY = top + 14;
                    graphics.fill(left + 3, emptyY, left + cardW - 3, emptyY + 15, 0xFF141117);
                    graphics.renderOutline(left + 3, emptyY, cardW - 6, 15, hovered && holdingBlock ? 0xFF5CE1E6 : 0xFF5A3B42);
                    String emptyMsg = holdingBlock && hovered
                            ? Component.translatable(LANG + "drop_to_add").getString()
                            : Component.translatable(LANG + "empty_slot_hint").getString();
                    graphics.drawString(font, font.plainSubstrByWidth(emptyMsg, cardW - 12),
                            left + 7, emptyY + 4, hovered && holdingBlock ? 0xFF7CE8FF : 0xFFC78C8C, false);
                } else {
                    List<Block> cands = slot.candidates();
                    int maxChips = maxVisibleChips(cardW);
                    boolean overflow = cands.size() > maxChips;
                    int shown = overflow ? Math.max(1, maxChips - 1) : cands.size();

                    for (int ci = 0; ci < shown; ci++) {
                        Rect2i chip = chipRect(card, ci);
                        Rect2i rem = chipRemoveRect(chip);
                        boolean chipHover = contains(chip, mouseX, mouseY);
                        boolean remHover = contains(rem, mouseX, mouseY);

                        int chipBg = chipHover ? 0xFF2B3B52 : 0xFF121822;
                        int chipBorder = (ci == 0 && slot.mode() == SlotMode.PRIORITY && cands.size() > 1)
                                ? 0xFFD9A441 : (chipHover ? 0xFF6BB5FF : 0xFF39485C);
                        graphics.fill(chip.getX(), chip.getY(), chip.getX() + chip.getWidth(), chip.getY() + chip.getHeight(), chipBg);
                        graphics.renderOutline(chip.getX(), chip.getY(), chip.getWidth(), chip.getHeight(), chipBorder);

                        ItemStack icon = new ItemStack(cands.get(ci));
                        graphics.renderItem(icon, chip.getX() + 1, chip.getY() + 1);

                        graphics.pose().pushPose();
                        graphics.pose().translate(0.0f, 0.0f, 220.0f);
                        int xBg = remHover ? 0xFFE04545 : (chipHover ? 0xCC7A2828 : 0x9930181D);
                        graphics.fill(rem.getX(), rem.getY(), rem.getX() + rem.getWidth(), rem.getY() + rem.getHeight(), xBg);
                        graphics.drawString(font, "\u00d7", rem.getX() + 1, rem.getY() - 1,
                                remHover ? 0xFFFFFFFF : 0xFFFFB0B0, false);
                        graphics.pose().popPose();
                    }

                    if (overflow) {
                        Rect2i moreRect = chipRect(card, shown);
                        int extra = cands.size() - shown;
                        graphics.fill(moreRect.getX(), moreRect.getY(),
                                moreRect.getX() + moreRect.getWidth(), moreRect.getY() + moreRect.getHeight(), 0xFF1E293B);
                        graphics.renderOutline(moreRect.getX(), moreRect.getY(), moreRect.getWidth(), moreRect.getHeight(), 0xFF4F6B8E);
                        String plus = "+" + extra;
                        graphics.drawString(font, plus, moreRect.getX() + Math.max(1, (moreRect.getWidth() - font.width(plus)) / 2),
                                moreRect.getY() + 5, 0xFF9ED5FF, false);
                    }
                }
            }
        }

        if (hasSlotScrollbar()) {
            int totalRows = totalSlotRows();
            int maxScroll = Math.max(1, totalRows - visibleRows);
            int trackX = rightX + rightW - 8;
            int trackH = Math.max(10, listBottom - listTop - 2);
            int thumbH = Math.max(12, trackH * visibleRows / totalRows);
            int thumbY = listTop + 1 + (int) ((trackH - thumbH) * (firstSlotRow / (double) maxScroll));
            graphics.fill(trackX, listTop + 1, trackX + 3, listBottom - 1, 0xFF222B38);
            graphics.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, 0xFF7FA6CF);
        }
    }

    private void renderBlueprint3D(GuiGraphics graphics) {
        if (baseBlueprint.changes().isEmpty()) {
            return;
        }
        graphics.enableScissor(vpX + 1, vpY + 1, vpX + vpW - 1, vpY + vpH - 1);

        int sx = Math.max(1, baseBlueprint.sizeX());
        int sy = Math.max(1, baseBlueprint.sizeY());
        int sz = Math.max(1, baseBlueprint.sizeZ());
        double centerX = sx * 0.5;
        double centerY = sy * 0.5;
        double centerZ = sz * 0.5;
        int longestSide = Math.max(sx, Math.max(sy, sz));
        float baseScale = Math.max(1, Math.min(vpW, vpH - 18)) * 0.55f / longestSide;
        float scale = baseScale * camZoom;

        float diagonal = new Vector3f(sx + 8, sy + 8, sz + 8).length();
        float depthCompensation = Math.min(1.0f, 600.0f / Math.max(1.0f, diagonal * scale));

        PoseStack poseStack = graphics.pose();
        poseStack.pushPose();
        poseStack.translate(vpX + vpW * 0.5f + panX, vpY + vpH * 0.53f + panY, 450.0f);
        poseStack.last().pose().scale(1.0f, 1.0f, depthCompensation);
        poseStack.scale(scale, -scale, scale);
        poseStack.mulPose(Axis.XP.rotationDegrees(camPitch));
        poseStack.mulPose(Axis.YP.rotationDegrees(camYaw));
        poseStack.translate(-centerX, -centerY, -centerZ);

        RenderSystem.enableDepthTest();
        Lighting.setupFor3DItems();

        MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        BlockRenderDispatcher dispatcher = Minecraft.getInstance().getBlockRenderer();

        for (RenderVoxel voxel : renderVoxels) {
            if (voxel.dy() > layerSliceMaxY) {
                continue;
            }
            poseStack.pushPose();
            poseStack.translate(voxel.dx(), voxel.dy(), voxel.dz());
            dispatcher.renderSingleBlock(
                    voxel.state(),
                    poseStack,
                    bufferSource,
                    LightTexture.FULL_BRIGHT,
                    OverlayTexture.NO_OVERLAY
            );
            poseStack.popPose();
        }
        bufferSource.endBatch();

        VertexConsumer lineConsumer = bufferSource.getBuffer(RenderType.lines());
        AABB box = new AABB(0, 0, 0, sx, sy, sz).inflate(0.01);
        LevelRenderer.renderLineBox(poseStack, lineConsumer, box, 0.35f, 0.85f, 1.0f, 0.75f);

        float axLen = Math.max(2.0f, Math.min(6.0f, longestSide * 0.35f));
        PoseStack.Pose last = poseStack.last();
        lineConsumer.addVertex(last, 0, 0, 0).setColor(1.0f, 0.25f, 0.25f, 1.0f).setNormal(last, 1, 0, 0);
        lineConsumer.addVertex(last, axLen, 0, 0).setColor(1.0f, 0.25f, 0.25f, 1.0f).setNormal(last, 1, 0, 0);
        lineConsumer.addVertex(last, 0, 0, 0).setColor(1.0f, 0.9f, 0.25f, 1.0f).setNormal(last, 0, 1, 0);
        lineConsumer.addVertex(last, 0, axLen, 0).setColor(1.0f, 0.9f, 0.25f, 1.0f).setNormal(last, 0, 1, 0);
        lineConsumer.addVertex(last, 0, 0, 0).setColor(0.3f, 0.6f, 1.0f, 1.0f).setNormal(last, 0, 0, 1);
        lineConsumer.addVertex(last, 0, 0, axLen).setColor(0.3f, 0.6f, 1.0f, 1.0f).setNormal(last, 0, 0, 1);
        bufferSource.endBatch();

        Lighting.setupForFlatItems();
        poseStack.popPose();
        graphics.disableScissor();
    }

    @Override
    protected void renderLabels(GuiGraphics graphics, int mouseX, int mouseY) {
        if (!editorMode) {
            renderTableLabels(graphics);
        }
    }

    private void renderTableLabels(GuiGraphics graphics) {
        graphics.drawString(font, title, 8, 7, 0xFFF2D08B, false);
        graphics.drawString(font, playerInventoryTitle, BlueprintEditorTableMenu.INV_START_X, 95, 0xFF9EB4CC, false);

        int infoX = 47;
        int maxW = TABLE_W - infoX - 10;
        if (baseBlueprint.changes().isEmpty()) {
            graphics.drawString(font, Component.translatable(LANG + "insert_blueprint"), infoX, 28, 0xFFA8B6C8, false);
            graphics.drawString(font, font.plainSubstrByWidth(
                    Component.translatable(LANG + "table_hint").getString(), maxW), infoX, 42, 0xFF7B8CA3, false);
            return;
        }

        graphics.drawString(font, font.plainSubstrByWidth(baseBlueprint.title(), maxW), infoX, 26, 0xFFE6F1FF, false);
        Component summary = Component.translatable(LANG + "bp_summary",
                baseBlueprint.sizeX(), baseBlueprint.sizeY(), baseBlueprint.sizeZ(),
                renderVoxels.size(), allSlots.size());
        graphics.drawString(font, font.plainSubstrByWidth(summary.getString(), maxW), infoX, 39, 0xFF9ED5FF, false);

        if (hasUnsavedChanges()) {
            Component unsaved = Component.translatable(LANG + "unsaved_edits", countModifiedSlots());
            graphics.drawString(font, font.plainSubstrByWidth(unsaved.getString(), maxW), infoX, 52, 0xFFF5D76E, false);
        } else if (menu.getServerUndoDepth() > 0) {
            Component rollbackInfo = Component.translatable(LANG + "rollback_available", menu.getServerUndoDepth());
            graphics.drawString(font, font.plainSubstrByWidth(rollbackInfo.getString(), maxW), infoX, 52, 0xFF7CE8A4, false);
        } else if (!baseBlueprint.materialRules().isEmpty()) {
            Component customInfo = Component.translatable(LANG + "saved_rules_active", baseBlueprint.materialRules().size());
            graphics.drawString(font, font.plainSubstrByWidth(customInfo.getString(), maxW), infoX, 52, 0xFF7CE8FF, false);
        } else {
            Component ready = Component.translatable(LANG + "ready_to_edit");
            graphics.drawString(font, font.plainSubstrByWidth(ready.getString(), maxW), infoX, 52, 0xFF8FA2B8, false);
        }
    }

    private void renderEditorOverlayLabels(GuiGraphics graphics, int mouseX, int mouseY) {
        // Left top title (cleanly bounded before layer buttons)
        int titleMaxW = Math.max(24, (layerDownBtn != null ? layerDownBtn.getX() : vpX + vpW) - vpX - 4);
        graphics.drawString(font, font.plainSubstrByWidth(baseBlueprint.title(), titleMaxW), vpX + 1, edY + 8, 0xFFE6F1FF, false);

        // Compact translucent stats strip inside top of 3D viewport
        String stats = Component.translatable(LANG + "layer_stats", renderVoxels.size(),
                layerSliceMaxY + 1, Math.max(1, baseBlueprint.sizeY())).getString();
        graphics.fill(vpX + 1, vpY + 1, vpX + vpW - 1, vpY + 13, 0x990B1018);
        graphics.drawString(font, font.plainSubstrByWidth(stats, vpW - 8), vpX + 4, vpY + 3, 0xFF9ED5FF, false);

        // Subtle viewport drag hint
        String hint = Component.translatable("screen.smartbuilder.ponder.mouse_hint").getString();
        graphics.drawString(font, font.plainSubstrByWidth(hint, vpW - 8), vpX + 4, vpY + vpH - 10, 0xAA8EA4BC, false);

        // Bottom-left inventory box header
        String invHint = Component.translatable(LANG + "drag_hint").getString();
        graphics.drawString(font, font.plainSubstrByWidth(invHint, invBoxW - 8),
                invBoxX + 4, invBoxY + 2, 0xFF9EB4CC, false);

        // Right panel header
        int modCount = countModifiedSlots();
        Component matHeader = modCount == 0
                ? Component.translatable(LANG + "materials_header", allSlots.size())
                : Component.translatable(LANG + "materials_header_modified", allSlots.size(), modCount);
        graphics.drawString(font, font.plainSubstrByWidth(matHeader.getString(), rightW - 10),
                rightX + 5, rightY + 4, 0xFFF2D08B, false);

        // Status toast in bottom action bar center
        if (!statusBanner.isEmpty() && System.currentTimeMillis() < statusExpireMs) {
            int toastX = edX + 134;
            int toastRight = editorSaveBtn != null ? editorSaveBtn.getX() - 6 : edX + edW - 120;
            if (toastRight - toastX > 20) {
                graphics.drawString(font, font.plainSubstrByWidth(statusBanner, toastRight - toastX),
                        toastX, edY + edH - 16, statusColor, false);
            }
        }

        // Dragged backpack ghost block icon following cursor
        if (draggingInventorySample && !draggedSampleStack.isEmpty()) {
            graphics.pose().pushPose();
            graphics.pose().translate(0.0f, 0.0f, 500.0f);
            graphics.renderItem(draggedSampleStack, mouseX - 8, mouseY - 8);
            graphics.pose().popPose();
        }

        // Hover tooltips for mode pill, reset button, chips, and slot cards
        if (!draggingInventorySample && menu.getCarried().isEmpty()) {
            CardHit hit = cardAt(mouseX, mouseY);
            if (hit != null) {
                MaterialSlotSummary slot = hit.slot();
                Rect2i card = hit.rect();
                boolean showReset = slot.isModified();

                if (showReset && contains(resetBtnRect(card), mouseX, mouseY)) {
                    graphics.renderTooltip(font, Component.translatable(LANG + "tooltip_reset_slot"), mouseX, mouseY);
                    return;
                }
                if (contains(modePillRect(card, showReset), mouseX, mouseY)) {
                    graphics.renderComponentTooltip(font, List.of(
                            Component.translatable(LANG + "tooltip_mode_title", modeLabel(slot.mode())),
                            modeTooltip(slot.mode()),
                            Component.translatable(LANG + "tooltip_mode_cycle")
                    ), mouseX, mouseY);
                    return;
                }
                int maxChips = maxVisibleChips(card.getWidth());
                List<Block> cands = slot.candidates();
                boolean overflow = cands.size() > maxChips;
                int shown = overflow ? Math.max(1, maxChips - 1) : cands.size();
                for (int ci = 0; ci < shown; ci++) {
                    Rect2i chip = chipRect(card, ci);
                    if (contains(chip, mouseX, mouseY)) {
                        if (contains(chipRemoveRect(chip), mouseX, mouseY)) {
                            graphics.renderTooltip(font, Component.translatable(LANG + "tooltip_remove_chip"), mouseX, mouseY);
                        } else {
                            List<Component> lines = new ArrayList<>();
                            lines.add(cands.get(ci).getName());
                            lines.add(Component.translatable(LANG + "tooltip_chip_order", ci + 1, cands.size()));
                            if (ci > 0) {
                                lines.add(Component.translatable(LANG + "tooltip_chip_promote"));
                            }
                            lines.add(Component.translatable(LANG + "tooltip_chip_remove_hint"));
                            graphics.renderComponentTooltip(font, lines, mouseX, mouseY);
                        }
                        return;
                    }
                }
                if (overflow && contains(chipRect(card, shown), mouseX, mouseY)) {
                    List<Component> lines = new ArrayList<>();
                    lines.add(Component.translatable(LANG + "tooltip_all_candidates", cands.size()));
                    for (int i = 0; i < cands.size(); i++) {
                        lines.add(Component.literal(" " + (i + 1) + ". " + cands.get(i).getName().getString()));
                    }
                    graphics.renderComponentTooltip(font, lines, mouseX, mouseY);
                    return;
                }
                List<Component> cardLines = new ArrayList<>();
                cardLines.add(Component.translatable(LANG + "tooltip_slot_origin", slot.originalBlock().getName()));
                cardLines.add(Component.translatable(LANG + "tooltip_count", slot.count()));
                if (slot.isEmpty()) {
                    cardLines.add(Component.translatable(LANG + "tooltip_empty_slot_state"));
                } else {
                    cardLines.add(Component.translatable(LANG + "tooltip_add_hint"));
                }
                graphics.renderComponentTooltip(font, cardLines, mouseX, mouseY);
            }
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        if (editorMode) {
            renderEditorOverlayLabels(graphics, mouseX, mouseY);
        }
        renderTooltip(graphics, mouseX, mouseY);
    }
}
