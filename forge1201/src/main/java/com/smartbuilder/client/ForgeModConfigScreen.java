package com.smartbuilder.client;

import com.smartbuilder.config.SmartBuilderConfig;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraftforge.common.ForgeConfigSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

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

    private static String fmt(int value) {
        return String.format(Locale.ROOT, "%,d", value);
    }

    private static long cubeSide(int volume) {
        return Math.round(Math.cbrt(volume));
    }

    private sealed interface Row permits IntRow, DoubleRow, BoolRow {
        String key();
        Component label();
        void resetToDefault();
        String validate();
        default boolean isInvalid() { return validate() != null; }
        default String rangeHint() { return ""; }
        default List<Component> tooltipLines() { return List.of(); }
        void apply();
    }

    private static final class IntRow implements Row {
        final String key;
        final ForgeConfigSpec.IntValue config;
        final int min;
        final int max;
        final int defaultValue;
        final boolean isVolume;
        String text;
        EditBox box;
        boolean crossFieldInvalid = false;

        IntRow(String key, ForgeConfigSpec.IntValue config, ForgeConfigSpec spec, int min, int max, int defaultValue) {
            this(key, config, spec, min, max, defaultValue, false);
        }

        IntRow(String key, ForgeConfigSpec.IntValue config, ForgeConfigSpec spec, int min, int max, int defaultValue, boolean isVolume) {
            this.key = key;
            this.config = config;
            this.min = min;
            this.max = max;
            this.defaultValue = defaultValue;
            this.isVolume = isVolume;
            this.text = Integer.toString(spec.isLoaded() ? config.get() : defaultValue);
        }

        @Override public String key() { return key; }
        @Override public Component label() { return Component.translatable("smartbuilder.configuration." + key); }
        @Override public void resetToDefault() {
            text = Integer.toString(defaultValue);
            if (box != null) box.setValue(text);
        }

        Integer parsedValueOrNull() {
            try {
                int v = Integer.parseInt(text.trim());
                return (v >= min && v <= max) ? v : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }

        @Override
        public String rangeHint() {
            if (isVolume) {
                return "≤" + fmt(max);
            }
            return fmt(min) + ".." + fmt(max);
        }

        @Override
        public List<Component> tooltipLines() {
            List<Component> lines = new ArrayList<>();
            lines.add(label().copy().withStyle(s -> s.withColor(0xFFF2D08B)));
            String tipKey = "smartbuilder.configuration." + key + ".tooltip";
            if (I18n.exists(tipKey)) {
                lines.add(Component.translatable(tipKey).withStyle(s -> s.withColor(0xFFD8E4F2)));
            }
            if (isVolume) {
                lines.add(Component.translatable("screen.smartbuilder.config.tooltip_range_cube",
                        fmt(min), fmt(max), Long.toString(cubeSide(max))).withStyle(s -> s.withColor(0xFF8FB4DC)));
            } else {
                lines.add(Component.translatable("screen.smartbuilder.config.tooltip_range",
                        fmt(min), fmt(max)).withStyle(s -> s.withColor(0xFF8FB4DC)));
            }
            return lines;
        }

        @Override
        public String validate() {
            if (parsedValueOrNull() == null) {
                if (isVolume) {
                    return Component.translatable("screen.smartbuilder.config.invalid_range_cube",
                            label().getString(), fmt(min), fmt(max), Long.toString(cubeSide(max))).getString();
                }
                return Component.translatable("screen.smartbuilder.config.invalid_range",
                        label().getString(), fmt(min), fmt(max)).getString();
            }
            return null;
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
        public String rangeHint() {
            return String.format(Locale.ROOT, "%.2f..%.2f", min, max);
        }

        @Override
        public List<Component> tooltipLines() {
            List<Component> lines = new ArrayList<>();
            lines.add(label().copy().withStyle(s -> s.withColor(0xFFF2D08B)));
            String tipKey = "smartbuilder.configuration." + key + ".tooltip";
            if (I18n.exists(tipKey)) {
                lines.add(Component.translatable(tipKey).withStyle(s -> s.withColor(0xFFD8E4F2)));
            }
            lines.add(Component.translatable("screen.smartbuilder.config.tooltip_range",
                    String.format(Locale.ROOT, "%.2f", min),
                    String.format(Locale.ROOT, "%.2f", max)).withStyle(s -> s.withColor(0xFF8FB4DC)));
            return lines;
        }

        @Override
        public String validate() {
            try {
                double v = Double.parseDouble(text.trim());
                if (Double.isNaN(v) || v < min || v > max) {
                    return Component.translatable("screen.smartbuilder.config.invalid_range",
                            label().getString(),
                            String.format(Locale.ROOT, "%.2f", min),
                            String.format(Locale.ROOT, "%.2f", max)).getString();
                }
                return null;
            } catch (NumberFormatException e) {
                return Component.translatable("screen.smartbuilder.config.invalid_range",
                        label().getString(),
                        String.format(Locale.ROOT, "%.2f", min),
                        String.format(Locale.ROOT, "%.2f", max)).getString();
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
    private String statusMessage = "";
    private int statusColor = 0xFF9FB8D4;
    private boolean hasBlockingError = false;
    private int controlX, controlW;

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
        commonRows.add(new IntRow("maxOuterVolume", g.maxOuterVolume, gs,
                SmartBuilderConfig.MAX_OUTER_VOLUME_MIN, SmartBuilderConfig.MAX_OUTER_VOLUME_LIMIT, 262144, true));
        commonRows.add(new IntRow("maxInnerVolume", g.maxInnerVolume, gs,
                SmartBuilderConfig.MAX_INNER_VOLUME_MIN, SmartBuilderConfig.MAX_INNER_VOLUME_LIMIT, 65536, true));
        commonRows.add(new IntRow("masterMachineMaxFaceRange", g.masterMachineMaxFaceRange, gs,
                SmartBuilderConfig.MASTER_MAX_FACE_RANGE_MIN, SmartBuilderConfig.MASTER_MAX_FACE_RANGE_LIMIT, 128, false));
        commonRows.add(new IntRow("masterMaxOuterVolume", g.masterMaxOuterVolume, gs,
                SmartBuilderConfig.MASTER_MAX_OUTER_VOLUME_MIN, SmartBuilderConfig.MASTER_MAX_OUTER_VOLUME_LIMIT, 1048576, true));
        commonRows.add(new IntRow("masterMaxInnerVolume", g.masterMaxInnerVolume, gs,
                SmartBuilderConfig.MASTER_MAX_INNER_VOLUME_MIN, SmartBuilderConfig.MASTER_MAX_INNER_VOLUME_LIMIT, 524288, true));
        commonRows.add(new IntRow("cannonTicksPerBlock", g.cannonTicksPerBlock, gs, 1, 40, 4, false));
        commonRows.add(new IntRow("creativeCannonBlocksPerTick", g.creativeCannonBlocksPerTick, gs, 1, 500, 50, false));
    }

    private List<Row> activeRows() {
        return activeTab == Tab.CLIENT ? clientRows : commonRows;
    }

    @Override
    protected void init() {
        clearWidgets();
        panelW = Math.min(460, this.width - 20);
        panelH = Math.max(204, this.height - 20);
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
        listBottom = panelY + panelH - 40;

        List<Row> rows = activeRows();
        int visible = Math.max(1, (listBottom - listTop) / ROW_H);
        int maxScroll = Math.max(0, rows.size() - visible);
        scrollOffset = Mth.clamp(scrollOffset, 0, maxScroll);

        controlW = 96;
        controlX = panelX + panelW - 14 - controlW;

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
                    refreshValidation();
                });
                ir.box = box;
            } else if (row instanceof DoubleRow dr) {
                EditBox box = addRenderableWidget(new EditBox(font, controlX, y + 1, controlW, 17, dr.label()));
                box.setMaxLength(10);
                box.setValue(dr.text);
                box.setResponder(v -> {
                    dr.text = v;
                    refreshValidation();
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
        refreshValidation();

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
        init();
    }

    private void resetActiveTab() {
        for (Row row : activeRows()) {
            row.resetToDefault();
        }
        refreshValidation();
    }

    private IntRow findIntRow(List<Row> rows, String key) {
        for (Row r : rows) {
            if (r instanceof IntRow ir && ir.key.equals(key)) return ir;
        }
        return null;
    }

    private String checkCrossFieldErrors() {
        IntRow stdOuter = findIntRow(commonRows, "maxOuterVolume");
        IntRow stdInner = findIntRow(commonRows, "maxInnerVolume");
        IntRow mstOuter = findIntRow(commonRows, "masterMaxOuterVolume");
        IntRow mstInner = findIntRow(commonRows, "masterMaxInnerVolume");
        if (stdOuter != null) stdOuter.crossFieldInvalid = false;
        if (stdInner != null) stdInner.crossFieldInvalid = false;
        if (mstOuter != null) mstOuter.crossFieldInvalid = false;
        if (mstInner != null) mstInner.crossFieldInvalid = false;

        if (stdOuter != null && stdInner != null) {
            Integer ov = stdOuter.parsedValueOrNull();
            Integer iv = stdInner.parsedValueOrNull();
            if (ov != null && iv != null && iv > ov) {
                stdOuter.crossFieldInvalid = true;
                stdInner.crossFieldInvalid = true;
                return Component.translatable("screen.smartbuilder.config.inner_gt_outer",
                        stdInner.label().getString(), stdOuter.label().getString()).getString();
            }
        }
        if (mstOuter != null && mstInner != null) {
            Integer ov = mstOuter.parsedValueOrNull();
            Integer iv = mstInner.parsedValueOrNull();
            if (ov != null && iv != null && iv > ov) {
                mstOuter.crossFieldInvalid = true;
                mstInner.crossFieldInvalid = true;
                return Component.translatable("screen.smartbuilder.config.inner_gt_outer",
                        mstInner.label().getString(), mstOuter.label().getString()).getString();
            }
        }
        return null;
    }

    private void refreshValidation() {
        String crossErr = checkCrossFieldErrors();
        String firstErr = null;
        for (Row row : activeRows()) {
            String err = row.validate();
            if (err != null) {
                firstErr = err;
                break;
            }
        }
        if (firstErr == null) {
            List<Row> other = activeTab == Tab.CLIENT ? commonRows : clientRows;
            for (Row row : other) {
                String err = row.validate();
                if (err != null) {
                    firstErr = err;
                    break;
                }
            }
        }
        if (firstErr == null) {
            firstErr = crossErr;
        }

        // Update EditBox text colors live
        for (Row row : activeRows()) {
            if (row instanceof IntRow ir && ir.box != null) {
                boolean bad = ir.isInvalid() || ir.crossFieldInvalid;
                ir.box.setTextColor(bad ? 0xFFFF6666 : 0xFFE0E0E0);
            } else if (row instanceof DoubleRow dr && dr.box != null) {
                dr.box.setTextColor(dr.isInvalid() ? 0xFFFF6666 : 0xFFE0E0E0);
            }
        }

        if (firstErr != null) {
            hasBlockingError = true;
            statusColor = 0xFFFF6E6E;
            statusMessage = firstErr;
            return;
        }

        hasBlockingError = false;
        IntRow mstOuter = findIntRow(commonRows, "masterMaxOuterVolume");
        IntRow mstInner = findIntRow(commonRows, "masterMaxInnerVolume");
        Integer mov = mstOuter == null ? null : mstOuter.parsedValueOrNull();
        Integer miv = mstInner == null ? null : mstInner.parsedValueOrNull();
        if ((mov != null && mov > SmartBuilderConfig.HIGH_MEMORY_VOLUME_WARN)
                || (miv != null && miv > SmartBuilderConfig.HIGH_MEMORY_VOLUME_WARN)) {
            statusColor = 0xFFFFC857;
            statusMessage = Component.translatable("screen.smartbuilder.config.high_mem_warn").getString();
            return;
        }
        if (activeTab == Tab.COMMON) {
            statusColor = 0xFF9FB8D4;
            statusMessage = Component.translatable("screen.smartbuilder.config.max_space_summary").getString();
        } else {
            statusColor = 0xFF9FB8D4;
            statusMessage = "";
        }
    }

    private void saveAndClose() {
        for (Row row : clientRows) {
            String err = row.validate();
            if (err != null) {
                activeTab = Tab.CLIENT;
                init();
                hasBlockingError = true;
                statusColor = 0xFFFF6E6E;
                statusMessage = err;
                return;
            }
        }
        for (Row row : commonRows) {
            String err = row.validate();
            if (err != null) {
                activeTab = Tab.COMMON;
                init();
                hasBlockingError = true;
                statusColor = 0xFFFF6E6E;
                statusMessage = err;
                return;
            }
        }
        String crossErr = checkCrossFieldErrors();
        if (crossErr != null) {
            activeTab = Tab.COMMON;
            init();
            hasBlockingError = true;
            statusColor = 0xFFFF6E6E;
            statusMessage = crossErr;
            return;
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
        Row hoveredRow = null;
        for (int i = 0; i < visible && scrollOffset + i < rows.size(); i++) {
            Row row = rows.get(scrollOffset + i);
            int y = listTop + i * ROW_H;
            if (i % 2 == 0) {
                graphics.fill(panelX + 8, y, panelX + panelW - 10, y + ROW_H - 1, 0x44222D3D);
            }
            boolean bad = row.isInvalid() || (row instanceof IntRow ir && ir.crossFieldInvalid);
            String hint = row.rangeHint();
            int hintW = hint.isEmpty() ? 0 : font.width(hint) + 8;
            int labelMaxW = Math.max(60, controlX - (panelX + 12) - hintW - 4);
            graphics.drawString(font, font.plainSubstrByWidth(row.label().getString(), labelMaxW),
                    panelX + 12, y + 6, bad ? 0xFFFF9A9A : 0xFFE2ECF8, false);
            if (!hint.isEmpty()) {
                graphics.drawString(font, hint, controlX - hintW + 2, y + 6,
                        bad ? 0xFFFF7777 : 0xFF7E96B3, false);
            }
            if (bad && ((row instanceof IntRow ir2 && ir2.box != null) || (row instanceof DoubleRow dr2 && dr2.box != null))) {
                graphics.renderOutline(controlX - 1, y, controlW + 2, 19, 0xFFFF5555);
            }
            if (mouseX >= panelX + 8 && mouseX < controlX && mouseY >= y && mouseY < y + ROW_H - 1) {
                hoveredRow = row;
            }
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

        if (!statusMessage.isEmpty()) {
            graphics.drawString(font, font.plainSubstrByWidth(statusMessage, panelW - 16),
                    panelX + 8, listBottom + 5, statusColor, false);
        }

        super.render(graphics, mouseX, mouseY, partialTick);

        if (hoveredRow != null) {
            List<Component> tip = hoveredRow.tooltipLines();
            if (!tip.isEmpty()) {
                graphics.renderTooltip(font, tip, Optional.empty(), mouseX, mouseY);
            }
        }
    }
}
