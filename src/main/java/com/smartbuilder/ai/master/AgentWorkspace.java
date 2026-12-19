package com.smartbuilder.ai.master;

import com.google.gson.Gson;
import com.google.gson.stream.JsonWriter;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.SmartBuilderDebugLog;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Local, best-effort artifacts for replaying and diagnosing a construction job. */
final class AgentWorkspace {
    private static final Gson GSON = new Gson();
    @Nullable private final Path directory;
    private boolean writeFailed;
    private int captureNumber;

    AgentWorkspace(@Nullable Path root, String taskId) {
        directory = root == null ? null : root.resolve(taskId);
    }

    static String json(Object value) {
        return GSON.toJson(value);
    }

    @Nullable Path directory() {
        return directory;
    }

    @Nullable Path writeBinary(String name, byte[] bytes) {
        if (directory == null || writeFailed || bytes == null) return null;
        try {
            Files.createDirectories(directory);
            Path path = directory.resolve(name);
            Files.write(path, bytes);
            return path.toAbsolutePath();
        } catch (IOException | IllegalArgumentException e) {
            writeFailed = true;
            SmartBuilderDebugLog.logError("Could not save binary artifact " + name + " in " + directory, e);
            return null;
        }
    }

    void write(String name, String content) {
        save(name, path -> Files.writeString(path, content));
    }

    void recordResponse(int call, String module, String stage, int attempt,
                        List<OpenAiArchitectClient.ChatMessage> messages, String input, boolean imageAttached, String output) {
        if (directory == null || writeFailed) return;
        write("call-%03d.json".formatted(call), json(Map.of("module", module, "stage", stage, "attempt", attempt,
                "messages", messages, "input", input, "imageAttached", imageAttached, "output", output)));
    }

    void recordCapture(String module, int version, PonderCaptureCoordinator.CaptureResult capture) {
        String filename = "capture-%03d-%s-v%d-%s".formatted(++captureNumber, module, version, capture.preset());
        write(filename + ".json", json(Map.of("yaw", capture.actualYaw(), "pitch", capture.actualPitch(),
                "zoom", capture.actualZoom(), "failure", capture.failureReason() == null ? "" : capture.failureReason())));
        if (capture.isSuccess()) {
            save(filename + ".png", path -> Files.write(path, Base64.getDecoder().decode(capture.pngBase64())));
        }
    }

    void writeScene(SelectionBox box, int version, Map<BlockPos, BlockState> blocks) {
        save("accepted-scene.json", path -> {
            Map<BlockState, Integer> palette = new LinkedHashMap<>();
            for (BlockState state : blocks.values()) palette.computeIfAbsent(state, unused -> palette.size());
            try (JsonWriter writer = new JsonWriter(Files.newBufferedWriter(path))) {
                writer.beginObject();
                writer.name("version").value(version);
                writer.name("origin");
                writePosition(writer, box.min());
                writer.name("palette").beginArray();
                for (BlockState state : palette.keySet()) {
                    writer.beginObject();
                    writer.name("id").value(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
                    writer.name("properties").beginObject();
                    for (Property<?> property : state.getProperties()) writeProperty(writer, state, property);
                    writer.endObject();
                    writer.endObject();
                }
                writer.endArray();
                writer.name("blocks").beginArray();
                for (var entry : blocks.entrySet()) {
                    BlockPos local = entry.getKey();
                    writer.beginArray().value(local.getX()).value(local.getY()).value(local.getZ());
                    writer.value(palette.get(entry.getValue())).endArray();
                }
                writer.endArray().endObject();
            }
        });
    }

    private static void writePosition(JsonWriter writer, BlockPos position) throws IOException {
        writer.beginArray().value(position.getX()).value(position.getY()).value(position.getZ()).endArray();
    }

    private static <T extends Comparable<T>> void writeProperty(JsonWriter writer, BlockState state,
                                                                 Property<T> property) throws IOException {
        writer.name(property.getName()).value(property.getName(state.getValue(property)));
    }

    private void save(String filename, ArtifactWriter writer) {
        if (directory == null || writeFailed) return;
        try {
            Files.createDirectories(directory);
            writer.write(directory.resolve(filename));
        } catch (IOException | IllegalArgumentException e) {
            writeFailed = true;
            SmartBuilderDebugLog.logError("Could not save Master Agent artifacts in " + directory, e);
        }
    }

    @FunctionalInterface
    private interface ArtifactWriter {
        void write(Path path) throws IOException;
    }
}
