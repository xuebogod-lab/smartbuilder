package com.smartbuilder.client;

import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.SmartBuilderDebugLog;
import com.smartbuilder.ai.VoxelScriptEngine;
import com.smartbuilder.ai.WorldContextExtractor;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persists the active 3D Ponder preview, AI conversation, and undo history across screen closes/reopens.
 */
public class PonderSessionState {

    public record UndoSnapshot(
            String title,
            @Nullable VoxelScriptEngine.ScriptResult shape,
            Map<String, BlueprintDslCompiler.PaletteEntry> palette,
            boolean whiteboxMode,
            int aiHistorySize
    ) {}

    private static @Nullable PonderSessionState activeSession;

    public final SelectionBox outerBox;
    public final SelectionBox innerBox;
    public final WorldContextExtractor.ExtractedContext extractedContext;
    public final OpenAiArchitectClient aiClient;

    public final List<Component> chatLog = new ArrayList<>();
    public final Deque<UndoSnapshot> undoStack = new ArrayDeque<>();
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
        SmartBuilderDebugLog.logInfo("New Ponder session started. Outer="
                + outerBox.sizeX() + "x" + outerBox.sizeY() + "x" + outerBox.sizeZ()
                + ", Inner=" + innerBox.sizeX() + "x" + innerBox.sizeY() + "x" + innerBox.sizeZ());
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

    public void pushUndoSnapshot() {
        if (undoStack.size() >= 20) {
            undoStack.removeLast();
        }
        undoStack.push(new UndoSnapshot(
                currentTitle,
                currentShape,
                new LinkedHashMap<>(currentPalette),
                whiteboxMode,
                aiClient.getHistorySize()
        ));
    }

    public boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public boolean undo() {
        if (undoStack.isEmpty()) {
            return false;
        }
        UndoSnapshot snap = undoStack.pop();
        this.currentTitle = snap.title();
        this.currentShape = snap.shape();
        this.currentPalette = new LinkedHashMap<>(snap.palette());
        this.whiteboxMode = snap.whiteboxMode();
        this.aiClient.rollbackHistoryTo(snap.aiHistorySize());
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.undone").withStyle(ChatFormatting.YELLOW));
        SmartBuilderDebugLog.logInfo("Undo performed. Remaining undo steps: " + undoStack.size());
        return true;
    }

    public void clearAll() {
        pushUndoSnapshot();
        currentShape = null;
        currentPalette.clear();
        currentTitle = "AI Architecture";
        whiteboxMode = true;
        chatLog.clear();
        aiClient.resetHistory();
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.cleared").withStyle(ChatFormatting.YELLOW));
        addWelcomeMessages();
        SmartBuilderDebugLog.logInfo("Session cleared by user.");
    }

    private void addWelcomeMessages() {
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome",
                outerBox.sizeX(), outerBox.sizeY(), outerBox.sizeZ(),
                innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ()).withStyle(ChatFormatting.AQUA));
        chatLog.add(Component.translatable("screen.smartbuilder.ponder.welcome_hint").withStyle(ChatFormatting.GRAY));
        chatLog.add(Component.literal("调试日志: " + SmartBuilderDebugLog.getLogFilePath().toString())
                .withStyle(ChatFormatting.DARK_GRAY));
    }
}
