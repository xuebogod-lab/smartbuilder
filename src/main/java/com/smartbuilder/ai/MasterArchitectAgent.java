package com.smartbuilder.ai;

import com.smartbuilder.ai.master.AgentBudgetTracker;
import com.smartbuilder.ai.master.MasterArchitectOrchestrator;
import com.smartbuilder.ai.master.MasterProjectArchive;
import com.smartbuilder.ai.master.PonderCaptureCoordinator;
import com.smartbuilder.ai.master.TerrainSnapshot;
import com.smartbuilder.ai.master.WorldReference;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.neoforged.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Runtime entry point wiring SmartBuilder's Master Mode (Master Builder Wand Page 2)
 * to the modular MasterArchitectOrchestrator (Chief Architect -> Rhino Modules ->
 * Geometry/Terrain Validator -> Coherent Material Compilation -> Ponder Targeted Visual Review).
 */
public final class MasterArchitectAgent {

    private static final ExecutorService AGENT_EXECUTOR = createAgentExecutor();

    private static ExecutorService createAgentExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                4, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "SmartBuilder-MasterAgent");
                    t.setDaemon(true);
                    return t;
                }
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public record ActiveTask(
            String taskId,
            MasterArchitectOrchestrator orchestrator,
            CompletableFuture<OpenAiArchitectClient.ShapePlan> future
    ) {
        public void cancel() {
            orchestrator.cancel();
        }
    }

    private MasterArchitectAgent() {}

    public static String buildMasterSystemPrompt(SelectionBox innerBox, boolean soloMode, String worldContextJson) {
        return "SmartBuilder Master Architect Orchestrator Session (" + innerBox.sizeX() + "x" + innerBox.sizeY() + "x" + innerBox.sizeZ() + ")";
    }

    public static String buildMasterFollowUpSystemPrompt(String conversationId, SelectionBox innerBox) {
        return "SmartBuilder Master Architect Follow-Up (" + conversationId + ")";
    }

    public static CompletableFuture<MasterProjectArchive.Snapshot> loadProject(MasterProjectArchive archive) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return archive.load();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, AGENT_EXECUTOR);
    }

    /**
     * Launches an asynchronous, cancellable modular Master Architect task.
     * IMPORTANT: Must be invoked on the main client thread so TerrainSnapshot is captured thread-safely!
     */
    public static ActiveTask launchMasterTask(
            OpenAiArchitectClient client,
            String userPrompt,
            @Nullable String screenshotBase64,
            SelectionBox innerBox,
            boolean soloMode,
            @Nullable Level level,
            @Nullable Player player,
            PonderCaptureCoordinator.CaptureGateway captureGateway,
            @Nullable Consumer<String> progressCallback
    ) {
        return launchMasterTask(client, userPrompt, screenshotBase64, innerBox, soloMode, level,
                player, captureGateway, progressCallback, null, null, null, Set::of);
    }

    public static ActiveTask launchMasterTask(
            OpenAiArchitectClient client, String userPrompt, @Nullable String screenshotBase64,
            SelectionBox innerBox, boolean soloMode, @Nullable Level level,
            @Nullable Player player, PonderCaptureCoordinator.CaptureGateway captureGateway,
            @Nullable Consumer<String> progressCallback, @Nullable MasterProjectArchive archive,
            @Nullable MasterProjectArchive.Snapshot prior, @Nullable WorldReference reference, Supplier<Set<Block>> acquiredBlocks
    ) {
        TerrainSnapshot terrainSnapshot = prior == null || reference != null ? TerrainSnapshot.capture(level, innerBox, soloMode) : prior.terrain();
        String projectId = prior == null ? MasterProjectArchive.newProjectId() : prior.projectId();

        AgentBudgetTracker.Config budgetCfg = new AgentBudgetTracker.Config(
                SmartBuilderConfig.CLIENT.masterAgentMaxApiCalls.get(),
                SmartBuilderConfig.CLIENT.masterAgentMaxTotalTokens.get(),
                SmartBuilderConfig.CLIENT.masterAgentTaskTimeoutSeconds.get() * 1000L,
                SmartBuilderConfig.CLIENT.masterAgentMaxGeoRetries.get(),
                SmartBuilderConfig.CLIENT.masterAgentMaxPaintRetries.get(),
                1
        );

        MasterArchitectOrchestrator.Options opts = new MasterArchitectOrchestrator.Options(
                budgetCfg,
                ModpackBlockMatcher.Scope.ALL_VANILLA,
                SmartBuilderConfig.CLIENT.masterAgentEnableVisualReview.get(),
                6_000L,
                player,
                FMLPaths.GAMEDIR.get().resolve("smartbuilder").resolve("work"),
                acquiredBlocks
        );

        MasterArchitectOrchestrator.LlmGateway llmGateway =
                (messages, userText, imgBase64, cb) -> client.sendProjectCompletion(projectId, messages, userText, imgBase64, cb);

        MasterArchitectOrchestrator orchestrator = new MasterArchitectOrchestrator(
                innerBox,
                terrainSnapshot,
                llmGateway,
                captureGateway,
                opts,
                progressCallback,
                archive,
                prior,
                projectId, reference
        );

        CompletableFuture<OpenAiArchitectClient.ShapePlan> future = CompletableFuture.supplyAsync(() -> {
            MasterArchitectOrchestrator.MasterRunResult runResult = orchestrator.run(userPrompt, screenshotBase64);
            return new OpenAiArchitectClient.ShapePlan(
                    runResult.title(),
                    runResult.summary(),
                    runResult.combinedScript(),
                    runResult.compositeVoxels(),
                    runResult.sharedPalette(),
                    runResult.compiledBlocks(),
                    runResult.stoppedByBudgetOrTimeout() || !runResult.pendingModulesWithReasons().isEmpty()
            );
        }, AGENT_EXECUTOR);

        return new ActiveTask(orchestrator.taskId(), orchestrator, future);
    }

    /**
     * Fallback compatibility bridge if called via OpenAiArchitectClient without explicit capture gateway.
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
        PonderCaptureCoordinator.CaptureGateway headlessGateway = (tId, mId, ver, preset, box, anc, f, terr, blks) ->
                CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                        mId, ver, preset, 45f, 28f, 1f, null, "No active Ponder capture gateway"));
        return launchMasterTask(client, userText, screenshotBase64, innerBox, level == null, level,
                null, headlessGateway, progressCallback).future();
    }
}
