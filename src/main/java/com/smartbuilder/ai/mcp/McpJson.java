package com.smartbuilder.ai.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * Null-safe JSON helpers for MCP tool requests.
 * Strips JsonNull object properties recursively so optional fields passed as null never crash handlers.
 */
public final class McpJson {
    private McpJson() {}

    public static JsonObject sanitizeObject(@Nullable JsonObject input) {
        JsonObject out = new JsonObject();
        if (input == null) return out;
        for (Map.Entry<String, JsonElement> entry : input.entrySet()) {
            JsonElement val = entry.getValue();
            if (val == null || val.isJsonNull()) {
                continue;
            }
            out.add(entry.getKey(), sanitizeElement(val));
        }
        return out;
    }

    private static JsonElement sanitizeElement(JsonElement element) {
        if (element.isJsonObject()) {
            return sanitizeObject(element.getAsJsonObject());
        }
        if (element.isJsonArray()) {
            JsonArray arr = new JsonArray();
            for (JsonElement item : element.getAsJsonArray()) {
                if (item == null || item.isJsonNull()) continue;
                arr.add(sanitizeElement(item));
            }
            return arr;
        }
        return element.deepCopy();
    }

    public static String optString(@Nullable JsonObject obj, String key, String fallback) {
        if (obj == null) return fallback;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        String s = el.getAsString().trim();
        return s.isEmpty() ? fallback : s;
    }

    public static int optInt(@Nullable JsonObject obj, String key, int fallback) {
        if (obj == null) return fallback;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        try {
            return el.getAsBigDecimal().intValue();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    public static boolean optBool(@Nullable JsonObject obj, String key, boolean fallback) {
        if (obj == null) return fallback;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            return fallback;
        }
        return el.getAsBoolean();
    }

    @Nullable
    public static JsonObject optObject(@Nullable JsonObject obj, String key) {
        if (obj == null) return null;
        JsonElement el = obj.get(key);
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : null;
    }

    @Nullable
    public static JsonArray optArray(@Nullable JsonObject obj, String key) {
        if (obj == null) return null;
        JsonElement el = obj.get(key);
        return (el != null && el.isJsonArray()) ? el.getAsJsonArray() : null;
    }
}
