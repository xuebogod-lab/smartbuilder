package com.smartbuilder.ai;

import com.smartbuilder.data.SelectionBox;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Placeholder hook between Master Builder Wand AI requests and Ponder 3D rendering.
 * The previous small built-in Rhino agent has been intentionally removed and left empty here
 * so a new agent architecture can be plugged in cleanly later.
 */
public final class MasterArchitectAgent {

    private MasterArchitectAgent() {}

    public static String buildMasterSystemPrompt(SelectionBox innerBox, boolean soloMode, String worldContextJson) {
        // TODO: plug in next-generation Master Agent system prompt here
        return "";
    }

    public static String buildMasterFollowUpSystemPrompt(String conversationId, SelectionBox innerBox) {
        // TODO: plug in next-generation Master Agent follow-up prompt here
        return "";
    }

    /**
     * Entry point invoked when the player sends a build/edit request inside Master Mode.
     * Currently left empty (stub) between request submission and Ponder rendering.
     */
    public static CompletableFuture<OpenAiArchitectClient.ShapePlan> runAgentLoop(
            OpenAiArchitectClient client,
            List<OpenAiArchitectClient.ChatMessage> baseMessages,
            String userText,
            @Nullable String screenshotBase64,
            SelectionBox innerBox,
            @Nullable Level level,
            @Nullable Consumer<String> progressCallback
    ) {
        // TODO: implement the new Master Mode request -> Ponder voxel generation pipeline here
        if (progressCallback != null) {
            progressCallback.accept("[大师模式] 请求至 Ponder 渲染的 Agent 模块当前已留空，等待接入新方案。");
        }
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException("大师模式 Agent 逻辑当前已留空（待接入新方案）")
        );
    }
}
