package com.smartbuilder.ai;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Autonomous Master Architect Agent (unlocked by the Nether Star Master Builder Wand).
 *
 * Implements a mature multi-stage procedural architecture workflow:
 * 1. Delimited raw JavaScript protocol (NO JSON-string escaping of code!)
 * 2. 6-Stage procedural pipeline prompt: Terrain/Terraces -> Foundations/Access ->
 *    Primary Architecture -> Roofs/Silhouettes -> Weathering/Foliage -> Lighting/Details
 * 3. Execution inside sandboxed Mozilla Rhino ES6 + ArchLib standard library
 * 4. Automated local VoxelDiagnostics (MC walkability BFS + floating + lighting checks)
 * 5. Autonomous Self-Critique & Repair refinement loop (up to configurable N passes).
 */
public final class MasterArchitectAgent {

    private static final Pattern CODE_FENCE_PATTERN = Pattern.compile("```(?:js|javascript)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    private MasterArchitectAgent() {}

    public static String buildMasterSystemPrompt(SelectionBox innerBox, boolean soloMode, String worldContextJson) {
        String contextSection = soloMode
                ? "BUILD MODE: STANDALONE INNER-BOX ONLY (build freely inside the box starting from base y=0, or sculpt your own dramatic island/mountain terrain inside [0, SX-1] x [0, SY-1] x [0, SZ-1]!)"
                : "World Context JSON (ground heights already ignore trees/leaves):\n" + worldContextJson;

        String groundingRule = soloMode
                ? "Ground all structures solidly on base y=0 or on sculpted terrain terraces. Never leave unintended floating blocks."
                : "NEVER float! Root all foundations, stilts, bridges, and retaining walls cleanly into groundY(x, z) using pillarDown(...) or stone retaining walls.";

        return """
                You are a GRANDMASTER Minecraft 3D Procedural Architect Agent (Master Builder Wand — Full ES6 JavaScript + ArchLib).
                You write clean, modular, multi-function ES6 JavaScript to sculpt monumental, richly detailed 3D voxel architecture!
                Do NOT name raw Minecraft block IDs; instead assign rich semantic part tags (12-25+ distinct tags like "cliff_stone", "mossy_stone", "foundation", "wall_plaster", "wall_weathered", "frame_dark", "roof_main", "roof_trim", "stair_stone", "bridge_deck", "sakura_leaves", "pine_leaves", "glow_warm", "window") so Stage 2 paints them into breathtaking modpack/vanilla palettes.
                
                INNER BOX BOUNDS: X in [0, %d], Y in [0, %d], Z in [0, %d].
                Global constants: SX = %d, SY = %d, SZ = %d, PI = Math.PI.
                
                %s
                
                FULL ES6 JAVASCRIPT + ARCHLIB PROCEDURAL API:
                - Base Voxel Primitives:
                  * set(x,y,z,tag) / box(x1,y1,z1,x2,y2,z2,tag) / hollowBox(x1,y1,z1,x2,y2,z2,tag) / clear(x1,y1,z1,x2,y2,z2)
                  * pillar(x,y,z,tag,axis)  | pillarDown(x,startY,z,tag)
                  * stairs(x,y,z,tag,facing,half)  // facing: "north"|"south"|"east"|"west", half: "bottom"|"top"
                  * slab(x,y,z,tag,half)  | wall(x,y,z,tag)  | fence(x,y,z,tag)
                  * trapdoor(x,y,z,tag,facing,open,half)  | door(x,y,z,tag,facing)
                  * glass(x,y,z,tag)  | pane(x,y,z,tag)  | leaves(x,y,z,tag)  | carpet(x,y,z,tag)
                  * lantern(x,y,z,hanging,tag)  | torch(x,y,z)  | glow(x,y,z,tag)  | chain(x,y,z)  | pot(x,y,z)  | water(x,y,z)
                  * decor(x,y,z,kind,facing)  // campfire, barrel, chest, bookshelf, furnace, anvil, lectern, bell, cauldron, etc.
                - Terrain & Smooth Noise / Math:
                  * groundY(x,z), isWater(x,z)
                  * perlin2(x,z), fbm2(x,z,octaves,scale), fbm3(x,y,z,octaves,scale), hash(x,y,z), lerp(a,b,t), smoothstep(e0,e1,x), clamp(v,lo,hi), dist2(x1,z1,x2,z2), dist3(...)
                - High-Level ArchLib Macros (USE THESE for monumental scale & curves!):
                  * cylinder(cx, y1, y2, cz, rx, rz, tag, hollow)
                  * cone(cx, yBase, cz, rBase, height, tag, hollow)
                  * dome(cx, cy, cz, r, tag, hollow)
                  * line3d(x1, y1, z1, x2, y2, z2, tag)
                  * arch(x1, y, z1, x2, z2, height, tag)
                  * catenary(x1, y1, z1, x2, y2, z2, sag, tag)  // suspension bridges / hanging chains ("chain")
                  * stairsLine(x1, y1, z1, x2, y2, z2, width, tag)  // auto-oriented walkable staircases with headroom!
                  * gableRoof(x1, yBase, z1, x2, z2, overhang, ridgeAxis, roofTag, trimTag)  // ridgeAxis: "x"|"z"
                  * pagodaRoof(cx, yBase, cz, rx, rz, height, curve, roofTag, trimTag)  // curved Chinese flying-eaves roof!
                  * spiralStair(cx, y1, y2, cz, radius, stepTag, coreTag)
                  * tree(x, y, z, style, height, trunkTag, leafTag)  // style: "pine"|"sakura"|"oak"|"willow"
                  * waterfall(x, yTop, yBottom, z, width)
                  * scatter(x1, y1, z1, x2, y2, z2, fromTag, toTag, prob, scale)  // smooth noise weathering/moss!
                
                6-STAGE ARCHITECTURAL PIPELINE (structure your JS into clean modular functions!):
                1. buildTerrainAndTerraces(): Sculpt hills/cliffs/courtyard terraces or level foundation pads.
                2. buildFoundationsAndAccess(): Retaining walls, grand staircases (stairsLine), bridges (catenary/arch), docks/gates. Ensure Minecraft walkability (step up<=1, headroom>=2)!
                3. buildPrimaryArchitecture(): Multi-tiered halls, towers, courtyards, colonnades, recessed windows, balconies.
                4. buildRoofsAndSilhouettes(): Dramatic layered roofs (pagodaRoof / gableRoof / dome / cone), spires, overhanging eaves.
                5. buildWeatheringAndFoliage(): Use scatter() for mossy/cracked stone variation; plant pine/sakura/oak trees, ivy leaves, waterfalls/ponds.
                6. buildLightingAndDetails(): Hanging lanterns on chains, warm glow accents under eaves & paths, decor furniture, flower pots.
                
                CRITICAL RULES:
                - %s
                - Keep ALL coordinates strictly inside [0, SX-1], [0, SY-1], [0, SZ-1].
                - Write RICH, SUBSTANTIAL, MODULAR JavaScript (150-450+ lines is encouraged for complex builds!).
                - JS Compatibility: use standard `var`/`let` and simple indexed `for (var i = 0; i < arr.length; i++)` loops; avoid `for (const [a,b] of ...)` destructuring, optional chaining `?.`, and spread `{...obj}`.
                
                OUTPUT FORMAT (STRICT — NO JSON-ESCAPED CODE!):
                ===META===
                {"title": "Poetic architectural name", "summary": "Concise architectural overview in the user's language"}
                ===PLAN===
                Brief 4-6 bullet macro layout plan (axes, terraces, focal landmark, circulation, material hierarchy).
                ===CODE===
                ```js
                // Complete, directly executable ES6 JavaScript calling your 6 modular stage functions!
                ```
                """.formatted(
                innerBox.sizeX() - 1, innerBox.sizeY() - 1, innerBox.sizeZ() - 1,
                innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ(),
                contextSection,
                groundingRule
        );
    }

    public static String buildMasterFollowUpSystemPrompt(String conversationId, SelectionBox innerBox) {
        return """
                You are the Master Architect Agent continuing session %s (INNER BOX: SX=%d, SY=%d, SZ=%d, full ES6 JS + ArchLib).
                Update the complete JavaScript architecture program according to the player's latest instruction (and optional screenshot).
                Keep using the exact same delimited output format:
                ===META===
                {"title": "...", "summary": "..."}
                ===CODE===
                ```js
                // Complete updated ES6 JavaScript
                ```
                """.formatted(conversationId, innerBox.sizeX(), innerBox.sizeY(), innerBox.sizeZ());
    }

    public record ParsedAgentOutput(String title, String summary, String code) {}

    public static ParsedAgentOutput parseDelimitedOutput(String raw) {
        String title = "Master Architecture";
        String summary = "Generated by Master Architect Agent.";

        // 1. Extract META json if present
        int metaIdx = raw.indexOf("===META===");
        int planIdx = raw.indexOf("===PLAN===");
        int codeIdx = raw.indexOf("===CODE===");

        if (metaIdx >= 0) {
            int metaEnd = raw.length();
            if (planIdx > metaIdx) metaEnd = Math.min(metaEnd, planIdx);
            if (codeIdx > metaIdx) metaEnd = Math.min(metaEnd, codeIdx);
            String metaChunk = raw.substring(metaIdx + "===META===".length(), metaEnd).trim();
            try {
                String jsonStr = BlueprintDslCompiler.extractJsonObject(metaChunk);
                JsonObject meta = JsonParser.parseString(jsonStr).getAsJsonObject();
                if (meta.has("title")) title = meta.get("title").getAsString();
                if (meta.has("summary")) summary = meta.get("summary").getAsString();
            } catch (Exception ignored) {
                // Keep defaults if META JSON is malformed
            }
        }

        // 2. Extract raw JS code block (never JSON-escaped!)
        String codeSearchArea = codeIdx >= 0 ? raw.substring(codeIdx + "===CODE===".length()) : raw;
        Matcher m = CODE_FENCE_PATTERN.matcher(codeSearchArea);
        String code;
        if (m.find()) {
            code = m.group(1).trim();
        } else if (codeIdx >= 0) {
            code = codeSearchArea.trim();
        } else {
            // Fallback: maybe the model still replied with legacy JSON {"script": "..."}
            String jsonText = BlueprintDslCompiler.extractJsonObject(raw);
            JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();
            if (root.has("title")) title = root.get("title").getAsString();
            if (root.has("summary")) summary = root.get("summary").getAsString();
            if (!root.has("script")) {
                throw new RuntimeException("Master Agent response missing ===CODE=== block and missing legacy 'script' field.");
            }
            code = root.get("script").getAsString();
        }

        if (code.isBlank()) {
            throw new RuntimeException("Master Agent produced empty JavaScript code.");
        }
        return new ParsedAgentOutput(title, summary, code);
    }

    /**
     * Runs the autonomous Master Architect Agent loop:
     * Initial generation -> Sandboxed Rhino execution -> Local VoxelDiagnostics ->
     * Automatic Self-Critique & Repair (up to masterAgentMaxRefinements passes).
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
        int maxRefinements = Math.max(0, Math.min(2, SmartBuilderConfig.CLIENT.masterAgentMaxRefinements.get()));
        // Allow up to 2 automatic syntax/runtime self-heal retries on top of architectural polish passes
        return executePass(client, baseMessages, userText, screenshotBase64, innerBox, level, progressCallback, 0, maxRefinements, 0);
    }

    private static CompletableFuture<OpenAiArchitectClient.ShapePlan> executePass(
            OpenAiArchitectClient client,
            List<OpenAiArchitectClient.ChatMessage> messages,
            String userText,
            @Nullable String screenshotBase64,
            SelectionBox innerBox,
            @Nullable Level level,
            @Nullable Consumer<String> progressCallback,
            int polishIndex,
            int maxRefinements,
            int errorRetries
    ) {
        String passLabel = (polishIndex == 0 && errorRetries == 0)
                ? "[大师Agent 1/" + (maxRefinements + 1) + "] 宏观规划与 6 阶段模块化建模中..."
                : (errorRetries > 0
                        ? "[大师Agent 自动修复 " + errorRetries + "/2] 正在修复脚本错误..."
                        : "[大师Agent " + (polishIndex + 1) + "/" + (maxRefinements + 1) + "] 正在根据体检报告自主精雕细节...");
        if (progressCallback != null) progressCallback.accept(passLabel);

        return client.sendRawCompletion(messages, userText, (polishIndex == 0 && errorRetries == 0) ? screenshotBase64 : null, progressCallback)
                .thenCompose(rawAssistant -> {
                    SmartBuilderDebugLog.logSection("MASTER AGENT PASS (polish=" + polishIndex + ", errRetry=" + errorRetries + ") RAW OUTPUT", rawAssistant);

                    ParsedAgentOutput parsed;
                    try {
                        parsed = parseDelimitedOutput(rawAssistant);
                    } catch (Throwable parseErr) {
                        if (errorRetries < 2) {
                            if (progressCallback != null) {
                                progressCallback.accept("[大师Agent] 输出格式异常，正在自动重试修正: " + parseErr.getMessage());
                            }
                            List<OpenAiArchitectClient.ChatMessage> nextMsgs = new ArrayList<>(messages);
                            nextMsgs.add(new OpenAiArchitectClient.ChatMessage("user", userText));
                            nextMsgs.add(new OpenAiArchitectClient.ChatMessage("assistant", rawAssistant));
                            String retryPrompt = "Your previous response could not be parsed (" + parseErr.getMessage()
                                    + "). Output strictly using ===META===, ===CODE=== and a ```js ... ``` block.";
                            return executePass(client, nextMsgs, retryPrompt, null, innerBox, level, progressCallback, polishIndex, maxRefinements, errorRetries + 1);
                        }
                        return CompletableFuture.failedFuture(parseErr);
                    }

                    SmartBuilderDebugLog.logSection("MASTER AGENT JS CODE (" + parsed.code().length() + " chars)", parsed.code());
                    if (progressCallback != null) {
                        progressCallback.accept("[大师Agent] 正在 Rhino JS 沙箱中执行架构脚本（" + parsed.code().length() + " 字符）...");
                    }

                    VoxelScriptEngine.ScriptResult result;
                    try {
                        result = RhinoArchitectEngine.execute(parsed.code(), innerBox, level);
                    } catch (Throwable jsErr) {
                        SmartBuilderDebugLog.logError("Master Agent Rhino JS runtime error (polish=" + polishIndex + ", errRetry=" + errorRetries + ")", jsErr);
                        if (errorRetries < 2) {
                            if (progressCallback != null) {
                                progressCallback.accept("[大师Agent] 脚本运行出错，正在自动修复 Bug: " + jsErr.getMessage());
                            }
                            List<OpenAiArchitectClient.ChatMessage> nextMsgs = new ArrayList<>(messages);
                            nextMsgs.add(new OpenAiArchitectClient.ChatMessage("user", userText));
                            nextMsgs.add(new OpenAiArchitectClient.ChatMessage("assistant", rawAssistant));
                            String snippet = extractErrorContext(parsed.code(), jsErr.getMessage());
                            String fixPrompt = "Your JavaScript threw a Rhino error during execution:\n"
                                    + jsErr.getMessage()
                                    + (snippet.isEmpty() ? "" : "\nOffending code context:\n" + snippet)
                                    + "\nFix the bug (use simple `var` and standard indexed `for (var i = 0; ...)` loops, no `const` redeclarations or `for-of` destructuring) and return the COMPLETE corrected ===META=== and ===CODE=== ```js``` script.";
                            return executePass(client, nextMsgs, fixPrompt, null, innerBox, level, progressCallback, polishIndex, maxRefinements, errorRetries + 1);
                        }
                        return CompletableFuture.failedFuture(new RuntimeException("Rhino JS error: " + jsErr.getMessage(), jsErr));
                    }

                    // Run local automated voxel diagnostics!
                    VoxelDiagnostics.Report report = VoxelDiagnostics.analyze(result, innerBox);
                    SmartBuilderDebugLog.logSection("MASTER AGENT DIAGNOSTICS (polish=" + polishIndex + ")", report.toAgentPromptReport());
                    if (progressCallback != null) {
                        progressCallback.accept("[大师Agent] " + report.toChineseHudSummary());
                    }

                    // Decide whether to trigger autonomous self-critique & refinement pass
                    if (polishIndex < maxRefinements && (report.hasMajorIssues() || result.voxels().isEmpty())) {
                        if (progressCallback != null) {
                            progressCallback.accept("[大师Agent] 检测到 " + report.issues().size() + " 项可优化问题，启动自动精修循环...");
                        }
                        List<OpenAiArchitectClient.ChatMessage> nextMsgs = new ArrayList<>(messages);
                        nextMsgs.add(new OpenAiArchitectClient.ChatMessage("user", userText));
                        nextMsgs.add(new OpenAiArchitectClient.ChatMessage("assistant", rawAssistant));
                        String critiquePrompt = "Automated Voxel Inspector evaluated your build:\n"
                                + report.toAgentPromptReport()
                                + "\nRefine and upgrade your JavaScript to fix every listed issue, enrich architectural detail (roof overhangs, weathering scatter, trees, warm lighting, walkable stairs), and return the COMPLETE updated ===META=== and ===CODE=== ```js``` script.";
                        return executePass(client, nextMsgs, critiquePrompt, null, innerBox, level, progressCallback, polishIndex + 1, maxRefinements, 0);
                    }

                    String enrichedSummary = parsed.summary() + " [" + report.toChineseHudSummary() + "]";
                    return CompletableFuture.completedFuture(new OpenAiArchitectClient.ShapePlan(
                            parsed.title(),
                            enrichedSummary,
                            parsed.code(),
                            result,
                            null
                    ));
                });
    }

    private static String extractErrorContext(String code, @Nullable String errMsg) {
        if (errMsg == null) return "";
        Matcher m = Pattern.compile("#(\\d+)").matcher(errMsg);
        if (!m.find()) return "";
        int lineNum = Integer.parseInt(m.group(1));
        String[] lines = code.split("\\r?\\n");
        if (lineNum < 1 || lineNum > lines.length) return "";
        int start = Math.max(1, lineNum - 3);
        int end = Math.min(lines.length, lineNum + 3);
        StringBuilder sb = new StringBuilder();
        for (int ln = start; ln <= end; ln++) {
            sb.append(ln == lineNum ? ">> " : "   ").append(ln).append(": ").append(lines[ln - 1]).append("\n");
        }
        return sb.toString();
    }
}
