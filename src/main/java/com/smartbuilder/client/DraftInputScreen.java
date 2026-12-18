package com.smartbuilder.client;

import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Keep live edits on the same screen when Minecraft rebuilds its widget list. */
abstract class DraftInputScreen extends Screen {
    protected DraftInputScreen(Component title) {
        super(title);
    }

    @Override
    protected void rebuildWidgets() {
        var previous = getFocused();
        super.rebuildWidgets();
        if (previous instanceof EditBox box && box.visible && box.active && children().contains(box)) {
            setFocused(box);
        }
    }

    protected EditBox inputBox(EditBox previous, int x, int y, int width, int height,
                               Component label, int maxLength, String initialValue) {
        if (previous == null) {
            EditBox field = new EditBox(font, x, y, width, height, label);
            field.setMaxLength(maxLength);
            field.setValue(initialValue);
            return addRenderableWidget(field);
        }
        // Reuse the original widget, including blank drafts and either selection direction.
        previous.setX(x);
        previous.setY(y);
        previous.setWidth(width);
        if (previous.getHighlighted().isEmpty()) {
            // Recalculate horizontal scrolling for long text in the narrower field on both loaders.
            previous.setHighlightPos(previous.getCursorPosition());
        }
        return addRenderableWidget(previous);
    }
}
