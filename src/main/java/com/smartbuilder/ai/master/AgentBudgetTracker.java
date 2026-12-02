package com.smartbuilder.ai.master;

import com.smartbuilder.ai.SmartBuilderDebugLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified Call Budget, Token Accounting, Deadline, Cancellation, Review Caching,
 * and No-Progress Stopping Controller (Section 6 of Master Architect Spec).
 *
 * Every LLM call (plan, script, paint, vision review, replan, retry) deducts from one shared budget.
 */
public final class AgentBudgetTracker {

    public record Config(
            int maxApiCalls,
            int maxTotalTokens,
            long taskTimeoutMs,
            int maxGeoRetriesPerModule,
            int maxPaintRetriesPerModule,
            int maxReplans
    ) {
        public static Config defaults() {
            return new Config(36, 600_000, 1_200_000L, 1, 1, 1);
        }
    }

    public record CallLogEntry(
            String moduleId,
            String stage,
            int attempt,
            int promptTokens,
            int completionTokens,
            boolean usageReported,
            long elapsedMs
    ) {}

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
    private int replansUsed = 0;
    private final Map<String, Integer> geoRetriesUsed = new HashMap<>();
    private final Map<String, Integer> paintRetriesUsed = new HashMap<>();

    // No-progress evidence trackers per module
    private final Map<String, Set<Long>> seenGeoHashes = new HashMap<>();
    private final Map<String, Set<String>> seenGeoErrorSigs = new HashMap<>();
    private final Map<String, Set<Long>> seenMaterialHashes = new HashMap<>();
    private final Map<String, Set<String>> seenColorIssueSigs = new HashMap<>();
    private final Map<String, String> reviewCache = new HashMap<>();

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
        if (totalTokensUsed + Math.max(0, estimatedInputTokens) > config.maxTotalTokens()) {
            return BudgetDecision.deny("达到累计 Token 预算上限 (" + totalTokensUsed + " + est "
                    + estimatedInputTokens + " > " + config.maxTotalTokens() + ")");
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
        apiCallsUsed++;
        totalTokensUsed += Math.max(0, promptTokens) + Math.max(0, completionTokens);
        CallLogEntry entry = new CallLogEntry(moduleId, stage, attempt, promptTokens, completionTokens, usageReported, elapsedMs);
        callLog.add(entry);
        SmartBuilderDebugLog.logInfo(String.format(
                "[MasterBudget %s] call=%d/%d mod=%s stage=%s attempt=%d tokens=%d+%d(%s) cumTokens=%d/%d elapsed=%dms",
                taskId, apiCallsUsed, config.maxApiCalls(), moduleId, stage, attempt,
                promptTokens, completionTokens, usageReported ? "actual" : "est",
                totalTokensUsed, config.maxTotalTokens(), elapsedMs
        ));
    }

    public synchronized boolean canRetryGeo(String moduleId) {
        return geoRetriesUsed.getOrDefault(moduleId, 0) < config.maxGeoRetriesPerModule();
    }

    public synchronized int consumeGeoRetry(String moduleId) {
        int next = geoRetriesUsed.getOrDefault(moduleId, 0) + 1;
        geoRetriesUsed.put(moduleId, next);
        return next;
    }

    public synchronized boolean canRetryPaint(String moduleId) {
        return paintRetriesUsed.getOrDefault(moduleId, 0) < config.maxPaintRetriesPerModule();
    }

    public synchronized int consumePaintRetry(String moduleId) {
        int next = paintRetriesUsed.getOrDefault(moduleId, 0) + 1;
        paintRetriesUsed.put(moduleId, next);
        return next;
    }

    public synchronized boolean canReplan() {
        return replansUsed < config.maxReplans();
    }

    public synchronized int consumeReplan() {
        return ++replansUsed;
    }

    /**
     * Records a geometry attempt's voxel fingerprint & error signature.
     * Returns true if NO PROGRESS was made (identical geometry OR repeated identical error signature).
     */
    public synchronized boolean recordAndCheckGeoNoProgress(String moduleId, long geoHash, String errorSig) {
        Set<Long> hashes = seenGeoHashes.computeIfAbsent(moduleId, k -> new HashSet<>());
        boolean sameGeo = !hashes.add(geoHash);

        boolean sameErr = false;
        if (errorSig != null && !errorSig.isBlank()) {
            Set<String> sigs = seenGeoErrorSigs.computeIfAbsent(moduleId, k -> new HashSet<>());
            sameErr = !sigs.add(errorSig);
        }
        return sameGeo || sameErr;
    }

    /**
     * Records a paint attempt's compiled real-block fingerprint & color issue signature.
     * Returns true if NO PROGRESS was made (identical actual blocks OR repeated identical color issue).
     */
    public synchronized boolean recordAndCheckPaintNoProgress(String moduleId, long materialHash, String issueSig) {
        Set<Long> hashes = seenMaterialHashes.computeIfAbsent(moduleId, k -> new HashSet<>());
        boolean sameMat = !hashes.add(materialHash);

        boolean sameIssue = false;
        if (issueSig != null && !issueSig.isBlank()) {
            Set<String> sigs = seenColorIssueSigs.computeIfAbsent(moduleId, k -> new HashSet<>());
            sameIssue = !sigs.add(issueSig);
        }
        return sameMat || sameIssue;
    }

    public synchronized String getCachedReview(String cacheKey) {
        return reviewCache.get(cacheKey);
    }

    public synchronized void putCachedReview(String cacheKey, String rawVerdict) {
        reviewCache.put(cacheKey, rawVerdict);
    }

    public synchronized String summaryLine() {
        long sec = (System.currentTimeMillis() - startEpochMs) / 1000L;
        return String.format("调用 %d/%d 次 | Token %d/%d | 耗时 %ds",
                apiCallsUsed, config.maxApiCalls(), totalTokensUsed, config.maxTotalTokens(), sec);
    }
}
