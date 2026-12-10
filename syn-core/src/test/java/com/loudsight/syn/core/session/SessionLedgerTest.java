package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SessionLedgerTest {

    private static final String TRANSCRIPT = """
            {"type":"user","timestamp":"2026-11-06T10:00:00.000Z","gitBranch":"master","message":{"role":"user","content":"do it"}}
            {"type":"assistant","timestamp":"2026-11-06T10:00:05.000Z","message":{"id":"m1","usage":{"input_tokens":10,"output_tokens":5,"cache_read_input_tokens":100,"cache_creation_input_tokens":20},"content":[{"type":"tool_use","id":"t1","name":"Edit","input":{"file_path":"/r/A.java"}}]}}
            {"type":"assistant","timestamp":"2026-11-06T10:00:06.000Z","message":{"id":"m1","usage":{"input_tokens":10,"output_tokens":5,"cache_read_input_tokens":100,"cache_creation_input_tokens":20},"content":[{"type":"tool_use","id":"t2","name":"Bash","input":{"command":"mvn -o verify -f pom.xml"}},{"type":"tool_use","id":"t3","name":"Agent","input":{}}]}}
            {"type":"user","timestamp":"2026-11-06T10:01:00.000Z","message":{"content":[{"type":"tool_result","tool_use_id":"t2","is_error":true,"content":"BUILD FAILURE"}]}}
            {"type":"assistant","timestamp":"2026-11-06T10:01:05.000Z","message":{"id":"m2","usage":{"input_tokens":1,"output_tokens":2},"content":[{"type":"tool_use","id":"t4","name":"Bash","input":{"command":"git commit -m x"}}]}}
            {"type":"user","timestamp":"2026-11-06T10:01:10.000Z","message":{"content":[{"type":"tool_result","tool_use_id":"t4","content":"ok"}]}}
            {"type":"user","timestamp":"2026-11-06T10:02:00.000Z","message":{"content":[{"type":"text","text":"[Request interrupted by user]"}]}}
            {"type":"user","timestamp":"2026-11-06T10:03:00.000Z","message":{"content":"no, do it differently"}}
            not json
            """;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void summarizesOneSession(@TempDir Path root) throws Exception {
        Path file = Files2.write(root.resolve("abc-123.jsonl"), TRANSCRIPT);

        JsonNode entry = SessionLedger.summarize(file);

        assertEquals("abc-123", entry.path("session").asString());
        assertEquals("2026-11-06", entry.path("date").asString());
        assertEquals("master", entry.path("branch").asString());
        assertEquals(11, entry.path("tokensIn").asLong(), "m1 counted once");
        assertEquals(7, entry.path("tokensOut").asLong());
        assertEquals(100, entry.path("cacheRead").asLong());
        assertEquals(180, entry.path("wallClockSec").asLong());
        assertEquals(1, entry.path("commits").asInt());
        assertEquals("/r/A.java", entry.path("files").get(0).asString());
        assertEquals(1, entry.path("oracles").size());
        assertEquals(false, entry.path("oracles").get(0).path("ok").asBoolean());
        assertEquals(2, entry.path("nudges").asInt(), "interrupt turn and the correction");
        assertEquals(1, entry.path("interrupts").asInt());
        assertEquals(1, entry.path("subagents").asInt());
    }

    private static final String LONG_CMD = "mvn verify " + "x".repeat(200);

    private static final String GOLDEN_TRANSCRIPT = String.join("\n",
            "{\"type\":\"user\",\"timestamp\":\"2026-11-06T10:00:00.000Z\",\"gitBranch\":\"feat\",\"message\":{\"content\":\"start\"}}",
            "{\"type\":\"assistant\",\"timestamp\":\"2026-11-06T10:00:01.000Z\",\"cwd\":\"/r\",\"message\":{\"id\":\"a1\","
                    + "\"usage\":{\"input_tokens\":3,\"output_tokens\":4,\"cache_read_input_tokens\":5,\"cache_creation_input_tokens\":6},"
                    + "\"content\":[{\"type\":\"tool_use\",\"id\":\"n1\",\"name\":\"NotebookEdit\",\"input\":{\"notebook_path\":\"/r/nb/x.ipynb\"}},"
                    + "{\"type\":\"tool_use\",\"id\":\"ok1\",\"name\":\"Bash\",\"input\":{\"command\":\"syn deploy-check-preflight\"}},"
                    + "{\"type\":\"tool_use\",\"id\":\"long1\",\"name\":\"Bash\",\"input\":{\"command\":\"" + LONG_CMD + "\"}},"
                    + "{\"type\":\"tool_use\",\"id\":\"ce\",\"name\":\"Bash\",\"input\":{\"command\":\"git commit -m e\"}},"
                    + "{\"type\":\"tool_use\",\"id\":\"cg\",\"name\":\"Bash\",\"input\":{\"command\":\"git commit -m g\"}},"
                    + "{\"type\":\"tool_use\",\"id\":\"tk\",\"name\":\"Task\",\"input\":{}},"
                    + "{\"type\":\"text\",\"text\":\"hi\"}]}}",
            "{\"type\":\"user\",\"timestamp\":\"2026-11-06T10:00:02.000Z\",\"message\":{\"content\":["
                    + "{\"type\":\"tool_result\",\"tool_use_id\":\"ok1\",\"content\":\"fine\"},"
                    + "{\"type\":\"tool_result\",\"tool_use_id\":\"long1\",\"is_error\":true,\"content\":\"The user doesn't want to proceed\"},"
                    + "{\"type\":\"tool_result\",\"tool_use_id\":\"ce\",\"is_error\":true,\"content\":\"boom\"},"
                    + "{\"type\":\"tool_result\",\"tool_use_id\":\"cg\",\"content\":\"ok\"}]}}",
            "{\"type\":\"user\",\"timestamp\":\"2026-11-06T10:00:03.000Z\",\"isSidechain\":true,\"message\":{\"content\":\"side turn\"}}",
            "{\"type\":\"user\",\"timestamp\":\"2026-11-06T10:00:04.000Z\",\"isMeta\":true,\"message\":{\"content\":\"meta turn\"}}",
            "{ corrupt line",
            "{\"type\":\"user\",\"timestamp\":\"not-a-time\",\"message\":{\"content\":\"[Request interrupted by user] again\"}}",
            "{\"type\":\"user\",\"timestamp\":\"2026-11-06T10:00:10.000Z\",\"message\":{\"content\":\"third\"}}",
            "");

    private static final String GOLDEN_ENTRY = "{\"date\":\"2026-11-06\",\"session\":\"gold\",\"branch\":\"feat\",\"tokensIn\":3,"
            + "\"tokensOut\":4,\"cacheRead\":5,\"cacheCreate\":6,\"wallClockSec\":10,\"commits\":1,\"files\":[\"nb/x.ipynb\"],"
            + "\"filesTotal\":1,\"oracles\":[{\"cmd\":\"syn deploy-check-preflight\",\"ok\":true,\"finished\":true},"
            + "{\"cmd\":\"" + LONG_CMD.substring(0, 160) + "\",\"ok\":false,\"finished\":true}],\"nudges\":2,"
            + "\"nudgesNote\":\"approximate: human-typed turns after the first, excluding injected notifications, reminders and command wrappers\","
            + "\"interrupts\":1,\"denials\":1,\"subagents\":1}";

    @Test
    void goldenEntryPinsEveryField(@TempDir Path root) throws Exception {
        Path file = Files2.write(root.resolve("gold.jsonl"), GOLDEN_TRANSCRIPT);

        assertEquals(GOLDEN_ENTRY, MAPPER.writeValueAsString(SessionLedger.summarize(file)));
    }

    @Test
    void goldenNoTimestampsAndNoExtension(@TempDir Path root) throws Exception {
        Path file = Files2.write(root.resolve("plain-name"), "{\"type\":\"user\",\"message\":{\"content\":\"only\"}}\n");

        assertEquals("{\"date\":\"\",\"session\":\"plain-name\",\"branch\":\"\",\"tokensIn\":0,\"tokensOut\":0,\"cacheRead\":0,"
                + "\"cacheCreate\":0,\"wallClockSec\":0,\"commits\":0,\"files\":[],\"filesTotal\":0,\"oracles\":[],\"nudges\":0,"
                + "\"nudgesNote\":\"approximate: human-typed turns after the first, excluding injected notifications, reminders and command wrappers\","
                + "\"interrupts\":0,\"denials\":0,\"subagents\":0}", MAPPER.writeValueAsString(SessionLedger.summarize(file)));
    }

    @Test
    void recordsDistinctRepoRelativeFilesCapped(@TempDir Path root) throws Exception {
        StringBuilder transcript = new StringBuilder();
        transcript.append("{\"type\":\"user\",\"timestamp\":\"2026-11-06T10:00:00.000Z\",\"cwd\":\"/r\",\"message\":{\"content\":\"go\"}}\n");
        for (int i = 0; i < 210; i++) {
            transcript.append("{\"type\":\"assistant\",\"cwd\":\"/r\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"w")
                    .append(i).append("\",\"name\":\"Write\",\"input\":{\"file_path\":\"/r/src/F").append(i % 205).append(".java\"}}]}}\n");
        }
        transcript.append("{\"type\":\"assistant\",\"cwd\":\"/r\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"o\",\"name\":\"Edit\",\"input\":{\"file_path\":\"/elsewhere/X\"}}]}}\n");
        Path file = Files2.write(root.resolve("s.jsonl"), transcript.toString());

        JsonNode entry = SessionLedger.summarize(file);

        assertEquals(200, entry.path("files").size());
        assertEquals(206, entry.path("filesTotal").asInt(), "205 distinct repo files plus one outside");
        assertEquals("/elsewhere/X", entry.path("files").get(0).asString(), "sorted; outside paths stay absolute");
        assertEquals("src/F0.java", entry.path("files").get(1).asString());
        assertEquals("a/b", SessionLedger.relativize("/r/a/b", "/r/"));
        assertEquals("/rx/a", SessionLedger.relativize("/rx/a", "/r"));
    }

    private static final String COORDINATOR = """
            {"type":"user","timestamp":"2026-11-06T10:00:00.000Z","message":{"content":"coordinate"}}
            {"type":"user","timestamp":"2026-11-06T10:01:00.000Z","message":{"content":"<task-notification>\\n<task-id>a</task-id></task-notification>"}}
            {"type":"user","timestamp":"2026-11-06T10:01:10.000Z","message":{"content":[{"type":"text","text":"<task-notification>done</task-notification>"}]}}
            {"type":"user","timestamp":"2026-11-06T10:01:20.000Z","message":{"content":[{"type":"text","text":"<system-reminder>x</system-reminder>"}]}}
            {"type":"user","timestamp":"2026-11-06T10:01:30.000Z","message":{"content":"[SYSTEM NOTIFICATION] worker finished"}}
            {"type":"user","timestamp":"2026-11-06T10:01:40.000Z","message":{"content":"<subagent-result>report</subagent-result>"}}
            {"type":"user","timestamp":"2026-11-06T10:01:50.000Z","message":{"content":"<command-name>/coordinate</command-name>"}}
            {"type":"user","timestamp":"2026-11-06T10:01:55.000Z","message":{"content":"<local-command-stdout>ok</local-command-stdout>"}}
            {"type":"user","timestamp":"2026-11-06T10:01:56.000Z","message":{"content":"Another Claude session sent a message:\\n<agent-message from=\\"x\\">hi</agent-message>"}}
            {"type":"user","timestamp":"2026-11-06T10:01:57.000Z","message":{"content":"This session is being continued from a previous conversation that ran out of context."}}
            {"type":"user","timestamp":"2026-11-06T10:01:58.000Z","message":{"content":"<bash-input>ls</bash-input>"}}
            {"type":"user","timestamp":"2026-11-06T10:02:00.000Z","message":{"content":"actually land T5 first"}}
            """;

    @Test
    void injectedTurnsAreNotNudges(@TempDir Path root) throws Exception {
        Path file = Files2.write(root.resolve("coord.jsonl"), COORDINATOR);

        JsonNode entry = SessionLedger.summarize(file);

        assertEquals(1, entry.path("nudges").asInt(), "only the human correction counts");
    }

}
