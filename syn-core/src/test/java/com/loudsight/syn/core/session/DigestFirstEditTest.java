package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class DigestFirstEditTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static String assistant(String id, int input, int read, int create, String block) {
        return "{\"type\":\"assistant\",\"timestamp\":\"2026-12-01T10:00:00.000Z\",\"message\":{\"id\":\"" + id
                + "\",\"model\":\"claude-sonnet-5-5\",\"usage\":{\"input_tokens\":" + input + ",\"output_tokens\":7,\"cache_read_input_tokens\":"
                + read + ",\"cache_creation_input_tokens\":" + create + "},\"content\":[" + block + "]}}";
    }

    private static final AtomicInteger COUNTER = new AtomicInteger();

    private static String use(String name, String input) {
        return "{\"type\":\"tool_use\",\"id\":\"t-" + name + COUNTER.incrementAndGet() + "\",\"name\":\"" + name + "\",\"input\":" + input + "}";
    }

    private static ObjectNode digest(Path root, String report) throws Exception {
        Path dir = Files.createDirectories(root.resolve("sess").resolve("subagents"));
        Path file = dir.resolve("agent-aedit.jsonl");
        String handback = use("SubagentHandback", MAPPER.writeValueAsString(MAPPER.createObjectNode().put("message", report)));
        Files.writeString(file, String.join("\n",
                assistant("m1", 10, 100, 5, use("Read", "{\"file_path\":\"/r/A.java\"}")),
                assistant("m2", 20, 300, 6, use("Read", "{\"file_path\":\"/r/A.java\"}")),
                assistant("m3", 30, 900, 70, use("Grep", "{}") + "," + use("Edit", "{\"file_path\":\"/r/A.java\"}")),
                assistant("m4", 40, 1000, 80, use("Write", "{\"file_path\":\"/r/B.java\"}")),
                assistant("m5", 50, 1100, 90, handback)) + "\n", StandardCharsets.UTF_8);
        return SessionDigest.digest("sess", file);
    }

    @Test
    void firstEditRecordsCallsBeforeItAndThatMessagesContext(@TempDir Path root) throws Exception {
        ObjectNode digest = digest(root, "status: done abc1234 and the word defaced");

        assertEquals(3, digest.path("callsBeforeFirstEdit").asInt(), "two reads and a grep precede the first Edit");
        assertEquals(1000, digest.path("ctxAtFirstEdit").asLong(), "30 + 900 + 70 of the Edit message, not the later Write");
        assertEquals(1, digest.path("repeatedReads").asInt());
        assertEquals(List.of("abc1234"), digest.path("reportShas").valueStream().map(n -> n.asString()).toList());
    }

    @Test
    void recordedRowCarriesToolCallsRepeatedReadsAndFirstEditFigures(@TempDir Path root) throws Exception {
        ObjectNode row = DigestRecord.row(digest(root, "done"));

        assertEquals(1, row.path("repeatedReads").asInt());
        assertEquals(3, row.path("callsBeforeFirstEdit").asInt());
        assertEquals(1000, row.path("ctxAtFirstEdit").asLong());
        assertEquals(2, row.path("toolCalls").path("Read").asInt());
        assertTrue(row.has("toolCalls"));
    }

    @Test
    void recordedRowSaysWhetherAReportWasFound(@TempDir Path root) throws Exception {
        ObjectNode row = DigestRecord.row(digest(root, "done"));

        assertTrue(row.path("reportFound").asBoolean(), "without it, the missing-line flags of a row with no report read as compliant");
    }
}
