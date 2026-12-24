package com.loudsight.syn.plugin.kit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The markdown copy of one ledger task, and its reader: {@code parse(render(sections))} gives the sections back,
 * whatever their text holds. A section is {@code ## type id}; a field is {@code - name: value}, or, when the value
 * spans lines, {@code - name |} followed by every line of it behind {@code "> "}.
 */
final class LedgerMarkdown {

    /** One entity: what it is, which one, and its fields in order. */
    record Section(String type, String id, Map<String, String> fields) {
        Section {
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }
    }

    private static final String HEADER = "<!-- Exported by coord-export-ledger; the instance holds the live copy. -->";
    private static final List<String> TYPES = List.of("task", "detail", "handover", "decision", "evidence", "event");
    private static final Pattern HEADING = Pattern.compile("## ([a-z]+) (\\S+)");
    private static final Pattern LINE = Pattern.compile("- ([a-z]+): (.*)", Pattern.DOTALL);
    private static final Pattern BLOCK = Pattern.compile("- ([a-z]+) \\|");
    private static final String QUOTE = "> ";

    private LedgerMarkdown() {
    }

    static String render(List<Section> sections) {
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        for (Section section : sections) {
            out.append("\n## ").append(section.type()).append(' ').append(section.id()).append("\n\n");
            section.fields().forEach((name, value) -> field(out, name, value));
        }
        return out.toString();
    }

    private static void field(StringBuilder out, String name, String value) {
        if (value.indexOf('\n') < 0) {
            out.append("- ").append(name).append(": ").append(value).append('\n');
            return;
        }
        out.append("- ").append(name).append(" |\n");
        for (String line : value.split("\n", -1)) {
            out.append(QUOTE).append(line).append('\n');
        }
    }

    /**
     * The sections of a rendered file.
     *
     * @throws IllegalArgumentException for a line this format does not have, so that no hand edit is silently lost
     */
    static List<Section> parse(String markdown) {
        List<Section> sections = new ArrayList<>();
        String[] lines = markdown.split("\n", -1);
        Map<String, String> fields = null;
        String type = "";
        String id = "";
        int next = 0;
        while (next < lines.length) {
            String line = lines[next];
            next++;
            if (line.isEmpty() || (fields == null && HEADER.equals(line))) {
                continue;
            }
            Matcher heading = HEADING.matcher(line);
            if (heading.matches()) {
                if (fields != null) {
                    sections.add(new Section(type, id, fields));
                }
                type = heading.group(1);
                id = heading.group(2);
                fields = new LinkedHashMap<>();
                continue;
            }
            Matcher block = BLOCK.matcher(line);
            Matcher single = LINE.matcher(line);
            if (fields != null && block.matches()) {
                List<String> value = new ArrayList<>();
                while (next < lines.length && lines[next].startsWith(QUOTE)) {
                    value.add(lines[next].substring(QUOTE.length()));
                    next++;
                }
                fields.put(block.group(1), String.join("\n", value));
            } else if (fields != null && single.matches()) {
                fields.put(single.group(1), single.group(2));
            } else {
                throw new IllegalArgumentException("line " + next + " is not part of an exported ledger file");
            }
        }
        if (fields != null) {
            sections.add(new Section(type, id, fields));
        }
        return sections;
    }

    /**
     * {@code fetched} over {@code kept}: a section of the same type and id is replaced, and one only {@code kept} has
     * stays, since a reply holds no more than the newest entries that fit it. Ordered by type, then time.
     */
    static List<Section> merge(List<Section> kept, List<Section> fetched) {
        Map<String, Section> byKey = new LinkedHashMap<>();
        kept.forEach(section -> byKey.put(section.type() + ' ' + section.id(), section));
        fetched.forEach(section -> byKey.put(section.type() + ' ' + section.id(), section));
        return byKey.values().stream()
                .sorted(Comparator.<Section>comparingInt(section -> TYPES.indexOf(section.type()))
                        .thenComparing(section -> section.fields().getOrDefault("at", ""))
                        .thenComparing(Section::id))
                .toList();
    }
}
