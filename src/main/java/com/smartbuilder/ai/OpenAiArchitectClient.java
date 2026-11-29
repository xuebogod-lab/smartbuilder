package com.smartbuilder.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class OpenAiArchitectClient {

    public record ChatMessage(String role, String content) {}

    private final List<ChatMessage> history = new ArrayList<>();
    private final SelectionBox innerBox;
    private final String worldContextJson;

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    public OpenAiArchitectClient(SelectionBox innerBox, String worldContextJson) {
        this.innerBox = innerBox;
        this.worldContextJson = worldContextJson;
        this.history.add(new ChatMessage("system", buildSystemPrompt()));
    }

    private String buildSystemPrompt() {
        return """
                You are an expert Minecraft 1.21.1 architect.
                The player selected an OUTER context box (surrounding terrain & existing style) and an INNER build box where your building must fit.
                All coordinates in your response MUST be local to the INNER build box:
                - X in [0, %d]
                - Y in [0, %d]
                - Z in [0, %d]
                
                World Context JSON:
                %s
                
                Respond ONLY with a valid JSON object (no markdown fences, no extra prose outside JSON) using this schema:
                {
                  "title": "Short building name",
                  "summary": "Brief explanation of design/changes in the user's language",
                  "operations": [
                    {"op": "fill", "from": [x1,y1,z1], "to": [x2,y2,z2], "block": "minecraft:cobblestone"},
                    {"op": "hollow_box", "from": [x1,y1,z1], "to": [x2,y2,z2], "block": "minecraft:oak_planks"},
                    {"op": "walls", "from": [x1,y1,z1], "to": [x2,y2,z2], "block": "minecraft:oak_planks"},
                    {"op": "gable_roof", "from": [x1,y1,z1], "to": [x2,y2,z2], "axis": "x", "block": "minecraft:spruce_stairs", "gable_block": "minecraft:oak_planks", "ridge_block": "minecraft:spruce_slab"},
                    {"op": "cylinder", "center": [x,y,z], "radius": 3, "height": 5, "hollow": true, "block": "minecraft:stone_bricks"},
                    {"op": "set", "pos": [x,y,z], "block": "minecraft:oak_door[facing=south,half=lower]"},
                    {"op": "clear", "from": [x1,y1,z1], "to": [x2,y2,z2]}
                  ]
                }
                
                Rules:
                1. Use valid Minecraft 1.21.1 block IDs (e.g., minecraft:oak_planks, minecraft:spruce_stairs, minecraft:stone_bricks, minecraft:glass_pane, minecraft:lantern).
                2. Always return the COMPLETE updated list of operations for the entire building when the user asks for modifications.
                3. Place the foundation at inner_ground_y_local from the World Context JSON so it sits naturally on the terrain.
                4. Add architectural depth: corner pillars, recessed windows, door frames, pitched/gable roofs, and lighting.
                """.formatted(
                innerBox.sizeX() - 1,
                innerBox.sizeY() - 1,
                innerBox.sizeZ() - 1,
                worldContextJson
        );
    }

    public CompletableFuture<BlueprintDslCompiler.CompiledPlan> requestDesign(String userPrompt) {
        String endpoint = SmartBuilderConfig.CLIENT.apiEndpoint.get().trim();
        String apiKey = SmartBuilderConfig.CLIENT.apiKey.get().trim();
        String model = SmartBuilderConfig.CLIENT.modelName.get().trim();
        double temperature = SmartBuilderConfig.CLIENT.temperature.get();
        int timeoutSec = SmartBuilderConfig.CLIENT.requestTimeoutSeconds.get();

        if (endpoint.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("API Endpoint is empty. Configure it in API Settings."));
        }

        List<ChatMessage> snapshot = new ArrayList<>(this.history);
        snapshot.add(new ChatMessage("user", userPrompt));

        JsonObject payload = new JsonObject();
        payload.addProperty("model", model);
        payload.addProperty("temperature", temperature);

        JsonArray messagesArr = new JsonArray();
        for (ChatMessage msg : snapshot) {
            JsonObject m = new JsonObject();
            m.addProperty("role", msg.role());
            m.addProperty("content", msg.content());
            messagesArr.add(m);
        }
        payload.add("messages", messagesArr);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()));

        if (!apiKey.isEmpty()) {
            reqBuilder.header("Authorization", "Bearer " + apiKey);
        }

        HttpRequest request = reqBuilder.build();

        return HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw new RuntimeException("HTTP " + response.statusCode() + ": " + truncate(response.body(), 240));
                    }
                    JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
                    JsonArray choices = body.getAsJsonArray("choices");
                    if (choices == null || choices.isEmpty()) {
                        throw new RuntimeException("AI returned empty choices");
                    }
                    String assistantContent = choices.get(0).getAsJsonObject()
                            .getAsJsonObject("message")
                            .get("content").getAsString();

                    BlueprintDslCompiler.CompiledPlan plan = BlueprintDslCompiler.compileFromAiResponse(assistantContent, innerBox);

                    // Record successful turn in history for iterative refinement
                    synchronized (this.history) {
                        this.history.add(new ChatMessage("user", userPrompt));
                        this.history.add(new ChatMessage("assistant", plan.rawJson()));
                    }
                    return plan;
                });
    }

    public void resetHistory() {
        synchronized (this.history) {
            this.history.clear();
            this.history.add(new ChatMessage("system", buildSystemPrompt()));
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
