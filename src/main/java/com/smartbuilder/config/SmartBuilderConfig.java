package com.smartbuilder.config;

import net.neoforged.neoforge.common.ModConfigSpec;

public class SmartBuilderConfig {

    public static final ModConfigSpec CLIENT_SPEC;
    public static final Client CLIENT;

    public static final ModConfigSpec COMMON_SPEC;
    public static final Common COMMON;

    static {
        ModConfigSpec.Builder clientBuilder = new ModConfigSpec.Builder();
        CLIENT = new Client(clientBuilder);
        CLIENT_SPEC = clientBuilder.build();

        ModConfigSpec.Builder commonBuilder = new ModConfigSpec.Builder();
        COMMON = new Common(commonBuilder);
        COMMON_SPEC = commonBuilder.build();
    }

    public static class Client {
        public final ModConfigSpec.ConfigValue<String> apiEndpoint;
        public final ModConfigSpec.ConfigValue<String> apiKey;
        public final ModConfigSpec.ConfigValue<String> modelName;
        public final ModConfigSpec.ConfigValue<String> reasoningEffort;
        public final ModConfigSpec.DoubleValue temperature;
        public final ModConfigSpec.IntValue requestTimeoutSeconds;
        public final ModConfigSpec.IntValue masterAgentMaxApiCalls;
        public final ModConfigSpec.IntValue masterAgentMaxTotalTokens;
        public final ModConfigSpec.IntValue masterAgentTaskTimeoutSeconds;
        public final ModConfigSpec.BooleanValue masterAgentEnableVisualReview;
        public final ModConfigSpec.BooleanValue preferResponsesApi;
        public final ModConfigSpec.BooleanValue localMcpMode;
        public final ModConfigSpec.IntValue localMcpPort;
        public final ModConfigSpec.ConfigValue<String> localMcpToken;

        public Client(ModConfigSpec.Builder builder) {
            builder.comment("SmartBuilder AI Client Settings (OpenAI-compatible Chat Completions API)")
                    .push("ai");

            apiEndpoint = builder
                    .comment("OpenAI-compatible chat completions endpoint URL (e.g. https://api.openai.com/v1/chat/completions, https://api.deepseek.com/v1/chat/completions, http://localhost:11434/v1/chat/completions)")
                    .define("apiEndpoint", "https://api.openai.com/v1/chat/completions");

            apiKey = builder
                    .comment("API key for the AI provider (leave empty to fall back to the SMARTBUILDER_API_KEY environment variable, or for local Ollama if not required)")
                    .define("apiKey", "");

            modelName = builder
                    .comment("Model identifier (e.g. gpt-4o-mini, deepseek-chat, gemini-2.0-flash, qwen2.5-coder)")
                    .define("modelName", "gpt-4o-mini");

            reasoningEffort = builder
                    .comment("Optional AI reasoning effort sent as reasoning_effort (e.g. minimal, low, medium, high, xhigh, none, or custom). Leave empty for provider default.")
                    .define("reasoningEffort", "");

            temperature = builder
                    .comment("Sampling temperature for architectural generation")
                    .defineInRange("temperature", 0.35, 0.0, 2.0);

            requestTimeoutSeconds = builder
                    .comment("HTTP request timeout in seconds (default 1200 = 20 minutes, range 15-3600)")
                    .defineInRange("requestTimeoutSeconds", 1200, 15, 3600);

            masterAgentMaxApiCalls = builder
                    .comment("Maximum total LLM API calls per Master Architect task (plan + modules + paint + visual reviews + retries)")
                    .defineInRange("masterAgentMaxApiCalls", 36, 2, 120);

            masterAgentMaxTotalTokens = builder
                    .comment("Maximum cumulative token budget (prompt + completion) per Master Architect task")
                    .defineInRange("masterAgentMaxTotalTokens", 600000, 10000, 4000000);

            masterAgentTaskTimeoutSeconds = builder
                    .comment("Overall wall-clock deadline (seconds) for one Master Architect task")
                    .defineInRange("masterAgentTaskTimeoutSeconds", 1200, 30, 3600);

            masterAgentEnableVisualReview = builder
                    .comment("Enable automatic Ponder screenshot feedback after edits and before finishing (requires vision-capable model)")
                    .define("masterAgentEnableVisualReview", true);

            preferResponsesApi = builder
                    .comment("Prefer OpenAI Responses API (/v1/responses) for GPT-5/GPT-6/o-series models to enable high server-side prompt cache hits (automatically falls back to /v1/chat/completions if unsupported)")
                    .define("preferResponsesApi", true);

            localMcpMode = builder
                    .comment("Use built-in local MCP server mode instead of direct API calls so desktop agents (Antigravity, Cursor, Claude Code) can build directly using their own quota")
                    .define("localMcpMode", false);

            localMcpPort = builder
                    .comment("Loopback port (127.0.0.1) for the built-in local MCP HTTP server (range 1024-65535)")
                    .defineInRange("localMcpPort", 25585, 1024, 65535);

            localMcpToken = builder
                    .comment("Optional Bearer token required by the local MCP server (leave empty for loopback-only access without token)")
                    .define("localMcpToken", "");

            builder.pop();
        }
    }

    public static final int MAX_OUTER_VOLUME_MIN = 64;
    public static final int MAX_OUTER_VOLUME_LIMIT = 16_777_216;
    public static final int MAX_INNER_VOLUME_MIN = 8;
    public static final int MAX_INNER_VOLUME_LIMIT = 4_194_304;
    public static final int MASTER_MAX_FACE_RANGE_MIN = 8;
    public static final int MASTER_MAX_FACE_RANGE_LIMIT = 512;
    public static final int MASTER_MAX_OUTER_VOLUME_MIN = 64;
    public static final int MASTER_MAX_OUTER_VOLUME_LIMIT = 134_217_728;
    public static final int MASTER_MAX_INNER_VOLUME_MIN = 8;
    public static final int MASTER_MAX_INNER_VOLUME_LIMIT = 67_108_864;
    public static final int HIGH_MEMORY_VOLUME_WARN = 67_108_864;

    public static class Common {
        public final ModConfigSpec.IntValue maxOuterVolume;
        public final ModConfigSpec.IntValue maxInnerVolume;
        public final ModConfigSpec.IntValue masterMachineMaxFaceRange;
        public final ModConfigSpec.IntValue masterMaxOuterVolume;
        public final ModConfigSpec.IntValue masterMaxInnerVolume;
        public final ModConfigSpec.IntValue cannonTicksPerBlock;
        public final ModConfigSpec.IntValue creativeCannonBlocksPerTick;

        public Common(ModConfigSpec.Builder builder) {
            builder.comment("SmartBuilder Selection & Blueprint Cannon Settings")
                    .push("general");

            maxOuterVolume = builder
                    .comment("Maximum allowed volume (blocks) for the outer context selection box (Standard Wand, max " + MAX_OUTER_VOLUME_LIMIT + " = 256^3)")
                    .defineInRange("maxOuterVolume", 262144, MAX_OUTER_VOLUME_MIN, MAX_OUTER_VOLUME_LIMIT);

            maxInnerVolume = builder
                    .comment("Maximum allowed volume (blocks) for the inner build selection box (Standard Wand, max " + MAX_INNER_VOLUME_LIMIT + ")")
                    .defineInRange("maxInnerVolume", 65536, MAX_INNER_VOLUME_MIN, MAX_INNER_VOLUME_LIMIT);

            masterMachineMaxFaceRange = builder
                    .comment("Maximum outward expansion distance (blocks) per face for the Master Architect Machine (range " + MASTER_MAX_FACE_RANGE_MIN + "-" + MASTER_MAX_FACE_RANGE_LIMIT + ")")
                    .defineInRange("masterMachineMaxFaceRange", 128, MASTER_MAX_FACE_RANGE_MIN, MASTER_MAX_FACE_RANGE_LIMIT);

            masterMaxOuterVolume = builder
                    .comment("Maximum allowed volume (blocks) for the outer context box (Master Architect Machine, max " + MASTER_MAX_OUTER_VOLUME_LIMIT + " = 512^3)")
                    .defineInRange("masterMaxOuterVolume", 1048576, MASTER_MAX_OUTER_VOLUME_MIN, MASTER_MAX_OUTER_VOLUME_LIMIT);

            masterMaxInnerVolume = builder
                    .comment("Maximum allowed volume (blocks) for the inner build box (Master Architect Machine, max " + MASTER_MAX_INNER_VOLUME_LIMIT + ")")
                    .defineInRange("masterMaxInnerVolume", 524288, MASTER_MAX_INNER_VOLUME_MIN, MASTER_MAX_INNER_VOLUME_LIMIT);

            cannonTicksPerBlock = builder
                    .comment("How many game ticks between each block fired by the Standard Blueprint Cannon (20 ticks = 1 second)")
                    .defineInRange("cannonTicksPerBlock", 4, 1, 40);

            creativeCannonBlocksPerTick = builder
                    .comment("How many blocks the Creative Blueprint Cannon prints per game tick (default 50 = 1000 blocks/sec, range 1-500)")
                    .defineInRange("creativeCannonBlocksPerTick", 50, 1, 500);

            builder.pop();
        }
    }
}
