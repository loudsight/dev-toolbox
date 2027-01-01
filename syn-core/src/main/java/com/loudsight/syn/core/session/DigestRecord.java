package com.loudsight.syn.core.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Persists worker digest rows as JSON lines so a digest outlives its transcript (transcripts are deleted after
 * {@code cleanupPeriodDays}). One line per (session, agent); a rerun replaces the line of a worker already recorded and
 * appends new ones, so the file never holds a duplicate.
 */
public final class DigestRecord {

    /** The {@code .syn/config.properties} key naming the file, relative to the repo root. */
    public static final String FILE_KEY = "digest.record-file";
    public static final String DEFAULT_FILE = "kb/reports/worker-digest.jsonl";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final List<String> COPIED = List.of("session", "agent", "agentType", "model", "turns", "weighted", "firstAt", "lastAt",
            "wallClockSec", "claimsVerifyPass", "verifyPassed", "verifyBackground", "claimWithoutVerify", "denials", "hookBlocks",
            "mvnTest", "skipTests", "compactions", "readCalls", "repeatedReads", "reportFound", "missingHooksLine",
            "missingFactsLine", "factsWrong", "toolCalls", "callsBeforeFirstEdit", "ctxAtFirstEdit");

    private DigestRecord() {
    }

    /** The persisted row of a digest: identity, model, raw and weighted tokens, tool-call counts, claim flags, timestamps. */
    public static ObjectNode row(JsonNode digest) {
        ObjectNode row = MAPPER.createObjectNode();
        for (String field : COPIED) {
            if (digest.has(field)) {
                row.set(field, digest.get(field));
            }
        }
        row.put("rawTokens", digest.path("tokens").path("total").asLong());
        row.set("tokens", digest.path("tokens"));
        return row;
    }

    /** Merges {@code digests} into {@code file}, idempotent per (session, agent); returns the number of lines now in the file. */
    public static int record(Path file, List<ObjectNode> digests) {
        List<ObjectNode> lines = new ArrayList<>(read(file));
        for (ObjectNode digest : digests) {
            ObjectNode row = row(digest);
            // A worker resumed from an earlier session was recorded there from part of its transcript.
            digest.path(SessionDigest.EARLIER_SESSIONS).forEach(session -> lines.removeIf(
                    line -> key(line).equals(session.asString("") + "/" + row.path("agent").asString(""))));
            int at = indexOf(lines, row);
            if (at < 0) {
                lines.add(row);
            } else {
                lines.set(at, row);
            }
        }
        write(file, lines);
        return lines.size();
    }

    private static int indexOf(List<ObjectNode> lines, ObjectNode row) {
        for (int i = 0; i < lines.size(); i++) {
            if (key(lines.get(i)).equals(key(row))) {
                return i;
            }
        }
        return -1;
    }

    private static String key(JsonNode row) {
        return row.path("session").asString("") + "/" + row.path("agent").asString("");
    }

    private static List<ObjectNode> read(Path file) {
        List<ObjectNode> lines = new ArrayList<>();
        if (!Files.isRegularFile(file)) {
            return lines;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                JsonNode node = line.isBlank() ? null : SessionLedger.parse(line);
                if (node instanceof ObjectNode object) {
                    lines.add(object);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return lines;
    }

    private static void write(Path file, List<ObjectNode> lines) {
        StringBuilder text = new StringBuilder();
        for (ObjectNode line : lines) {
            text.append(MAPPER.writeValueAsString(line)).append('\n');
        }
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, text.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
