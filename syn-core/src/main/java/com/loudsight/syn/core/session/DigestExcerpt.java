package com.loudsight.syn.core.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * The transcript records around one tool use, for judging a digest finding without opening the transcript: the record
 * holding the call (its {@code tool_use}, or the {@code tool_result} answering it) and {@value #WINDOW} records either side,
 * each cut to {@value #MAX_CHARS} characters with secret-looking values replaced by {@code [redacted]}.
 */
public final class DigestExcerpt {

    public static final int WINDOW = 3;
    public static final int MAX_CHARS = 300;
    public static final String REDACTED = "[redacted]";
    private static final Pattern NAMED_SECRET = Pattern.compile(
            "(?i)((?:token|secret|password|passwd|api[_-]?key|authorization|bearer|credential)[\"']?\\s*[:=]?\\s*[\"']?(?:(?:bearer|basic)\\s+)?)[^\\s\"',;}]{4,}");
    private static final Pattern KNOWN_SECRET = Pattern.compile(
            "\\b(?:sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_.-]+|AKIA[0-9A-Z]{12,}|pass://\\S+)");

    private DigestExcerpt() {
    }

    /** The printable lines of the window around {@code toolUseId}, or an empty list when no record names that call. */
    public static List<String> excerpt(Path transcript, String toolUseId) {
        List<String> records = records(transcript);
        int at = -1;
        for (int i = 0; i < records.size() && at < 0; i++) {
            if (names(records.get(i), toolUseId)) {
                at = i;
            }
        }
        List<String> lines = new ArrayList<>();
        if (at < 0) {
            return lines;
        }
        for (int i = Math.max(0, at - WINDOW); i <= Math.min(records.size() - 1, at + WINDOW); i++) {
            lines.add((i == at ? "> " : "  ") + (i + 1) + " " + render(records.get(i)));
        }
        return lines;
    }

    public static String redact(String text) {
        String named = NAMED_SECRET.matcher(text).replaceAll("$1" + REDACTED);
        return KNOWN_SECRET.matcher(named).replaceAll(REDACTED);
    }

    public static String truncate(String text) {
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() <= MAX_CHARS ? flat : flat.substring(0, MAX_CHARS) + "... [+" + (flat.length() - MAX_CHARS) + " chars]";
    }

    private static List<String> records(Path transcript) {
        try {
            return Files.readAllLines(transcript, StandardCharsets.UTF_8).stream().filter(line -> !line.isBlank()).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean names(String record, String toolUseId) {
        if (!record.contains(toolUseId)) {
            return false;
        }
        JsonNode node = SessionLedger.parse(record);
        if (node == null) {
            return false;
        }
        for (JsonNode block : node.path("message").path("content")) {
            if (toolUseId.equals(block.path("id").asString("")) || toolUseId.equals(block.path("tool_use_id").asString(""))) {
                return true;
            }
        }
        return false;
    }

    private static String render(String record) {
        JsonNode node = SessionLedger.parse(record);
        if (node == null) {
            return "(malformed) " + truncate(redact(record));
        }
        StringBuilder text = new StringBuilder(node.path("type").asString("?")).append(": ");
        JsonNode content = node.path("message").path("content");
        if (content.isString()) {
            text.append(content.asString());
        } else if (content.isArray()) {
            content.forEach(block -> text.append(block(block)).append(" | "));
        } else {
            text.append(node.path("subtype").asString(""));
        }
        return truncate(redact(text.toString()));
    }

    private static String block(JsonNode block) {
        return switch (block.path("type").asString("")) {
            case "text" -> block.path("text").asString("");
            case "tool_use" -> "tool_use " + block.path("name").asString("") + " " + block.path("input");
            case "tool_result" -> "tool_result " + (block.path("is_error").asBoolean() ? "ERROR " : "") + block.path("content");
            default -> block.path("type").asString("?");
        };
    }
}
