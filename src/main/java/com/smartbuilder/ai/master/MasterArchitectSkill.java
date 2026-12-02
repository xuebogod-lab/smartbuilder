package com.smartbuilder.ai.master;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Model-facing tool instructions bundled with the mod. */
final class MasterArchitectSkill {
    private static final String RESOURCE = "/smartbuilder/skills/master-architect/SKILL.md";
    private static final Map<String, String> SECTIONS = loadSections();

    private MasterArchitectSkill() {}

    static String planningTools() {
        return SECTIONS.get("Planning tools") + "\n\n" + SECTIONS.get("Camera arguments");
    }

    static String draftTools() {
        return SECTIONS.get("Draft tools");
    }

    static String reviewResponse() {
        return SECTIONS.get("Review response") + "\n\n" + SECTIONS.get("Camera arguments");
    }

    private static Map<String, String> loadSections() {
        try (var resource = MasterArchitectSkill.class.getResourceAsStream(RESOURCE)) {
            if (resource == null) throw new IllegalStateException("Missing " + RESOURCE);
            String markdown = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> sections = new HashMap<>();
            String[] parts = markdown.split("(?m)^## ");
            for (int i = 1; i < parts.length; i++) {
                String[] section = parts[i].split("\\R", 2);
                sections.put(section[0].strip(), section[1].strip());
            }
            return Map.copyOf(sections);
        } catch (IOException error) {
            throw new UncheckedIOException("Could not load " + RESOURCE, error);
        }
    }
}
