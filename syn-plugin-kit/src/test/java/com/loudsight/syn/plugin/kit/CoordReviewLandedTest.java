package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.core.session.SessionDigest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class CoordReviewLandedTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final AtomicInteger COUNTER = new AtomicInteger();

    private static String assistant(String id, int input, int read, int create, String block) {
        return "{\"type\":\"assistant\",\"timestamp\":\"2026-12-01T10:00:00.000Z\",\"message\":{\"id\":\"" + id
                + "\",\"model\":\"claude-sonnet-5-5\",\"usage\":{\"input_tokens\":" + input + ",\"output_tokens\":7,\"cache_read_input_tokens\":"
                + read + ",\"cache_creation_input_tokens\":" + create + "},\"content\":[" + block + "]}}";
    }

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
    void landedMatchesAReportShaAgainstGitLogOrALandedPlanRow(@TempDir Path root) throws Exception {
        ObjectNode digest = digest(root, "commit abc1234");

        assertEquals("yes", CoordReviewLanded.of(List.of("abc1234ffff"), List.of()).landed(digest));
        assertEquals("yes", CoordReviewLanded.of(List.of(), List.of("| t-x | landed abc1234 |")).landed(digest));
        assertEquals("no", CoordReviewLanded.of(List.of("deadbeef"), List.of("| t-x | landed 999 |")).landed(digest));
    }

    @Test
    void topLineIsDescriptionTokensCallsBeforeEditRepeatedReadsLanded(@TempDir Path root) throws Exception {
        ObjectNode digest = digest(root, "commit abc1234");
        digest.put("description", "T-X do it");

        List<String> lines = CoordReviewPrevious.packet(List.of(root.resolve("sess")), List.of(digest), 0, List.of(),
                CoordReviewLanded.of(List.of("abc1234ffff"), List.of()));

        String top = lines.stream().filter(l -> l.startsWith("top ")).findFirst().orElseThrow();
        assertTrue(top.contains("T-X do it | "), top);
        assertTrue(top.endsWith(" | 3 | 1 | yes"), top);
    }
}
