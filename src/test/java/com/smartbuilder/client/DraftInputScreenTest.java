package com.smartbuilder.client;

import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DraftInputScreenTest {
    private static final class Form extends DraftInputScreen {
        EditBox prompt, range;
        Form() { super(Component.empty()); }
        @Override protected void setInitialFocus() {} // No active game window in this test.
        @Override protected void init() {
            prompt = inputBox(prompt, 4, height - 20, width - 8, 16, Component.empty(), Integer.MAX_VALUE, "");
            range = inputBox(range, width / 2, 20, 60, 16, Component.empty(), 4, "32");
        }
    }

    @Test void resizingKeepsLongDraftSelectionFocusAndEmptyField() {
        Form form = new Form();
        form.resize(null, 720, 440);
        String text = "\u5efa\u7b51".repeat(350);
        form.prompt.setValue(text);
        form.prompt.setCursorPosition(13);
        form.prompt.setHighlightPos(5);
        form.setFocused(form.prompt);
        form.range.setValue("");
        for (int size : new int[]{360, 920, 450}) {
            form.resize(null, size, 300);
            assertEquals(2, form.children().size());
            assertEquals(size - 8, form.prompt.getWidth());
            assertEquals(size / 2, form.range.getX());
            assertEquals(text, form.prompt.getValue());
            assertEquals(13, form.prompt.getCursorPosition());
            assertEquals(text.substring(5, 13), form.prompt.getHighlighted());
            assertSame(form.prompt, form.getFocused());
            assertTrue(form.prompt.isFocused());
            assertEquals("", form.range.getValue());
        }
        form.prompt.setValue("");
        form.range.setValue("007");
        form.setFocused(form.range);
        form.resize(null, 600, 400);
        assertEquals("", form.prompt.getValue());
        assertEquals("007", form.range.getValue());
        assertSame(form.range, form.getFocused());
    }
}
