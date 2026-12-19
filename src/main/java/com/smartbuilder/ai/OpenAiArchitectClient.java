package com.smartbuilder.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Two-Stage AI Architect Client:
 * - Stage 1 (Geometry Whitebox): AI receives the catalog of Minecraft's 16 universal block geometry types
 *   (no specific block IDs!) and writes a free-form VoxelScript to sculpt detailed 3D architecture.
 * - Stage 2 (Color & Texture Painting): AI assigns RGB hex colors + texture feel to each architectural part tag,
 *   and ModpackBlockMatcher matches each (BlockShape + TextureFeel + RGB) to the closest real block.
 */
public class OpenAiArchitectClient {

    public record ChatMessage(String role, String content) {}

    public static final class HttpFailure extends RuntimeException {
        private final int status;
        private final String retryAfter;

        public HttpFailure(int status, @Nullable String retryAfter, String detail) {
            super("HTTP " + status + ": " + truncate(detail, 240));
            this.status = status;
            this.retryAfter = retryAfter;
        }

        public int status() { return status; }
        @Nullable public String retryAfter() { return retryAfter; }
    }

    public static final class ConnectionFailure extends RuntimeException {
        private final boolean requestStarted;

        public ConnectionFailure(IOException cause, boolean requestStarted) {
            super(cause.getMessage(), cause);
            this.requestStarted = requestStarted;
        }

        public boolean requestStarted() { return requestStarted; }
    }

    public static final class EmptyModelResponseException extends RuntimeException {
        private final String finishReason;
        private final LlmCallResult usage;

        public EmptyModelResponseException(String finishReason, int reasoningChars, LlmCallResult usage) {
            super("AI stream ended with empty content (reasoning chars: " + reasoningChars
                    + ", finish reason: " + (finishReason.isBlank() ? "unreported" : finishReason) + ")");
            this.finishReason = finishReason;
            this.usage = usage;
        }

        public boolean canRetry() {
            return !"content_filter".equals(finishReason) && !"tool_calls".equals(finishReason);
        }

        public LlmCallResult usage() { return usage; }
    }

    public record LlmCallResult(
            String content,
            int promptTokens,
            int completionTokens,
            boolean usageReported,
            long elapsedMs,
            int cachedPromptTokens
    ) {
        public LlmCallResult(
                String content,
                int promptTokens,
                int completionTokens,
                boolean usageReported,
                long elapsedMs
        ) {
            this(content, promptTokens, completionTokens, usageReported, elapsedMs, 0);
        }
    }

    public record ConnectionConfig(
            String apiEndpoint,
            String apiKey,
            String modelName,
            String reasoningEffort,
            double temperature,
            int requestTimeoutSeconds,
            boolean preferResponsesApi
    ) {}

    public record ShapePlan(
            String title,
            String summary,
            String script,
            VoxelScriptEngine.ScriptResult scriptResult,
            @Nullable Map<String, BlueprintDslCompiler.PaletteEntry> optionalPalette,
            @Nullable Map<net.minecraft.core.BlockPos, net.minecraft.world.level.block.state.BlockState> compiledBlocks,
            boolean partial
    ) {
        public ShapePlan(String title, String summary, String script, VoxelScriptEngine.ScriptResult scriptResult,
                         @Nullable Map<String, BlueprintDslCompiler.PaletteEntry> optionalPalette,
                         @Nullable Map<net.minecraft.core.BlockPos, net.minecraft.world.level.block.state.BlockState> compiledBlocks) {
            this(title, summary, script, scriptResult, optionalPalette, compiledBlocks, false);
        }
        public ShapePlan(
                String title,
                String summary,
                String script,
                VoxelScriptEngine.ScriptResult scriptResult,
                @Nullable Map<String, BlueprintDslCompiler.PaletteEntry> optionalPalette
        ) {
            this(title, summary, script, scriptResult, optionalPalette, null);
        }
    }

    public record PaintPlan(
            String summary,
            Map<String, BlueprintDslCompiler.PaletteEntry> palette
    ) {}

    private final List<ChatMessage> history = new ArrayList<>();
    private final AtomicReference<CompletableFuture<LlmCallResult>> activeRequest = new AtomicReference<>();
    private volatile boolean cancelled;

    /** Retire this ordinary-mode client, including pending voxel lookup continuations. */
    public void cancelRequests() {
        cancelled = true;
        var request = activeRequest.getAndSet(null);
        if (request != null) request.cancel(true);
    }
    private final SelectionBox innerBox;
    private final boolean soloMode;
    private final boolean masterMode;
    private final String worldContextJson;
    private String conversationId;
    @Nullable
    private String latestShapeJson = null;

    public static final String API_KEY_ENV_VAR = "SMARTBUILDER_API_KEY";

    private static final ExecutorService IO_EXECUTOR = createIoExecutor();

    private static final SystemProxySelector PROXY_SELECTOR = SystemProxySelector.createDefault();

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .proxy(PROXY_SELECTOR)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .executor(IO_EXECUTOR)
            .build();

    private static ExecutorService createIoExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                6, 6, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "SmartBuilder-AI-Worker");
                    t.setDaemon(true);
                    return t;
                }
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public static String resolveApiKey(@Nullable String configuredKey) {
        return resolveApiKey(configuredKey, System.getenv(API_KEY_ENV_VAR));
    }

    static String resolveApiKey(@Nullable String configuredKey, @Nullable String envKey) {
        if (configuredKey != null && !configuredKey.isBlank()) {
            return configuredKey.trim();
        }
        if (envKey != null && !envKey.isBlank()) {
            return envKey.trim();
        }
        return "";
    }

    private static boolean isRequestStarted(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            if (cursor instanceof ConnectException
                    || cursor instanceof UnknownHostException
                    || cursor instanceof NoRouteToHostException
                    || cursor instanceof UnresolvedAddressException) {
                return false;
            }
            cursor = cursor.getCause();
        }
        return true;
    }

    public OpenAiArchitectClient(SelectionBox innerBox, boolean soloMode, boolean masterMode, String worldContextJson) {
        this.innerBox = innerBox;
        this.soloMode = soloMode;
        this.masterMode = masterMode;
        this.worldContextJson = worldContextJson;
        this.conversationId = newConversationId();
        this.history.add(new ChatMessage("system", masterMode
                ? MasterArchitectAgent.buildMasterSystemPrompt(innerBox, soloMode, worldContextJson)
                : buildShapeSystemPrompt()));
    }

    private static String newConversationId() {
        return "sb-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public String getConversationId() {
        return conversationId;
    }

    private String buildShapeSystemPrompt() {
        String contextSection = soloMode
                ? "BUILD MODE: STANDALONE INNER-BOX ONLY (ignore surrounding environment; build freely on flat base y=0 inside the inner box!)."
                : "World Context JSON (ground heights already ignore trees/leaves):\n" + worldContextJson;

        String groundingRule = soloMode
                ? "2. Build cleanly starting at base y=0 inside the box with complete walls, floor, roof, and exterior/interior details."
                : "2. NEVER float! Always use pillarDown(...) or groundY(x, z) so foundations and stilts root cleanly into slopes and waterbeds.";

        return """
                You are a master Minecraft 3D voxel architect (Stage 1: Pure Geometry Whitebox Sculpting).
                Do NOT name specific Minecraft or mod blocks! Instead, build using Minecraft's 17 UNIVERSAL BLOCK GEOMETRY TYPES and assign a semantic part tag (e.g. "foundation", "wall", "frame", "roof", "shutter", "terrace", "chimney") to each piece. Stage 2 will paint every part with colors and textures!
                
                INNER BOX BOUNDS: X in [0, %d], Y in [0, %d], Z in [0, %d].
                Constants in script: SX = %d, SY = %d, SZ = %d.
                
                %s
                
                UNIVERSAL BLOCK GEOMETRY CATALOG (VoxelScript API):
                - Terrain queries:
                  * groundY(x, z) -> local Y of true solid ground at (x, z)
                  * isWater(x, z) -> 1 if water column, 0 otherwise
                - 17 Architectural Block Geometry Functions:
                  1. set(x, y, z, tag) / box(x1,y1,z1,x2,y2,z2,tag)  -> Full cube block
                  2. pillar(x, y, z, tag, axis)                      -> Log/column pillar (axis: "x"|"y"|"z")
                  3. stairs(x, y, z, tag, facing, half)              -> Stair block (facing: "north"|"south"|"east"|"west", half: "bottom"|"top" for upside-down eaves/arches!)
                  4. slab(x, y, z, tag, half)                        -> Half-slab (half: "bottom"|"top" for curved roofs, window sills, ledges)
                  5. wall(x, y, z, tag)                              -> Slender stone wall / balustrade / chimney cap
                  6. fence(x, y, z, tag)                             -> Wooden railing / post
                  7. trapdoor(x, y, z, tag, facing, open, half)      -> Shutter / planter wrap (IMPORTANT: in Minecraft, open=true stands VERTICAL upright for shutters/planters placed 1 block OUTSIDE the wall; open=false lies FLAT horizontal for shelves/ceilings!)
                  8. door(x, y, z, tag, facing)                      -> 2-block tall door
                  9. glass(x, y, z, tag)                             -> Full glass block
                  10. pane(x, y, z, tag)                             -> Thin recessed glass pane
                      Place panes in straight rows capped at both ends by full-block jambs on the same plane and at each pane Y.
                      Put shutters, slabs and other thin details outside that plane. Use glass(...) when the frame cannot connect on both sides.
                  11. lantern(x, y, z, hanging, tag)                 -> Lantern (hanging: true|false)
                  12. torch(x, y, z)                                 -> Standing torch
                  13. pot(x, y, z)                                   -> Decorative flower pot
                  14. leaves(x, y, z, tag)                           -> Decorative foliage / ivy / bush
                  15. chain(x, y, z)                                 -> Vertical hanging chain
                  16. carpet(x, y, z, tag)                           -> Floor rug / thin trim
                  17. decor(x, y, z, kind, facing)                   -> Functional & decorative furniture! Allowed kind values: "campfire", "soul_campfire", "stonecutter", "composter", "barrel", "chest", "crafting_table", "furnace", "smoker", "blast_furnace", "bookshelf", "anvil", "grindstone", "smithing_table", "loom", "cartography_table", "lectern", "cauldron", "brewing_stand", "hay_bale", "jukebox", "enchanting_table", "bell", "scaffolding"
                - Helpers: clear(x1,y1,z1,x2,y2,z2), pillarDown(x,startY,z,tag)
                - JS-like syntax: let/var, arrays [], .length, for/for-of/while, if/else, function, ? :, sin, cos, abs, floor, ceil, round, sqrt, pow, min, max, clamp, noise(x, z).
                
                Respond ONLY with a valid JSON object (no markdown fences):
                {
                  "title": "Short poetic building name",
                  "summary": "Brief description of the geometry & layout in the user's language",
                  "script": "let baseY = ...; // complete VoxelScript"
                }
                
                ARCHITECTURAL EXCELLENCE RULES:
                1. Rich geometric detail! Combine full blocks with pillar framing, overhanging roofs using stairs + upside-down stairs ("top") + slabs, recessed glass panes with trapdoor shutters & slab flower sills + flower pots, stone wall balustrades, hanging lanterns on chains, decor furniture, and foliage/ivy accents.
                %s
                3. Clear intersecting blocks inside the building envelope with clear(...) before building.
                4. When the user requests edits (or attaches a 3D screenshot), return the COMPLETE updated VoxelScript.
                """.formatted(
                innerBox.sizeX() - 1, innerBox.sizeY() - 1, innerBox.sizeZ() - 1,
                innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ(),
                contextSection,
                groundingRule
        );
    }

    private String buildPaintSystemPrompt() {
        return """
                You are a master Minecraft architectural colorist & material artist (Stage 2: Color & Texture Painting).
                Do NOT use specific Minecraft or mod block IDs!
                For each architectural part tag in the whitebox, choose a harmonious hex RGB color ("#RRGGBB") and a material texture feel.
                Our local engine will match each part's EXACT block geometry (stairs/slab/wall/trapdoor/pillar/block/pane/etc.) + your texture feel + closest RGB color in the player's current modpack!
                
                Allowed "texture" values:
                "stone", "wood", "plaster", "metal", "glass", "leaves", "wool".
                
                Respond ONLY with a valid JSON object (no markdown fences):
                {
                  "summary": "Brief explanation of the color & material theme in the user's language",
                  "palette": {
                    "foundation": {"color": "#6E7378", "texture": "stone", "variation": true},
                    "wall":       {"color": "#DDD0B8", "texture": "plaster", "variation": true},
                    "frame":      {"color": "#4A3321", "texture": "wood", "variation": false},
                    "roof":       {"color": "#384B5C", "texture": "stone", "variation": true},
                    "shutter":    {"color": "#5C3D24", "texture": "wood", "variation": false}
                  }
                }
                Set "variation": true on stone/plaster/roof parts for subtle natural weathering blends.
                """;
    }


    public CompletableFuture<ShapePlan> requestShapeScript(
            String userPrompt,
            @Nullable String screenshotBase64,
            @Nullable Level level,
            @Nullable Consumer<String> progressCallback
    ) {
        List<ChatMessage> messagesToSend = new ArrayList<>();
        boolean isFollowUp;
        synchronized (this.history) {
            isFollowUp = masterMode && this.latestShapeJson != null && this.history.size() > 1;
            if (isFollowUp) {
                // Subsequent detail edits: do NOT resend the huge initial catalog & terrain dump!
                messagesToSend.add(new ChatMessage("system", MasterArchitectAgent.buildMasterFollowUpSystemPrompt(conversationId, innerBox)));
                messagesToSend.add(new ChatMessage("assistant", this.latestShapeJson));
            } else {
                // Send the initial geometry catalog and terrain context.
                messagesToSend.add(this.history.get(0));
            }
        }

        String textContent = screenshotBase64 != null && !screenshotBase64.isEmpty()
                ? userPrompt + "\n[Attached is a player-provided reference image, not necessarily the current site.]"
                : userPrompt;

        if (masterMode) {
            SmartBuilderDebugLog.logSection("MASTER AGENT REQUEST (" + (isFollowUp ? "FOLLOW-UP" : "INITIAL") + ")",
                    "ConversationId: " + conversationId
                            + "\nModel: " + SmartBuilderConfig.CLIENT.modelName.get().trim()
                            + "\nInnerBox: " + innerBox.sizeX() + "x" + innerBox.sizeY() + "x" + innerBox.sizeZ()
                            + "\nPrompt: " + userPrompt);
            return MasterArchitectAgent.runAgentLoop(this, messagesToSend, textContent, screenshotBase64, innerBox, level, progressCallback)
                    .thenApply(plan -> {
                        String savedReply = "===META===\n{\"title\":\"" + plan.title().replace("\"", "'")
                                + "\",\"summary\":\"" + plan.summary().replace("\"", "'")
                                + "\"}\n===CODE===\n```js\n" + plan.script() + "\n```";
                        synchronized (this.history) {
                            this.history.add(new ChatMessage("user", userPrompt));
                            this.history.add(new ChatMessage("assistant", savedReply));
                            this.latestShapeJson = savedReply;
                        }
                        return plan;
                    });
        }

        SmartBuilderDebugLog.logSection("STAGE 1 SHAPE REQUEST (" + (isFollowUp ? "FOLLOW-UP EDIT" : "INITIAL") + ")",
                "ConversationId: " + conversationId
                        + "\nEndpoint: " + SmartBuilderConfig.CLIENT.apiEndpoint.get().trim()
                        + "\nModel: " + SmartBuilderConfig.CLIENT.modelName.get().trim()
                        + "\nInnerBox: " + innerBox.sizeX() + "x" + innerBox.sizeY() + "x" + innerBox.sizeZ()
                        + "\nScreenshot attached: " + (screenshotBase64 != null ? (screenshotBase64.length() + " base64 chars") : "NO")
                        + "\nMode: " + (isFollowUp ? "Lightweight follow-up (catalog & terrain omitted)" : "Initial full context")
                        + "\nPrompt: " + userPrompt);

        report(progressCallback, "[1/4] 正在发送" + (isFollowUp ? "修改" : "初始造型") + "请求 [" + conversationId + "]（模型: "
                + SmartBuilderConfig.CLIENT.modelName.get().trim() + "）...");
        long startMs = System.currentTimeMillis();

        return sendChatCompletion(messagesToSend, textContent, screenshotBase64, progressCallback)
                .thenApply(assistantContent -> {
                    long elapsedMs = System.currentTimeMillis() - startMs;
                    SmartBuilderDebugLog.logSection("STAGE 1 RAW AI RESPONSE (" + elapsedMs + " ms)", assistantContent);
                    report(progressCallback, String.format("[2/4] 已收到 AI 回复（耗时 %.1fs，%d 字符），正在提取 JSON...",
                            elapsedMs / 1000.0, assistantContent.length()));

                    try {
                        String jsonText = BlueprintDslCompiler.extractJsonObject(assistantContent);
                        JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();

                        String title = root.has("title") ? root.get("title").getAsString() : "AI Architecture";
                        String summary = root.has("summary") ? root.get("summary").getAsString() : "Generated procedural 3D whitebox.";
                        if (!root.has("script")) {
                            throw new RuntimeException("AI response missing 'script' field. Keys: " + root.keySet());
                        }
                        String script = root.get("script").getAsString();
                        SmartBuilderDebugLog.logSection("STAGE 1 EXTRACTED VOXELSCRIPT", script);

                        report(progressCallback, "[3/4] 正在沙箱中执行建房微脚本（" + script.length() + " 字符）...");
                        VoxelScriptEngine.ScriptResult result = VoxelScriptEngine.execute(script, innerBox, level);

                        SmartBuilderDebugLog.logSection("STAGE 1 EXECUTION DIAGNOSTICS",
                                "Placed voxels: " + result.voxels().size()
                                        + "\nOut-of-bounds dropped: " + result.outOfBoundsCount()
                                        + "\nUsed part tags: " + result.usedTags()
                                        + "\nTag shapes: " + result.tagShapes()
                                        + "\nUnknown functions: " + result.unknownFunctions()
                                        + "\nParse warnings: " + result.parseWarnings());

                        report(progressCallback, "[4/4] 解析完成：生成 " + result.voxels().size()
                                + " 个体素（越界丢弃 " + result.outOfBoundsCount() + " 个"
                                + (result.unknownFunctions().isEmpty() ? "" : "，未知函数 " + result.unknownFunctions()) + "）");

                        Map<String, BlueprintDslCompiler.PaletteEntry> optPalette = null;
                        if (root.has("palette") && root.get("palette").isJsonObject()) {
                            optPalette = BlueprintDslCompiler.parsePaintPalette(root.getAsJsonObject("palette"));
                        }


                        return new ShapePlan(title, summary, script, result, optPalette);
                    } catch (Throwable t) {
                        SmartBuilderDebugLog.logError("Stage 1 parse/execute failed", t);
                        throw (t instanceof RuntimeException re) ? re : new RuntimeException(t);
                    }
                });
    }

    private static final int MAX_VOXEL_LOOKUPS = 2;
    private static final String VOXEL_EDIT_PROMPT = """
            Edit the current Minecraft voxel table to satisfy the player's request while preserving unrelated entries.
            The table is the current preview plan. Entries are indexed by local [x,y,z] coordinates, starting at 0.
            Rows are [x,y,z,shape,tag,facing,axis,topHalf,openOrHanging]. A position absent from the table preserves the world.
            If the part summary isn't enough, request a bounded lookup by tag, range, or both. Queries show up to 160 rows.
            A lookup response must be JSON: {"revision":1,"inspect":{"tag":"bridge_deck","from":[0,0,0],"to":[8,5,8]}}.
            After the lookup budget is exhausted, return edits only. Prefer a small number of operations that express the change.
            Return one JSON object: {"revision":1,"summary":"Describe the change in the player's language","ops":[...]}. Copy the exact input revision.
            Each operation accepts from [x,y,z] for one cell and optional to [x,y,z] for inclusive opposite corners.
            - {"op":"remove","tag":"underdeck"} removes matching plan entries so the original world shows through.
            - {"op":"clear","from":[2,0,3],"to":[7,1,6]} writes explicit AIR and clears blocks at construction time, including positions absent from the plan. A tag filters to matching plan entries if supplied.
            - {"op":"put","from":[2,2,3],"voxel":{"shape":"STAIRS","tag":"arch_ring","facing":"north","topHalf":true}} writes a cell or fills a range.
            remove and clear accept a tag, coordinates, or both. put requires coordinates and uses voxel.tag for the new part.
            Shapes: BLOCK, PILLAR, STAIRS, SLAB, WALL, FENCE, TRAPDOOR, DOOR, GLASS, GLASS_PANE, LANTERN, TORCH,
            FLOWER_POT, LEAVES, CHAIN, CARPET, DECOR, WATER, GLOW. Use an existing tag to retain its palette.
            Optional fields: facing (north/south/east/west), axis (x/y/z), topHalf (stairs/slabs/door halves),
            openOrHanging (trapdoors/lanterns). A DOOR uses two rows with the same facing and tag, with topHalf set for the upper row.
            Frame each row of GLASS_PANE with full-block jambs on both ends at the same Y and in the same plane.
            Keep trapdoors, slabs and other thin trim out of the jamb positions. Use GLASS when the pane cannot connect on both sides.
            For DECOR reuse a supported decor:<kind> tag. Operations run in order. Return an empty ops list when no change can be made.
            """;

    public CompletableFuture<VoxelTableEditor.EditResult> requestVoxelEdit(
            String userPrompt, VoxelScriptEngine.ScriptResult shape, long revision,
            @Nullable String screenshot, @Nullable Consumer<String> progressCallback
    ) {
        return CompletableFuture.supplyAsync(() -> VoxelTableEditor.describe(shape, innerBox, revision), IO_EXECUTOR)
                .thenCompose(table -> requestVoxelEdit(userPrompt, shape, revision, table, new JsonArray(), screenshot, progressCallback));
    }

    private CompletableFuture<VoxelTableEditor.EditResult> requestVoxelEdit(
            String userPrompt, VoxelScriptEngine.ScriptResult shape, long revision, JsonObject table,
            JsonArray lookups, @Nullable String screenshot, @Nullable Consumer<String> progressCallback
    ) {
        int remaining = MAX_VOXEL_LOOKUPS - lookups.size();
        String input = (screenshot == null ? "" : "Attached: player reference image.\n")
                + "Player request:\n" + userPrompt + "\nCurrent plan:\n" + table
                + "\nLookups remaining: " + remaining + "\nLookup results:\n" + lookups;
        SmartBuilderDebugLog.logSection("VOXEL TABLE EDIT REQUEST " + conversationId, input);
        return sendChatCompletion(List.of(new ChatMessage("system", VOXEL_EDIT_PROMPT)), input, screenshot, progressCallback)
                .thenCompose(content -> {
                    SmartBuilderDebugLog.logSection("VOXEL TABLE EDIT RESPONSE " + conversationId, content);
                    JsonObject reply = JsonParser.parseString(BlueprintDslCompiler.extractJsonObject(content)).getAsJsonObject();
                    VoxelTableEditor.requireRevision(reply, revision);
                    if (reply.has("inspect")) {
                        if (reply.has("ops")) throw new IllegalArgumentException("方块查询和编辑需要分开提交。");
                        if (remaining == 0) throw new IllegalArgumentException("已达到方块明细查询上限，请缩小或明确修改范围。");
                        JsonObject selector = reply.getAsJsonObject("inspect");
                        var result = VoxelTableEditor.inspect(shape, innerBox, selector);
                        result.add("selector", selector);
                        lookups.add(result);
                        report(progressCallback, "已读取指定部位的方块明细，正在继续修改…");
                        return requestVoxelEdit(userPrompt, shape, revision, table, lookups, screenshot, progressCallback);
                    }
                    return CompletableFuture.completedFuture(VoxelTableEditor.apply(shape, innerBox, revision, reply));
                });
    }

    public CompletableFuture<PaintPlan> requestColorPainting(
            String styleHint,
            Map<String, Set<BlockShape>> tagShapes,
            @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback
    ) {
        List<ChatMessage> paintMsgs = List.of(new ChatMessage("system", buildPaintSystemPrompt()));

        StringBuilder userText = new StringBuilder();
        userText.append("Paint the current 3D architectural whitebox.\n");
        userText.append("Part tags and their Minecraft geometry shapes:\n");
        for (Map.Entry<String, Set<BlockShape>> e : tagShapes.entrySet()) {
            if (e.getKey().startsWith("decor:")) continue; // furniture keeps its native appearance
            userText.append("  - ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
        }
        if (styleHint != null && !styleHint.isBlank()) {
            userText.append("Player's style/color preference: ").append(styleHint).append("\n");
        } else {
            userText.append("Choose a natural, cohesive, scenic color & texture theme fitting the surrounding biome and terrain.\n");
        }
        if (screenshotBase64 != null && !screenshotBase64.isEmpty()) {
            userText.append("[Attached is a player-provided visual reference for the requested palette.]");
        }

        SmartBuilderDebugLog.logSection("STAGE 2 PAINT REQUEST",
                "Model: " + SmartBuilderConfig.CLIENT.modelName.get().trim()
                        + "\nTagShapes: " + tagShapes
                        + "\nStyleHint: " + styleHint);

        report(progressCallback, "[1/3] 正在发送涂装请求给 AI（共 " + tagShapes.size() + " 个建筑部位）...");
        long startMs = System.currentTimeMillis();

        return sendChatCompletion(paintMsgs, userText.toString(), screenshotBase64, progressCallback)
                .thenApply(assistantContent -> {
                    long elapsedMs = System.currentTimeMillis() - startMs;
                    SmartBuilderDebugLog.logSection("STAGE 2 RAW AI RESPONSE (" + elapsedMs + " ms)", assistantContent);
                    report(progressCallback, String.format("[2/3] 已收到涂装方案（耗时 %.1fs），正在匹配整合包方块...", elapsedMs / 1000.0));

                    try {
                        String jsonText = BlueprintDslCompiler.extractJsonObject(assistantContent);
                        JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();
                        String summary = root.has("summary") ? root.get("summary").getAsString() : "Applied AI color & texture palette.";
                        JsonObject palObj = root.has("palette") && root.get("palette").isJsonObject()
                                ? root.getAsJsonObject("palette")
                                : root;
                        Map<String, BlueprintDslCompiler.PaletteEntry> palette = BlueprintDslCompiler.parsePaintPalette(palObj);
                        SmartBuilderDebugLog.logSection("STAGE 2 PARSED PALETTE", palette.toString());
                        report(progressCallback, "[3/3] 涂装解析完成：已匹配 " + palette.size() + " 个部位色卡！");
                        return new PaintPlan(summary, palette);
                    } catch (Throwable t) {
                        SmartBuilderDebugLog.logError("Stage 2 paint parse failed", t);
                        throw (t instanceof RuntimeException re) ? re : new RuntimeException(t);
                    }
                });
    }

    private static void report(@Nullable Consumer<String> cb, String msg) {
        if (cb != null) cb.accept(msg);
    }

    public int getHistorySize() {
        synchronized (this.history) {
            return this.history.size();
        }
    }

    public void rollbackHistoryTo(int targetSize) {
        synchronized (this.history) {
            int safe = Math.max(1, targetSize); // always preserve system prompt at index 0
            while (this.history.size() > safe) {
                this.history.remove(this.history.size() - 1);
            }
            this.latestShapeJson = null;
            for (int i = this.history.size() - 1; i >= 1; i--) {
                if ("assistant".equals(this.history.get(i).role())) {
                    this.latestShapeJson = this.history.get(i).content();
                    break;
                }
            }
        }
    }

    public CompletableFuture<LlmCallResult> sendDetailedCompletion(
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback
    ) {
        return sendChatCompletionDetailed(priorMessages, userText, screenshotBase64, progressCallback);
    }

    CompletableFuture<LlmCallResult> sendProjectCompletion(
            String projectId, List<ChatMessage> priorMessages, String userText,
            @Nullable String screenshotBase64, @Nullable Consumer<String> progressCallback
    ) {
        return sendChatCompletionDetailed(priorMessages, userText, screenshotBase64, progressCallback, projectId);
    }

    CompletableFuture<String> sendRawCompletion(
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback
    ) {
        return sendChatCompletion(priorMessages, userText, screenshotBase64, progressCallback);
    }

    private CompletableFuture<String> sendChatCompletion(
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback
    ) {
        return sendChatCompletionDetailed(priorMessages, userText, screenshotBase64, progressCallback)
                .thenApply(LlmCallResult::content);
    }

    public static final List<String> DEFAULT_REASONING_EFFORTS =
            List.of("", "minimal", "low", "medium", "high", "xhigh", "none");

    public record ProviderModelInfo(String id, List<String> reasoningEfforts) {}

    public record ProviderCatalog(String modelsEndpoint, List<ProviderModelInfo> models) {
        @Nullable
        public ProviderModelInfo findModel(String id) {
            if (id == null || id.isBlank()) return null;
            String needle = id.trim();
            for (ProviderModelInfo m : models) {
                if (m.id().equalsIgnoreCase(needle)) return m;
            }
            return null;
        }
    }

    private static final Map<String, ProviderCatalog> PROVIDER_CATALOG_CACHE = new ConcurrentHashMap<>();
    private static final Set<String> RESPONSES_UNSUPPORTED_HOSTS = ConcurrentHashMap.newKeySet();
    private static final Set<String> CACHE_KEY_UNSUPPORTED_ENDPOINTS = ConcurrentHashMap.newKeySet();
    private static final String USER_AGENT = "SmartBuilder/1.3.4";

    @Nullable
    public static ProviderCatalog getCachedCatalog(String rawEndpoint) {
        String key = normalizeModelsEndpoint(rawEndpoint);
        return key.isEmpty() ? null : PROVIDER_CATALOG_CACHE.get(key);
    }

    public static List<String> getReasoningOptionsForModel(@Nullable ProviderCatalog catalog, String modelId) {
        if (catalog != null) {
            ProviderModelInfo info = catalog.findModel(modelId);
            if (info != null && !info.reasoningEfforts().isEmpty()) {
                LinkedHashSet<String> opts = new LinkedHashSet<>();
                opts.add(""); // Always allow Default (omit parameter)
                opts.addAll(info.reasoningEfforts());
                return List.copyOf(opts);
            }
        }
        return DEFAULT_REASONING_EFFORTS;
    }

    public static String normalizeModelsEndpoint(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.isEmpty()) return "";
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if (lower.endsWith("/models")) {
            return cleaned;
        }
        if (lower.endsWith("/chat/completions")) {
            cleaned = cleaned.substring(0, cleaned.length() - "/chat/completions".length());
            return cleaned + "/models";
        }
        if (lower.endsWith("/responses")) {
            cleaned = cleaned.substring(0, cleaned.length() - "/responses".length());
            return cleaned + "/models";
        }
        if (lower.endsWith("/completions")) {
            cleaned = cleaned.substring(0, cleaned.length() - "/completions".length());
            return cleaned + "/models";
        }
        try {
            URI uri = URI.create(cleaned);
            String path = uri.getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) {
                return cleaned + "/v1/models";
            }
            return cleaned + "/models";
        } catch (IllegalArgumentException ignored) {
            return cleaned + "/models";
        }
    }

    public static CompletableFuture<ProviderCatalog> fetchProviderModels(String rawEndpoint, String rawApiKey) {
        String modelsUrl = normalizeModelsEndpoint(rawEndpoint);
        String apiKey = resolveApiKey(rawApiKey);
        if (modelsUrl.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("API 地址为空，请先填写 API 地址"));
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                URI modelsUri = URI.create(modelsUrl);
                SmartBuilderDebugLog.logInfo("Fetching provider models from " + modelsUrl
                        + " (proxy=" + PROXY_SELECTOR.describeRoute(modelsUri) + ")");
                HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(modelsUri)
                        .timeout(Duration.ofSeconds(15))
                        .header("Accept", "application/json")
                        .header("User-Agent", USER_AGENT)
                        .GET();
                if (!apiKey.isEmpty()) {
                    reqBuilder.header("Authorization", "Bearer " + apiKey);
                }

                HttpResponse<String> response = HTTP_CLIENT.send(
                        reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status < 200 || status >= 300) {
                    String errBody = response.body() == null ? "" : response.body();
                    SmartBuilderDebugLog.logSection("MODELS HTTP ERROR " + status, errBody);
                    throw new RuntimeException("HTTP " + status + ": " + truncate(errBody, 160));
                }

                String body = response.body() == null ? "" : response.body();
                ProviderCatalog catalog = parseModelsResponse(modelsUrl, body);
                PROVIDER_CATALOG_CACHE.put(modelsUrl, catalog);
                SmartBuilderDebugLog.logInfo("Fetched " + catalog.models().size() + " models from " + modelsUrl);
                return catalog;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                SmartBuilderDebugLog.logError("Failed to fetch provider models", ie);
                throw new RuntimeException("获取模型列表被中断", ie);
            } catch (Throwable t) {
                SmartBuilderDebugLog.logError("Failed to fetch provider models", t);
                throw (t instanceof RuntimeException re) ? re : new RuntimeException(t.getMessage(), t);
            }
        }, IO_EXECUTOR);
    }

    public static ProviderCatalog parseModelsResponse(String modelsEndpoint, String jsonBody) {
        String trimmed = jsonBody != null ? jsonBody.trim() : "";
        JsonElement root;
        try {
            root = JsonParser.parseString(trimmed);
        } catch (Throwable parseErr) {
            throw new RuntimeException("模型列表接口返回了非 JSON 内容（" + modelsEndpoint + "）：" + truncate(trimmed, 100));
        }

        JsonArray arr = null;
        if (root.isJsonArray()) {
            arr = root.getAsJsonArray();
        } else if (root.isJsonObject()) {
            JsonObject obj = root.getAsJsonObject();
            if (obj.has("data") && obj.get("data").isJsonArray()) {
                arr = obj.getAsJsonArray("data");
            } else if (obj.has("models") && obj.get("models").isJsonArray()) {
                arr = obj.getAsJsonArray("models");
            }
        }
        if (arr == null) {
            throw new RuntimeException("模型列表 JSON 缺少 data/models 数组");
        }

        Map<String, ProviderModelInfo> byId = new LinkedHashMap<>();
        for (JsonElement el : arr) {
            if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                String id = el.getAsString().trim();
                if (!id.isEmpty()) {
                    byId.putIfAbsent(id, new ProviderModelInfo(id, List.of()));
                }
            } else if (el.isJsonObject()) {
                JsonObject mObj = el.getAsJsonObject();
                String id = "";
                if (mObj.has("id") && mObj.get("id").isJsonPrimitive()) {
                    id = mObj.get("id").getAsString().trim();
                } else if (mObj.has("name") && mObj.get("name").isJsonPrimitive()) {
                    id = mObj.get("name").getAsString().trim();
                }
                if (id.isEmpty()) continue;
                List<String> efforts = extractReasoningEfforts(mObj);
                byId.put(id, new ProviderModelInfo(id, efforts));
            }
        }

        List<ProviderModelInfo> sorted = new ArrayList<>(byId.values());
        sorted.sort(Comparator.comparing(m -> m.id().toLowerCase(Locale.ROOT)));
        return new ProviderCatalog(modelsEndpoint, List.copyOf(sorted));
    }

    private static List<String> extractReasoningEfforts(JsonObject modelObj) {
        LinkedHashSet<String> efforts = new LinkedHashSet<>();
        String[] directArrayKeys = {
                "supported_reasoning_efforts",
                "reasoning_efforts",
                "reasoning_effort_levels",
                "thinking_levels",
                "supported_thinking_levels",
                "effort_levels"
        };
        for (String key : directArrayKeys) {
            collectStringArray(modelObj.get(key), efforts);
        }
        String[] nestedObjKeys = {"reasoning", "thinking", "capabilities", "metadata"};
        String[] subArrayKeys = {"efforts", "supported_efforts", "reasoning_efforts", "levels", "values", "enum"};
        for (String objKey : nestedObjKeys) {
            JsonElement nested = modelObj.get(objKey);
            if (nested != null && nested.isJsonObject()) {
                JsonObject nObj = nested.getAsJsonObject();
                for (String subKey : subArrayKeys) {
                    collectStringArray(nObj.get(subKey), efforts);
                }
            }
        }
        return List.copyOf(efforts);
    }

    private static void collectStringArray(@Nullable JsonElement el, Set<String> out) {
        if (el == null || !el.isJsonArray()) return;
        for (JsonElement item : el.getAsJsonArray()) {
            if (item != null && item.isJsonPrimitive()) {
                String v = item.getAsString().trim();
                if (!v.isEmpty()) out.add(v);
            }
        }
    }

    public static String normalizeChatCompletionsEndpoint(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.isEmpty()) return "";
        try {
            URI uri = URI.create(cleaned);
            String path = uri.getPath();
            String lowerPath = path != null ? path.toLowerCase(Locale.ROOT) : "";
            if (lowerPath.endsWith("/chat/completions") || lowerPath.endsWith("/completions") || lowerPath.endsWith("/responses")) {
                return cleaned;
            }
            if (lowerPath.isEmpty() || "/".equals(lowerPath)) {
                return cleaned + "/v1/chat/completions";
            }
            return cleaned + "/chat/completions";
        } catch (IllegalArgumentException ignored) {
            String lower = cleaned.toLowerCase(Locale.ROOT);
            if (lower.endsWith("/chat/completions") || lower.endsWith("/completions") || lower.endsWith("/responses")) {
                return cleaned;
            }
            return cleaned + "/chat/completions";
        }
    }

    public static boolean isResponsesEndpoint(@Nullable String raw) {
        if (raw == null) return false;
        String cleaned = raw.trim();
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        return cleaned.toLowerCase(Locale.ROOT).endsWith("/responses");
    }

    public static String deriveResponsesEndpoint(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.isEmpty()) return "";
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if (lower.endsWith("/responses")) {
            return cleaned;
        }
        if (lower.endsWith("/chat/completions")) {
            return cleaned.substring(0, cleaned.length() - "/chat/completions".length()) + "/responses";
        }
        if (lower.endsWith("/completions")) {
            return cleaned.substring(0, cleaned.length() - "/completions".length()) + "/responses";
        }
        try {
            URI uri = URI.create(cleaned);
            String path = uri.getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) {
                return cleaned + "/v1/responses";
            }
            return cleaned + "/responses";
        } catch (IllegalArgumentException ignored) {
            return cleaned + "/responses";
        }
    }

    public static boolean isResponsesNativeModel(@Nullable String model) {
        if (model == null || model.isBlank()) return false;
        String lower = model.trim().toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < lower.length()) {
            lower = lower.substring(slash + 1);
        }
        return lower.startsWith("gpt-5")
                || lower.startsWith("gpt-6")
                || lower.startsWith("o1")
                || lower.startsWith("o3")
                || lower.startsWith("o4")
                || lower.startsWith("codex");
    }

    public static String stablePromptCacheKey(@Nullable String requestConversationId) {
        if (requestConversationId == null || requestConversationId.isBlank()) return "";
        return UUID.nameUUIDFromBytes(("smartbuilder:" + requestConversationId.trim()).getBytes(StandardCharsets.UTF_8)).toString();
    }

    public static int parseCachedPromptTokens(@Nullable JsonObject usage, int promptTokens) {
        if (usage == null) return 0;
        int cached = 0;
        if (usage.has("prompt_tokens_details") && usage.get("prompt_tokens_details").isJsonObject()) {
            JsonObject details = usage.getAsJsonObject("prompt_tokens_details");
            if (details.has("cached_tokens") && !details.get("cached_tokens").isJsonNull()) {
                cached = Math.max(cached, details.get("cached_tokens").getAsInt());
            }
        }
        if (usage.has("input_tokens_details") && usage.get("input_tokens_details").isJsonObject()) {
            JsonObject details = usage.getAsJsonObject("input_tokens_details");
            if (details.has("cached_tokens") && !details.get("cached_tokens").isJsonNull()) {
                cached = Math.max(cached, details.get("cached_tokens").getAsInt());
            }
        }
        if (usage.has("prompt_cache_hit_tokens") && !usage.get("prompt_cache_hit_tokens").isJsonNull()) {
            cached = Math.max(cached, usage.get("prompt_cache_hit_tokens").getAsInt());
        }
        if (usage.has("cache_read_input_tokens") && !usage.get("cache_read_input_tokens").isJsonNull()) {
            cached = Math.max(cached, usage.get("cache_read_input_tokens").getAsInt());
        }
        if (cached < 0) cached = 0;
        return promptTokens > 0 ? Math.min(promptTokens, cached) : cached;
    }

    private static boolean isActiveReasoningEffort(@Nullable String reasoningEffort) {
        if (reasoningEffort == null) return false;
        String trimmed = reasoningEffort.trim();
        return !trimmed.isEmpty()
                && !"default".equalsIgnoreCase(trimmed)
                && !"默认".equals(trimmed);
    }

    private static String hostCacheBucket(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            return (uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT)) + "://"
                    + (uri.getAuthority() == null ? endpoint : uri.getAuthority().toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return endpoint.toLowerCase(Locale.ROOT);
        }
    }

    private static boolean isClaudeModel(@Nullable String model) {
        return model != null && model.toLowerCase(Locale.ROOT).contains("claude");
    }

    static JsonObject buildResponsesPayload(
            ConnectionConfig config,
            String requestConversationId,
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64
    ) {
        JsonObject payload = new JsonObject();
        payload.addProperty("model", config.modelName().trim());
        boolean hasReasoning = isActiveReasoningEffort(config.reasoningEffort());
        if (hasReasoning) {
            JsonObject reasoning = new JsonObject();
            reasoning.addProperty("effort", config.reasoningEffort().trim());
            payload.add("reasoning", reasoning);
        } else if (!isResponsesNativeModel(config.modelName())) {
            payload.addProperty("temperature", config.temperature());
        }
        String cacheKey = stablePromptCacheKey(requestConversationId);
        if (!cacheKey.isEmpty()) {
            payload.addProperty("prompt_cache_key", cacheKey);
        }
        // Non-streaming Responses API preserves server-side prompt cache affinity across turns.
        payload.addProperty("stream", false);

        StringBuilder instructions = new StringBuilder();
        JsonArray inputArr = new JsonArray();
        for (ChatMessage msg : priorMessages) {
            String role = msg.role() == null ? "user" : msg.role();
            String content = msg.content() == null ? "" : msg.content();
            if ("system".equals(role) || "developer".equals(role)) {
                if (instructions.length() > 0) instructions.append("\n\n");
                instructions.append(content);
            } else {
                JsonObject item = new JsonObject();
                item.addProperty("role", role);
                item.addProperty("content", content);
                inputArr.add(item);
            }
        }
        if (instructions.length() > 0) {
            payload.addProperty("instructions", instructions.toString());
        }

        JsonObject userItem = new JsonObject();
        userItem.addProperty("role", "user");
        if (screenshotBase64 != null && !screenshotBase64.isEmpty()) {
            JsonArray parts = new JsonArray();
            JsonObject textPart = new JsonObject();
            textPart.addProperty("type", "input_text");
            textPart.addProperty("text", userText);
            parts.add(textPart);

            JsonObject imagePart = new JsonObject();
            imagePart.addProperty("type", "input_image");
            String mediaType = screenshotBase64.startsWith("/9j/") ? "image/jpeg" : "image/png";
            imagePart.addProperty("image_url", "data:" + mediaType + ";base64," + screenshotBase64);
            parts.add(imagePart);

            userItem.add("content", parts);
        } else {
            userItem.addProperty("content", userText);
        }
        inputArr.add(userItem);
        payload.add("input", inputArr);
        return payload;
    }

    static JsonObject buildChatCompletionsPayload(
            ConnectionConfig config,
            String requestConversationId,
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            boolean includePromptCacheKey
    ) {
        JsonObject payload = new JsonObject();
        String model = config.modelName().trim();
        payload.addProperty("model", model);
        payload.addProperty("temperature", config.temperature());
        if (isActiveReasoningEffort(config.reasoningEffort())) {
            payload.addProperty("reasoning_effort", config.reasoningEffort().trim());
        }
        if (includePromptCacheKey) {
            String cacheKey = stablePromptCacheKey(requestConversationId);
            if (!cacheKey.isEmpty()) {
                payload.addProperty("prompt_cache_key", cacheKey);
            }
        }
        payload.addProperty("stream", true);
        JsonObject streamOpts = new JsonObject();
        streamOpts.addProperty("include_usage", true);
        payload.add("stream_options", streamOpts);

        boolean claudeCacheControl = isClaudeModel(model);
        JsonArray messagesArr = new JsonArray();
        int lastPriorIdx = priorMessages.size() - 1;
        for (int i = 0; i < priorMessages.size(); i++) {
            ChatMessage msg = priorMessages.get(i);
            JsonObject m = new JsonObject();
            m.addProperty("role", msg.role());
            String content = msg.content() == null ? "" : msg.content();
            boolean markCacheBreakpoint = claudeCacheControl && (i == 0 || (lastPriorIdx > 0 && i == lastPriorIdx));
            if (markCacheBreakpoint) {
                JsonArray parts = new JsonArray();
                JsonObject textPart = new JsonObject();
                textPart.addProperty("type", "text");
                textPart.addProperty("text", content);
                JsonObject cc = new JsonObject();
                cc.addProperty("type", "ephemeral");
                textPart.add("cache_control", cc);
                parts.add(textPart);
                m.add("content", parts);
            } else {
                m.addProperty("content", content);
            }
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
            String mediaType = screenshotBase64.startsWith("/9j/") ? "image/jpeg" : "image/png";
            imageUrl.addProperty("url", "data:" + mediaType + ";base64," + screenshotBase64);
            imagePart.add("image_url", imageUrl);
            contentParts.add(imagePart);

            userMsgObj.add("content", contentParts);
        } else {
            userMsgObj.addProperty("content", userText);
        }
        messagesArr.add(userMsgObj);
        payload.add("messages", messagesArr);
        return payload;
    }

    static LlmCallResult parseResponsesJson(String respBody, int estPromptTokens, long elapsedMs, String endpoint) {
        String trimmed = respBody == null ? "" : respBody.trim();
        if (trimmed.isEmpty()) {
            throw new EmptyModelResponseException("", 0,
                    new LlmCallResult("", estPromptTokens, 0, false, elapsedMs, 0));
        }
        JsonObject body;
        try {
            body = JsonParser.parseString(trimmed).getAsJsonObject();
        } catch (Throwable parseErr) {
            SmartBuilderDebugLog.logSection("NON-JSON HTTP 200 RESPONSE (" + endpoint + ")", truncate(trimmed, 600));
            throw new RuntimeException("API 返回了非 JSON 内容（Responses 接口: " + endpoint + "，返回预览: " + truncate(trimmed, 120) + "）");
        }
        if (body.has("error") && !body.get("error").isJsonNull()) {
            throw new RuntimeException("API error: " + truncate(body.get("error").toString(), 240));
        }
        int promptTokens = estPromptTokens;
        int completionTokens = 0;
        int cachedPromptTokens = 0;
        boolean usageReported = false;
        if (body.has("usage") && body.get("usage").isJsonObject()) {
            JsonObject u = body.getAsJsonObject("usage");
            if (u.has("input_tokens") && !u.get("input_tokens").isJsonNull()) {
                promptTokens = u.get("input_tokens").getAsInt();
                usageReported = true;
            } else if (u.has("prompt_tokens") && !u.get("prompt_tokens").isJsonNull()) {
                promptTokens = u.get("prompt_tokens").getAsInt();
                usageReported = true;
            }
            if (u.has("output_tokens") && !u.get("output_tokens").isJsonNull()) {
                completionTokens = u.get("output_tokens").getAsInt();
                usageReported = true;
            } else if (u.has("completion_tokens") && !u.get("completion_tokens").isJsonNull()) {
                completionTokens = u.get("completion_tokens").getAsInt();
                usageReported = true;
            }
            cachedPromptTokens = parseCachedPromptTokens(u, promptTokens);
        }

        StringBuilder contentBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();
        if (body.has("output") && body.get("output").isJsonArray()) {
            for (JsonElement el : body.getAsJsonArray("output")) {
                if (!el.isJsonObject()) continue;
                JsonObject item = el.getAsJsonObject();
                String type = item.has("type") && item.get("type").isJsonPrimitive() ? item.get("type").getAsString() : "";
                if ("message".equals(type) && item.has("content") && item.get("content").isJsonArray()) {
                    for (JsonElement partEl : item.getAsJsonArray("content")) {
                        if (!partEl.isJsonObject()) continue;
                        JsonObject part = partEl.getAsJsonObject();
                        String pType = part.has("type") && part.get("type").isJsonPrimitive() ? part.get("type").getAsString() : "";
                        if (("output_text".equals(pType) || "text".equals(pType))
                                && part.has("text") && !part.get("text").isJsonNull()) {
                            contentBuilder.append(part.get("text").getAsString());
                        }
                    }
                } else if ("reasoning".equals(type) && item.has("summary") && item.get("summary").isJsonArray()) {
                    for (JsonElement sumEl : item.getAsJsonArray("summary")) {
                        if (sumEl.isJsonObject()) {
                            JsonObject sum = sumEl.getAsJsonObject();
                            if (sum.has("text") && !sum.get("text").isJsonNull()) {
                                reasoningBuilder.append(sum.get("text").getAsString());
                            }
                        }
                    }
                }
            }
        }
        if (contentBuilder.length() == 0 && body.has("output_text") && !body.get("output_text").isJsonNull()) {
            contentBuilder.append(body.get("output_text").getAsString());
        }
        if (reasoningBuilder.length() > 0) {
            SmartBuilderDebugLog.logSection("AI REASONING TRACE (" + reasoningBuilder.length() + " chars)",
                    truncate(reasoningBuilder.toString(), 2000));
        }

        String finalContent = contentBuilder.toString();
        if (!usageReported) {
            completionTokens = Math.max(1, (finalContent.length() + reasoningBuilder.length()) / 3);
        }
        LlmCallResult result = new LlmCallResult(finalContent, promptTokens, completionTokens, usageReported, elapsedMs, cachedPromptTokens);
        if (finalContent.isBlank()) {
            String reason = "";
            if (body.has("incomplete_details") && body.get("incomplete_details").isJsonObject()) {
                JsonObject inc = body.getAsJsonObject("incomplete_details");
                if (inc.has("reason") && !inc.get("reason").isJsonNull()) {
                    reason = inc.get("reason").getAsString();
                }
            }
            if (reason.isEmpty() && body.has("status") && !body.get("status").isJsonNull()) {
                reason = body.get("status").getAsString();
            }
            throw new EmptyModelResponseException(reason, reasoningBuilder.length(), result);
        }
        return result;
    }

    private static boolean shouldFallbackFromResponses(HttpFailure error) {
        int s = error.status();
        if (s == 404 || s == 405 || s == 501) return true;
        if (s == 400 || s == 422) {
            String msg = error.getMessage() == null ? "" : error.getMessage().toLowerCase(Locale.ROOT);
            return msg.contains("responses") || msg.contains("not found") || msg.contains("not supported")
                    || msg.contains("unsupported") || msg.contains("unknown path") || msg.contains("invalid url");
        }
        return false;
    }

    private static boolean shouldRetryWithoutCacheKey(HttpFailure error) {
        int s = error.status();
        if (s != 400 && s != 422) return false;
        String msg = error.getMessage() == null ? "" : error.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("prompt_cache_key") || msg.contains("additional properties")
                || msg.contains("extra_forbidden") || msg.contains("unrecognized request argument");
    }

    private static void logUsageTelemetry(String protocol, String model, LlmCallResult result) {
        double hitPct = result.promptTokens() > 0 ? (result.cachedPromptTokens() * 100.0) / result.promptTokens() : 0.0;
        SmartBuilderDebugLog.logInfo(String.format(Locale.ROOT,
                "[LLM Usage] protocol=%s model=%s prompt=%d cached=%d (%.1f%%) completion=%d reported=%s elapsed=%dms",
                protocol, model, result.promptTokens(), result.cachedPromptTokens(), hitPct,
                result.completionTokens(), result.usageReported(), result.elapsedMs()));
    }

    private CompletableFuture<LlmCallResult> sendChatCompletionDetailed(
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback
    ) {
        return sendChatCompletionDetailed(priorMessages, userText, screenshotBase64, progressCallback, conversationId);
    }

    private CompletableFuture<LlmCallResult> sendChatCompletionDetailed(
            List<ChatMessage> priorMessages, String userText, @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback, String requestConversationId
    ) {
        ConnectionConfig config = new ConnectionConfig(
                SmartBuilderConfig.CLIENT.apiEndpoint.get().trim(),
                resolveApiKey(SmartBuilderConfig.CLIENT.apiKey.get()),
                SmartBuilderConfig.CLIENT.modelName.get().trim(),
                SmartBuilderConfig.CLIENT.reasoningEffort.get().trim(),
                SmartBuilderConfig.CLIENT.temperature.get(),
                SmartBuilderConfig.CLIENT.requestTimeoutSeconds.get(),
                SmartBuilderConfig.CLIENT.preferResponsesApi.get()
        );
        return sendConfiguredCompletion(config, requestConversationId, priorMessages, userText, screenshotBase64, progressCallback, !masterMode);
    }

    public static CompletableFuture<LlmCallResult> sendConfiguredCompletion(
            ConnectionConfig config,
            String requestConversationId,
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback
    ) {
        return sendStaticCompletion(config, requestConversationId, priorMessages, userText, screenshotBase64, progressCallback, null, false);
    }

    private CompletableFuture<LlmCallResult> sendConfiguredCompletion(
            ConnectionConfig config,
            String requestConversationId,
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback,
            boolean trackAsActiveRequest
    ) {
        return sendStaticCompletion(config, requestConversationId, priorMessages, userText, screenshotBase64, progressCallback, this, trackAsActiveRequest);
    }

    private static CompletableFuture<LlmCallResult> sendStaticCompletion(
            ConnectionConfig config,
            String requestConversationId,
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            @Nullable Consumer<String> progressCallback,
            @Nullable OpenAiArchitectClient owner,
            boolean trackAsActiveRequest
    ) {
        String rawEndpoint = config.apiEndpoint() == null ? "" : config.apiEndpoint().trim();
        String apiKey = resolveApiKey(config.apiKey());
        String model = config.modelName() == null ? "" : config.modelName().trim();
        int effectiveTimeoutSec = Math.max(15, config.requestTimeoutSeconds());

        if (rawEndpoint.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("API Endpoint is empty. Configure it in API Settings."));
        }

        int estimatedPromptChars = userText != null ? userText.length() : 0;
        for (ChatMessage msg : priorMessages) {
            estimatedPromptChars += msg.content() != null ? msg.content().length() : 0;
        }
        final int estPromptTokens = Math.max(1, estimatedPromptChars / 3)
                + (screenshotBase64 != null && !screenshotBase64.isEmpty() ? 1000 : 0);

        CompletableFuture<LlmCallResult> request = new CompletableFuture<>();
        if (owner != null && trackAsActiveRequest) {
            owner.activeRequest.set(request);
            request.whenComplete((result, error) -> owner.activeRequest.compareAndSet(request, null));
            if (owner.cancelled) {
                request.cancel(true);
                return request;
            }
        }
        AtomicReference<CompletableFuture<HttpResponse<InputStream>>> httpFutureRef = new AtomicReference<>();
        AtomicReference<InputStream> streamRef = new AtomicReference<>();
        request.whenCompleteAsync((result, failure) -> {
            if (request.isCancelled()) {
                CompletableFuture<HttpResponse<InputStream>> inFlight = httpFutureRef.getAndSet(null);
                if (inFlight != null) inFlight.cancel(true);
                InputStream active = streamRef.getAndSet(null);
                if (active != null) {
                    try {
                        active.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }, IO_EXECUTOR);

        boolean explicitResponses = isResponsesEndpoint(rawEndpoint);
        String hostBucket = hostCacheBucket(rawEndpoint);
        boolean autoUpgradeToResponses = !explicitResponses
                && config.preferResponsesApi()
                && isResponsesNativeModel(model)
                && !RESPONSES_UNSUPPORTED_HOSTS.contains(hostBucket);
        boolean tryResponses = explicitResponses || autoUpgradeToResponses;

        CompletableFuture.supplyAsync(() -> {
            if (tryResponses) {
                String responsesEndpoint = deriveResponsesEndpoint(rawEndpoint);
                try {
                    LlmCallResult res = executeResponsesRequest(
                            config, responsesEndpoint, apiKey, requestConversationId, priorMessages, userText,
                            screenshotBase64, estPromptTokens, effectiveTimeoutSec, progressCallback,
                            request, httpFutureRef, streamRef
                    );
                    logUsageTelemetry("responses", model, res);
                    return res;
                } catch (HttpFailure hf) {
                    if (autoUpgradeToResponses && shouldFallbackFromResponses(hf)) {
                        RESPONSES_UNSUPPORTED_HOSTS.add(hostBucket);
                        SmartBuilderDebugLog.logInfo("Responses API unavailable at " + responsesEndpoint
                                + " (HTTP " + hf.status() + "); falling back to Chat Completions.");
                    } else {
                        throw hf;
                    }
                }
            }

            String chatEndpoint = normalizeChatCompletionsEndpoint(rawEndpoint);
            if (!chatEndpoint.equals(rawEndpoint)) {
                SmartBuilderDebugLog.logInfo("Normalized API endpoint: " + rawEndpoint + " -> " + chatEndpoint);
            }
            boolean includeCacheKey = !CACHE_KEY_UNSUPPORTED_ENDPOINTS.contains(chatEndpoint);
            try {
                LlmCallResult res = executeChatCompletionsRequest(
                        config, chatEndpoint, apiKey, requestConversationId, priorMessages, userText,
                        screenshotBase64, estPromptTokens, effectiveTimeoutSec, includeCacheKey, progressCallback,
                        request, httpFutureRef, streamRef
                );
                logUsageTelemetry("chat_completions", model, res);
                return res;
            } catch (HttpFailure hf) {
                if (includeCacheKey && shouldRetryWithoutCacheKey(hf)) {
                    CACHE_KEY_UNSUPPORTED_ENDPOINTS.add(chatEndpoint);
                    SmartBuilderDebugLog.logInfo("Endpoint " + chatEndpoint
                            + " rejected prompt_cache_key (HTTP " + hf.status() + "); retrying without prompt_cache_key.");
                    LlmCallResult res = executeChatCompletionsRequest(
                            config, chatEndpoint, apiKey, requestConversationId, priorMessages, userText,
                            screenshotBase64, estPromptTokens, effectiveTimeoutSec, false, progressCallback,
                            request, httpFutureRef, streamRef
                    );
                    logUsageTelemetry("chat_completions", model, res);
                    return res;
                }
                throw hf;
            }
        }, IO_EXECUTOR).whenComplete((result, failure) -> {
            if (failure == null) request.complete(result);
            else request.completeExceptionally(failure);
        });
        return request;
    }

    private static HttpResponse<InputStream> sendHttpPost(
            String endpoint,
            String apiKey,
            String requestConversationId,
            byte[] bodyBytes,
            String acceptHeader,
            int effectiveTimeoutSec,
            CompletableFuture<?> request,
            AtomicReference<CompletableFuture<HttpResponse<InputStream>>> httpFutureRef
    ) {
        if (request.isCancelled()) throw new CancellationException();
        URI endpointUri = URI.create(endpoint);
        SmartBuilderDebugLog.logInfo("HTTP POST " + endpoint
                + " (proxy=" + PROXY_SELECTOR.describeRoute(endpointUri) + ")");
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(endpointUri)
                .timeout(Duration.ofSeconds(effectiveTimeoutSec))
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("Accept", acceptHeader)
                .header("User-Agent", USER_AGENT)
                .header("X-Conversation-Id", requestConversationId)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
        if (!apiKey.isEmpty()) {
            reqBuilder.header("Authorization", "Bearer " + apiKey);
        }

        CompletableFuture<HttpResponse<InputStream>> httpFuture =
                HTTP_CLIENT.sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
        httpFutureRef.set(httpFuture);
        if (request.isCancelled()) {
            httpFuture.cancel(true);
            throw new CancellationException();
        }
        try {
            return httpFuture.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (request.isCancelled()) throw new CancellationException();
            throw new ConnectionFailure(new IOException("HTTP request interrupted", ie), true);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            if (cause instanceof IOException io) {
                throw new ConnectionFailure(io, isRequestStarted(io));
            }
            if (cause instanceof CancellationException ce) {
                throw ce;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause.getMessage(), cause);
        }
    }

    private static LlmCallResult executeResponsesRequest(
            ConnectionConfig config,
            String endpoint,
            String apiKey,
            String requestConversationId,
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            int estPromptTokens,
            int effectiveTimeoutSec,
            @Nullable Consumer<String> progressCallback,
            CompletableFuture<?> request,
            AtomicReference<CompletableFuture<HttpResponse<InputStream>>> httpFutureRef,
            AtomicReference<InputStream> streamRef
    ) {
        JsonObject payload = buildResponsesPayload(config, requestConversationId, priorMessages, userText, screenshotBase64);
        if (isActiveReasoningEffort(config.reasoningEffort())) {
            SmartBuilderDebugLog.logInfo("Using Responses API reasoning.effort=" + config.reasoningEffort().trim());
        }
        byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        long startMs = System.currentTimeMillis();
        boolean requestStarted = false;
        try {
            SmartBuilderDebugLog.logInfo("Opening Responses API connection to " + endpoint
                    + " (payload " + bodyBytes.length + " bytes, timeout " + effectiveTimeoutSec + "s)");
            report(progressCallback, "[STREAM]正在通过 Responses 缓存通道请求模型思考与输出...");
            HttpResponse<InputStream> response = sendHttpPost(
                    endpoint, apiKey, requestConversationId, bodyBytes,
                    "application/json, text/event-stream", effectiveTimeoutSec, request, httpFutureRef
            );
            requestStarted = true;
            InputStream responseStream = response.body();
            streamRef.set(responseStream);
            if (request.isCancelled()) throw new CancellationException();

            int status = response.statusCode();
            SmartBuilderDebugLog.logInfo("Received Responses HTTP status: " + status);
            if (status < 200 || status >= 300) {
                String errBody;
                try {
                    errBody = readAllUtf8(responseStream);
                } catch (IOException error) {
                    errBody = error.getMessage() == null ? "Unable to read error response" : error.getMessage();
                } finally {
                    streamRef.set(null);
                }
                SmartBuilderDebugLog.logSection("HTTP ERROR " + status + " (RESPONSES)", errBody);
                String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
                throw new HttpFailure(status, retryAfter, errBody);
            }

            String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            if (contentType.contains("text/event-stream")) {
                return parseResponsesSse(responseStream, estPromptTokens, startMs, endpoint, request, progressCallback);
            }
            String respBody = readAllUtf8(responseStream);
            streamRef.set(null);
            long elapsedMs = System.currentTimeMillis() - startMs;
            return parseResponsesJson(respBody, estPromptTokens, elapsedMs, endpoint);
        } catch (Throwable t) {
            if (!request.isCancelled()) SmartBuilderDebugLog.logError("Responses HTTP request failed", t);
            if (t instanceof IOException io) throw new ConnectionFailure(io, requestStarted || isRequestStarted(io));
            throw (t instanceof RuntimeException re) ? re : new RuntimeException(t.getMessage(), t);
        } finally {
            httpFutureRef.set(null);
            InputStream remaining = streamRef.getAndSet(null);
            if (remaining != null) {
                try {
                    remaining.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static LlmCallResult parseResponsesSse(
            InputStream responseStream,
            int estPromptTokens,
            long startMs,
            String endpoint,
            CompletableFuture<?> request,
            @Nullable Consumer<String> progressCallback
    ) throws IOException {
        StringBuilder contentBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();
        JsonObject completedResponse = null;
        long lastReportMs = System.currentTimeMillis();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(responseStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (request.isCancelled()) throw new CancellationException();
                String trimmed = line.trim();
                if (!trimmed.startsWith("data:")) continue;
                String data = trimmed.substring(5).trim();
                if ("[DONE]".equals(data) || data.isEmpty()) continue;
                try {
                    JsonObject ev = JsonParser.parseString(data).getAsJsonObject();
                    String type = ev.has("type") && ev.get("type").isJsonPrimitive() ? ev.get("type").getAsString() : "";
                    if ("response.output_text.delta".equals(type) && ev.has("delta") && !ev.get("delta").isJsonNull()) {
                        contentBuilder.append(ev.get("delta").getAsString());
                    } else if ("response.reasoning_summary_text.delta".equals(type) && ev.has("delta") && !ev.get("delta").isJsonNull()) {
                        reasoningBuilder.append(ev.get("delta").getAsString());
                    } else if (("response.completed".equals(type) || "response.incomplete".equals(type))
                            && ev.has("response") && ev.get("response").isJsonObject()) {
                        completedResponse = ev.getAsJsonObject("response");
                    }
                } catch (Exception ignored) {
                }
                long now = System.currentTimeMillis();
                if (now - lastReportMs >= 2000) {
                    lastReportMs = now;
                    if (contentBuilder.length() > 0) {
                        report(progressCallback, "[STREAM]正在接收输出... 已生成 " + contentBuilder.length() + " 字");
                    } else if (reasoningBuilder.length() > 0) {
                        report(progressCallback, "[STREAM]AI 深度思考中... 已思考 " + reasoningBuilder.length() + " 字");
                    }
                }
            }
        }
        long elapsedMs = System.currentTimeMillis() - startMs;
        if (completedResponse != null) {
            LlmCallResult parsed = parseResponsesJson(completedResponse.toString(), estPromptTokens, elapsedMs, endpoint);
            if (!parsed.content().isBlank() || contentBuilder.length() == 0) {
                return parsed;
            }
            return new LlmCallResult(contentBuilder.toString(), parsed.promptTokens(), parsed.completionTokens(),
                    parsed.usageReported(), elapsedMs, parsed.cachedPromptTokens());
        }
        String text = contentBuilder.toString();
        int completionTokens = Math.max(1, (text.length() + reasoningBuilder.length()) / 3);
        LlmCallResult res = new LlmCallResult(text, estPromptTokens, completionTokens, false, elapsedMs, 0);
        if (text.isBlank()) {
            throw new EmptyModelResponseException("", reasoningBuilder.length(), res);
        }
        return res;
    }

    private static LlmCallResult executeChatCompletionsRequest(
            ConnectionConfig config,
            String endpoint,
            String apiKey,
            String requestConversationId,
            List<ChatMessage> priorMessages,
            String userText,
            @Nullable String screenshotBase64,
            int estPromptTokens,
            int effectiveTimeoutSec,
            boolean includePromptCacheKey,
            @Nullable Consumer<String> progressCallback,
            CompletableFuture<?> request,
            AtomicReference<CompletableFuture<HttpResponse<InputStream>>> httpFutureRef,
            AtomicReference<InputStream> streamRef
    ) {
        JsonObject payload = buildChatCompletionsPayload(
                config, requestConversationId, priorMessages, userText, screenshotBase64, includePromptCacheKey
        );
        if (isActiveReasoningEffort(config.reasoningEffort())) {
            SmartBuilderDebugLog.logInfo("Using reasoning_effort=" + config.reasoningEffort().trim());
        }
        byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        long startMs = System.currentTimeMillis();
        boolean requestStarted = false;
        try {
            SmartBuilderDebugLog.logInfo("Opening streaming HttpClient connection to " + endpoint
                    + " (payload " + bodyBytes.length + " bytes, timeout " + effectiveTimeoutSec + "s)");
            HttpResponse<InputStream> response = sendHttpPost(
                    endpoint, apiKey, requestConversationId, bodyBytes,
                    "text/event-stream, application/json", effectiveTimeoutSec, request, httpFutureRef
            );
            requestStarted = true;
            InputStream responseStream = response.body();
            streamRef.set(responseStream);
            if (request.isCancelled()) throw new CancellationException();

            int status = response.statusCode();
            SmartBuilderDebugLog.logInfo("Received HTTP status: " + status);

            if (status < 200 || status >= 300) {
                String errBody;
                try {
                    errBody = readAllUtf8(responseStream);
                } catch (IOException error) {
                    errBody = error.getMessage() == null ? "Unable to read error response" : error.getMessage();
                } finally {
                    streamRef.set(null);
                }
                SmartBuilderDebugLog.logSection("HTTP ERROR " + status, errBody);
                String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
                throw new HttpFailure(status, retryAfter, errBody);
            }

            report(progressCallback, "[STREAM]已连接服务器 (HTTP 200)，等待模型输出...");

            StringBuilder contentBuilder = new StringBuilder();
            StringBuilder reasoningBuilder = new StringBuilder();
            StringBuilder rawFallback = new StringBuilder();
            boolean isSse = false;
            String finishReason = "";
            boolean usageReported = false;
            int promptTokens = estPromptTokens;
            int completionTokens = 0;
            int cachedPromptTokens = 0;
            long lastReportMs = System.currentTimeMillis();

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(responseStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (request.isCancelled()) throw new CancellationException();
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;

                    if (trimmed.startsWith("data:")) {
                        isSse = true;
                        String data = trimmed.substring(5).trim();
                        if ("[DONE]".equals(data)) break;
                        try {
                            JsonObject chunk = JsonParser.parseString(data).getAsJsonObject();
                            if (chunk.has("usage") && chunk.get("usage").isJsonObject()) {
                                JsonObject u = chunk.getAsJsonObject("usage");
                                if (u.has("prompt_tokens") && !u.get("prompt_tokens").isJsonNull()) {
                                    promptTokens = u.get("prompt_tokens").getAsInt();
                                    usageReported = true;
                                }
                                if (u.has("completion_tokens") && !u.get("completion_tokens").isJsonNull()) {
                                    completionTokens = u.get("completion_tokens").getAsInt();
                                    usageReported = true;
                                }
                                cachedPromptTokens = Math.max(cachedPromptTokens, parseCachedPromptTokens(u, promptTokens));
                            }
                            JsonArray choices = chunk.getAsJsonArray("choices");
                            if (choices != null && !choices.isEmpty()) {
                                JsonObject c0 = choices.get(0).getAsJsonObject();
                                if (c0.has("finish_reason") && !c0.get("finish_reason").isJsonNull()) {
                                    finishReason = c0.get("finish_reason").getAsString();
                                }
                                JsonObject delta = c0.has("delta") && c0.get("delta").isJsonObject()
                                        ? c0.getAsJsonObject("delta") : null;
                                if (delta != null) {
                                    if (delta.has("reasoning_content") && !delta.get("reasoning_content").isJsonNull()) {
                                        reasoningBuilder.append(delta.get("reasoning_content").getAsString());
                                    }
                                    if (delta.has("content") && !delta.get("content").isJsonNull()) {
                                        contentBuilder.append(delta.get("content").getAsString());
                                    }
                                }
                            }
                        } catch (Exception ignored) {
                            // Ignore keep-alive or non-JSON SSE comments
                        }

                        long now = System.currentTimeMillis();
                        if (now - lastReportMs >= 2000) {
                            lastReportMs = now;
                            if (contentBuilder.length() > 0) {
                                report(progressCallback, "[STREAM]正在接收输出... 已生成 " + contentBuilder.length() + " 字");
                            } else if (reasoningBuilder.length() > 0) {
                                report(progressCallback, "[STREAM]AI 深度思考中... 已思考 " + reasoningBuilder.length() + " 字");
                            }
                        }
                    } else if (!isSse) {
                        rawFallback.append(line).append("\n");
                    }
                }
            }

            if (reasoningBuilder.length() > 0) {
                SmartBuilderDebugLog.logSection("AI REASONING TRACE (" + reasoningBuilder.length() + " chars)",
                        truncate(reasoningBuilder.toString(), 2000));
            }

            long elapsedMs = System.currentTimeMillis() - startMs;
            if (isSse) {
                String finalContent = contentBuilder.toString();
                if (!usageReported) {
                    completionTokens = Math.max(1, (finalContent.length() + reasoningBuilder.length()) / 3);
                }
                var result = new LlmCallResult(finalContent, promptTokens, completionTokens, usageReported, elapsedMs, cachedPromptTokens);
                if (finalContent.isBlank()) {
                    throw new EmptyModelResponseException(finishReason, reasoningBuilder.length(), result);
                }
                return result;
            }

            // Non-streaming JSON fallback
            String respBody = rawFallback.toString().trim();
            if (respBody.isEmpty()) {
                throw new EmptyModelResponseException("", 0,
                        new LlmCallResult("", promptTokens, 0, false, elapsedMs, 0));
            }
            JsonObject body;
            try {
                body = JsonParser.parseString(respBody).getAsJsonObject();
            } catch (Throwable parseErr) {
                SmartBuilderDebugLog.logSection("NON-JSON HTTP 200 RESPONSE (" + endpoint + ")", truncate(respBody, 600));
                throw new RuntimeException("API 返回了非 JSON 内容（请检查 API 地址是否为有效的 OpenAI Chat Completions 接口，当前请求: "
                        + endpoint + "，返回预览: " + truncate(respBody, 120) + "）");
            }
            if (body.has("usage") && body.get("usage").isJsonObject()) {
                JsonObject u = body.getAsJsonObject("usage");
                if (u.has("prompt_tokens") && !u.get("prompt_tokens").isJsonNull()) {
                    promptTokens = u.get("prompt_tokens").getAsInt();
                    usageReported = true;
                }
                if (u.has("completion_tokens") && !u.get("completion_tokens").isJsonNull()) {
                    completionTokens = u.get("completion_tokens").getAsInt();
                    usageReported = true;
                }
                cachedPromptTokens = Math.max(cachedPromptTokens, parseCachedPromptTokens(u, promptTokens));
            }
            JsonArray choices = body.getAsJsonArray("choices");
            if (choices == null && body.has("error")) {
                throw new RuntimeException("API error: " + truncate(body.get("error").toString(), 240));
            }
            JsonObject choice = choices == null || choices.isEmpty() ? new JsonObject() : choices.get(0).getAsJsonObject();
            JsonObject message = choice.getAsJsonObject("message");
            String msgContent = message != null && message.has("content") && !message.get("content").isJsonNull()
                    ? message.get("content").getAsString() : "";
            if (msgContent.isBlank()) {
                String reason = choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()
                        ? choice.get("finish_reason").getAsString() : "";
                throw new EmptyModelResponseException(reason, 0,
                        new LlmCallResult("", promptTokens, completionTokens, usageReported, elapsedMs, cachedPromptTokens));
            }
            if (!usageReported) {
                completionTokens = Math.max(1, msgContent.length() / 3);
            }
            return new LlmCallResult(msgContent, promptTokens, completionTokens, usageReported, elapsedMs, cachedPromptTokens);
        } catch (Throwable t) {
            if (!request.isCancelled()) SmartBuilderDebugLog.logError("HTTP request failed", t);
            if (t instanceof IOException io) throw new ConnectionFailure(io, requestStarted || isRequestStarted(io));
            throw (t instanceof RuntimeException re) ? re : new RuntimeException(t.getMessage(), t);
        } finally {
            httpFutureRef.set(null);
            InputStream remaining = streamRef.getAndSet(null);
            if (remaining != null) {
                try {
                    remaining.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String readAllUtf8(@Nullable InputStream is) throws Exception {
        if (is == null) return "";
        try (InputStream in = is; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toString(StandardCharsets.UTF_8);
        }
    }

    public void resetHistory() {
        synchronized (this.history) {
            this.history.clear();
            this.latestShapeJson = null;
            this.conversationId = newConversationId();
            this.history.add(new ChatMessage("system", masterMode
                    ? MasterArchitectAgent.buildMasterSystemPrompt(innerBox, soloMode, worldContextJson)
                    : buildShapeSystemPrompt()));
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
