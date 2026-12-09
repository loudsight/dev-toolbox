package com.loudsight.syn.core.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/** Where the transcripts of a Claude Code session are and how large their text is. */
public final class TranscriptFiles {

    private TranscriptFiles() {
    }

    /** The subagent (worker) transcripts of {@code sessionDir} last modified on or after {@code from} (UTC), sorted. */
    public static List<Path> workers(Path sessionDir, LocalDate from) {
        try (Stream<Path> list = Files.list(sessionDir.resolve("subagents"))) {
            return list.filter(path -> {
                String name = String.valueOf(path.getFileName());
                return name.startsWith("agent-") && name.endsWith(".jsonl") && !modifiedBefore(path, from);
            }).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** True when {@code file} was last modified before {@code from} (UTC). */
    public static boolean modifiedBefore(Path file, LocalDate from) {
        try {
            return Files.getLastModifiedTime(file).toInstant().atOffset(ZoneOffset.UTC).toLocalDate().isBefore(from);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The characters of a tool result's {@code content}: the string itself, or the sum of its blocks' {@code text}. */
    public static long textChars(JsonNode content) {
        if (content.isString()) {
            return content.asString().length();
        }
        long chars = 0;
        for (JsonNode block : content) {
            chars += block.path("text").asString("").length();
        }
        return chars;
    }
}
