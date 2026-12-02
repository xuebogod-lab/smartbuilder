package com.smartbuilder.ai.master;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.BlueprintDslCompiler;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** The current generated script. Model edits are applied to this exact revision. */
record GeometryDraft(String filename, String source) {
    static final int PAGE_SIZE = 6_000;
    private static final int MAX_EDITS = 8;
    private static final Pattern LINE_BREAK = Pattern.compile("\\r\\n|[\\r\\n\\u2028\\u2029]");

    private record Line(int start, int textEnd, int end) {}

    JsonObject parseReply(String raw) {
        return JsonParser.parseString(BlueprintDslCompiler.extractJsonObject(raw)).getAsJsonObject();
    }

    String readPage(JsonObject request) {
        if (request.has("file")) requireCurrentFile(request);
        int offset = request.has("offset") ? request.get("offset").getAsBigDecimal().intValueExact() : 0;
        if (offset < 0 || offset > source.length()) throw new IllegalArgumentException("Invalid script offset");
        int end = Math.min(source.length(), offset + PAGE_SIZE);
        var page = new StringBuilder("FILE: ").append(filename).append(" | offset=").append(offset)
                .append(" | next_offset=").append(end < source.length() ? end : -1)
                .append(" | length=").append(source.length()).append('\n');
        List<Line> lines = lines();
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            if (line.end() <= offset) continue;
            if (line.start() >= end) break;
            int start = Math.min(line.textEnd(), Math.max(line.start(), offset));
            int textEnd = Math.min(line.textEnd(), end);
            page.append(i + 1).append(" | ");
            if (line.start() < offset) page.append("[continued] ");
            page.append(source, start, textEnd);
            if (line.textEnd() > end) page.append(" [continues]");
            page.append('\n');
        }
        return page.toString();
    }

    String replaceLines(JsonObject request) {
        requireCurrentFile(request);
        List<Line> lines = lines();
        var revised = new StringBuilder(source.length());
        int cursor = 0;
        int previousEndLine = 0;
        for (JsonElement item : edits(request)) {
            JsonObject edit = item.getAsJsonObject();
            int startLine = readLineNumber(edit, "start_line");
            int endLine = readLineNumber(edit, "end_line");
            if (startLine <= previousEndLine || endLine < startLine || endLine > lines.size()) {
                throw new IllegalArgumentException("Use ordered, non-overlapping line ranges inside 1.." + lines.size());
            }
            Line first = lines.get(startLine - 1);
            Line last = lines.get(endLine - 1);
            String replacement = readString(edit.get("replace"), "replace");
            revised.append(source, cursor, first.start()).append(replacement);
            if (!replacement.isEmpty()) revised.append(source, last.textEnd(), last.end());
            cursor = last.end();
            previousEndLine = endLine;
        }
        return checkRevised(revised.append(source, cursor, source.length()).toString());
    }

    private List<Line> lines() {
        var lines = new ArrayList<Line>();
        var breaks = LINE_BREAK.matcher(source);
        int start = 0;
        while (breaks.find()) {
            lines.add(new Line(start, breaks.start(), breaks.end()));
            start = breaks.end();
        }
        if (start < source.length()) lines.add(new Line(start, source.length(), source.length()));
        return lines;
    }

    private void requireCurrentFile(JsonObject request) {
        if (!filename.equals(readString(request.get("file"), "file"))) {
            throw new IllegalArgumentException("Only the current candidate file is available: " + filename);
        }
    }

    private static int readLineNumber(JsonObject edit, String field) {
        JsonElement value = edit.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected an integer " + field);
        }
        try {
            return value.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException invalidNumber) {
            throw new IllegalArgumentException("Expected an integer " + field);
        }
    }

    private static JsonArray edits(JsonObject reply) {
        if (!reply.has("edits") || !reply.get("edits").isJsonArray()) {
            throw new IllegalArgumentException("The edit request needs an edits array");
        }
        var edits = reply.getAsJsonArray("edits");
        if (edits.isEmpty() || edits.size() > MAX_EDITS) throw new IllegalArgumentException("Return 1 to 8 edits");
        return edits;
    }

    // Older repair replies used unique text anchors instead of a named edit_script action.
    String apply(JsonObject reply) {
        var edits = edits(reply);
        String revised = source;
        for (int i = 0; i < edits.size(); i++) {
            var edit = edits.get(i).getAsJsonObject();
            String find = readString(edit.get("find"), "find");
            String replace = readString(edit.get("replace"), "replace");
            if (find.isBlank() || find.equals(replace)) throw new IllegalArgumentException("Edit " + (i + 1) + " must change a nonblank fragment");
            int start = revised.indexOf(find);
            if (start < 0 || revised.indexOf(find, start + 1) >= 0) {
                throw new IllegalArgumentException("Edit " + (i + 1) + " must match exactly once. Copy the original spacing and use more surrounding text if needed.");
            }
            revised = revised.substring(0, start) + replace + revised.substring(start + find.length());
        }
        return checkRevised(revised);
    }

    private String checkRevised(String revised) {
        if (revised.isBlank() || revised.equals(source)) throw new IllegalArgumentException("Edits must leave a changed, nonempty script");
        return revised;
    }

    private static String readString(JsonElement field, String name) {
        if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected a string " + name);
        }
        return field.getAsString();
    }
}
