package com.smartbuilder.client;

import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.OpenAiArchitectClient.ProviderCatalog;
import com.smartbuilder.ai.OpenAiArchitectClient.ProviderModelInfo;
import com.smartbuilder.config.SmartBuilderConfig;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.ConfigurationScreen.ConfigurationSectionScreen;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

public final class AiProviderConfigScreen extends Screen {
    private static final String PREFIX = "screen.smartbuilder.ai_config.";
    private static final String PONDER = "screen.smartbuilder.ponder.";

    private final Screen parent;
    private String endpoint = SmartBuilderConfig.CLIENT_SPEC.isLoaded() ? SmartBuilderConfig.CLIENT.apiEndpoint.get() : "https://api.openai.com/v1/chat/completions";
    private String apiKey = SmartBuilderConfig.CLIENT_SPEC.isLoaded() ? SmartBuilderConfig.CLIENT.apiKey.get() : "";
    private String model = SmartBuilderConfig.CLIENT_SPEC.isLoaded() ? SmartBuilderConfig.CLIENT.modelName.get() : "gpt-4o-mini";
    private String effort = SmartBuilderConfig.CLIENT_SPEC.isLoaded() ? SmartBuilderConfig.CLIENT.reasoningEffort.get() : "";
    private ProviderCatalog catalog;
    private long requestId;
    private boolean fetching;
    private Component status = Component.empty();
    private int statusColor;
    private int left;
    private int top;
    private int panelWidth;
    private EditBox endpointInput;
    private EditBox keyInput;
    private EditBox modelInput;
    private EditBox effortInput;
    private Button fetchButton;
    private Button modelButton;
    private Button effortButton;

    public AiProviderConfigScreen(Screen parent) {
        super(Component.translatable(PREFIX + "title"));
        this.parent = parent;
    }

// @neo
    public static Screen configSection(ConfigurationScreen parent, ModConfig.Type type, ModConfig config, Component title) {
        if (type != ModConfig.Type.CLIENT) return new ConfigurationSectionScreen(parent, type, config, title);
        return new ConfigurationSectionScreen(parent, type, config, title) {
            @Override
            protected Collection<? extends Element> createSyntheticValues() {
                Component label = Component.translatable(PREFIX + "title");
                Button open = Button.builder(Component.translatable(PREFIX + "open"),
                        button -> minecraft.setScreen(new AiProviderConfigScreen(this))).width(Button.DEFAULT_WIDTH).build();
                return List.of(new Element(label, Component.translatable(PREFIX + "tooltip"), open, false));
            }
        };
    }

// @forge
// @end
    @Override
    protected void init() {
        panelWidth = Math.min(374, width - 24);
        left = (width - panelWidth) / 2;
        top = Math.max(28, (height - 200) / 2);
        int pickWidth = 66;
        int inputWidth = panelWidth - pickWidth - 4;
        int pickX = left + inputWidth + 4;

        endpointInput = input("apiEndpoint", endpoint, 0, panelWidth, 2048, value -> {
            boolean changed = !OpenAiArchitectClient.normalizeModelsEndpoint(endpoint)
                    .equals(OpenAiArchitectClient.normalizeModelsEndpoint(value));
            endpoint = value;
            if (changed) invalidateCatalog();
        });
        keyInput = input("apiKey", apiKey, 32, panelWidth, 4096, value -> {
            boolean changed = !apiKey.trim().equals(value.trim());
            apiKey = value;
            if (changed) invalidateCatalog();
        });
        keyInput.setFormatter((text, offset) -> Component.literal("*".repeat(text.length())).getVisualOrderText());

        fetchButton = addRenderableWidget(Button.builder(Component.translatable(PONDER + "fetch_models"),
                button -> fetchModels()).bounds(left, top + 62, panelWidth, 20).build());
        modelInput = input("modelName", model, 110, inputWidth, 512, value -> {
            model = value;
            updateButtons();
        });
        modelButton = addRenderableWidget(Button.builder(Component.translatable(PREFIX + "pick"),
                button -> showModelPicker()).bounds(pickX, top + 110, pickWidth, 18).build());
        effortInput = input("reasoningEffort", effort, 142, inputWidth, 128, value -> effort = value);
        effortInput.setHint(Component.translatable(PREFIX + "default_effort"));
        effortButton = addRenderableWidget(Button.builder(Component.translatable(PREFIX + "pick"),
                button -> showEffortPicker()).bounds(pickX, top + 142, pickWidth, 18).build());

        int buttonWidth = (panelWidth - 4) / 2;
        addRenderableWidget(Button.builder(Component.translatable(PONDER + "save_settings"), button -> save())
                .bounds(left, top + 173, buttonWidth, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, button -> onClose())
                .bounds(left + buttonWidth + 4, top + 173, panelWidth - buttonWidth - 4, 20).build());
        updateButtons();
    }

    private EditBox input(String key, String value, int yOffset, int fieldWidth, int maxLength, Consumer<String> onEdit) {
        EditBox field = addRenderableWidget(new EditBox(font, left, top + yOffset, fieldWidth, 18,
                Component.translatable("smartbuilder.configuration." + key)));
        field.setMaxLength(Math.max(maxLength, value.length()));
        field.setValue(value);
        field.setResponder(onEdit);
        return field;
    }

    private void invalidateCatalog() {
        ++requestId;
        fetching = false;
        catalog = null;
        status = Component.empty();
        updateButtons();
    }

    private void fetchModels() {
        if (endpoint.isBlank()) {
            showStatus(Component.translatable(PONDER + "models_empty_endpoint"), 0xFFFF7777);
            return;
        }
        long request = ++requestId;
        String submittedKey = apiKey.trim();
        fetching = true;
        showStatus(Component.translatable(PONDER + "fetching_models"), 0xFFFFD773);
        var client = minecraft;
        OpenAiArchitectClient.fetchProviderModels(endpoint, submittedKey).whenComplete((result, error) ->
                client.execute(() -> {
                    if (request != requestId) return;
                    fetching = false;
                    if (error != null) {
                        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
                        String detail = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                        if (!submittedKey.isEmpty()) detail = detail.replace(submittedKey, "***");
                        showStatus(Component.translatable(PONDER + "models_fetch_failed", detail.replaceAll("\\s+", " ")), 0xFFFF7777);
                    } else {
                        catalog = result;
                        if (result.models().isEmpty()) {
                            showStatus(Component.translatable(PONDER + "models_none_found"), 0xFFFFD773);
                        } else {
                            showStatus(Component.translatable(PREFIX + "models_loaded", result.models().size()), 0xFF7CE8A4);
                        }
                    }
                }));
    }

    private void showStatus(Component message, int color) {
        status = message;
        statusColor = color;
        updateButtons();
    }

    private void updateButtons() {
        fetchButton.active = !fetching;
        fetchButton.setMessage(Component.translatable(PONDER + (fetching ? "fetching_models" : "fetch_models")));
        modelButton.active = catalog != null && !catalog.models().isEmpty();
        ProviderModelInfo info = catalog == null ? null : catalog.findModel(model);
        effortButton.setTooltip(Tooltip.create(info != null && !info.reasoningEfforts().isEmpty()
                ? Component.translatable(PONDER + "reasoning_provider_opts", String.join(", ", info.reasoningEfforts()))
                : Component.translatable(PREFIX + "effort_fallback")));
    }

    private void showModelPicker() {
        if (catalog == null) return;
        List<Choice> choices = catalog.models().stream().map(info -> new Choice(info.id(), Component.literal(info.id()))).toList();
        minecraft.setScreen(new Picker(this, Component.translatable(PREFIX + "pick_model"), choices, model, true, selected -> {
            model = selected;
            ProviderModelInfo info = catalog == null ? null : catalog.findModel(selected);
            if (info != null && !info.reasoningEfforts().isEmpty() && !effort.isBlank()
                    && !info.reasoningEfforts().contains(effort.trim())) {
                effort = "";
            }
        }));
    }

    private void showEffortPicker() {
        List<String> options = OpenAiArchitectClient.getReasoningOptionsForModel(catalog, model);
        List<Choice> choices = new ArrayList<>(options.size());
        for (String option : options) {
            Component label = option.isEmpty() ? Component.translatable(PREFIX + "default_effort") : Component.literal(option);
            choices.add(new Choice(option, label));
        }
        minecraft.setScreen(new Picker(this, Component.translatable(PREFIX + "pick_effort"), choices, effort, false,
                selected -> effort = selected));
    }

    private void save() {
        var config = SmartBuilderConfig.CLIENT;
        config.apiEndpoint.set(endpoint.trim());
        config.apiKey.set(apiKey.trim());
        config.modelName.set(model.trim());
        config.reasoningEffort.set(effort.trim());
        if (SmartBuilderConfig.CLIENT_SPEC.isLoaded()) {
            SmartBuilderConfig.CLIENT_SPEC.save();
        }
        onClose();
    }

    @Override
    public void onClose() {
        ++requestId;
        minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
// @neo
// @forge
//|        renderBackground(graphics);
// @end
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(font, title, width / 2, top - 25, 0xFFFFFFFF);
        for (EditBox input : List.of(endpointInput, keyInput, modelInput, effortInput)) {
            graphics.drawString(font, input.getMessage(), left, input.getY() - 11, 0xFFFFFFFF);
        }
        if (!status.getString().isEmpty()) {
            graphics.drawString(font, font.plainSubstrByWidth(status.getString(), panelWidth), left, top + 85, statusColor);
            if (mouseX >= left && mouseX < left + panelWidth && mouseY >= top + 84 && mouseY < top + 96
                    && font.width(status) > panelWidth) {
                graphics.renderTooltip(font, status, mouseX, mouseY);
            }
        }
    }

    private record Choice(String value, Component label) {}

    private static final class Picker extends Screen {
        private final Screen parent;
        private final List<Choice> choices;
        private final boolean searchable;
        private final Consumer<String> onPick;
        private String selected;
        private String filter = "";
        private ChoiceList list;
        private Button select;

        Picker(Screen parent, Component title, List<Choice> choices, String selected, boolean searchable, Consumer<String> onPick) {
            super(title);
            this.parent = parent;
            this.choices = choices;
            this.selected = selected;
            this.searchable = searchable;
            this.onPick = onPick;
        }

        @Override
        protected void init() {
            int rowWidth = Math.min(370, width - 40);
            int listTop = searchable ? 52 : 32;
            list = addRenderableWidget(new ChoiceList(rowWidth, listTop));
            select = addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> {
                ChoiceList.Row row = list.getSelected();
                if (row != null) {
                    onPick.accept(row.choice.value());
                    onClose();
                }
            }).bounds(width / 2 - 106, height - 26, 102, 20).build());
            addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, button -> onClose())
                    .bounds(width / 2 + 4, height - 26, 102, 20).build());
            list.rebuild();
            if (searchable) {
                Component searchLabel = Component.translatable(PREFIX + "search");
                EditBox search = addRenderableWidget(new EditBox(font, (width - rowWidth) / 2, 27, rowWidth, 18, searchLabel));
                search.setMaxLength(512);
                search.setValue(filter);
                search.setHint(searchLabel);
                search.setResponder(value -> {
                    filter = value;
                    list.rebuild();
                });
                setInitialFocus(search);
            }
        }

        @Override
        public void onClose() {
            minecraft.setScreen(parent);
        }

        @Override
        public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
// @neo
// @forge
//|            renderBackground(graphics);
// @end
            super.render(graphics, mouseX, mouseY, partialTick);
            graphics.drawCenteredString(font, title, width / 2, 12, 0xFFFFFFFF);
            if (list.children().isEmpty()) {
                graphics.drawCenteredString(font, Component.translatable(PREFIX + "no_matches"),
                        width / 2, (height + list.topEdge() - 32) / 2, 0xFFCCCCCC);
            }
        }

        private final class ChoiceList extends ObjectSelectionList<ChoiceList.Row> {
            private final int rowWidth;

            int topEdge() {
// @neo
                return getY();
// @forge
//|                return y0;
// @end
            }

            ChoiceList(int rowWidth, int top) {
// @neo
                super(Picker.this.minecraft, Picker.this.width, Picker.this.height - top - 32, top, 20);
// @forge
//|                super(Picker.this.minecraft, Picker.this.width, Picker.this.height, top, Picker.this.height - 32, 20);
// @end
                this.rowWidth = rowWidth;
            }

            void rebuild() {
                clearEntries();
                setScrollAmount(0);
                String query = filter.trim().toLowerCase(Locale.ROOT);
                Row matching = null;
                for (Choice choice : choices) {
                    if (!choice.value().toLowerCase(Locale.ROOT).contains(query)) continue;
                    Row row = new Row(choice);
                    addEntry(row);
                    if (choice.value().equals(selected)) matching = row;
                }
                if (matching != null) {
                    setSelected(matching);
                    centerScrollOn(matching);
                }
                select.active = getSelected() != null;
            }

            @Override
            public int getRowWidth() {
                return rowWidth;
            }

            @Override
            public void setSelected(Row row) {
                super.setSelected(row);
                if (row != null) selected = row.choice.value();
                select.active = row != null;
            }

            private final class Row extends ObjectSelectionList.Entry<Row> {
                private final Choice choice;

                Row(Choice choice) {
                    this.choice = choice;
                }

                @Override
                public Component getNarration() {
                    return choice.label();
                }

                @Override
                public void render(GuiGraphics graphics, int index, int top, int left, int width, int height,
                                   int mouseX, int mouseY, boolean hovered, float partialTick) {
                    graphics.drawString(font, font.plainSubstrByWidth(choice.label().getString(), width - 12), left + 6,
                            top + (height - font.lineHeight) / 2, 0xFFFFFFFF);
                }
            }
        }
    }
}
