package com.smartbuilder.block;

import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.network.CannonActionPayload;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.List;

public class BlueprintCannonScreen extends AbstractContainerScreen<BlueprintCannonMenu> {

    private Button startStopButton;
    private Button resetButton;
    private Button highSpeedButton;
    private Button undoButton;
    private static final String LANG = "screen.smartbuilder.cannon.";
    private static final int MAIN_WIDTH = 176;
    private static final int SUPPLY_WIDTH = 130;

    public BlueprintCannonScreen(BlueprintCannonMenu menu, Inventory playerInventory, Component title) {
        super(menu, playerInventory, title);
        this.imageWidth = menu.isCreativeCannon() ? MAIN_WIDTH : MAIN_WIDTH + SUPPLY_WIDTH;
        this.imageHeight = 178;
        this.inventoryLabelY = 85;
    }

    @Override
    protected void init() {
        super.init();

        int x = this.leftPos;
        int y = this.topPos;

        startStopButton = addRenderableWidget(Button.builder(Component.translatable(LANG + "start"),
                button -> sendAction(CannonActionPayload.ACTION_TOGGLE_RUNNING))
                .bounds(x + 8, y + 52, 52, 18).build());
        resetButton = addRenderableWidget(Button.builder(Component.translatable(LANG + "reset"),
                button -> sendAction(CannonActionPayload.ACTION_RESET_PROGRESS))
                .bounds(x + 63, y + 52, 46, 18).build());

        if (!menu.isCreativeCannon()) {
            highSpeedButton = addRenderableWidget(Button.builder(Component.translatable(LANG + "speed_off"),
                    button -> sendAction(CannonActionPayload.ACTION_TOGGLE_HIGH_SPEED))
                    .bounds(x + 50, y + 25, 60, 18).build());
            undoButton = addRenderableWidget(Button.builder(Component.translatable(LANG + "undo"), button -> confirmUndo())
                    .bounds(x + MAIN_WIDTH + 8, y + imageHeight - 27, SUPPLY_WIDTH - 16, 18).build());
        }
        refreshButtons();
    }

    private void sendAction(int action) {
        PacketDistributor.sendToServer(new CannonActionPayload(menu.blockEntity.getBlockPos(), menu.containerId, action));
    }

    private void confirmUndo() {
        if (menu.getStatusCode() == BlueprintCannonBlockEntity.STATUS_UNDO_WAIT) {
            sendAction(CannonActionPayload.ACTION_UNDO);
            return;
        }
        minecraft.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.setScreen(this);
            if (confirmed) sendAction(CannonActionPayload.ACTION_UNDO);
        }, Component.translatable(LANG + "undo"), Component.translatable(LANG + "undo_confirm")));
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        refreshButtons();
    }

    private void refreshButtons() {
        boolean undoing = menu.isUndoing();
        boolean undoWaiting = menu.getStatusCode() == BlueprintCannonBlockEntity.STATUS_UNDO_WAIT;
        int current = menu.getCurrentIndex();
        startStopButton.setMessage(Component.translatable(LANG + (menu.isRunning() ? "pause"
                : current < menu.getTotalChanges() && (current > 0 || menu.getStatusCode() == BlueprintCannonBlockEntity.STATUS_MISSING_MATERIAL)
                ? "resume" : "start")));
        startStopButton.active = !undoing && !undoWaiting && menu.getSlot(0).hasItem();
        resetButton.active = !undoing && !undoWaiting && menu.getSlot(0).hasItem();
        if (undoButton != null) {
            undoButton.setMessage(Component.translatable(LANG + (undoWaiting ? "resume_undo" : "undo")));
            undoButton.active = menu.canUndo() && !undoing;
        }
        if (highSpeedButton != null) {
            highSpeedButton.setMessage(Component.translatable(LANG + (menu.isHighSpeedMode() ? "speed_on" : "speed_off")));
            highSpeedButton.active = !undoing;
        }
    }

    @Override
    protected void renderBg(GuiGraphics graphics, float partialTick, int mouseX, int mouseY) {
        int x = this.leftPos;
        int y = this.topPos;

        boolean creative = menu.isCreativeCannon();
        // Main panel (brass/slate for standard, obsidian/purple-gold for creative cannon)
        graphics.fill(x, y, x + imageWidth, y + imageHeight, creative ? 0xFF1E182B : 0xFF232934);
        graphics.renderOutline(x, y, imageWidth, imageHeight, creative ? 0xFFB87BFF : 0xFFB8924A);

        if (!creative) {
            graphics.fill(x + MAIN_WIDTH, y + 1, x + imageWidth - 1, y + imageHeight - 1, 0xFF1B2029);
            graphics.vLine(x + MAIN_WIDTH, y + 6, y + imageHeight - 7, 0xFF535B68);
        }

        // Blueprint slot highlight
        drawSlotBox(graphics, x + 25, y + 25, 0xFF3E6B99);

        if (!creative) {
            for (int row = 0; row < 3; row++) {
                for (int col = 0; col < 3; col++) {
                    drawSlotBox(graphics, x + 115 + col * 18, y + 17 + row * 18, 0xFF4B5566);
                }
            }
        }

        // Player inventory slots
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                drawSlotBox(graphics, x + 7 + col * 18, y + 95 + row * 18, 0xFF3A4250);
            }
        }
        // Hotbar slots
        for (int col = 0; col < 9; col++) {
            drawSlotBox(graphics, x + 7 + col * 18, y + 153, 0xFF3A4250);
        }

        // Progress bar
        int barX = x + 8;
        int barY = y + 74;
        int barW = 160;
        int barH = 8;
        graphics.fill(barX, barY, barX + barW, barY + barH, 0xFF141820);
        graphics.renderOutline(barX, barY, barW, barH, 0xFF5A6578);

        int total = menu.getTotalChanges();
        int done = menu.getCurrentIndex();
        if (total > 0) {
            int filled = Math.min(barW - 2, (int) ((barW - 2) * ((float) done / total)));
            int color = menu.getStatusCode() == BlueprintCannonBlockEntity.STATUS_MISSING_MATERIAL
                    ? 0xFFE05A47
                    : 0xFF4CC97A;
            graphics.fill(barX + 1, barY + 1, barX + 1 + filled, barY + barH - 1, color);
        }
    }

    private void drawSlotBox(GuiGraphics graphics, int sx, int sy, int borderColor) {
        graphics.fill(sx, sy, sx + 18, sy + 18, 0xFF151922);
        graphics.renderOutline(sx, sy, 18, 18, borderColor);
    }

    @Override
    protected void renderLabels(GuiGraphics graphics, int mouseX, int mouseY) {
        boolean creative = menu.isCreativeCannon();
        graphics.drawString(this.font, this.title, 8, 6, creative ? 0xFFE2B8FF : 0xFFF2D08B, false);
        if (!creative) {
            graphics.drawString(this.font, Component.translatable(LANG + "supply"), 115, 7, 0xFFB0BDD0, false);
        } else {
            int rate = SmartBuilderConfig.COMMON.creativeCannonBlocksPerTick.get();
            graphics.drawString(this.font, Component.translatable("screen.smartbuilder.cannon.creative_badge"), 49, 22, 0xFFF5D76E, false);
            graphics.drawString(this.font, Component.translatable("screen.smartbuilder.cannon.creative_rate", rate), 49, 34, 0xFF8BE9FD, false);
        }

        int total = menu.getTotalChanges();
        int done = menu.getCurrentIndex();
        String progressText = done + " / " + total;
        graphics.drawString(this.font, progressText, 8, 84, 0xFFCFD8E3, false);

        int status = menu.getStatusCode();
        Component message = switch (status) {
            case BlueprintCannonBlockEntity.STATUS_MISSING_MATERIAL -> Component.translatable(LANG + "paused_material");
            case BlueprintCannonBlockEntity.STATUS_DONE -> Component.translatable(LANG + "done");
            case BlueprintCannonBlockEntity.STATUS_BUILDING -> Component.translatable(LANG + "building");
            case BlueprintCannonBlockEntity.STATUS_BLOCKED -> Component.translatable(LANG + "blocked");
            case BlueprintCannonBlockEntity.STATUS_PROTECTED -> Component.translatable(LANG + "protected");
            case BlueprintCannonBlockEntity.STATUS_UNDOING -> Component.translatable(LANG + "undoing");
            case BlueprintCannonBlockEntity.STATUS_UNDO_WAIT -> Component.translatable(LANG + "undo_wait");
            case BlueprintCannonBlockEntity.STATUS_UNDONE -> Component.translatable(LANG + "undone");
            case BlueprintCannonBlockEntity.STATUS_UNDO_SKIPPED -> Component.translatable(LANG + "undo_skipped", menu.blockEntity.getUndoSkipped());
            default -> Component.empty();
        };
        int statusX = Math.max(58, 14 + font.width(progressText));
        int color = status == BlueprintCannonBlockEntity.STATUS_DONE || status == BlueprintCannonBlockEntity.STATUS_UNDONE
                ? 0xFF66E68C : status == BlueprintCannonBlockEntity.STATUS_BUILDING || status == BlueprintCannonBlockEntity.STATUS_UNDOING
                ? 0xFF7CE8FF : 0xFFFF9A82;
        graphics.drawString(font, font.plainSubstrByWidth(message.getString(), MAIN_WIDTH - 6 - statusX), statusX, 84, color, false);
        if (status == BlueprintCannonBlockEntity.STATUS_MISSING_MATERIAL) {
            message = Component.translatable(LANG + "missing", menu.blockEntity.getMissingMaterial());
        }
        if (!message.getString().isEmpty() && mouseX >= leftPos + statusX && mouseX < leftPos + MAIN_WIDTH
                && mouseY >= topPos + 83 && mouseY <= topPos + 94) {
            graphics.renderTooltip(font, message, mouseX - leftPos, mouseY - topPos);
        }
        if (!creative) renderSupply(graphics, mouseX - leftPos, mouseY - topPos);
    }

    private void renderSupply(GuiGraphics graphics, int mouseX, int mouseY) {
        int x = MAIN_WIDTH + 8;
        int maxWidth = SUPPLY_WIDTH - 16;
        graphics.drawString(font, Component.translatable(LANG + "supply_title"), x, 8, 0xFFF2D08B, false);
        var report = menu.getSupplyReport();
        if (report == null) {
            graphics.drawString(font, Component.translatable(LANG + "scanning_supply"), x, 22, 0xFFB0BDD0, false);
            return;
        }

        var directions = new ArrayList<Component>();
        for (Direction side : Direction.values()) {
            if ((report.faces() & (1 << side.get3DDataValue())) != 0) {
                directions.add(Component.translatable(LANG + "side." + side.getName()));
            }
        }
        Component adjacent = directions.isEmpty() ? Component.translatable(LANG + "no_adjacent")
                : Component.translatable(LANG + "adjacent", directions.size());
        graphics.drawString(font, adjacent, x, 22, directions.isEmpty() ? 0xFFB0BDD0 : 0xFF7CE8A4, false);
        if (!directions.isEmpty() && mouseX >= x && mouseX < x + maxWidth && mouseY >= 20 && mouseY <= 32) {
            graphics.renderComponentTooltip(font, directions, mouseX, mouseY);
        }

        Component heading = !menu.getSlot(0).hasItem() ? Component.translatable(LANG + "insert_blueprint")
                : report.scanning() && report.shortages().isEmpty() ? Component.translatable(LANG + "scanning_supply")
                : report.scanning() || report.unloaded() ? Component.translatable(LANG + "estimated_shortages")
                : report.shortages().isEmpty() ? Component.translatable(LANG + "supplied")
                : Component.translatable(LANG + "shortages");
        graphics.drawString(font, font.plainSubstrByWidth(heading.getString(), maxWidth), x, 36, 0xFFCFD8E3, false);

        int y = 48;
        for (var shortage : report.shortages()) {
            ItemStack item = new ItemStack(shortage.item());
            String count = shortage.available() + "/" + shortage.needed();
            graphics.renderItem(item, x, y);
            int textWidth = Math.max(0, maxWidth - 20 - font.width(count) - 4);
            graphics.drawString(font, font.plainSubstrByWidth(item.getHoverName().getString(), textWidth), x + 20, y + 4,
                    0xFFCFD8E3, false);
            graphics.drawString(font, count, x + maxWidth - font.width(count), y + 4, 0xFFFF9A82, false);
            if (mouseX >= x && mouseX < x + maxWidth && mouseY >= y && mouseY < y + 18) {
                graphics.renderComponentTooltip(font, List.of(item.getHoverName(),
                        Component.translatable(LANG + "missing_count", shortage.needed() - shortage.available())), mouseX, mouseY);
            }
            y += 18;
        }
        int other = report.shortageTypes() - report.shortages().size();
        if (other > 0) {
            graphics.drawString(font, Component.translatable(LANG + "more_shortages", other), x, 140, 0xFFB0BDD0, false);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        this.renderTooltip(graphics, mouseX, mouseY);
    }
}
