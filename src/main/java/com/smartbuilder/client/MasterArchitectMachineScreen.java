package com.smartbuilder.client;

import com.smartbuilder.block.MasterArchitectMachineBlockEntity;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;
import com.smartbuilder.network.SaveMasterMachinePayload;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * Configuration UI for the Master Architect Machine block.
 * Lets the player enter the 6 outward face distances (+X, -X, +Y, -Y, +Z, -Z) relative to the machine origin,
 * configure outer context margin / solo mode / wireframe visibility, save live bounds, and launch the Master Architect Agent.
 */
public class MasterArchitectMachineScreen extends Screen {

    private static final int PANEL_W = 324;
    private static final int PANEL_H = 248;

    private final MasterArchitectMachineBlockEntity machine;

    private EditBox eastInput;
    private EditBox westInput;
    private EditBox upInput;
    private EditBox downInput;
    private EditBox southInput;
    private EditBox northInput;
    private EditBox outerMarginInput;

    private Button soloModeButton;
    private Button showBoundsButton;

    private boolean soloMode;
    private boolean showBounds;
    private String errorMessage = "";

    private int leftPos;
    private int topPos;

    public MasterArchitectMachineScreen(MasterArchitectMachineBlockEntity machine) {
        super(Component.translatable("screen.smartbuilder.master_machine.title"));
        this.machine = machine;
        this.soloMode = machine.isSoloMode();
        this.showBounds = machine.isShowBounds();
    }

    @Override
    protected void init() {
        super.init();
        this.leftPos = (this.width - PANEL_W) / 2;
        this.topPos = (this.height - PANEL_H) / 2;

        int col1X = leftPos + 88;
        int col2X = leftPos + 236;
        int boxW = 64;
        int boxH = 18;

        // Row 1: X Axis (+X East, -X West)
        eastInput = createIntBox(col1X, topPos + 46, boxW, boxH, machine.getEastPosX());
        westInput = createIntBox(col2X, topPos + 46, boxW, boxH, machine.getWestNegX());

        // Row 2: Y Axis (+Y Up, -Y Down)
        upInput = createIntBox(col1X, topPos + 72, boxW, boxH, machine.getUpPosY());
        downInput = createIntBox(col2X, topPos + 72, boxW, boxH, machine.getDownNegY());

        // Row 3: Z Axis (+Z South, -Z North)
        southInput = createIntBox(col1X, topPos + 98, boxW, boxH, machine.getSouthPosZ());
        northInput = createIntBox(col2X, topPos + 98, boxW, boxH, machine.getNorthNegZ());

        // Row 4: Outer Margin + Mode toggles
        outerMarginInput = createIntBox(leftPos + 104, topPos + 128, 44, boxH, machine.getOuterMargin());

        soloModeButton = addRenderableWidget(Button.builder(
                getSoloLabel(),
                b -> {
                    soloMode = !soloMode;
                    b.setMessage(getSoloLabel());
                    errorMessage = "";
                }
        ).bounds(leftPos + 156, topPos + 128, 82, 18).build());

        showBoundsButton = addRenderableWidget(Button.builder(
                getBoundsLabel(),
                b -> {
                    showBounds = !showBounds;
                    b.setMessage(getBoundsLabel());
                }
        ).bounds(leftPos + 242, topPos + 128, 70, 18).build());

        // Bottom Buttons: Save Bounds & Launch Master Agent
        addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.master_machine.save"),
                b -> {
                    saveToServer();
                    this.onClose();
                }
        ).bounds(leftPos + 14, topPos + PANEL_H - 30, 118, 20).build());

        addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.master_machine.launch"),
                b -> launchMasterAgent()
        ).bounds(leftPos + 140, topPos + PANEL_H - 30, 170, 20).build());
    }

    private EditBox createIntBox(int x, int y, int w, int h, int initialValue) {
        EditBox box = new EditBox(this.font, x, y, w, h, Component.empty());
        box.setMaxLength(4);
        box.setValue(Integer.toString(initialValue));
        box.setFilter(s -> s.isEmpty() || s.chars().allMatch(Character::isDigit));
        box.setResponder(s -> errorMessage = "");
        return addRenderableWidget(box);
    }

    private Component getSoloLabel() {
        return Component.translatable(soloMode
                ? "screen.smartbuilder.master_machine.mode_solo"
                : "screen.smartbuilder.master_machine.mode_dual");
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

    private int east() { return parseNonNeg(eastInput, MasterArchitectMachineBlockEntity.getMaxFaceExtent()); }
    private int west() { return parseNonNeg(westInput, MasterArchitectMachineBlockEntity.getMaxFaceExtent()); }
    private int up() { return parseNonNeg(upInput, MasterArchitectMachineBlockEntity.getMaxFaceExtent()); }
    private int down() { return parseNonNeg(downInput, MasterArchitectMachineBlockEntity.getMaxFaceExtent()); }
    private int south() { return parseNonNeg(southInput, MasterArchitectMachineBlockEntity.getMaxFaceExtent()); }
    private int north() { return parseNonNeg(northInput, MasterArchitectMachineBlockEntity.getMaxFaceExtent()); }
    private int outerMargin() { return parseNonNeg(outerMarginInput, MasterArchitectMachineBlockEntity.MAX_OUTER_MARGIN); }

    private void saveToServer() {
        int e = east(), w = west(), u = up(), d = down(), s = south(), n = north(), om = outerMargin();
        // Optimistically update local client BlockEntity for immediate wireframe feedback
        machine.applyConfig(e, w, u, d, s, n, om, soloMode, showBounds);
        PacketDistributor.sendToServer(new SaveMasterMachinePayload(
                machine.getBlockPos(), e, w, u, d, s, n, om, soloMode, showBounds
        ));
    }

    private void launchMasterAgent() {
        int e = east(), w = west(), u = up(), d = down(), s = south(), n = north(), om = outerMargin();
        SelectionBox inner = MasterArchitectMachineBlockEntity.computeInnerBox(machine.getBlockPos(), e, w, u, d, s, n);
        SelectionBox outer = MasterArchitectMachineBlockEntity.computeOuterBox(inner, om, soloMode);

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

        saveToServer();
        Minecraft.getInstance().setScreen(new PonderPreviewScreen(outer, inner, soloMode, true));
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBlurredBackground(partialTick);
        graphics.fill(0, 0, this.width, this.height, 0x990D0B14);

        // Panel body (Obsidian + Purple/Gold Nether Star trim)
        graphics.fill(leftPos, topPos, leftPos + PANEL_W, topPos + PANEL_H, 0xF5181524);
        graphics.renderOutline(leftPos, topPos, PANEL_W, PANEL_H, 0xFFB87BFF);
        graphics.fill(leftPos + 1, topPos + 1, leftPos + PANEL_W - 1, topPos + 24, 0xFF281D3D);

        // Title & Origin Coordinates
        BlockPos origin = machine.getBlockPos();
        graphics.drawString(this.font, this.title, leftPos + 10, topPos + 8, 0xFFF5D76E, false);
        String originStr = String.format("(%d, %d, %d)", origin.getX(), origin.getY(), origin.getZ());
        graphics.drawString(this.font, originStr, leftPos + PANEL_W - this.font.width(originStr) - 10, topPos + 8, 0xFFCDB4FF, false);

        // Subtitle instruction
        graphics.drawString(this.font,
                Component.translatable("screen.smartbuilder.master_machine.subtitle"),
                leftPos + 12, topPos + 30, 0xFFB9B5C9, false);

        // 6 Face Labels (Color-coded by RGB axes)
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.east"), leftPos + 14, topPos + 51, 0xFFFF6E6E, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.west"), leftPos + 164, topPos + 51, 0xFFFF9E9E, false);

        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.up"), leftPos + 14, topPos + 77, 0xFFFFE766, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.down"), leftPos + 164, topPos + 77, 0xFFD9C77A, false);

        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.south"), leftPos + 14, topPos + 103, 0xFF6BB5FF, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.north"), leftPos + 164, topPos + 103, 0xFFA6D1FF, false);

        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.master_machine.outer_margin"), leftPos + 14, topPos + 133, 0xFFD8B8FF, false);

        // Live Bounding Box Volume Readout
        SelectionBox inner = MasterArchitectMachineBlockEntity.computeInnerBox(origin, east(), west(), up(), down(), south(), north());
        SelectionBox outer = MasterArchitectMachineBlockEntity.computeOuterBox(inner, outerMargin(), soloMode);
        int maxInner = SmartBuilderConfig.COMMON.masterMaxInnerVolume.get();
        int maxOuter = SmartBuilderConfig.COMMON.masterMaxOuterVolume.get();

        int infoY = topPos + 156;
        graphics.fill(leftPos + 12, infoY, leftPos + PANEL_W - 12, infoY + 52, 0xCC100E18);
        graphics.renderOutline(leftPos + 12, infoY, PANEL_W - 24, 52, 0xFF4B3D68);

        int innerColor = inner.volume() > maxInner ? 0xFFFF6060 : 0xFFF5D76E;
        graphics.drawString(this.font,
                Component.translatable("screen.smartbuilder.master_machine.inner_info",
                        inner.sizeX(), inner.sizeY(), inner.sizeZ(), inner.volume(), maxInner),
                leftPos + 18, infoY + 8, innerColor, false);

        int outerColor = (!soloMode && outer.volume() > maxOuter) ? 0xFFFF6060 : 0xFFD5A6FF;
        Component outerInfo = soloMode
                ? Component.translatable("screen.smartbuilder.master_machine.outer_info_solo")
                : Component.translatable("screen.smartbuilder.master_machine.outer_info",
                        outer.sizeX(), outer.sizeY(), outer.sizeZ(), outer.volume(), maxOuter);
        graphics.drawString(this.font, outerInfo, leftPos + 18, infoY + 23, outerColor, false);

        if (!errorMessage.isEmpty()) {
            graphics.drawString(this.font, Component.literal(errorMessage).withStyle(ChatFormatting.RED),
                    leftPos + 18, infoY + 38, 0xFFFF6060, false);
        } else {
            graphics.drawString(this.font,
                    Component.translatable("screen.smartbuilder.master_machine.axis_hint"),
                    leftPos + 18, infoY + 38, 0xFF8C86A0, false);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
