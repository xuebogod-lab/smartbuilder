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
        public final ModConfigSpec.DoubleValue temperature;
        public final ModConfigSpec.IntValue requestTimeoutSeconds;
        public final ModConfigSpec.IntValue masterAgentMaxRefinements;

        public Client(ModConfigSpec.Builder builder) {
            builder.comment("SmartBuilder AI Client Settings (OpenAI-compatible Chat Completions API)")
                    .push("ai");

            apiEndpoint = builder
                    .comment("OpenAI-compatible chat completions endpoint URL (e.g. https://api.openai.com/v1/chat/completions, https://api.deepseek.com/v1/chat/completions, http://localhost:11434/v1/chat/completions)")
                    .define("apiEndpoint", "https://api.openai.com/v1/chat/completions");

            apiKey = builder
                    .comment("API key for the AI provider (leave empty for local Ollama if not required)")
                    .define("apiKey", "");

            modelName = builder
                    .comment("Model identifier (e.g. gpt-4o-mini, deepseek-chat, gemini-2.0-flash, qwen2.5-coder)")
                    .define("modelName", "gpt-4o-mini");

            temperature = builder
                    .comment("Sampling temperature for architectural generation")
                    .defineInRange("temperature", 0.35, 0.0, 2.0);

            requestTimeoutSeconds = builder
                    .comment("HTTP request timeout in seconds (default 1200 = 20 minutes, range 15-3600)")
                    .defineInRange("requestTimeoutSeconds", 1200, 15, 3600);

            masterAgentMaxRefinements = builder
                    .comment("Maximum automatic self-critique & repair passes for the Master Builder Wand Agent (0 = single pass, 1-2 = auto-inspect & polish)")
                    .defineInRange("masterAgentMaxRefinements", 1, 0, 2);

            builder.pop();
        }
    }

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
                    .comment("Maximum allowed volume (blocks) for the outer context selection box (Standard Wand)")
                    .defineInRange("maxOuterVolume", 262144, 64, 2097152);

            maxInnerVolume = builder
                    .comment("Maximum allowed volume (blocks) for the inner build selection box (Standard Wand)")
                    .defineInRange("maxInnerVolume", 65536, 8, 524288);

            masterMachineMaxFaceRange = builder
                    .comment("Maximum outward expansion distance (blocks) per face for the Master Architect Machine (range 8-512)")
                    .defineInRange("masterMachineMaxFaceRange", 128, 8, 512);

            masterMaxOuterVolume = builder
                    .comment("Maximum allowed volume (blocks) for the outer context box (Master Architect Machine)")
                    .defineInRange("masterMaxOuterVolume", 1048576, 64, 16777216);

            masterMaxInnerVolume = builder
                    .comment("Maximum allowed volume (blocks) for the inner build box (Master Architect Machine)")
                    .defineInRange("masterMaxInnerVolume", 524288, 8, 16777216);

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
