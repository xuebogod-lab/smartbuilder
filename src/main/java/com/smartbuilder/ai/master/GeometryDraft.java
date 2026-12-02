package com.smartbuilder.ai.master;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.BlueprintDslCompiler;

/** The current generated script. Model edits are applied to this exact revision. */
record GeometryDraft(String filename, String source) {
    static final int PAGE_SIZE = 6_000;
    private static final int MAX_EDITS = 8;

    JsonObject parseReply(String raw) {
        return JsonParser.parseString(BlueprintDslCompiler.extractJsonObject(raw)).getAsJsonObject();
    }

    String readPage(JsonObject request) {
        if (request.has("file") && !filename.equals(request.get("file").getAsString())) {
            throw new IllegalArgumentException("Only the current candidate file is available: " + filename);
        }
        int offset = request.has("offset") ? request.get("offset").getAsBigDecimal().intValueExact() : 0;
        if (offset < 0 || offset > source.length()) throw new IllegalArgumentException("Invalid script offset");
        int end = Math.min(source.length(), offset + PAGE_SIZE);
        return "FILE: " + filename + " | offset=" + offset + " | next_offset=" + (end < source.length() ? end : -1)
                + " | length=" + source.length() + "\n" + source.substring(offset, end);
    }

    String apply(JsonObject reply) {
        if (!reply.has("edits") || !reply.get("edits").isJsonArray()) {
            throw new IllegalArgumentException("Return an edits array or a read_script request");
        }
        var edits = reply.getAsJsonArray("edits");
        if (edits.isEmpty() || edits.size() > MAX_EDITS) throw new IllegalArgumentException("Return 1 to 8 edits");
        String revised = source;
        for (int i = 0; i < edits.size(); i++) {
            var edit = edits.get(i).getAsJsonObject();
            String find = readString(edit.get("find"));
            String replace = readString(edit.get("replace"));
            if (find.isBlank() || find.equals(replace)) throw new IllegalArgumentException("Edit " + (i + 1) + " must change a nonblank fragment");
            int start = revised.indexOf(find);
            if (start < 0 || revised.indexOf(find, start + 1) >= 0) {
                throw new IllegalArgumentException("Edit " + (i + 1) + " must match exactly once. Copy the original spacing and use more surrounding text if needed.");
            }
            revised = revised.substring(0, start) + replace + revised.substring(start + find.length());
        }
        if (revised.isBlank() || revised.equals(source)) throw new IllegalArgumentException("Edits must leave a changed, nonempty script");
        return revised;
    }

    private static String readString(JsonElement field) {
        if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Each edit needs string fields find and replace");
        }
        return field.getAsString();
    }
}
