package com.smartbuilder.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
