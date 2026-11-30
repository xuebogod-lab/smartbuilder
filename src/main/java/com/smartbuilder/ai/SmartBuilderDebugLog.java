package com.smartbuilder.ai;

import com.smartbuilder.SmartBuilderMod;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Writes detailed AI request/response, VoxelScript source, execution diagnostics,
 * and block matching logs to <gameDir>/logs/smartbuilder-debug.log for easy debugging.
 */
public final class SmartBuilderDebugLog {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static Path cachedLogPath;

    private SmartBuilderDebugLog() {}

    public static synchronized Path getLogFilePath() {
        if (cachedLogPath == null) {
            Path gameDir;
            try {
                gameDir = Minecraft.getInstance().gameDirectory.toPath();
            } catch (Throwable t) {
                gameDir = Path.of(".");
            }
            cachedLogPath = gameDir.resolve("logs").resolve("smartbuilder-debug.log").toAbsolutePath().normalize();
            try {
                Files.createDirectories(cachedLogPath.getParent());
            } catch (IOException e) {
                SmartBuilderMod.LOGGER.warn("Failed to create SmartBuilder log directory", e);
            }
        }
        return cachedLogPath;
    }

    public static synchronized void logSection(String title, String content) {
        String ts = LocalDateTime.now().format(TS_FMT);
        String entry = "\n==================== [" + ts + "] " + title + " ====================\n"
                + (content == null ? "<null>" : content) + "\n";
        writeRaw(entry);
    }

    public static synchronized void logInfo(String message) {
        String ts = LocalDateTime.now().format(TS_FMT);
        writeRaw("[" + ts + "] [INFO] " + message + "\n");
    }

    public static synchronized void logError(String message, Throwable error) {
        String ts = LocalDateTime.now().format(TS_FMT);
        StringBuilder sb = new StringBuilder();
        sb.append("[").append(ts).append("] [ERROR] ").append(message).append("\n");
        if (error != null) {
            sb.append(error.getClass().getName()).append(": ").append(error.getMessage()).append("\n");
            for (StackTraceElement el : error.getStackTrace()) {
                sb.append("    at ").append(el).append("\n");
            }
            Throwable cause = error.getCause();
            if (cause != null && cause != error) {
                sb.append("Caused by: ").append(cause.getClass().getName()).append(": ").append(cause.getMessage()).append("\n");
            }
        }
        writeRaw(sb.toString());
    }

    private static void writeRaw(String text) {
        try {
            Path path = getLogFilePath();
            Files.createDirectories(path.getParent());
            Files.writeString(
                    path,
                    text,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            SmartBuilderMod.LOGGER.error("Failed to write SmartBuilder debug log", e);
        }
    }
}
