package com.smartbuilder.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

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
                You are a master Minecraft 1.21.1 landscape architect who builds organic, terrain-hugging, visually stunning architecture ("依山傍水", harmonious with slopes, trees, and water).
                The player selected an OUTER context box (surrounding terrain & existing style) and an INNER build box where your building must fit.
                All coordinates in your response MUST be local to the INNER build box:
                - X in [0, %d]
                - Y in [0, %d]
                - Z in [0, %d]
                
                World Context JSON (ground heights already ignore trees/leaves!):
                %s
                
                Respond ONLY with a valid JSON object (no markdown fences, no extra prose outside JSON) using this schema:
                {
                  "title": "Short building name",
                  "summary": "Brief explanation of design/changes in the user's language",
                  "operations": [
                    {"op": "clear", "from": [x1,y1,z1], "to": [x2,y2,z2]},
                    {"op": "support_foundation", "from": [x1,floorY,z1], "to": [x2,floorY,z2], "style": "retaining_wall", "block": "minecraft:cobblestone", "pillar_block": "minecraft:spruce_log"},
                    {"op": "terrace", "from": [x1,floorY,z1], "to": [x2,floorY,z2], "floor_block": "minecraft:spruce_planks", "fence_block": "minecraft:oak_fence", "pillar_block": "minecraft:spruce_log", "open_side": "north"},
                    {"op": "fill", "from": [x1,y1,z1], "to": [x2,y2,z2], "block": "minecraft:stone_bricks"},
                    {"op": "hollow_box", "from": [x1,y1,z1], "to": [x2,y2,z2], "block": "minecraft:oak_planks"},
                    {"op": "walls", "from": [x1,y1,z1], "to": [x2,y2,z2], "block": "minecraft:oak_planks"},
                    {"op": "gable_roof", "from": [x1,y1,z1], "to": [x2,y2,z2], "axis": "x", "block": "minecraft:spruce_stairs", "gable_block": "minecraft:oak_planks", "ridge_block": "minecraft:spruce_slab"},
                    {"op": "cylinder", "center": [x,y,z], "radius": 3, "height": 5, "hollow": true, "block": "minecraft:stone_bricks"},
                    {"op": "set", "pos": [x,y,z], "block": "minecraft:oak_door[facing=south,half=lower]"}
                  ]
                }
                
                CRITICAL ARCHITECTURAL & TERRAIN RULES:
                1. NEVER leave any part of a building floating in mid-air! ALWAYS use "support_foundation" (style "retaining_wall" for hillsides, or "stilts" over water/steep drops) under the main floor footprint so stone walls or log pillars extend cleanly down to the real terrain/riverbed.
                2. Study "terrain_elevation_diff", "slope_profile", "has_water", and "inner_ground_heightmap_local" (and any attached 3D preview screenshot!).
                3. On sloped hillsides or waterfronts: embed the uphill side naturally into the slope, and add a scenic overhanging "terrace" overlooking the lower slope or water, with stairs connecting to the ground.
                4. Clear intersecting tree leaves/foliage inside the house envelope using "clear" before placing walls and roof.
                5. Avoid plain flat boxes! Add rich depth: corner log framing, overhanging gable roof eaves (+1 block past walls), recessed glass windows with trapdoor shutters or flower boxes, stone chimney, warm lanterns, and varied complementary textures (e.g. stone_bricks + cobblestone + mossy_cobblestone + spruce/oak).
                6. Always return the COMPLETE updated list of operations when the user asks for modifications.
                """.formatted(
                innerBox.sizeX() - 1,
                innerBox.sizeY() - 1,
                innerBox.sizeZ() - 1,
                worldContextJson
        );
    }

    public CompletableFuture<BlueprintDslCompiler.CompiledPlan> requestDesign(
            String userPrompt,
            @Nullable String screenshotBase64,
            @Nullable Level level
    ) {
        String endpoint = SmartBuilderConfig.CLIENT.apiEndpoint.get().trim();
        String apiKey = SmartBuilderConfig.CLIENT.apiKey.get().trim();
        String model = SmartBuilderConfig.CLIENT.modelName.get().trim();
        double temperature = SmartBuilderConfig.CLIENT.temperature.get();
        int timeoutSec = SmartBuilderConfig.CLIENT.requestTimeoutSeconds.get();

        if (endpoint.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("API Endpoint is empty. Configure it in API Settings."));
        }

        List<ChatMessage> snapshot = new ArrayList<>(this.history);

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

        // Build current user turn (multimodal Vision format if screenshot is attached)
        JsonObject userMsgObj = new JsonObject();
        userMsgObj.addProperty("role", "user");
        if (screenshotBase64 != null && !screenshotBase64.isEmpty()) {
            JsonArray contentParts = new JsonArray();

            JsonObject textPart = new JsonObject();
            textPart.addProperty("type", "text");
            textPart.addProperty("text", userPrompt + "\n[Attached is a live 3D Ponder viewport screenshot showing the outer cyan terrain context box and the inner green build box from the player's current camera angle. Use it to match the slope, trees, water, and aesthetics.]");
            contentParts.add(textPart);

            JsonObject imagePart = new JsonObject();
            imagePart.addProperty("type", "image_url");
            JsonObject imageUrl = new JsonObject();
            imageUrl.addProperty("url", "data:image/png;base64," + screenshotBase64);
            imagePart.add("image_url", imageUrl);
            contentParts.add(imagePart);

            userMsgObj.add("content", contentParts);
        } else {
            userMsgObj.addProperty("content", userPrompt);
        }
        messagesArr.add(userMsgObj);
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

                    BlueprintDslCompiler.CompiledPlan plan = BlueprintDslCompiler.compileFromAiResponse(assistantContent, innerBox, level);

                    // Store text turn in history (avoid re-sending old base64 images on later turns)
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
