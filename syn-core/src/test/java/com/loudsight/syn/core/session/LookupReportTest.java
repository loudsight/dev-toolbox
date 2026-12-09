package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The lookup report over synthetic main and worker transcripts. */
class LookupReportTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-11-27");
    private static final String IN_WINDOW = "2026-11-26T10:00:00Z";
    private static final String BEFORE = "2026-11-01T10:00:00Z";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** A tool call and its result of {@code kilobytes} KB, as two transcript lines. */
    private static String call(String id, String at, String tool, String field, String value, int kilobytes) {
        ObjectNode use = MAPPER.createObjectNode().put("type", "assistant").put("timestamp", at).put("cwd", "/home/u/code/repo");
        ObjectNode block = use.putObject("message").putArray("content").addObject().put("type", "tool_use").put("id", id).put("name", tool);
        block.putObject("input").put(field, value);
        ObjectNode result = MAPPER.createObjectNode().put("type", "user").put("timestamp", at);
        result.putObject("message").putArray("content").addObject().put("type", "tool_result").put("tool_use_id", id)
                .put("content", "x".repeat(kilobytes * 1024));
        return use + "\n" + result + "\n";
    }

    private static String bash(String id, String command, int kilobytes) {
        return call(id, IN_WINDOW, "Bash", "command", command, kilobytes);
    }

    /**
     * Two sessions. Each main transcript greps the kb; each has a worker that greps for a type, one of them after
     * codemap-find. Session b's main transcript repeats a call of session a, as a resumed session does.
     */
    private static Path transcripts(Path root) throws Exception {
        Path dir = root.resolve("projects").resolve("-home-u-code-repo");
        Files2.write(dir.resolve("a.jsonl"), bash("m1", "grep -rn SECRETWORD kb/recipes", 2)
                + call("m2", IN_WINDOW, "Read", "file_path", "/home/u/code/repo/Hidden.java", 1)
                + call("old", BEFORE, "Bash", "command", "grep -rn ancient kb", 50)
                + "not json \"tool_use\"\n");
        Files2.write(dir.resolve("b.jsonl"), bash("m1", "grep -rn SECRETWORD kb/recipes", 2)
                + bash("m3", "scripts/syn fact-find-docs SECRETWORD", 1) + bash("m4", "grep -rn SECRETWORD kb/facts", 4)
                + bash("m5", "mvn -o verify", 3));
        Files2.write(dir.resolve("a/subagents/agent-1.jsonl"), bash("w1", "grep -rn SecretType modules", 10)
                + bash("w2", "grep -n BUILD /private/tmp/s/scratchpad/verify.log", 1)
                + call("w3", IN_WINDOW, "Read", "file_path", "/home/u/code/repo/modules/a/target/x.txt", 1)
                + call("w4", IN_WINDOW, "WebSearch", "query", "SECRETWORD", 1));
        Files2.write(dir.resolve("b/subagents/agent-2.jsonl"),
                call("w5", BEFORE, "Bash", "command", "scripts/syn codemap-find SecretType", 1)
                        + bash("w6", "grep -rn SecretType modules; cat kb/recipes/hidden.md", 8)
                        + call("w7", IN_WINDOW, "Grep", "pattern", "SecretType", 2));
        return dir;
    }

    private static LookupReport report(List<Path> directories, int minSessions) throws Exception {
        LocalDate from = TODAY.minusDays(7);
        return LookupReport.of(LookupTally.read(directories, from), from, directories.size(), minSessions);
    }

    private static JsonNode json(Path dir, int minSessions) throws Exception {
        return MAPPER.readTree(MAPPER.writeValueAsString(report(List.of(dir), minSessions)));
    }

    private static List<String> row(JsonNode rows, String key, String value, String... fields) {
        for (JsonNode row : rows) {
            if (value.equals(row.path(key).asString(""))) {
                return List.of(fields).stream().map(field -> row.path(field).asString("")).toList();
            }
        }
        return List.of();
    }

    @Test
    void countsMainAndWorkerLookupsOnceAndLeavesOutOwnOutput(@TempDir Path root) throws Exception {
        JsonNode report = json(transcripts(root), 1);

        assertEquals("2026-11-20", report.path("since").asString(""));
        assertEquals(2, report.path("sessions").asInt());
        assertEquals(2, report.path("mainTranscripts").asInt());
        assertEquals(2, report.path("workerTranscripts").asInt());
        assertEquals(1, report.path("duplicates").asInt(), "m1 is in two transcripts");
        assertEquals(2, report.path("mainRawSearches").asInt());
        assertEquals(3, report.path("workerRawSearches").asInt(), "two shell calls and one Grep");
        JsonNode categories = report.path("categories");
        assertEquals(List.of("0", "2"), row(categories, "category", "own-output read (not a lookup)", "mainCalls", "workerCalls"));
        assertEquals(List.of("1", "0"), row(categories, "category", "Read tool", "mainCalls", "workerCalls"));
        assertEquals(List.of("1", "0"), row(categories, "category", "syn lookup", "mainCalls", "workerCalls"));
        assertEquals(List.of("0", "1"), row(categories, "category", "web", "mainCalls", "workerCalls"));
        assertEquals(List.of("5", "6"), row(categories, "category", "all tool calls", "mainCalls", "workerCalls"));
        assertEquals(List.of("1", "0"), row(report.path("synLookups"), "command", "fact-find-docs", "mainCalls", "workerCalls"));
        assertEquals(List.of(), row(report.path("synLookups"), "command", "codemap-find", "mainCalls"), "run before the window");

        JsonNode shapes = report.path("shapes");
        String[] fields = {"use", "mainCalls", "workerCalls", "transcripts", "sessions", "kb", "untried"};
        assertEquals(List.of("codemap-find", "0", "3", "2", "2", "16", "1"),
                row(shapes, "shape", SearchShape.JAVA_TYPE_NAME.label(), fields), "worker 2 had tried codemap-find; worker 1 had not");
        assertEquals(List.of("fact-find-docs", "2", "0", "2", "2", "6", "1"),
                row(shapes, "shape", SearchShape.KB_ACROSS.label(), fields), "the second grep came after fact-find-docs");
        assertEquals(List.of("grep is right", "0", "1", "1", "1", "4", "-1"),
                row(shapes, "shape", SearchShape.KB_READ.label(), fields), "half of the shared result");
        assertEquals(SearchShape.JAVA_TYPE_NAME.label(), shapes.get(0).path("shape").asString(""), "ranked by result size");
    }

    @Test
    void printsShapesAndNumbersOnlyAndFoldsRareShapes(@TempDir Path root) throws Exception {
        Path dir = transcripts(root);

        String text = report(List.of(dir), 2).human(2);

        assertTrue(text.contains("Raw searches (shell search + Grep/Glob tool): main 2, worker 3"), text);
        assertTrue(Pattern.compile("0 +3 +2 +2 +16 +1  java: type name search across dirs -> codemap-find").matcher(text).find(), text);
        assertTrue(text.contains("not listed: 1 shapes, 1 calls, 4 KB"), text);
        assertFalse(Pattern.compile("(?i)secret|hidden|/home/|ancient").matcher(text).find(), "no query or path: " + text);
        assertTrue(text.lines().count() <= LookupReport.MAX_ROWS + 25, text);
    }


    @Test
    void readsEachRealProjectDirectoryOfTheCheckoutOnce(@TempDir Path root) throws Exception {
        Path projects = Files.createDirectories(root.resolve("projects"));
        Path parent = Files.createDirectories(projects.resolve("-home-u-code"));
        Path library = Files.createDirectories(projects.resolve("-home-u-code-repo-library"));
        Files.createDirectories(projects.resolve("-home-u-code-other"));
        Files.createSymbolicLink(projects.resolve("-home-u-code-repo"), Path.of("-home-u-code"));
        Files.createSymbolicLink(projects.resolve("-home-u-code-repo-again"), Path.of("-home-u-code"));

        List<Path> found = LookupReport.projectDirectories(projects, "-home-u-code-repo");

        assertEquals(List.of(parent.toRealPath(), library.toRealPath()), found);
    }
}
