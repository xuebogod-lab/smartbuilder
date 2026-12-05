package com.smartbuilder.block;

import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.network.CannonActionPayload;
import com.smartbuilder.network.CannonSupplyPayload;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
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
    private static final int CREATIVE_WIDTH = 176;
    private static final int STANDARD_WIDTH = 264;
    private static final int SUPPLY_LEFT = 116;
    private static final int SUPPLY_RIGHT = STANDARD_WIDTH - 7;
    private static final int LIST_TOP = 35;
    private static final int ROW_HEIGHT = 16;
    private static final int VISIBLE_ROWS = 6;
    private static final int LIST_BOTTOM = LIST_TOP + ROW_HEIGHT * VISIBLE_ROWS;
    private int firstSupplyRow;
    private double scrollRemainder;
    private ItemStack displayedBlueprint = ItemStack.EMPTY;

    public BlueprintCannonScreen(BlueprintCannonMenu menu, Inventory playerInventory, Component title) {
        super(menu, playerInventory, title);
        this.imageWidth = menu.isCreativeCannon() ? CREATIVE_WIDTH : STANDARD_WIDTH;
        this.imageHeight = menu.isCreativeCannon() ? 178 : 234;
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
                    .bounds(x + 8, y + 108, 101, 18).build());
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
            graphics.fill(x + SUPPLY_LEFT, y + 7, x + SUPPLY_RIGHT, y + 143, 0xFF1B2029);
            graphics.renderOutline(x + SUPPLY_LEFT, y + 7, SUPPLY_RIGHT - SUPPLY_LEFT, 136, 0xFF4B5566);
            graphics.fill(x + SUPPLY_LEFT + 1, y + LIST_TOP, x + SUPPLY_RIGHT - 1, y + LIST_BOTTOM, 0xFF151922);
        }

        // Blueprint slot highlight
        drawSlotBox(graphics, x + 25, y + 25, 0xFF3E6B99);

        int inventoryX = x + menu.playerInventoryX();
        int inventoryY = y + menu.playerInventoryY();
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                drawSlotBox(graphics, inventoryX + col * 18 - 1, inventoryY + row * 18 - 1, 0xFF3A4250);
            }
        }
        for (int col = 0; col < 9; col++) {
            drawSlotBox(graphics, inventoryX + col * 18 - 1, inventoryY + 57, 0xFF3A4250);
        }

        // Progress bar
        int barX = x + 8;
        int barY = y + 74;
        int barW = creative ? 160 : 101;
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
        graphics.drawString(font, font.plainSubstrByWidth(title.getString(), creative ? 160 : 101),
                8, 6, creative ? 0xFFE2B8FF : 0xFFF2D08B, false);
        if (creative) {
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
        int statusX = creative ? Math.max(58, 14 + font.width(progressText)) : 8;
        int statusY = creative ? 84 : 95;
        int statusRight = creative ? CREATIVE_WIDTH - 6 : 109;
        int color = status == BlueprintCannonBlockEntity.STATUS_DONE || status == BlueprintCannonBlockEntity.STATUS_UNDONE
                ? 0xFF66E68C : status == BlueprintCannonBlockEntity.STATUS_BUILDING || status == BlueprintCannonBlockEntity.STATUS_UNDOING
                ? 0xFF7CE8FF : 0xFFFF9A82;
        graphics.drawString(font, font.plainSubstrByWidth(message.getString(), statusRight - statusX),
                statusX, statusY, color, false);
        if (status == BlueprintCannonBlockEntity.STATUS_MISSING_MATERIAL) {
            message = Component.translatable(LANG + "missing", menu.blockEntity.getMissingMaterial());
        }
        if (!message.getString().isEmpty() && mouseX >= leftPos + statusX && mouseX < leftPos + statusRight
                && mouseY >= topPos + statusY - 1 && mouseY < topPos + statusY + 10) {
            graphics.renderTooltip(font, message, mouseX - leftPos, mouseY - topPos);
        }
        if (!creative) renderSupply(graphics);
    }

    private void renderSupply(GuiGraphics graphics) {
        int textX = SUPPLY_LEFT + 6;
        graphics.drawString(font, Component.translatable(LANG + "supply_title"), textX, 13, 0xFFF2D08B, false);
        var report = menu.getSupplyReport();
        var rows = currentShortages();
        if (report != null) {
            int faces = Integer.bitCount(report.faces());
            var adjacent = faces == 0 ? Component.translatable(LANG + "no_adjacent")
                    : Component.translatable(LANG + "adjacent", faces);
            graphics.drawString(font, font.plainSubstrByWidth(adjacent.getString(), SUPPLY_RIGHT - textX - 5),
                    textX, 24, faces == 0 ? 0xFFB0BDD0 : 0xFF7CE8A4, false);
        }

        if (rows.isEmpty()) {
            String status;
            if (!displayedBlueprint.isEmpty()) {
                status = report == null || report.scanning() ? "scanning_supply"
                        : report.unloaded() ? "estimated_shortages" : "supplied";
            } else {
                status = "insert_blueprint";
            }
            graphics.drawString(font, Component.translatable(LANG + status), textX, LIST_TOP + 7, 0xFFCFD8E3, false);
            return;
        }

        int maxScroll = Math.max(0, rows.size() - VISIBLE_ROWS);
        int rowRight = SUPPLY_RIGHT - (maxScroll > 0 ? 7 : 1);
        int countRight = rowRight - 4;
        for (int row = 0; row < VISIBLE_ROWS && firstSupplyRow + row < rows.size(); row++) {
            var shortage = rows.get(firstSupplyRow + row);
            ItemStack item = new ItemStack(shortage.item());
            int y = LIST_TOP + row * ROW_HEIGHT;
            if (row % 2 == 0) graphics.fill(SUPPLY_LEFT + 1, y, rowRight, y + ROW_HEIGHT, 0xFF212734);
            graphics.renderItem(item, SUPPLY_LEFT + 3, y);
            int nameX = SUPPLY_LEFT + 22;
            String count = "\u00d7" + (shortage.needed() - shortage.available());
            int countX = countRight - font.width(count);
            int nameWidth = Math.max(0, countX - nameX - 4);
            graphics.drawString(font, font.plainSubstrByWidth(item.getHoverName().getString(), nameWidth),
                    nameX, y + 4, 0xFFCFD8E3, false);
            graphics.drawString(font, count, countX, y + 4, 0xFFFF9A82, false);
        }

        if (maxScroll > 0) {
            int trackHeight = LIST_BOTTOM - LIST_TOP;
            int thumbHeight = Math.max(8, trackHeight * VISIBLE_ROWS / rows.size());
            int thumbTop = LIST_TOP + (int) ((trackHeight - thumbHeight) * (firstSupplyRow / (double) maxScroll));
            graphics.fill(SUPPLY_RIGHT - 6, LIST_TOP, SUPPLY_RIGHT - 2, LIST_BOTTOM, 0xFF2D3442);
            graphics.fill(SUPPLY_RIGHT - 6, thumbTop, SUPPLY_RIGHT - 2, thumbTop + thumbHeight, 0xFF8190A6);
        }
        if (report.scanning() || report.unloaded()) {
            graphics.drawString(font, Component.translatable(LANG + "estimated_shortages"),
                    textX, LIST_BOTTOM + 2, 0xFFB0BDD0, false);
        }
    }

    private List<CannonSupplyPayload.Shortage> currentShortages() {
        ItemStack blueprint = menu.getSlot(0).getItem();
        if (displayedBlueprint != blueprint) {
            displayedBlueprint = blueprint;
            firstSupplyRow = 0;
            scrollRemainder = 0;
        }
        var report = menu.getSupplyReport();
        var rows = blueprint.isEmpty() || report == null
                ? List.<CannonSupplyPayload.Shortage>of() : report.shortages();
        firstSupplyRow = Mth.clamp(firstSupplyRow, 0, Math.max(0, rows.size() - VISIBLE_ROWS));
        return rows;
    }

    private boolean isOverSupplyRows(double mouseX, double mouseY) {
        return mouseX >= leftPos + SUPPLY_LEFT + 1 && mouseX < leftPos + SUPPLY_RIGHT - 1
                && mouseY >= topPos + LIST_TOP && mouseY < topPos + LIST_BOTTOM;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (menu.isCreativeCannon() || !isOverSupplyRows(mouseX, mouseY) || scrollY == 0) {
            return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
        }
        int maxScroll = Math.max(0, currentShortages().size() - VISIBLE_ROWS);
        if (maxScroll == 0) return true;
        if (Math.signum(scrollRemainder) != Math.signum(scrollY)) scrollRemainder = 0;
        scrollRemainder += scrollY;
        int steps = (int) scrollRemainder;
        scrollRemainder -= steps;
        firstSupplyRow = Mth.clamp(firstSupplyRow - steps, 0, maxScroll);
        return true;
    }

    private void renderSupplyTooltip(GuiGraphics graphics, int mouseX, int mouseY) {
        var report = menu.getSupplyReport();
        if (report == null) return;
        if (isOverSupplyRows(mouseX, mouseY)) {
            var rows = currentShortages();
            int index = firstSupplyRow + (mouseY - topPos - LIST_TOP) / ROW_HEIGHT;
            if (index >= rows.size() || mouseX >= leftPos + SUPPLY_RIGHT - 7) return;
            var shortage = rows.get(index);
            graphics.renderComponentTooltip(font, List.of(new ItemStack(shortage.item()).getHoverName(),
                    Component.translatable(LANG + "missing_count", shortage.needed() - shortage.available()),
                    Component.translatable(LANG + "stock_detail", shortage.available(), shortage.needed())), mouseX, mouseY);
        } else if (mouseX >= leftPos + SUPPLY_LEFT && mouseX < leftPos + SUPPLY_RIGHT
                && mouseY >= topPos + 23 && mouseY < topPos + 34 && report.faces() != 0) {
            var directions = new ArrayList<Component>();
            for (Direction side : Direction.values()) {
                if ((report.faces() & (1 << side.get3DDataValue())) != 0) {
                    directions.add(Component.translatable(LANG + "side." + side.getName()));
                }
            }
            graphics.renderComponentTooltip(font, directions, mouseX, mouseY);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        renderTooltip(graphics, mouseX, mouseY);
        if (!menu.isCreativeCannon()) renderSupplyTooltip(graphics, mouseX, mouseY);
    }
}
