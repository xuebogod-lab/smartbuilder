package com.smartbuilder.block;

import com.smartbuilder.network.CannonActionPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.neoforged.neoforge.network.PacketDistributor;

public class BlueprintCannonScreen extends AbstractContainerScreen<BlueprintCannonMenu> {

    private Button startStopButton;
    private Button resetButton;
    private Button highSpeedButton;
    private Button freeModeButton;

    public BlueprintCannonScreen(BlueprintCannonMenu menu, Inventory playerInventory, Component title) {
        super(menu, playerInventory, title);
        this.imageWidth = 176;
        this.imageHeight = 178;
        this.inventoryLabelY = 85;
    }

    @Override
    protected void init() {
        super.init();

        int x = this.leftPos;
        int y = this.topPos;

        startStopButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.cannon.start"),
                b -> PacketDistributor.sendToServer(new CannonActionPayload(
                        menu.blockEntity.getBlockPos(),
                        CannonActionPayload.ACTION_TOGGLE_RUNNING
                ))
        ).bounds(x + 8, y + 52, 52, 18).build());

        resetButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.cannon.reset"),
                b -> PacketDistributor.sendToServer(new CannonActionPayload(
                        menu.blockEntity.getBlockPos(),
                        CannonActionPayload.ACTION_RESET_PROGRESS
                ))
        ).bounds(x + 63, y + 52, 46, 18).build());

        highSpeedButton = addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.cannon.speed_off"),
                b -> PacketDistributor.sendToServer(new CannonActionPayload(
                        menu.blockEntity.getBlockPos(),
                        CannonActionPayload.ACTION_TOGGLE_HIGH_SPEED
                ))
        ).bounds(x + 50, y + 18, 60, 15).build());

        if (Minecraft.getInstance().player != null && Minecraft.getInstance().player.isCreative()) {
            freeModeButton = addRenderableWidget(Button.builder(
                    Component.translatable("screen.smartbuilder.cannon.free_off"),
                    b -> PacketDistributor.sendToServer(new CannonActionPayload(
                            menu.blockEntity.getBlockPos(),
                            CannonActionPayload.ACTION_TOGGLE_CREATIVE_MODE
                    ))
            ).bounds(x + 50, y + 35, 60, 15).build());
        }
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        if (startStopButton != null) {
            startStopButton.setMessage(Component.translatable(
                    menu.isRunning()
                            ? "screen.smartbuilder.cannon.pause"
                            : "screen.smartbuilder.cannon.start"
            ));
        }
        if (highSpeedButton != null) {
            highSpeedButton.setMessage(Component.translatable(
                    menu.isHighSpeedMode()
                            ? "screen.smartbuilder.cannon.speed_on"
                            : "screen.smartbuilder.cannon.speed_off"
            ));
        }
        if (freeModeButton != null) {
            freeModeButton.setMessage(Component.translatable(
                    menu.isFreeMode()
                            ? "screen.smartbuilder.cannon.free_on"
                            : "screen.smartbuilder.cannon.free_off"
            ));
        }
    }

    @Override
    protected void renderBg(GuiGraphics graphics, float partialTick, int mouseX, int mouseY) {
        int x = this.leftPos;
        int y = this.topPos;

        // Main panel (brass & slate industrial look)
        graphics.fill(x, y, x + imageWidth, y + imageHeight, 0xFF232934);
        graphics.renderOutline(x, y, imageWidth, imageHeight, 0xFFB8924A);

        // Blueprint slot highlight
        drawSlotBox(graphics, x + 25, y + 25, 0xFF3E6B99);

        // 3x3 internal supply slots
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                drawSlotBox(graphics, x + 115 + col * 18, y + 17 + row * 18, 0xFF4B5566);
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
        graphics.drawString(this.font, this.title, 8, 6, 0xFFF2D08B, false);
        graphics.drawString(this.font, Component.translatable("screen.smartbuilder.cannon.supply"), 116, 7, 0xFFB0BDD0, false);

        int total = menu.getTotalChanges();
        int done = menu.getCurrentIndex();
        String progressText = done + " / " + total;
        graphics.drawString(this.font, progressText, 8, 84, 0xFFCFD8E3, false);

        int status = menu.getStatusCode();
        if (status == BlueprintCannonBlockEntity.STATUS_MISSING_MATERIAL) {
            String missing = menu.blockEntity.getMissingMaterialName();
            Component msg = Component.translatable("screen.smartbuilder.cannon.missing", missing);
            graphics.drawString(this.font, msg, 62, 84, 0xFFFF7A6B, false);
        } else if (status == BlueprintCannonBlockEntity.STATUS_DONE) {
            graphics.drawString(this.font, Component.translatable("screen.smartbuilder.cannon.done"), 62, 84, 0xFF66E68C, false);
        } else if (status == BlueprintCannonBlockEntity.STATUS_BUILDING) {
            graphics.drawString(this.font, Component.translatable("screen.smartbuilder.cannon.building"), 62, 84, 0xFF7CE8FF, false);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        this.renderTooltip(graphics, mouseX, mouseY);
    }
}
