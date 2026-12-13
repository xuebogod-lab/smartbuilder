package com.smartbuilder.ai.master;

import com.smartbuilder.ai.OpenAiArchitectClient.HttpFailure;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

final class ModelRetryPolicy {
    static final int MAX_RETRIES = 10;
    static final int MAX_EMPTY_RETRIES = 3;

    private ModelRetryPolicy() {}

    static long httpDelayMs(HttpFailure error, int retry, long nowMs) {
        if (retry < 1 || retry > MAX_RETRIES) return -1;
        long fallback = switch (error.status()) {
            case 429 -> Math.min(120_000L, 15_000L << (retry - 1));
            case 500, 502, 503, 504 -> Math.min(60_000L, 2_000L << (retry - 1));
            default -> -1L;
        };
        String header = error.retryAfter();
        if (fallback < 0 || header == null || header.isBlank()) return fallback;
        String value = header.trim();
        try {
            if (value.matches("[0-9]+")) return Math.max(1000L, Math.multiplyExact(Long.parseLong(value), 1000L));
            Instant time = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(1000L, time.toEpochMilli() - nowMs);
        } catch (DateTimeParseException | NumberFormatException | ArithmeticException invalidHeader) {
            return fallback;
        }
    }
}
