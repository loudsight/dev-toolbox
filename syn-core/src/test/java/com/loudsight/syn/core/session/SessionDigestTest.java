package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class SessionDigestTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final List<String> SECRETS = List.of("SECRET-PROMPT", "SECRET-THOUGHT", "SECRET-FILE-BODY", "TAIL-SECRET");

    private static Path projects() throws URISyntaxException {
        return Path.of(Objects.requireNonNull(SessionDigestTest.class.getResource("/session-digest-workers/projects")).toURI());
    }

    private static Path worker(String session, String agent) throws URISyntaxException {
        return projects().resolve(session).resolve("subagents").resolve("agent-" + agent + ".jsonl");
    }

    @Test
    void claimOfPassWithoutAPassingForegroundVerifyIsFlagged() throws Exception {
        JsonNode digest = SessionDigest.digest("sess-1", worker("sess-1", "aclaim"));

        assertEquals("aclaim", digest.path("agent").asString());
        assertEquals("T-CLAIM claims pass without verify", digest.path("description").asString(), "from the meta file");
        assertEquals("claude-opus-5-5", digest.path("model").asString());
        assertTrue(digest.path("claimsVerifyPass").asBoolean());
        assertEquals(0, digest.path("verifyPassed").asInt(), "the only verify failed; the api-request-blob copy is not a call");
        assertTrue(digest.path("claimWithoutVerify").asBoolean());
        assertEquals(6, digest.path("turns").asInt(), "distinct message ids; m2 spans two lines");
        assertEquals(34, digest.path("tokens").path("input").asLong());
        assertEquals(14, digest.path("tokens").path("output").asLong());
        assertEquals(6000, digest.path("tokens").path("cacheRead").asLong());
        assertEquals(100, digest.path("tokens").path("cacheCreate").asLong());
        assertEquals(6148, digest.path("tokens").path("total").asLong());
        assertEquals(3001, digest.path("peakContext").asLong());
        assertEquals(300, digest.path("wallClockSec").asLong());
        assertEquals(1, digest.path("mvnTest").asInt());
        assertEquals(1, digest.path("skipTests").asInt());
        assertEquals(3, digest.path("readCalls").asInt());
        assertEquals(2, digest.path("repeatedReads").asInt());
        assertEquals("/r/A.java", digest.path("mostReadFile").asString());
        assertEquals(3, digest.path("mostReadCount").asInt());
        assertEquals(1, digest.path("malformedLines").asInt());
        assertTrue(digest.path("reportFound").asBoolean());
        assertTrue(digest.path("missingHooksLine").asBoolean());
        assertEquals(200, digest.path("reportHead").asString().length());
        assertTrue(digest.path("reportHead").asString().startsWith("status: done"));
        assertEquals(0, digest.path("denials").asInt());
        assertEquals(0, digest.path("compactions").asInt());
    }

    @Test
    void passingVerifyIsNotFlagged() throws Exception {
        JsonNode digest = SessionDigest.digest("sess-1", worker("sess-1", "apass"));

        assertTrue(digest.path("claimsVerifyPass").asBoolean());
        assertEquals(1, digest.path("verifyPassed").asInt());
        assertFalse(digest.path("claimWithoutVerify").asBoolean());
        assertEquals(2, digest.path("turns").asInt());
        assertEquals(129, digest.path("tokens").path("total").asLong());
        assertEquals("claude-sonnet-5-5", digest.path("model").asString());
        assertEquals(100, digest.path("wallClockSec").asLong());
        assertFalse(digest.path("missingHooksLine").asBoolean());
        assertEquals(0, digest.path("mvnTest").asInt());
        assertEquals(0, digest.path("malformedLines").asInt());
    }

    @Test
    void denialHookBlockAndHookMessageAreCountedAndAToolUseEndingHasNoReport() throws Exception {
        JsonNode digest = SessionDigest.digest("sess-1", worker("sess-1", "adeny"));

        assertEquals(1, digest.path("denials").asInt());
        assertEquals(1, digest.path("hookBlocks").asInt());
        assertEquals(1, digest.path("hookMessages").asInt());
        assertFalse(digest.path("reportFound").asBoolean(), "the last assistant block is a Bash call, not a report");
        assertFalse(digest.path("claimsVerifyPass").asBoolean(), "text before a later tool call is not the report");
        assertFalse(digest.path("claimWithoutVerify").asBoolean());
        assertEquals("", digest.path("description").asString(), "no meta file");
        assertEquals(3, digest.path("turns").asInt());
    }

    @Test
    void compactionCountedAndAnUnnotifiedBackgroundVerifyIsNoProof() throws Exception {
        JsonNode digest = SessionDigest.digest("sess-1", worker("sess-1", "acompact"));

        assertEquals(1, digest.path("compactions").asInt());
        assertEquals(155_100, digest.path("peakContext").asLong());
        assertEquals(1, digest.path("verifyBackground").asInt());
        assertEquals(0, digest.path("verifyPassed").asInt());
        assertTrue(digest.path("claimsVerifyPass").asBoolean(), "plain-text final report");
        assertTrue(digest.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void backgroundVerifyCountsOnlyWhenItsNotificationSaysExitCodeZero() throws Exception {
        JsonNode digest = SessionDigest.digest("sess-1", worker("sess-1", "abg"));

        assertEquals(2, digest.path("verifyBackground").asInt());
        assertEquals(1, digest.path("verifyPassed").asInt(), "bgok's notification says exit code 0; bgfail's says 1");
        assertTrue(digest.path("claimsVerifyPass").asBoolean(), "a long command between 'verify' and 'passed'");
        assertFalse(digest.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void claimDetection() {
        assertTrue(SessionDigest.claimsVerifyPass(
                "verify: `mvn -o verify -f build/syn/pom.xml -pl syn-engine,syn-plugin-graph,syn-plugin-deploy` passed. Tests: 278"));
        assertTrue(SessionDigest.claimsVerifyPass("mvn -o verify: pass (12 tests)"));
        assertTrue(SessionDigest.claimsVerifyPass("Verify: PASS"));
        assertTrue(SessionDigest.claimsVerifyPass("BUILD SUCCESS (mvn -o verify)"));
        assertFalse(SessionDigest.claimsVerifyPass("BUILD SUCCESS"), "names no goal");
        assertFalse(SessionDigest.claimsVerifyPass("mvn -o test: BUILD SUCCESS"));
        assertFalse(SessionDigest.claimsVerifyPass("verify: fail (FooTest)"));
        assertFalse(SessionDigest.claimsVerifyPass("verify: not run"));
        assertFalse(SessionDigest.claimsVerifyPass("Hooks: pre-commit passed, with no --no-verify. Conventions check passed"),
                "--no-verify is not a verify run");
        assertFalse(SessionDigest.claimsVerifyPass("status: done"));
    }

    @Test
    void aStatementThatNothingWasVerifiedIsNoClaim() {
        assertFalse(SessionDigest.claimsVerifyPass("test: BUILD SUCCESS. No `verify`, since no code changed."));
        assertFalse(SessionDigest.claimsVerifyPass("mvn -o verify: not run, no module changed; dependency:tree succeeded"));
        assertFalse(SessionDigest.claimsVerifyPass("`mvn -o verify -f pom.xml`: NOT passing"));
        assertFalse(SessionDigest.claimsVerifyPass("the final `mvn -o verify` cannot pass"));
        assertFalse(SessionDigest.claimsVerifyPass("mvn -o verify -pl backend: BUILD FAILURE, bot gate classes passed"));
        assertTrue(SessionDigest.claimsVerifyPass("verify: no failures, BUILD SUCCESS"), "'no' about something else");
        assertTrue(SessionDigest.claimsVerifyPass("verify of a: not run\nverify of b: passed"), "judged match by match");
    }

    /** A transcript segment of agent {@code ar} in {@code session}, as a resumed session writes it. */
    private static void segment(Path root, String session, String... lines) throws IOException {
        Path dir = Files.createDirectories(root.resolve(session).resolve("subagents"));
        Files.write(dir.resolve("agent-ar.jsonl"), List.of(lines), StandardCharsets.UTF_8);
    }

    private static String after(String parentUuid, String line) {
        return "{\"parentUuid\":\"" + parentUuid + "\"," + line.substring(1);
    }

    private static String at(String uuid, int minute, String line) {
        return "{\"uuid\":\"" + uuid + "\",\"timestamp\":\"2026-01-01T10:0" + minute + ":00Z\"," + line.substring(1);
    }

    @Test
    void aResumedWorkersSegmentsAreJudgedAsOneTranscript(@TempDir Path root) throws Exception {
        String call = at("u1", 1, bash("t1", "mvn -o verify"));
        // The later session sorts first by name: segments are ordered by their time.
        segment(root, "sess-b", call, at("u2", 2, result("t1", false)));
        segment(root, "sess-a", call, at("u3", 3, report("verify: passed")));

        List<ObjectNode> digests = SessionDigest.digestAll(SessionDigest.sessions(root, ""), "sess-a", LocalDate.MIN, null);

        assertEquals(1, digests.size());
        JsonNode digest = digests.get(0);
        assertEquals("sess-a", digest.path("session").asString(""));
        assertEquals("sess-b", digest.path("earlierSessions").path(0).asString(""));
        assertEquals(1, digest.path("verifyPassed").asInt(), "the repeated call record counts once");
        assertFalse(digest.path("claimWithoutVerify").asBoolean());
        assertTrue(SessionDigest.digestAll(SessionDigest.sessions(root, ""), "none", LocalDate.MIN, null).isEmpty());
    }

    @Test
    void aResumedWorkerThatNeverVerifiedIsStillFlagged(@TempDir Path root) throws Exception {
        segment(root, "sess-a", at("u1", 1, bash("t1", "mvn -o compile")), at("u2", 2, result("t1", false)));
        segment(root, "sess-b", after("u2", at("u3", 3, report("verify: passed"))));

        List<ObjectNode> digests = SessionDigest.digestAll(SessionDigest.sessions(root, ""), LocalDate.MIN, null);

        assertEquals(1, digests.size());
        assertTrue(digests.get(0).path("claimWithoutVerify").asBoolean());
    }

    @Test
    void anUnrelatedTranscriptOfTheSameAgentNameLendsNoVerification(@TempDir Path root) throws Exception {
        segment(root, "sess-a", at("u1", 1, bash("t1", "mvn -o verify")), at("u2", 2, result("t1", false)));
        segment(root, "sess-b", after("u9", at("u3", 3, bash("t2", "mvn -o compile"))), at("u4", 4, report("verify: passed")));

        List<ObjectNode> digests = SessionDigest.digestAll(SessionDigest.sessions(root, ""), LocalDate.MIN, null);

        assertEquals(2, digests.size());
        assertTrue(digests.stream().anyMatch(digest -> digest.path("claimWithoutVerify").asBoolean()));
    }

    @Test
    void recordingAResumedWorkerDropsTheRowOfItsEarlierSegment(@TempDir Path root) throws Exception {
        Path file = root.resolve("record.jsonl");
        Files.writeString(file, "{\"session\":\"sess-a\",\"agent\":\"ar\"}\n{\"session\":\"sess-a\",\"agent\":\"other\"}\n");
        segment(root, "sess-a", at("u1", 1, bash("t1", "mvn -o verify")));
        segment(root, "sess-b", after("u1", at("u2", 2, report("done"))));

        int lines = DigestRecord.record(file, SessionDigest.digestAll(SessionDigest.sessions(root, ""), LocalDate.MIN, null));

        assertEquals(2, lines);
        assertFalse(Files.readString(file).contains("\"session\":\"sess-a\",\"agent\":\"ar\""));
    }

    @Test
    void writesOneJsonPerWorkerOfTheSessionAndPrintsNoMessageText(@TempDir Path out) throws Exception {
        String stdout = table(projects(), "sess-1", out.resolve("digest"), 25);

        Path sessionDir = out.resolve("digest").resolve("sess-1");
        List<Path> files;
        try (Stream<Path> list = Files.list(sessionDir)) {
            files = list.sorted().toList();
        }
        assertEquals(6, files.size(), files.toString());
        assertTrue(Files.isRegularFile(sessionDir.resolve("aclaim.json")));
        assertFalse(Files.exists(out.resolve("digest").resolve("sess-2")), "--session filters");
        assertTrue(stdout.contains("6 workers"), stdout);
        assertTrue(stdout.contains("aclaim"), stdout);
        assertTrue(stdout.contains("claim-no-verify: 2"), stdout);
        for (String secret : SECRETS) {
            assertFalse(stdout.contains(secret), secret + " leaked to stdout");
            for (Path file : files) {
                assertFalse(Files.readString(file, StandardCharsets.UTF_8).contains(secret), secret + " leaked to " + file);
            }
        }
        assertEquals("aclaim", MAPPER.readTree(sessionDir.resolve("aclaim.json").toFile()).path("agent").asString());
    }

    @Test
    void dryRunWritesNothing(@TempDir Path out) throws Exception {
        String stdout = table(projects(), "", null, 25);

        assertTrue(stdout.contains("7 workers"), stdout);
        assertFalse(Files.exists(out.resolve("digest")));
    }

    @Test
    void factsLineIsParsedLikeTheHooksLine() throws Exception {
        JsonNode wrong = SessionDigest.digest("sess-1", worker("sess-1", "afacts"));
        assertFalse(wrong.path("missingFactsLine").asBoolean());
        assertEquals("wrong host-access: ssh printed Permission denied", wrong.path("factsLine").asString());
        assertTrue(wrong.path("factsWrong").asBoolean());

        JsonNode none = SessionDigest.digest("sess-1", worker("sess-1", "apass"));
        assertTrue(none.path("missingFactsLine").asBoolean(), "apass reports hooks but no facts");
        assertEquals("", none.path("factsLine").asString());
        assertFalse(none.path("factsWrong").asBoolean());

        JsonNode noReport = SessionDigest.digest("sess-1", worker("sess-1", "adeny"));
        assertFalse(noReport.path("missingFactsLine").asBoolean(), "no report, nothing to be missing from");
    }

    @Test
    void factsLineClassification() {
        assertTrue(SessionDigest.factsWrong("facts: relied on a, b | wrong c: evidence"));
        assertFalse(SessionDigest.factsWrong("relied on host-access"));
        assertFalse(SessionDigest.factsWrong("none"));
        assertEquals("none", SessionDigest.factsLine("status: done\n- facts: none\nhooks: none"));
        assertEquals("", SessionDigest.factsLine("status: done"));
    }

    @Test
    void tableShowsAFactsColumn(@TempDir Path out) throws Exception {
        String stdout = table(projects(), "", null, 25);
        assertTrue(stdout.contains(" facts "), stdout);
        assertTrue(stdout.lines().anyMatch(line -> line.startsWith("afacts") && line.contains(" WRONG ")), stdout);
    }

    private static JsonNode weightAgent(String agent) throws URISyntaxException {
        Path dir = Path.of(Objects.requireNonNull(SessionDigestTest.class.getResource("/session-digest-weights/projects")).toURI());
        return SessionDigest.digest("sess-w", dir.resolve("sess-w").resolve("subagents").resolve("agent-" + agent + ".jsonl"));
    }

    @Test
    void weightedTokensUseTheKbWeightsAndTheCacheWriteSplit() throws Exception {
        JsonNode opus = weightAgent("aopus");
        // 100 input + 10 output x 5 + 1000 read x 0.05 (Opus 5.5) + 100 5m write x 1.25 + 300 1h write x 2
        assertEquals(925, opus.path("weighted").asLong());
        JsonNode haiku = weightAgent("ahaiku");
        // 200 + 20 x 5 + 1000 x 0.1 + 100 unsplit write x 1.25
        assertEquals(525, haiku.path("weighted").asLong());
        assertEquals(1510, opus.path("byModel").path("claude-opus-5-5").path("tokens").asLong());
        assertEquals(925, opus.path("byModel").path("claude-opus-5-5").path("weighted").asLong());
        assertEquals(6148, SessionDigest.digest("sess-1", worker("sess-1", "aclaim")).path("tokens").path("total").asLong(),
                "raw tokens still reported");
        assertEquals(0.05, SessionDigest.readWeight("claude-sonnet-5-5"));
        assertEquals(0.1, SessionDigest.readWeight("claude-sonnet-5"));
    }

    @Test
    void sessionSummaryLeadsWithWeightedTotalAndPerModelShares(@TempDir Path out) throws Exception {
        Path dir = Path.of(Objects.requireNonNull(SessionDigestTest.class.getResource("/session-digest-weights/projects")).toURI());
        String stdout = table(dir, "", null, 25);

        // opus 925 + 10, haiku 525: 1460 weighted, 2840 raw; opus 64%, haiku 36%
        assertTrue(stdout.contains("session sess-w: weighted 1k (raw 2k), 3 agents; claude-haiku-5-5 36%, claude-opus-5-5 64%"),
                stdout);
        assertTrue(stdout.contains("model claude-opus-5-5: weighted 935 (raw 1k), 64% of weighted"), stdout);
        assertTrue(stdout.contains("model claude-haiku-5-5: weighted 525 (raw 1k), 36% of weighted"), stdout);
    }

    @Test
    void aPassingMvnInstallCountsAsAVerification() throws Exception {
        JsonNode digest = weightAgent("ainstall");

        assertTrue(digest.path("claimsVerifyPass").asBoolean());
        assertEquals(1, digest.path("verifyPassed").asInt());
        assertFalse(digest.path("claimWithoutVerify").asBoolean());
    }

    private static String call(String id, String tool, String key, String value) {
        return "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"" + id + "\",\"name\":\"" + tool
                + "\",\"input\":{\"" + key + "\":\"" + value + "\"}}]}}";
    }

    private static String bash(String id, String command) {
        return call(id, "Bash", "command", command);
    }

    private static String result(String id, boolean error) {
        return "{\"type\":\"user\",\"message\":{\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"" + id + "\",\"is_error\":"
                + error + ",\"content\":\"out\"}]}}";
    }

    private static String report(String text) {
        return "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"" + text + "\"}]}}";
    }

    private static JsonNode digestOf(Path dir, String... lines) throws IOException {
        Path file = Files.write(dir.resolve("agent-ainline.jsonl"), List.of(lines), StandardCharsets.UTF_8);
        return SessionDigest.digest("sess-i", file);
    }

    @Test
    void aQuotedPassFromAWorkerWithNothingToVerifyIsNotFlagged(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, call("t1", "Edit", "file_path", "/r/kb/plans/plan.md"),
                bash("t2", "git -C /r/kb commit -m plan"), report("Flags: tree landed, its log says verify BUILD SUCCESS"));

        assertTrue(digest.path("claimsVerifyPass").asBoolean());
        assertFalse(digest.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void aPassClaimAfterASourceChangeWithNoVerifyIsFlagged(@TempDir Path dir) throws Exception {
        JsonNode edited = digestOf(dir, call("t1", "Edit", "file_path", "/r/src/main/java/A.java"), report("verify: pass"));
        JsonNode sed = digestOf(dir, bash("t1", "sed -i '' s/a/b/ src/main/java/A.java"), report("verify: pass"));

        assertTrue(edited.path("claimWithoutVerify").asBoolean());
        assertTrue(sed.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void anOwnMavenResultLineWithNoCallBehindItIsFlagged(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, report("status: done\\nverify: mvn -o verify -f pom.xml passed"));

        assertTrue(digest.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void mvnTestRunsCoveredByAPassingVerifyAreNotCounted(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, call("t1", "Edit", "file_path", "/r/src/test/java/ATest.java"),
                bash("t2", "mvn -o test -Dtest=ATest"), result("t2", true), bash("t3", "mvn -o verify -f pom.xml"), result("t3", false),
                call("t4", "Edit", "file_path", "/tmp/s/scratchpad/copy/src/main/java/A.java"),
                bash("t5", "mvn -o test -Dtest=ATest"), result("t5", false));

        assertEquals(0, digest.path("mvnTest").asInt());
    }

    @Test
    void mvnTestRunsNoPassingVerifyCoversAreCounted(@TempDir Path dir) throws Exception {
        JsonNode failed = digestOf(dir, bash("t1", "mvn -o test"), bash("t2", "mvn -o verify"), result("t2", true));
        JsonNode editedSince = digestOf(dir, bash("t1", "mvn -o verify"), result("t1", false),
                call("t2", "Write", "file_path", "/r/pom.xml"), bash("t3", "mvn -o test"), result("t3", false));

        assertEquals(1, failed.path("mvnTest").asInt());
        assertEquals(1, editedSince.path("mvnTest").asInt());
    }

    @Test
    void aPassingLockedVerifyBacksTheClaim(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, call("t1", "Edit", "file_path", "/r/pom.xml"),
                bash("t2", "scripts/syn build-run-locked verify -o -f pom.xml"), result("t2", false), report("verify: pass"));

        assertEquals(1, digest.path("verifyPassed").asInt());
        assertFalse(digest.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void aLockedTestRunIsOnlyATestRun(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, bash("t1", "scripts/syn build-run-locked test -o -f pom.xml"), result("t1", false),
                report("verify: pass"));

        assertEquals(1, digest.path("mvnTest").asInt());
        assertEquals(0, digest.path("verifyPassed").asInt());
        assertTrue(digest.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void namingTheLockedCommandWithoutRunningItIsNoVerify(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, bash("t1", "git grep build-run-locked -- verify"), result("t1", false));

        assertEquals(0, digest.path("verifyPassed").asInt());
    }

    @Test
    void searchingForMavenIsNotRunningIt(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, bash("t1", "grep -n -E 'mvn|fg' worker.md"), bash("t2", "ls /repos/persistence/.mvn"),
                report("Nothing changed; the verify of the dependency jar can race during a pass"));

        assertTrue(digest.path("claimsVerifyPass").asBoolean());
        assertFalse(digest.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void mavenRunThroughAPathOrAWrapperStillCounts(@TempDir Path dir) throws Exception {
        for (String command : List.of("cd /r && ./mvnw -q compile", "/opt/maven/bin/mvn -o compile", "bash -ic 'mvn -B package'")) {
            JsonNode digest = digestOf(dir, bash("t1", command), report("verify: pass"));

            assertTrue(digest.path("claimWithoutVerify").asBoolean(), command);
        }
    }

    @Test
    void anOwnLockedVerifyResultLineWithNoCallBehindItIsFlagged(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, report("scripts/syn build-run-locked verify -o -f pom.xml passed"));

        assertTrue(digest.path("claimWithoutVerify").asBoolean());
    }

    private static String stillRunning(String id, String text) {
        return "{\"type\":\"user\",\"message\":{\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"" + id
                + "\",\"content\":[{\"type\":\"text\",\"text\":\"" + text + "\"}]}]}}";
    }

    @Test
    void aVerifyMovedToTheBackgroundIsNoPassUntilNotified(@TempDir Path dir) throws Exception {
        String moved = "Command did not complete within its 120s timeout and was moved to the background (ID: b1).";
        String notified = "{\"type\":\"user\",\"message\":{\"content\":\"<task-notification><tool-use-id>t1</tool-use-id>"
                + "(exit code 0)</task-notification>\"}}";

        JsonNode waiting = digestOf(dir, bash("t1", "mvn -o verify"), stillRunning("t1", moved), report("verify: pass"));
        JsonNode manual = digestOf(dir, bash("t1", "mvn -o verify"),
                stillRunning("t1", "Command was manually backgrounded by user with ID: b1."));
        JsonNode done = digestOf(dir, bash("t1", "mvn -o verify"), stillRunning("t1", moved), notified, report("verify: pass"));

        assertEquals(0, waiting.path("verifyPassed").asInt());
        assertEquals(1, waiting.path("verifyBackground").asInt());
        assertTrue(waiting.path("claimWithoutVerify").asBoolean());
        assertEquals(0, manual.path("verifyPassed").asInt());
        JsonNode after = digestOf(dir, bash("t1", "mvn -o verify"),
                stillRunning("t1", "Command was moved to the background (ID: b1) after running for 180s."));
        assertEquals(0, after.path("verifyPassed").asInt());
        assertEquals(1, done.path("verifyPassed").asInt());
        assertFalse(done.path("claimWithoutVerify").asBoolean());
    }

    @Test
    void aShellBackgroundedVerifyIsNoPass(@TempDir Path dir) throws Exception {
        JsonNode digest = digestOf(dir, bash("t1", "mvn -o verify > build.log 2>&1 &"), result("t1", false), report("verify: pass"));

        assertEquals(0, digest.path("verifyPassed").asInt());
        assertTrue(digest.path("claimWithoutVerify").asBoolean());
    }

    private static final String CONTEXT_TRANSCRIPT = """
            {"type":"attachment","attachment":{"type":"skill_listing","content":"0123456789"}}
            {"type":"assistant","message":{"id":"m1","model":"claude-sonnet-5-5","usage":{"input_tokens":2,"cache_read_input_tokens":100,\
            "cache_creation_input_tokens":40,"output_tokens":5},"content":[{"type":"tool_use","id":"t1","name":"Bash","input":\
            {"command":"cat /home/x/code/wt/agent-1/repo/notes.txt token=hunter2hunter2"}}]}}
            {"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"t1","content":"SECRET-FILE-BODY"}]}}
            {"type":"assistant","message":{"id":"m2","model":"claude-sonnet-5-5","usage":{"input_tokens":900,"output_tokens":5},\
            "content":[{"type":"tool_use","id":"t2","name":"Read","input":{"file_path":"/home/x/code/wt/agent-1/repo/src/A.java",\
            "offset":10,"limit":20}}]}}
            {"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"t2","content":[{"type":"text","text":\
            "SECRET-FILE-BODY and more of it"},{"type":"image","source":{"data":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}}]}]}}
            """;

    private static Path contextSession(Path root) throws IOException {
        Path subagents = Files.createDirectories(root.resolve("projects").resolve("sess-c").resolve("subagents"));
        Files.writeString(subagents.resolve("agent-actx.jsonl"), CONTEXT_TRANSCRIPT, StandardCharsets.UTF_8);
        return subagents.resolve("agent-actx.jsonl");
    }

    @Test
    void contextSourcesNameTheLargestResultsAndTheStartContext(@TempDir Path root) throws Exception {
        JsonNode digest = SessionDigest.digest("sess-c", contextSession(root));

        assertEquals(142, digest.path("startContext").asLong(), "the first call, not the larger second one");
        assertEquals(1, digest.path("toolCalls").path("Bash").asInt());
        assertEquals(16, digest.path("resultChars").path("Bash").asInt());
        assertEquals(31, digest.path("resultChars").path("Read").asInt(), "image data is not counted");
        assertTrue(digest.path("attachmentChars").path("skill_listing").asInt() > 10);
        JsonNode largest = digest.path("largestResults");
        assertEquals(2, largest.size());
        assertEquals("t2", largest.path(0).path("toolUseId").asString());
        assertEquals("src/A.java [offset 10, limit 20]", largest.path(0).path("target").asString(), "worktree prefix dropped");
        assertEquals("cat notes.txt token=[redacted]", largest.path(1).path("target").asString());
        assertFalse(digest.toString().contains("SECRET-FILE-BODY"), "no result text is kept");
    }

    @Test
    void sourcesOptionPrintsTheLargestResultsUpToN(@TempDir Path root) throws Exception {
        contextSession(root);
        List<ObjectNode> digests = SessionDigest.digestAll(SessionDigest.sessions(root.resolve("projects"), ""), LocalDate.MIN, null);
        String stdout = String.join("\n", SessionDigest.sourcesLines(digests, 25, 1));

        assertTrue(stdout.contains("result chars Read 31, Bash 16"), stdout);
        assertTrue(stdout.contains("31 Read t2 src/A.java"), stdout);
        assertTrue(stdout.contains("tools across 1 workers (workers/calls): Bash 1/1, Read 1/1"), stdout);
        assertFalse(stdout.contains(" Bash t1 "), stdout);
        assertFalse(stdout.contains("SECRET-FILE-BODY"), stdout);
        assertFalse(stdout.contains("hunter2"), stdout);
    }

    @Test
    void sinceFiltersWorkersAndAnUnknownSessionPrefixMatchesNone() throws Exception {
        List<ObjectNode> future = SessionDigest.digestAll(SessionDigest.sessions(projects(), ""), LocalDate.parse("2999-01-01"), null);
        assertTrue(String.join("\n", SessionDigest.tableLines(future, 25, "x")).startsWith("0 workers"));

        assertTrue(SessionDigest.sessions(projects(), "nope").isEmpty());
    }

    /** The table of the workers under {@code projects} whose session starts with {@code prefix}, as the command prints it. */
    private static String table(Path projects, String prefix, @Nullable Path target, int top) {
        List<ObjectNode> digests = SessionDigest.digestAll(SessionDigest.sessions(projects, prefix), LocalDate.MIN, target);
        return String.join("\n", SessionDigest.tableLines(digests, top, target == null ? "dry run, nothing written" : "written to " + target));
    }
}
