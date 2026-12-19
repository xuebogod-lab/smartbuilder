package com.smartbuilder.ai.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.smartbuilder.ai.master.MasterArchitectOrchestrator;
import com.smartbuilder.client.PonderSessionState;
import org.jetbrains.annotations.Nullable;

/**
 * Decouples the local MCP protocol/HTTP server from Minecraft's active client session
 * so both live gameplay and headless unit tests can drive the exact same MCP server.
 */
public interface LocalMcpSessionBridge {

    boolean hasActiveSession();

    JsonObject getStatusJson();

    String getGuideText();

    MasterArchitectOrchestrator.ToolStepResult executeTool(JsonObject action);

    static LocalMcpSessionBridge minecraftDefault() {
        return new MinecraftSessionBridge();
    }

    final class MinecraftSessionBridge implements LocalMcpSessionBridge {
        @Override
        public boolean hasActiveSession() {
            PonderSessionState session = PonderSessionState.getActiveSession();
            return session != null && session.hasActiveWorld();
        }

        @Override
        public JsonObject getStatusJson() {
            JsonObject status = new JsonObject();
            PonderSessionState session = PonderSessionState.getActiveSession();
            if (session == null || !session.hasActiveWorld()) {
                status.addProperty("active", false);
                status.addProperty("message",
                        "No active SmartBuilder selection. Right-click with the Master Builder Wand in Minecraft to select a build area.");
                return status;
            }
            status.addProperty("active", true);
            status.addProperty("masterMode", session.masterMode);
            status.addProperty("soloMode", session.soloMode);
            status.addProperty("worldReference", session.worldReference);
            status.addProperty("sizeX", session.innerBox.sizeX());
            status.addProperty("sizeY", session.innerBox.sizeY());
            status.addProperty("sizeZ", session.innerBox.sizeZ());
            status.addProperty("originX", session.innerBox.min().getX());
            status.addProperty("originY", session.innerBox.min().getY());
            status.addProperty("originZ", session.innerBox.min().getZ());
            status.addProperty("title", session.currentTitle);
            String pendingReq = session.pendingLocalAgentRequest();
            status.addProperty("pendingRequest", pendingReq == null ? "" : pendingReq);
            status.addProperty("hasReferenceImage", session.pendingLocalAgentImage() != null);
            int blocks = session.compiledMasterBlocks == null ? 0 : session.compiledMasterBlocks.size();
            status.addProperty("compiledBlocks", blocks);
            try {
                MasterArchitectOrchestrator orch = session.ensureMcpOrchestrator();
                status.addProperty("taskId", orch.taskId());
                status.addProperty("projectId", orch.projectId());
                status.addProperty("sceneVersion", orch.sceneVersion());
                JsonArray steps = new JsonArray();
                for (String s : orch.acceptedSteps()) steps.add(s);
                status.add("acceptedSteps", steps);
            } catch (RuntimeException e) {
                status.addProperty("orchestratorError", e.getMessage() == null ? e.toString() : e.getMessage());
            }
            return status;
        }

        @Override
        public String getGuideText() {
            PonderSessionState session = requireActiveSession();
            MasterArchitectOrchestrator orch = session.ensureMcpOrchestrator();
            return orch.interactiveGuide()
                    + "\n\n=== CURRENT SCENE ===\n" + orch.interactiveSceneSummary()
                    + "\n\n=== SITE TERRAIN SUMMARY (ground Y, not foot Y) ===\n" + orch.interactiveSiteSummary();
        }

        @Override
        public MasterArchitectOrchestrator.ToolStepResult executeTool(JsonObject action) {
            PonderSessionState session = requireActiveSession();
            MasterArchitectOrchestrator orch = session.ensureMcpOrchestrator();
            MasterArchitectOrchestrator.ToolStepResult result = orch.executeInteractiveAction(action);
            if (result.finished()) {
                session.onMcpBuildFinished(result);
            }
            return result;
        }

        private static PonderSessionState requireActiveSession() {
            PonderSessionState session = PonderSessionState.getActiveSession();
            if (session == null || !session.hasActiveWorld()) {
                throw new IllegalStateException(
                        "No active SmartBuilder selection. Right-click with the Master Builder Wand in Minecraft to select a build area.");
            }
            return session;
        }
    }

    static MasterArchitectOrchestrator.ToolStepResult fromOrchestrator(
            MasterArchitectOrchestrator orch, JsonObject action, @Nullable Runnable onFinish) {
        MasterArchitectOrchestrator.ToolStepResult result = orch.executeInteractiveAction(action);
        if (result.finished() && onFinish != null) {
            onFinish.run();
        }
        return result;
    }
}
