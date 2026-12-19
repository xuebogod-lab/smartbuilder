package com.smartbuilder.client;

import com.smartbuilder.config.SmartBuilderConfig;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraftforge.common.ForgeConfigSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Full native Mod Config GUI for Forge 1.20.1 (equivalent to NeoForge 1.21.1's ConfigurationScreen).
 * Lets players edit both smartbuilder-client.toml and smartbuilder-common.toml in-game,
 * plus jump directly into AiProviderConfigScreen for API/model/reasoning setup.
 */
public final class ForgeModConfigScreen extends Screen {

    private enum Tab {
        CLIENT,
        COMMON
    }

    private sealed interface Row permits IntRow, DoubleRow, BoolRow {
        String key();
        Component label();
        void resetToDefault();
        String validate();
        void apply();
    }

    private static final class IntRow implements Row {
        final String key;
        final ForgeConfigSpec.IntValue config;
        final int min;
        final int max;
        final int defaultValue;
        String text;
        EditBox box;

        IntRow(String key, ForgeConfigSpec.IntValue config, ForgeConfigSpec spec, int min, int max, int defaultValue) {
            this.key = key;
            this.config = config;
            this.min = min;
            this.max = max;
            this.defaultValue = defaultValue;
            this.text = Integer.toString(spec.isLoaded() ? config.get() : defaultValue);
        }

        @Override public String key() { return key; }
        @Override public Component label() { return Component.translatable("smartbuilder.configuration." + key); }
        @Override public void resetToDefault() {
            text = Integer.toString(defaultValue);
            if (box != null) box.setValue(text);
        }

        @Override
        public String validate() {
            try {
                int v = Integer.parseInt(text.trim());
                if (v < min || v > max) {
                    return label().getString() + " (" + min + " .. " + max + ")";
                }
                return null;
            } catch (NumberFormatException e) {
                return label().getString() + " (" + min + " .. " + max + ")";
            }
        }

        @Override
        public void apply() {
            config.set(Mth.clamp(Integer.parseInt(text.trim()), min, max));
        }
    }

    private static final class DoubleRow implements Row {
        final String key;
        final ForgeConfigSpec.DoubleValue config;
        final double min;
        final double max;
        final double defaultValue;
        String text;
        EditBox box;

        DoubleRow(String key, ForgeConfigSpec.DoubleValue config, ForgeConfigSpec spec, double min, double max, double defaultValue) {
            this.key = key;
            this.config = config;
            this.min = min;
            this.max = max;
            this.defaultValue = defaultValue;
            double current = spec.isLoaded() ? config.get() : defaultValue;
            this.text = String.format(Locale.ROOT, "%.2f", current);
        }

        @Override public String key() { return key; }
        @Override public Component label() { return Component.translatable("smartbuilder.configuration." + key); }
        @Override public void resetToDefault() {
            text = String.format(Locale.ROOT, "%.2f", defaultValue);
            if (box != null) box.setValue(text);
        }

        @Override
        public String validate() {
            try {
                double v = Double.parseDouble(text.trim());
                if (Double.isNaN(v) || v < min || v > max) {
                    return label().getString() + " (" + min + " .. " + max + ")";
                }
                return null;
            } catch (NumberFormatException e) {
                return label().getString() + " (" + min + " .. " + max + ")";
            }
        }

        @Override
        public void apply() {
            double v = Double.parseDouble(text.trim());
            config.set(Math.max(min, Math.min(max, v)));
        }
    }

    private static final class BoolRow implements Row {
        final String key;
        final ForgeConfigSpec.BooleanValue config;
        final boolean defaultValue;
        boolean value;
        Button toggle;

        BoolRow(String key, ForgeConfigSpec.BooleanValue config, ForgeConfigSpec spec, boolean defaultValue) {
            this.key = key;
            this.config = config;
            this.defaultValue = defaultValue;
            this.value = spec.isLoaded() ? config.get() : defaultValue;
        }

        @Override public String key() { return key; }
        @Override public Component label() { return Component.translatable("smartbuilder.configuration." + key); }
        @Override public void resetToDefault() {
            value = defaultValue;
            updateLabel();
        }

        void updateLabel() {
            if (toggle != null) {
                toggle.setMessage(value ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF);
            }
        }

        @Override public String validate() { return null; }
        @Override public void apply() { config.set(value); }
    }

    private static final int ROW_H = 22;
    private final Screen parent;
    private final List<Row> clientRows = new ArrayList<>();
    private final List<Row> commonRows = new ArrayList<>();

    private Tab activeTab = Tab.CLIENT;
    private int scrollOffset = 0;
    private int panelX, panelY, panelW, panelH;
    private int listTop, listBottom;
    private String errorMessage = "";

    private Button clientTabBtn;
    private Button commonTabBtn;

    public ForgeModConfigScreen(Screen parent) {
        super(Component.translatable("smartbuilder.configuration.title"));
        this.parent = parent;
        buildRows();
    }

    private void buildRows() {
        var c = SmartBuilderConfig.CLIENT;
        var cs = SmartBuilderConfig.CLIENT_SPEC;
        clientRows.add(new DoubleRow("temperature", c.temperature, cs, 0.0, 2.0, 0.35));
        clientRows.add(new IntRow("requestTimeoutSeconds", c.requestTimeoutSeconds, cs, 15, 3600, 1200));
        clientRows.add(new IntRow("masterAgentMaxApiCalls", c.masterAgentMaxApiCalls, cs, 2, 120, 36));
        clientRows.add(new IntRow("masterAgentMaxTotalTokens", c.masterAgentMaxTotalTokens, cs, 10000, 4000000, 600000));
        clientRows.add(new IntRow("masterAgentTaskTimeoutSeconds", c.masterAgentTaskTimeoutSeconds, cs, 30, 3600, 1200));
        clientRows.add(new BoolRow("masterAgentEnableVisualReview", c.masterAgentEnableVisualReview, cs, true));
        clientRows.add(new BoolRow("preferResponsesApi", c.preferResponsesApi, cs, true));
        clientRows.add(new BoolRow("localMcpMode", c.localMcpMode, cs, false));
        clientRows.add(new IntRow("localMcpPort", c.localMcpPort, cs, 1024, 65535, 25585));

        var g = SmartBuilderConfig.COMMON;
        var gs = SmartBuilderConfig.COMMON_SPEC;
        commonRows.add(new IntRow("maxOuterVolume", g.maxOuterVolume, gs, 64, 2097152, 262144));
        commonRows.add(new IntRow("maxInnerVolume", g.maxInnerVolume, gs, 8, 524288, 65536));
        commonRows.add(new IntRow("masterMachineMaxFaceRange", g.masterMachineMaxFaceRange, gs, 8, 512, 128));
        commonRows.add(new IntRow("masterMaxOuterVolume", g.masterMaxOuterVolume, gs, 64, 16777216, 1048576));
        commonRows.add(new IntRow("masterMaxInnerVolume", g.masterMaxInnerVolume, gs, 8, 16777216, 524288));
        commonRows.add(new IntRow("cannonTicksPerBlock", g.cannonTicksPerBlock, gs, 1, 40, 4));
        commonRows.add(new IntRow("creativeCannonBlocksPerTick", g.creativeCannonBlocksPerTick, gs, 1, 500, 50));
    }

    private List<Row> activeRows() {
        return activeTab == Tab.CLIENT ? clientRows : commonRows;
    }

    @Override
    protected void init() {
        clearWidgets();
        panelW = Math.min(410, this.width - 20);
        panelH = Math.max(196, this.height - 20);
        panelX = (this.width - panelW) / 2;
        panelY = (this.height - panelH) / 2;

        // Top tab bar
        int tabY = panelY + 22;
        int tabW = (panelW - 20) / 2;
        clientTabBtn = addRenderableWidget(Button.builder(
                Component.translatable("smartbuilder.configuration.section.smartbuilder.client.toml"),
                b -> switchTab(Tab.CLIENT))
                .bounds(panelX + 8, tabY, tabW, 18).build());
        commonTabBtn = addRenderableWidget(Button.builder(
                Component.translatable("smartbuilder.configuration.section.smartbuilder.common.toml"),
                b -> switchTab(Tab.COMMON))
                .bounds(panelX + 12 + tabW, tabY, panelW - 20 - tabW, 18).build());
        clientTabBtn.active = activeTab != Tab.CLIENT;
        commonTabBtn.active = activeTab != Tab.COMMON;

        listTop = tabY + 24;
        if (activeTab == Tab.CLIENT) {
            // Featured AI Provider / Model Settings entry button
            addRenderableWidget(Button.builder(
                    Component.translatable("screen.smartbuilder.ai_config.title").append(" · ")
                            .append(Component.translatable("screen.smartbuilder.ai_config.open")),
                    b -> minecraft.setScreen(new AiProviderConfigScreen(this)))
                    .bounds(panelX + 8, listTop, panelW - 16, 20).build());
            listTop += 26;
        }
        listBottom = panelY + panelH - 34;

        List<Row> rows = activeRows();
        int visible = Math.max(1, (listBottom - listTop) / ROW_H);
        int maxScroll = Math.max(0, rows.size() - visible);
        scrollOffset = Mth.clamp(scrollOffset, 0, maxScroll);

        int controlW = 92;
        int controlX = panelX + panelW - 14 - controlW;

        for (Row row : rows) {
            if (row instanceof IntRow ir) ir.box = null;
            else if (row instanceof DoubleRow dr) dr.box = null;
            else if (row instanceof BoolRow br) br.toggle = null;
        }

        for (int i = 0; i < visible && scrollOffset + i < rows.size(); i++) {
            Row row = rows.get(scrollOffset + i);
            int y = listTop + i * ROW_H;
            if (row instanceof IntRow ir) {
                EditBox box = addRenderableWidget(new EditBox(font, controlX, y + 1, controlW, 17, ir.label()));
                box.setMaxLength(12);
                box.setValue(ir.text);
                box.setResponder(v -> {
                    ir.text = v;
                    errorMessage = "";
                });
                ir.box = box;
            } else if (row instanceof DoubleRow dr) {
                EditBox box = addRenderableWidget(new EditBox(font, controlX, y + 1, controlW, 17, dr.label()));
                box.setMaxLength(10);
                box.setValue(dr.text);
                box.setResponder(v -> {
                    dr.text = v;
                    errorMessage = "";
                });
                dr.box = box;
            } else if (row instanceof BoolRow br) {
                Button btn = addRenderableWidget(Button.builder(
                        br.value ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF,
                        b -> {
                            br.value = !br.value;
                            br.updateLabel();
                        }).bounds(controlX, y + 1, controlW, 18).build());
                br.toggle = btn;
            }
        }

        // Bottom bar: Save, Reset Tab Defaults, Cancel
        int footY = panelY + panelH - 24;
        int btnW = (panelW - 24) / 3;
        addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.ponder.save_settings"),
                b -> saveAndClose())
                .bounds(panelX + 8, footY, btnW, 18).build());
        addRenderableWidget(Button.builder(
                Component.translatable("screen.smartbuilder.editor_table.btn_reset"),
                b -> resetActiveTab())
                .bounds(panelX + 12 + btnW, footY, btnW, 18).build());
        addRenderableWidget(Button.builder(
                CommonComponents.GUI_CANCEL,
                b -> onClose())
                .bounds(panelX + 16 + btnW * 2, footY, panelW - 24 - btnW * 2, 18).build());
    }

    private void switchTab(Tab tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        scrollOffset = 0;
        errorMessage = "";
        init();
    }

    private void resetActiveTab() {
        for (Row row : activeRows()) {
            row.resetToDefault();
        }
        errorMessage = "";
    }

    private void saveAndClose() {
        for (Row row : clientRows) {
            String err = row.validate();
            if (err != null) {
                activeTab = Tab.CLIENT;
                errorMessage = "Invalid: " + err;
                init();
                return;
            }
        }
        for (Row row : commonRows) {
            String err = row.validate();
            if (err != null) {
                activeTab = Tab.COMMON;
                errorMessage = "Invalid: " + err;
                init();
                return;
            }
        }
        if (SmartBuilderConfig.CLIENT_SPEC.isLoaded()) {
            for (Row row : clientRows) row.apply();
            SmartBuilderConfig.CLIENT_SPEC.save();
            com.smartbuilder.ai.mcp.LocalMcpServer.syncWithConfig();
        }
        if (SmartBuilderConfig.COMMON_SPEC.isLoaded()) {
            for (Row row : commonRows) row.apply();
            SmartBuilderConfig.COMMON_SPEC.save();
        }
        onClose();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollY) {
        if (scrollY != 0 && mouseX >= panelX && mouseX <= panelX + panelW && mouseY >= listTop && mouseY <= listBottom) {
            int visible = Math.max(1, (listBottom - listTop) / ROW_H);
            int maxScroll = Math.max(0, activeRows().size() - visible);
            if (maxScroll > 0) {
                int next = Mth.clamp(scrollOffset - (scrollY > 0 ? 1 : -1), 0, maxScroll);
                if (next != scrollOffset) {
                    scrollOffset = next;
                    init();
                }
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollY);
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics);

        graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, 0xEE18202C);
        graphics.renderOutline(panelX, panelY, panelW, panelH, 0xFF4F6B8E);

        graphics.drawCenteredString(font, title, panelX + panelW / 2, panelY + 8, 0xFFF2D08B);

        // List container
        graphics.fill(panelX + 6, listTop - 2, panelX + panelW - 6, listBottom + 2, 0xAA111620);
        graphics.renderOutline(panelX + 6, listTop - 2, panelW - 12, Math.max(10, listBottom - listTop + 4), 0xFF2D3B4E);

        List<Row> rows = activeRows();
        int visible = Math.max(1, (listBottom - listTop) / ROW_H);
        int labelMaxW = panelW - 126;
        for (int i = 0; i < visible && scrollOffset + i < rows.size(); i++) {
            Row row = rows.get(scrollOffset + i);
            int y = listTop + i * ROW_H;
            if (i % 2 == 0) {
                graphics.fill(panelX + 8, y, panelX + panelW - 10, y + ROW_H - 1, 0x44222D3D);
            }
            graphics.drawString(font, font.plainSubstrByWidth(row.label().getString(), labelMaxW),
                    panelX + 12, y + 6, 0xFFE2ECF8, false);
        }

        // Scrollbar if needed
        int maxScroll = Math.max(0, rows.size() - visible);
        if (maxScroll > 0) {
            int trackX = panelX + panelW - 9;
            int trackH = Math.max(10, listBottom - listTop);
            int thumbH = Math.max(12, trackH * visible / rows.size());
            int thumbY = listTop + (int) ((trackH - thumbH) * (scrollOffset / (double) maxScroll));
            graphics.fill(trackX, listTop, trackX + 2, listBottom, 0xFF222B38);
            graphics.fill(trackX, thumbY, trackX + 2, thumbY + thumbH, 0xFF7FA6CF);
        }

        if (!errorMessage.isEmpty()) {
            graphics.drawString(font, font.plainSubstrByWidth(errorMessage, panelW - 16),
                    panelX + 8, listBottom + 3, 0xFFFF7777, false);
        }

        super.render(graphics, mouseX, mouseY, partialTick);
    }
}
