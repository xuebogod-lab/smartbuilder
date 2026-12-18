package com.smartbuilder.client;

import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.SelectionBox;
import com.smartbuilder.item.MasterBuilderWandItem;
import com.smartbuilder.network.SaveMasterWandPayload;
import com.smartbuilder.platform.PlatformBridge;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;

/**
 * Page 1 of the Master Builder Wand 2-Page UI:
 * Configures the 6 outward face distances (+X, -X, +Y, -Y, +Z, -Z) around the wand's selected center point.
 * Players can freely switch back and forth between Page 1 (Bounds Config) and Page 2 (3D Ponder Preview);
 * switching to Page 2 immediately locks in the bounds and starts 3D Ponder rendering.
 */
public class MasterWandConfigScreen extends Screen {

    private static final int PANEL_W = 324;
    private static final int PANEL_H = 204;
    private static final int TAB_H = 18;
    private static final int TAB_GAP = 3;

    private final InteractionHand wandHand;
    private MasterWandData currentData;

    private EditBox eastInput;
    private EditBox westInput;
    private EditBox upInput;
    private EditBox downInput;
    private EditBox southInput;
    private EditBox northInput;
    private EditBox outerMarginInput;

    private boolean soloMode;
    private boolean worldReference;
    private Button dualButton, referenceButton, soloButton;
    private boolean showBounds;
    private String errorMessage = "";

    private int leftPos;
    private int topPos;

    public MasterWandConfigScreen(InteractionHand wandHand, MasterWandData initialData) {
        super(Component.translatable("screen.smartbuilder.master_wand.title"));
        this.wandHand = wandHand;
        this.currentData = initialData;
        this.soloMode = initialData.soloMode();
        this.worldReference = initialData.worldReference();
        this.showBounds = initialData.showBounds();
    }

    @Override
    protected void init() {
        super.init();
        int totalH = TAB_H + TAB_GAP + PANEL_H;
        this.leftPos = (this.width - PANEL_W) / 2;
        int tabsY = Math.max(4, (this.height - totalH) / 2);
        this.topPos = tabsY + TAB_H + TAB_GAP;

        // Top 2-Page Tab Switcher
        int tabW = (PANEL_W - 4) / 2;
        Button tabPage1 = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.master_wand.tab_bounds"),
                b -> {}
        ).bounds(leftPos, tabsY, tabW, TAB_H).build());
        tabPage1.active = false; // Currently on Page 1

        addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.master_wand.tab_preview"),
                b -> switchToPreviewPage()
        ).bounds(leftPos + tabW + 4, tabsY, PANEL_W - tabW - 4, TAB_H).build());

        int col1X = leftPos + 88;
        int col2X = leftPos + 236;
        int boxW = 64;
        int boxH = 16;

        // Row 1: X Axis (+X East, -X West)
        eastInput = createIntBox(col1X, topPos + 43, boxW, boxH, currentData.eastPosX());
        westInput = createIntBox(col2X, topPos + 43, boxW, boxH, currentData.westNegX());

        // Row 2: Y Axis (+Y Up, -Y Down)
        upInput = createIntBox(col1X, topPos + 64, boxW, boxH, currentData.upPosY());
        downInput = createIntBox(col2X, topPos + 64, boxW, boxH, currentData.downNegY());

        // Row 3: Z Axis (+Z South, -Z North)
        southInput = createIntBox(col1X, topPos + 85, boxW, boxH, currentData.southPosZ());
        northInput = createIntBox(col2X, topPos + 85, boxW, boxH, currentData.northNegZ());

        // Row 4: Outer Margin + Mode toggles
        outerMarginInput = createIntBox(leftPos + 104, topPos + 107, 44, boxH, currentData.outerMargin());

        dualButton = modeButton("dual", 12, false, false);
        referenceButton = modeButton("reference", 113, false, true);
        soloButton = modeButton("solo", 214, true, false);
        selectMode(soloMode, worldReference);

        addRenderableWidget(Button.builder(
                getBoundsLabel(),
                b -> {
                    showBounds = !showBounds;
                    b.setMessage(getBoundsLabel());
                }
        ).bounds(leftPos + 164, topPos + 107, 136, 16).build());

        // Bottom Buttons: Save Bounds & Switch to Page 2 (3D Ponder Preview)
        int btnY = topPos + PANEL_H - 27;
        addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.master_machine.save"),
                b -> {
                    commitBoundsToWand();
                    this.onClose();
                }
        ).bounds(leftPos + 14, btnY, 118, 19).build());

        addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.master_wand.enter_preview"),
                b -> switchToPreviewPage()
        ).bounds(leftPos + 140, btnY, 170, 19).build());
    }

    private EditBox createIntBox(int x, int y, int w, int h, int initialValue) {
        EditBox box = new EditBox(this.font, x, y, w, h, Component.empty());
        box.setMaxLength(4);
        box.setValue(Integer.toString(initialValue));
        box.setFilter(s -> s.isEmpty() || s.chars().allMatch(Character::isDigit));
        box.setResponder(s -> errorMessage = "");
        return addRenderableWidget(box);
    }

    private Button modeButton(String key, int offset, boolean solo, boolean reference) {
        return addRenderableWidget(Button.builder(Component.translatable("screen.smartbuilder.master_wand." + key),
                b -> selectMode(solo, reference)).bounds(leftPos + offset, topPos + 22, 98, 17).build());
    }

    private void selectMode(boolean solo, boolean reference) {
        soloMode = solo;
        worldReference = reference;
        dualButton.active = solo || reference;
        referenceButton.active = !reference;
        soloButton.active = !solo;
        outerMarginInput.setEditable(!solo);
        errorMessage = "";
    }

    private Component getBoundsLabel() {
        return Component.translatable(showBounds
                ? "screen.smartbuilder.master_machine.wireframe_on"
                : "screen.smartbuilder.master_machine.wireframe_off");
    }

    private int parseNonNeg(EditBox box, int max) {
        if (box == null) return 0;
        String s = box.getValue().trim();
        if (s.isEmpty()) return 0;
        try {
            return Math.max(0, Math.min(max, Integer.parseInt(s)));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private int east() { return parseNonNeg(eastInput, MasterWandData.getMaxFaceExtent()); }
    private int west() { return parseNonNeg(westInput, MasterWandData.getMaxFaceExtent()); }
    private int up() { return parseNonNeg(upInput, MasterWandData.getMaxFaceExtent()); }
    private int down() { return parseNonNeg(downInput, MasterWandData.getMaxFaceExtent()); }
    private int south() { return parseNonNeg(southInput, MasterWandData.getMaxFaceExtent()); }
    private int north() { return parseNonNeg(northInput, MasterWandData.getMaxFaceExtent()); }
    private int outerMargin() { return parseNonNeg(outerMarginInput, MasterWandData.MAX_OUTER_MARGIN); }

    private MasterWandData buildUpdatedData() {
        return currentData.withConfig(east(), west(), up(), down(), south(), north(), outerMargin(), soloMode, showBounds, worldReference);
    }

    private MasterWandData commitBoundsToWand() {
        MasterWandData updated = buildUpdatedData();
        this.currentData = updated;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            ItemStack held = mc.player.getItemInHand(wandHand);
            if (held.getItem() instanceof MasterBuilderWandItem) {
                MasterBuilderWandItem.setData(held, updated);
            }
        }
        PlatformBridge.sendToServer(new SaveMasterWandPayload(wandHand == InteractionHand.MAIN_HAND, updated));
        return updated;
    }

    private void switchToPreviewPage() {
        MasterWandData updated = buildUpdatedData();
        if (updated.center().isEmpty()) {
            errorMessage = Component.translatable("message.smartbuilder.master_wand.no_center").getString();
            return;
        }
        SelectionBox inner = updated.getInnerBox().orElseThrow();
        SelectionBox outer = updated.getOuterBox().orElseThrow();

        int maxInner = SmartBuilderConfig.COMMON.masterMaxInnerVolume.get();
        int maxOuter = SmartBuilderConfig.COMMON.masterMaxOuterVolume.get();

        if (inner.volume() > maxInner) {
            errorMessage = Component.translatable("message.smartbuilder.wand.inner_too_large", inner.volume(), maxInner).getString();
            return;
        }
        if (!soloMode && outer.volume() > maxOuter) {
            errorMessage = Component.translatable("message.smartbuilder.wand.outer_too_large", outer.volume(), maxOuter).getString();
            return;
        }

        // Lock in bounds on wand & immediately open Page 2 (Ponder 3D Preview)
        MasterWandData saved = commitBoundsToWand();
        Minecraft.getInstance().setScreen(new PonderPreviewScreen(outer, inner, soloMode, true, wandHand, saved));
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBlurredBackground(partialTick);
        graphics.fill(0, 0, this.width, this.height, 0x990D0B14);

        // Panel body (Obsidian + Purple/Gold Nether Star trim)
        graphics.fill(leftPos, topPos, leftPos + PANEL_W, topPos + PANEL_H, 0xF5181524);
        graphics.renderOutline(leftPos, topPos, PANEL_W, PANEL_H, 0xFFB87BFF);
        graphics.fill(leftPos + 1, topPos + 1, leftPos + PANEL_W - 1, topPos + 19, 0xFF281D3D);

        // Title & Center Coordinates
        BlockPos origin = currentData.center().orElse(BlockPos.ZERO);
        graphics.drawString(this.font, this.title, leftPos + 10, topPos + 5, 0xFFF5D76E, false);
        String originStr = String.format("(%d, %d, %d)", origin.getX(), origin.getY(), origin.getZ());
        graphics.drawString(this.font, originStr, leftPos + PANEL_W - this.font.width(originStr) - 10, topPos + 5, 0xFFCDB4FF, false);

        int selected = leftPos + (soloMode ? 214 : worldReference ? 113 : 12);
        graphics.renderOutline(selected - 1, topPos + 21, 100, 19, 0xFFF5D76E);

        // 6 Face Labels (Color-coded by RGB axes)
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.east"), leftPos + 14, topPos + 47, 0xFFFF6E6E, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.west"), leftPos + 164, topPos + 47, 0xFFFF9E9E, false);

        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.up"), leftPos + 14, topPos + 68, 0xFFFFE766, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.down"), leftPos + 164, topPos + 68, 0xFFD9C77A, false);

        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.south"), leftPos + 14, topPos + 89, 0xFF6BB5FF, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.north"), leftPos + 164, topPos + 89, 0xFFA6D1FF, false);

        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.outer_margin"), leftPos + 14, topPos + 111, 0xFFD8B8FF, false);

        // Live Bounding Box Volume Readout
        SelectionBox inner = MasterWandData.computeInnerBox(origin, east(), west(), up(), down(), south(), north());
        SelectionBox outer = MasterWandData.computeOuterBox(inner, outerMargin(), soloMode);
        int maxInner = SmartBuilderConfig.COMMON.masterMaxInnerVolume.get();
        int maxOuter = SmartBuilderConfig.COMMON.masterMaxOuterVolume.get();

        int infoY = topPos + 129;
        graphics.fill(leftPos + 12, infoY, leftPos + PANEL_W - 12, infoY + 44, 0xCC100E18);
        graphics.renderOutline(leftPos + 12, infoY, PANEL_W - 24, 44, 0xFF4B3D68);

        int innerColor = inner.volume() > maxInner ? 0xFFFF6060 : 0xFFF5D76E;
        graphics.drawString(this.font,
                Component.translatable("screen.smartbuilder.master_machine.inner_info",
                        inner.sizeX(), inner.sizeY(), inner.sizeZ(), inner.volume(), maxInner),
                leftPos + 18, infoY + 6, innerColor, false);

        int outerColor = (!soloMode && outer.volume() > maxOuter) ? 0xFFFF6060 : 0xFFD5A6FF;
        Component outerInfo = soloMode
                ? Component.translatable("screen.smartbuilder.master_machine.outer_info_solo")
                : Component.translatable("screen.smartbuilder.master_machine.outer_info",
                        outer.sizeX(), outer.sizeY(), outer.sizeZ(), outer.volume(), maxOuter);
        graphics.drawString(this.font, outerInfo, leftPos + 18, infoY + 19, outerColor, false);

        if (!errorMessage.isEmpty()) {
            graphics.drawString(this.font, Component.literal(errorMessage).withStyle(ChatFormatting.RED),
                    leftPos + 18, infoY + 31, 0xFFFF6060, false);
        } else {
            graphics.drawString(this.font,
                    Component.translatable(worldReference ? "screen.smartbuilder.master_wand.reference_hint"
                            : soloMode ? "screen.smartbuilder.master_wand.solo_hint" : "screen.smartbuilder.master_wand.dual_hint"),
                    leftPos + 18, infoY + 31, 0xFF8C86A0, false);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
// @neo
// @forge
//|        renderBackground(graphics);
// @end
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
