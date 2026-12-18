package com.smartbuilder.ai.master;

import com.smartbuilder.ai.SmartBuilderDebugLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified Call Budget, Token Accounting, Deadline, and Cancellation Controller.
 */
public final class AgentBudgetTracker {

    public record Config(
            int maxApiCalls,
            int maxTotalTokens,
            long taskTimeoutMs
    ) {
        public static Config defaults() {
            return new Config(36, 600_000, 1_200_000L);
        }
    }

    public record CallLogEntry(
            String moduleId,
            String stage,
            int attempt,
            int promptTokens,
            int completionTokens,
            boolean usageReported,
            long elapsedMs,
            int cachedPromptTokens
    ) {
        public CallLogEntry(
                String moduleId,
                String stage,
                int attempt,
                int promptTokens,
                int completionTokens,
                boolean usageReported,
                long elapsedMs
        ) {
            this(moduleId, stage, attempt, promptTokens, completionTokens, usageReported, elapsedMs, 0);
        }
    }

    public record BudgetDecision(boolean allowed, String stopReason) {
        public static final BudgetDecision OK = new BudgetDecision(true, "");
        public static BudgetDecision deny(String reason) { return new BudgetDecision(false, reason); }
    }

    private final String taskId;
    private final Config config;
    private final long startEpochMs;
    private final long deadlineEpochMs;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private int apiCallsUsed = 0;
    private int totalTokensUsed = 0;
    private int totalPromptTokens = 0;
    private int totalCachedPromptTokens = 0;
    private int effectiveTokensUsed = 0;

    private final List<CallLogEntry> callLog = new ArrayList<>();

    public AgentBudgetTracker(String taskId, Config config) {
        this.taskId = taskId;
        this.config = config;
        this.startEpochMs = System.currentTimeMillis();
        this.deadlineEpochMs = this.startEpochMs + Math.max(5_000L, config.taskTimeoutMs());
    }

    public String taskId() { return taskId; }
    public Config config() { return config; }

    public void cancel() {
        cancelled.set(true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public long remainingTimeMs() { return Math.max(0L, deadlineEpochMs - System.currentTimeMillis()); }

    public synchronized int getApiCallsUsed() { return apiCallsUsed; }
    public synchronized int getTotalTokensUsed() { return totalTokensUsed; }
    public synchronized int getTotalPromptTokens() { return totalPromptTokens; }
    public synchronized int getTotalCachedPromptTokens() { return totalCachedPromptTokens; }
    public synchronized int getEffectiveTokensUsed() { return effectiveTokensUsed; }
    public synchronized double getCacheHitRate() {
        return totalPromptTokens <= 0 ? 0.0 : (double) totalCachedPromptTokens / totalPromptTokens;
    }
    public synchronized int getRemainingApiCalls() { return Math.max(0, config.maxApiCalls() - apiCallsUsed); }
    public synchronized List<CallLogEntry> getCallLog() { return Collections.unmodifiableList(new ArrayList<>(callLog)); }

    /**
     * Checks task cancellation, API call cap, estimated token budget, and wall-clock deadline
     * BEFORE dispatching any model request.
     */
    public synchronized BudgetDecision checkCanCall(int estimatedInputTokens, String stageLabel) {
        if (cancelled.get()) {
            return BudgetDecision.deny("任务已被用户取消 (" + stageLabel + ")");
        }
        if (System.currentTimeMillis() >= deadlineEpochMs) {
            return BudgetDecision.deny("达到整项任务截止时间上限 (" + (config.taskTimeoutMs() / 1000) + "s)");
        }
        if (apiCallsUsed >= config.maxApiCalls()) {
            return BudgetDecision.deny("达到 API 调用次数上限 (" + apiCallsUsed + "/" + config.maxApiCalls() + ")");
        }
        int estUncached = Math.max(0, estimatedInputTokens);
        if (totalCachedPromptTokens > 0 && totalPromptTokens > 0) {
            double uncachedRatio = 1.0 - Math.min(0.9, (double) totalCachedPromptTokens / totalPromptTokens);
            estUncached = (int) Math.ceil(estUncached * (uncachedRatio + 0.1 * (1.0 - uncachedRatio)));
        }
        if (effectiveTokensUsed + estUncached > config.maxTotalTokens()) {
            return BudgetDecision.deny("达到累计 Token 预算上限 (" + effectiveTokensUsed + " + est "
                    + estUncached + " > " + config.maxTotalTokens() + ")");
        }
        return BudgetDecision.OK;
    }

    public synchronized void recordCall(
            String moduleId,
            String stage,
            int attempt,
            int promptTokens,
            int completionTokens,
            boolean usageReported,
            long elapsedMs
    ) {
        recordCall(moduleId, stage, attempt, promptTokens, completionTokens, usageReported, elapsedMs, 0);
    }

    public synchronized void recordCall(
            String moduleId,
            String stage,
            int attempt,
            int promptTokens,
            int completionTokens,
            boolean usageReported,
            long elapsedMs,
            int cachedPromptTokens
    ) {
        apiCallsUsed++;
        int safePrompt = Math.max(0, promptTokens);
        int safeCompletion = Math.max(0, completionTokens);
        int safeCached = Math.max(0, Math.min(safePrompt, cachedPromptTokens));
        totalPromptTokens += safePrompt;
        totalCachedPromptTokens += safeCached;
        totalTokensUsed += safePrompt + safeCompletion;
        effectiveTokensUsed += (safePrompt - safeCached) + (safeCached / 10) + safeCompletion;
        CallLogEntry entry = new CallLogEntry(moduleId, stage, attempt, safePrompt, safeCompletion,
                usageReported, elapsedMs, safeCached);
        callLog.add(entry);
        SmartBuilderDebugLog.logInfo(String.format(
                "[MasterBudget %s] call=%d/%d mod=%s stage=%s attempt=%d tokens=%d+%d(cached=%d,%s) cumTokens=%d effective=%d/%d elapsed=%dms",
                taskId, apiCallsUsed, config.maxApiCalls(), moduleId, stage, attempt,
                safePrompt, safeCompletion, safeCached, usageReported ? "actual" : "est",
                totalTokensUsed, effectiveTokensUsed, config.maxTotalTokens(), elapsedMs
        ));
    }

    public synchronized String summaryLine() {
        long sec = (System.currentTimeMillis() - startEpochMs) / 1000L;
        if (totalCachedPromptTokens > 0 && totalPromptTokens > 0) {
            double pct = (totalCachedPromptTokens * 100.0) / totalPromptTokens;
            return String.format(java.util.Locale.ROOT,
                    "调用 %d/%d 次 | Token %d/%d | 缓存命中 %d/%d (%.1f%%) | 耗时 %ds",
                    apiCallsUsed, config.maxApiCalls(), effectiveTokensUsed, config.maxTotalTokens(),
                    totalCachedPromptTokens, totalPromptTokens, pct, sec);
        }
        return String.format("调用 %d/%d 次 | Token %d/%d | 耗时 %ds",
                apiCallsUsed, config.maxApiCalls(), totalTokensUsed, config.maxTotalTokens(), sec);
    }
}
