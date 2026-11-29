package com.smartbuilder.client;

import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.VoxelScriptEngine;
import com.smartbuilder.ai.WorldContextExtractor;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persists the active 3D Ponder preview & AI conversation across screen closes/reopens
 * so reopening the Builder Wand lets the player continue iterating seamlessly.
 */
public class PonderSessionState {

    private static @Nullable PonderSessionState activeSession;

    public final SelectionBox outerBox;
    public final SelectionBox innerBox;
    public final WorldContextExtractor.ExtractedContext extractedContext;
    public final OpenAiArchitectClient aiClient;

    public final List<Component> chatLog = new ArrayList<>();
    public String currentTitle = "AI Architecture";

    @Nullable
    public VoxelScriptEngine.ScriptResult currentShape = null;
    public Map<String, BlueprintDslCompiler.PaletteEntry> currentPalette = new LinkedHashMap<>();

    public boolean whiteboxMode = true;
    public ModpackBlockMatcher.Scope paletteScope = ModpackBlockMatcher.Scope.ALL_MODS;

    // Persisted camera state
    public float camYaw = 45.0f;
    public float camPitch = 28.0f;
    public float camZoom = 1.0f;
    public float panX = 0.0f;
    public float panY = 0.0f;
    public boolean showOuterContext = true;
    public boolean diffOnlyMode = false;
    public int layerSliceMaxY;

    private PonderSessionState(SelectionBox outerBox, SelectionBox innerBox, @Nullable Level level) {
        this.outerBox = outerBox;
        this.innerBox = innerBox;
        this.layerSliceMaxY = outerBox.max().getY();
        if (level != null) {
            this.extractedContext = WorldContextExtractor.extract(level, outerBox, innerBox);
        } else {
            this.extractedContext = new WorldContextExtractor.ExtractedContext("{}", 0, 0, 0, false);
        }
        this.aiClient = new OpenAiArchitectClient(innerBox, extractedContext.jsonSummary());
        addWelcomeMessages();
    }

    public static PonderSessionState getOrCreate(SelectionBox outerBox, SelectionBox innerBox, @Nullable Level level) {
        if (activeSession != null
                && activeSession.outerBox.equals(outerBox)
                && activeSession.innerBox.equals(innerBox)) {
            return activeSession;
        }
        activeSession = new PonderSessionState(outerBox, innerBox, level);
        return activeSession;
    }

    public void clearAll() {
        currentShape = null;
        currentPalette.clear();
        currentTitle = "AI Architecture";
        whiteboxMode = true;
        chatLog.clear();
        aiClient.resetHistory();
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.cleared").withStyle(ChatFormatting.YELLOW));
        addWelcomeMessages();
    }

    private void addWelcomeMessages() {
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome",
                outerBox.sizeX(), outerBox.sizeY(), outerBox.sizeZ(),
                innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ()).withStyle(ChatFormatting.AQUA));
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome_hint").withStyle(ChatFormatting.GRAY));
    }
}
