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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Two-Stage AI Architect Client inspired by VoxelForgeV2:
 * - Stage 1 (Shape): AI writes a free-form procedural VoxelScript to sculpt the 3D whitebox architecture
 *   with live terrain awareness (groundY, isWater, pillarDown) and unlimited geometric creativity.
 * - Stage 2 (Paint): AI assigns hex RGB colors + material categories to each architectural part tag,
 *   which ModpackBlockMatcher automatically maps to real Vanilla / Modpack / Inventory blocks.
 */
public class OpenAiArchitectClient {

    public record ChatMessage(String role, String content) {}

    public record ShapePlan(
            String title,
            String summary,
            String script,
            VoxelScriptEngine.ScriptResult scriptResult,
            @Nullable Map<String, BlueprintDslCompiler.PaletteEntry> optionalPalette
    ) {}

    public record PaintPlan(
            String summary,
            Map<String, BlueprintDslCompiler.PaletteEntry> palette
    ) {}

    private final List<ChatMessage> history = new ArrayList<>();
    private final SelectionBox innerBox;
    private final String worldContextJson;

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    public OpenAiArchitectClient(SelectionBox innerBox, String worldContextJson) {
        this.innerBox = innerBox;
        this.worldContextJson = worldContextJson;
        this.history.add(new ChatMessage("system", buildShapeSystemPrompt()));
    }

    private String buildShapeSystemPrompt() {
        return """
                You are a world-class Minecraft 3D voxel architect (Stage 1: Structural Shape & Procedural Sculpting).
                Instead of listing thousands of raw coordinates or rigid box templates, you write a concise, expressive procedural VoxelScript (JS-like syntax) that sculpts a unique, organic, terrain-hugging building ("依山傍水") inside the INNER build box!
                
                INNER BOX BOUNDS: X in [0, %d], Y in [0, %d], Z in [0, %d].
                Constants available in script: SX = %d, SY = %d, SZ = %d.
                
                World Context JSON (ground heights already ignore trees/leaves):
                %s
                
                VoxelScript Built-in API:
                - Terrain queries (LIVE real-world terrain!):
                  * groundY(x, z) -> integer local Y of true solid ground at (x, z)
                  * isWater(x, z) -> 1 if water column, 0 otherwise
                - Placement functions (use semantic part tags like "foundation", "wall", "frame", "roof", "roof_ridge", "floor", "terrace", "fence", "window", "door", "light", "chimney", "foliage", or any custom part tag you invent!):
                  * set(x, y, z, tag)
                  * box(x1, y1, z1, x2, y2, z2, tag)
                  * clear(x1, y1, z1, x2, y2, z2)
                  * pillarDown(x, startY, z, tag) -> automatically extends pillar down to real groundY(x, z) (NEVER floats!)
                  * stairs(x, y, z, tag, facing) -> facing is "north"|"south"|"east"|"west"
                  * door(x, y, z, facing) -> places 2-block-tall door
                - Language features: let/var, for/while loops, if/else, ternary ? :, sin, cos, abs, floor, ceil, round, sqrt, pow, min, max, clamp, noise(x, z).
                
                Respond ONLY with a valid JSON object (no markdown fences):
                {
                  "title": "Short poetic building name",
                  "summary": "Brief description of the architectural design in the user's language",
                  "script": "let baseY = ...; // complete VoxelScript"
                }
                
                DESIGN RULES:
                1. Be creative and organic! Use multi-volume silhouettes (main hall + side wing/tower/porch/cantilevered terrace), curved or pitched overhanging roofs (using sin/cos or stepped stairs), recessed windows, eaves, and chimneys.
                2. ALWAYS ground the building to the real slope/water using pillarDown(...) or groundY(x, z) so NO part ever floats!
                3. Clear tree leaves/foliage inside the house envelope with clear(...) before building walls/roof.
                4. When the user asks for edits (or attaches a 3D screenshot), return the COMPLETE updated VoxelScript.
                """.formatted(
                innerBox.sizeX() - 1, innerBox.sizeY() - 1, innerBox.sizeZ() - 1,
                innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ(),
                worldContextJson
        );
    }

    private String buildPaintSystemPrompt() {
        return """
                You are a master Minecraft architectural colorist & material artist (Stage 2: VoxelForge-style RGB & Material Painting).
                Do NOT use Minecraft block IDs (because players use different modpacks!).
                Instead, for each architectural part tag in the building's whitebox, choose a harmonious hex RGB color ("#RRGGBB") and a material category. Our local engine will automatically match your RGB + material to the closest real blocks in the player's current modpack!
                
                Allowed "material" categories:
                "stone", "wood_planks", "wood_log", "plaster_or_wall", "roof_stairs", "slab", "glass", "light", "fence", "door", "leaves".
                
                Respond ONLY with a valid JSON object (no markdown fences):
                {
                  "summary": "Brief explanation of the color & material theme in the user's language",
                  "palette": {
                    "foundation": {"color": "#6E7378", "material": "stone", "variation": true},
                    "wall":       {"color": "#DDD0B8", "material": "plaster_or_wall", "variation": true},
                    "frame":      {"color": "#4A3321", "material": "wood_log", "variation": false},
                    "roof":       {"color": "#384B5C", "material": "roof_stairs", "variation": true}
                  }
                }
                Set "variation": true for stone/brick/plaster/roof parts that benefit from subtle natural weathering blends.
                """;
    }

    public CompletableFuture<ShapePlan> requestShapeScript(
            String userPrompt,
            @Nullable String screenshotBase64,
            @Nullable Level level
    ) {
        List<ChatMessage> snapshot;
        synchronized (this.history) {
            snapshot = new ArrayList<>(this.history);
        }

        String textContent = screenshotBase64 != null && !screenshotBase64.isEmpty()
                ? userPrompt + "\n[Attached is a 3D Ponder viewport screenshot showing the cyan outer terrain box, green inner build box, and N/S/E/W compass axes. Match the terrain slope, water, and surroundings!]"
                : userPrompt;

        return sendChatCompletion(snapshot, textContent, screenshotBase64)
                .thenApply(assistantContent -> {
                    String jsonText = BlueprintDslCompiler.extractJsonObject(assistantContent);
                    JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();

                    String title = root.has("title") ? root.get("title").getAsString() : "AI Architecture";
                    String summary = root.has("summary") ? root.get("summary").getAsString() : "Generated procedural 3D whitebox.";
                    if (!root.has("script")) {
                        throw new RuntimeException("AI response missing 'script' field");
                    }
                    String script = root.get("script").getAsString();
                    VoxelScriptEngine.ScriptResult result = VoxelScriptEngine.execute(script, innerBox, level);

                    Map<String, BlueprintDslCompiler.PaletteEntry> optPalette = null;
                    if (root.has("palette") && root.get("palette").isJsonObject()) {
                        optPalette = BlueprintDslCompiler.parsePaintPalette(root.getAsJsonObject("palette"));
                    }

                    synchronized (this.history) {
                        this.history.add(new ChatMessage("user", userPrompt));
                        this.history.add(new ChatMessage("assistant", jsonText));
                    }
                    return new ShapePlan(title, summary, script, result, optPalette);
                });
    }

    public CompletableFuture<PaintPlan> requestColorPainting(
            String styleHint,
            Set<String> usedTags,
            @Nullable String screenshotBase64
    ) {
        List<ChatMessage> paintMsgs = List.of(new ChatMessage("system", buildPaintSystemPrompt()));

        StringBuilder userText = new StringBuilder();
        userText.append("Paint the current 3D architectural whitebox.\n");
        userText.append("Architectural part tags to color: ").append(usedTags).append("\n");
        if (styleHint != null && !styleHint.isBlank()) {
            userText.append("Player's style/color preference: ").append(styleHint).append("\n");
        } else {
            userText.append("Choose a natural, cohesive, scenic color palette fitting the surrounding biome and terrain.\n");
        }
        if (screenshotBase64 != null && !screenshotBase64.isEmpty()) {
            userText.append("[Attached is a screenshot of the current 3D whitebox in its real terrain context.]");
        }

        return sendChatCompletion(paintMsgs, userText.toString(), screenshotBase64)
                .thenApply(assistantContent -> {
                    String jsonText = BlueprintDslCompiler.extractJsonObject(assistantContent);
                    JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();
                    String summary = root.has("summary") ? root.get("summary").getAsString() : "Applied AI color & material palette.";
                    JsonObject palObj = root.has("palette") && root.get("palette").isJsonObject()
                            ? root.getAsJsonObject("palette")
                            : root;
                    Map<String, BlueprintDslCompiler.PaletteEntry> palette = BlueprintDslCompiler.parsePaintPalette(palObj);
                    return new PaintPlan(summary, palette);
                });
    }

    private CompletableFuture<String> sendChatCompletion(
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64
    ) {
        String endpoint = SmartBuilderConfig.CLIENT.apiEndpoint.get().trim();
        String apiKey = SmartBuilderConfig.CLIENT.apiKey.get().trim();
        String model = SmartBuilderConfig.CLIENT.modelName.get().trim();
        double temperature = SmartBuilderConfig.CLIENT.temperature.get();
        int timeoutSec = SmartBuilderConfig.CLIENT.requestTimeoutSeconds.get();

        if (endpoint.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("API Endpoint is empty. Configure it in API Settings."));
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("model", model);
        payload.addProperty("temperature", temperature);

        JsonArray messagesArr = new JsonArray();
        for (ChatMessage msg : priorMessages) {
            JsonObject m = new JsonObject();
            m.addProperty("role", msg.role());
            m.addProperty("content", msg.content());
            messagesArr.add(m);
        }

        JsonObject userMsgObj = new JsonObject();
        userMsgObj.addProperty("role", "user");
        if (screenshotBase64 != null && !screenshotBase64.isEmpty()) {
            JsonArray contentParts = new JsonArray();

            JsonObject textPart = new JsonObject();
            textPart.addProperty("type", "text");
            textPart.addProperty("text", userText);
            contentParts.add(textPart);

            JsonObject imagePart = new JsonObject();
            imagePart.addProperty("type", "image_url");
            JsonObject imageUrl = new JsonObject();
            imageUrl.addProperty("url", "data:image/png;base64," + screenshotBase64);
            imagePart.add("image_url", imageUrl);
            contentParts.add(imagePart);

            userMsgObj.add("content", contentParts);
        } else {
            userMsgObj.addProperty("content", userText);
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

        return HTTP_CLIENT.sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw new RuntimeException("HTTP " + response.statusCode() + ": " + truncate(response.body(), 240));
                    }
                    JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
                    JsonArray choices = body.getAsJsonArray("choices");
                    if (choices == null || choices.isEmpty()) {
                        throw new RuntimeException("AI returned empty choices");
                    }
                    return choices.get(0).getAsJsonObject()
                            .getAsJsonObject("message")
                            .get("content").getAsString();
                });
    }

    public void resetHistory() {
        synchronized (this.history) {
            this.history.clear();
            this.history.add(new ChatMessage("system", buildShapeSystemPrompt()));
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
