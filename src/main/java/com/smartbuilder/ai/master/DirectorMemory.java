package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.smartbuilder.ai.OpenAiArchitectClient.ChatMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Append-only conversation transcript + query deduplication memory for Master Architect runs.
 * Preserves an immutable byte-for-byte message prefix across turns to maximize LLM prompt-cache hits,
 * compacting only when cumulative transcript tokens exceed a high ceiling.
 */
final class DirectorMemory {
    static final int COMPACTION_TOKEN_THRESHOLD = 60_000;
    static final int RESTORE_TRANSCRIPT_MAX_TOKENS = 45_000;

    private record Page(String text, int hits) {}
    private final LinkedHashMap<JsonObject, Page> reads = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashMap<String, String> errors = new LinkedHashMap<>();
    private final List<ChatMessage> transcript = new ArrayList<>();
    private int quietTurns;
    private int reused;
    private int transcriptCost;
    private String lastAction = "";

    private static String clip(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    // Conservative token estimate for mixed JS, Latin and Chinese.
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        int units = 0;
        for (int i = 0; i < text.length(); i++) units += text.charAt(i) < 128 ? 1 : 4;
        return 8 + units / 3;
    }

    private static int cost(String text) {
        return estimateTokens(text);
    }

    void loadTranscript(List<ChatMessage> restored) {
        if (restored == null || restored.isEmpty() || (restored.size() & 1) != 0) return;
        int totalCost = 0;
        for (int i = 0; i < restored.size(); i++) {
            ChatMessage msg = restored.get(i);
            if (msg == null || msg.content() == null) return;
            String expectedRole = (i & 1) == 0 ? "user" : "assistant";
            if (!expectedRole.equals(msg.role())) return;
            totalCost += cost(msg.content());
            if (totalCost > RESTORE_TRANSCRIPT_MAX_TOKENS) return;
        }
        transcript.clear();
        transcript.addAll(restored);
        transcriptCost = totalCost;
    }

    boolean hasTranscript() {
        return !transcript.isEmpty();
    }

    int estimatedTranscriptTokens() {
        return transcriptCost;
    }

    boolean needsCompaction() {
        return !transcript.isEmpty() && transcriptCost >= COMPACTION_TOKEN_THRESHOLD;
    }

    void compactTranscript() {
        transcript.clear();
        transcriptCost = 0;
    }

    List<ChatMessage> transcriptSnapshot() {
        return List.copyOf(transcript);
    }

    void appendHistory(List<ChatMessage> messages) { messages.addAll(transcript); }

    void remember(String exactUserText, String exactAssistantReply) {
        String userText = exactUserText == null ? "" : exactUserText;
        String replyText = exactAssistantReply == null ? "" : exactAssistantReply;
        transcript.add(new ChatMessage("user", userText));
        transcript.add(new ChatMessage("assistant", replyText));
        transcriptCost += cost(userText) + cost(replyText);
        reused = 0;
    }

    void failed(String id, String message) {
        reads.clear();
        quietTurns = 0;
        errors.put(id, clip(message, 480));
        while (errors.size() > 5) errors.remove(errors.keySet().iterator().next());
    }

    void changed(String id) {
        errors.remove(id);
        reads.clear();
        quietTurns = 0;
        reused = 0;
    }

    void observed(String label) {
        lastAction = clip(label, 100);
        quietTurns++;
    }

    String status() {
        return lastAction + (reused > 0 ? "，复用 " + reused + " 项" : "")
                + (quietTurns >= 3 ? "。已连续查询 " + quietTurns + " 轮，尚未施工。" : "。");
    }

    // Results can change while inventory or resource sampling changes. Compare fresh results,
    // keeping only the most recent pages instead of repeatedly sending identical material tables.
    private final LinkedHashMap<JsonObject,String> materialPages = new LinkedHashMap<>(16, .75f, true);

    String materials(JsonObject request, String result) {
        JsonObject key = request.deepCopy();
        key.remove("plan");
        key.remove("refresh");
        String previous = materialPages.put(key, result);
        if (materialPages.size() > 24) materialPages.remove(materialPages.keySet().iterator().next());
        if (!result.equals(previous) || request.has("refresh") && request.get("refresh").getAsBoolean()) return result;
        reused++;
        return "Same material results (refresh:true for full list): " + clip(result, 230);
    }

    String query(JsonObject request, Supplier<String> execute) {
        JsonObject key = request.deepCopy();
        key.remove("plan");
        key.remove("refresh");
        if (key.has("offset") && key.get("offset").getAsInt() == 0) key.remove("offset");
        Page previous = reads.get(key);
        if (previous != null && !(request.has("refresh") && request.get("refresh").getAsBoolean())) {
            reused++;
            reads.put(key, new Page(previous.text(), previous.hits() + 1));
            return "Unchanged. Use WORKING SET; request refresh:true only for missing lines. " + clip(previous.text(), 115);
        }
        String result = execute.get();
        if (!result.isBlank() && result.length() <= 9000) {
            reads.put(key, new Page(result, 0));
            while (reads.size() > 20) reads.remove(reads.keySet().iterator().next());
        }
        return result;
    }

    /**
     * Compact per-turn delta context for Turns 2+ where prior tool reads already exist verbatim in transcript.
     */
    String deltaContext(String receipt) {
        StringBuilder out = new StringBuilder();
        if (!errors.isEmpty()) out.append("\nUNRESOLVED EDITS (latest working scene preserved): ").append(errors);
        if (quietTurns >= 3) out.append("\n").append(quietTurns).append(" consecutive inspection turns. Related reads can be batched.");
        return out.toString();
    }

    String context(String receipt) {
        StringBuilder out = new StringBuilder();
        if (!errors.isEmpty()) out.append("\nUNRESOLVED EDITS (latest working scene preserved): ").append(errors);
        if (quietTurns >= 3) out.append("\n").append(quietTurns).append(" consecutive inspection turns. Related reads can be batched.");
        if (reads.isEmpty()) return out.toString();
        out.append("\nWORKING SET (unchanged until edits; refresh:true for an omitted page):\n");
        int available = Math.max(450, (quietTurns >= 4 ? 1250 : 2400) - cost(receipt));
        for (Map.Entry<JsonObject, Page> e : com.google.common.collect.Lists.reverse(new java.util.ArrayList<>(reads.entrySet()))) {
            var result = e.getValue().text();
            if (receipt.contains(result)) continue;
            boolean source = result.startsWith("FILE:");
            if (cost(result) <= available && e.getValue().hits() < 2 && (source || reused > 0 && available > 500)) {
                out.append(result).append('\n');
                available -= cost(result);
            } else if (available > 80) {
                String summary = source ? clip(result.lines().findFirst().orElse(""), 95) : clip(e.getKey().toString(), 110);
                out.append("Seen: ").append(summary).append('\n');
                available -= cost(summary);
            }
        }
        return out.toString();
    }
}
