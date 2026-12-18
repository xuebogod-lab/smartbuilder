package com.smartbuilder.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.master.AgentBudgetTracker;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiArchitectClientTest {

    @Test
    void resolveApiKeyPrefersConfiguredValueAndFallsBackToEnvironment() {
        assertEquals("sk-config", OpenAiArchitectClient.resolveApiKey("  sk-config  ", "sk-env"));
        assertEquals("sk-env", OpenAiArchitectClient.resolveApiKey("", "  sk-env  "));
        assertEquals("sk-env", OpenAiArchitectClient.resolveApiKey("   ", "sk-env"));
        assertEquals("sk-env", OpenAiArchitectClient.resolveApiKey(null, "sk-env"));
        assertEquals("", OpenAiArchitectClient.resolveApiKey("", "   "));
        assertEquals("", OpenAiArchitectClient.resolveApiKey(null, null));
    }

    @Test
    void derivesResponsesAndModelsEndpointsAndDetectsResponsesModels() {
        assertEquals("https://api.smallice.xyz/v1/responses",
                OpenAiArchitectClient.deriveResponsesEndpoint("https://api.smallice.xyz"));
        assertEquals("https://api.smallice.xyz/v1/responses",
                OpenAiArchitectClient.deriveResponsesEndpoint("https://api.smallice.xyz/v1/"));
        assertEquals("https://api.smallice.xyz/v1/responses",
                OpenAiArchitectClient.deriveResponsesEndpoint("https://api.smallice.xyz/v1/chat/completions"));
        assertEquals("https://api.smallice.xyz/v1/responses",
                OpenAiArchitectClient.deriveResponsesEndpoint("https://api.smallice.xyz/v1/responses"));
        assertEquals("https://api.smallice.xyz/v1/responses",
                OpenAiArchitectClient.normalizeChatCompletionsEndpoint("https://api.smallice.xyz/v1/responses"));
        assertEquals("https://api.smallice.xyz/v1/models",
                OpenAiArchitectClient.normalizeModelsEndpoint("https://api.smallice.xyz/v1/responses"));
        assertTrue(OpenAiArchitectClient.isResponsesEndpoint("https://api.smallice.xyz/v1/responses/"));
        assertFalse(OpenAiArchitectClient.isResponsesEndpoint("https://api.smallice.xyz/v1/chat/completions"));

        assertTrue(OpenAiArchitectClient.isResponsesNativeModel("gpt-6.2-sol"));
        assertTrue(OpenAiArchitectClient.isResponsesNativeModel("openai/gpt-5.6-sol"));
        assertTrue(OpenAiArchitectClient.isResponsesNativeModel("o3-mini"));
        assertFalse(OpenAiArchitectClient.isResponsesNativeModel("deepseek-chat"));
        assertFalse(OpenAiArchitectClient.isResponsesNativeModel("claude-sonnet-4"));
        assertFalse(OpenAiArchitectClient.isResponsesNativeModel("gpt-4o-mini"));
    }

    @Test
    void parsesCachedPromptTokensAcrossOpenAiResponsesDeepSeekAndAnthropicSchemas() {
        JsonObject chatUsage = JsonParser.parseString(
                "{\"prompt_tokens\":3000,\"prompt_tokens_details\":{\"cached_tokens\":2560}}").getAsJsonObject();
        assertEquals(2560, OpenAiArchitectClient.parseCachedPromptTokens(chatUsage, 3000));

        JsonObject respUsage = JsonParser.parseString(
                "{\"input_tokens\":4100,\"input_tokens_details\":{\"cached_tokens\":4084}}").getAsJsonObject();
        assertEquals(4084, OpenAiArchitectClient.parseCachedPromptTokens(respUsage, 4100));

        JsonObject deepSeekUsage = JsonParser.parseString(
                "{\"prompt_tokens\":2000,\"prompt_cache_hit_tokens\":1920}").getAsJsonObject();
        assertEquals(1920, OpenAiArchitectClient.parseCachedPromptTokens(deepSeekUsage, 2000));

        JsonObject claudeUsage = JsonParser.parseString(
                "{\"prompt_tokens\":2000,\"cache_read_input_tokens\":1800}").getAsJsonObject();
        assertEquals(1800, OpenAiArchitectClient.parseCachedPromptTokens(claudeUsage, 2000));

        // Clamped to promptTokens
        assertEquals(1000, OpenAiArchitectClient.parseCachedPromptTokens(respUsage, 1000));
    }

    @Test
    void buildsResponsesAndChatPayloadsWithCacheKeysAndParsesResponsesJson() {
        var cfg = new OpenAiArchitectClient.ConnectionConfig(
                "https://api.smallice.xyz", "sk-test", "gpt-6.2-sol", "medium", 0.35, 120, true);
        List<OpenAiArchitectClient.ChatMessage> prior = List.of(
                new OpenAiArchitectClient.ChatMessage("system", "SYS PROMPT"),
                new OpenAiArchitectClient.ChatMessage("user", "Turn 1"),
                new OpenAiArchitectClient.ChatMessage("assistant", "{\"action\":\"terrain\"}")
        );
        String png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jX1sAAAAASUVORK5CYII=";
        JsonObject respPayload = OpenAiArchitectClient.buildResponsesPayload(cfg, "ma-project-123", prior, "Turn 2", png);
        assertEquals("gpt-6.2-sol", respPayload.get("model").getAsString());
        assertEquals("SYS PROMPT", respPayload.get("instructions").getAsString());
        assertEquals("medium", respPayload.getAsJsonObject("reasoning").get("effort").getAsString());
        assertFalse(respPayload.get("stream").getAsBoolean());
        assertFalse(respPayload.has("temperature"));
        assertEquals(OpenAiArchitectClient.stablePromptCacheKey("ma-project-123"), respPayload.get("prompt_cache_key").getAsString());
        JsonArray inputArr = respPayload.getAsJsonArray("input");
        assertEquals(3, inputArr.size());
        JsonArray userParts = inputArr.get(2).getAsJsonObject().getAsJsonArray("content");
        assertEquals("input_text", userParts.get(0).getAsJsonObject().get("type").getAsString());
        assertEquals("input_image", userParts.get(1).getAsJsonObject().get("type").getAsString());

        // Claude Chat Completions payload gets cache_control breakpoints
        var claudeCfg = new OpenAiArchitectClient.ConnectionConfig(
                "https://openrouter.ai/api/v1", "sk-test", "anthropic/claude-sonnet-4", "", 0.35, 120, true);
        JsonObject chatPayload = OpenAiArchitectClient.buildChatCompletionsPayload(
                claudeCfg, "ma-project-123", prior, "Turn 2", null, true);
        assertTrue(chatPayload.has("prompt_cache_key"));
        JsonObject sysMsg = chatPayload.getAsJsonArray("messages").get(0).getAsJsonObject();
        assertEquals("ephemeral", sysMsg.getAsJsonArray("content").get(0).getAsJsonObject()
                .getAsJsonObject("cache_control").get("type").getAsString());

        // Parse Responses API JSON body
        String body = """
                {
                  "id": "resp_1",
                  "status": "completed",
                  "output": [
                    {"type": "reasoning", "summary": [{"type": "summary_text", "text": "thinking..."}]},
                    {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "{\\"action\\":\\"finish\\"}"}]}
                  ],
                  "usage": {
                    "input_tokens": 4120,
                    "output_tokens": 25,
                    "input_tokens_details": {"cached_tokens": 4084}
                  }
                }
                """;
        var parsed = OpenAiArchitectClient.parseResponsesJson(body, 100, 321L, "https://api.smallice.xyz/v1/responses");
        assertEquals("{\"action\":\"finish\"}", parsed.content());
        assertEquals(4120, parsed.promptTokens());
        assertEquals(25, parsed.completionTokens());
        assertEquals(4084, parsed.cachedPromptTokens());
        assertTrue(parsed.usageReported());
    }

    @Test
    void budgetTrackerAccountsForCachedTokensAndDisplaysHitRate() {
        var tracker = new AgentBudgetTracker("task-cache", new AgentBudgetTracker.Config(10, 50_000, 60_000L));
        tracker.recordCall("architect", "DECIDE", 1, 4000, 300, true, 500L, 0);
        tracker.recordCall("architect", "DECIDE", 2, 4500, 200, true, 400L, 4000);
        assertEquals(8500, tracker.getTotalPromptTokens());
        assertEquals(4000, tracker.getTotalCachedPromptTokens());
        assertEquals(4000.0 / 8500.0, tracker.getCacheHitRate(), 1e-6);
        assertEquals(4000 + 300 + 500 + 400 + 200, tracker.getEffectiveTokensUsed());
        assertTrue(tracker.summaryLine().contains("缓存命中 4000/8500"), tracker.summaryLine());
    }
}
