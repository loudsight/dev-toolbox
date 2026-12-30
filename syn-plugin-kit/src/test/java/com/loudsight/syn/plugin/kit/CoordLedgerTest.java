package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.loudsight.syn.plugin.kit.LedgerMarkdown.Section;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** Against a stand-in instance on the loopback address. */
class CoordLedgerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TEXT = "first\n## not a heading\n- not: a field\n\n> quoted\r\nlast\n";

    private final Map<String, Object> values = new LinkedHashMap<>();
    private final List<String> requests = new ArrayList<>();
    private final List<String> accessTokens = new ArrayList<>();
    private HttpServer server;
    private Map<String, String> environment;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(path + " " + body);
            accessTokens.add(exchange.getRequestHeaders().getFirst("CF-Access-Client-Id") + " "
                    + exchange.getRequestHeaders().getFirst("CF-Access-Client-Secret"));
            Map<String, Object> reply = new LinkedHashMap<>();
            if ("/oauth2/token".equals(path)) {
                reply.put("access_token", "t0ken");
            } else {
                reply.put("value", values.get(path.substring("/api/rpc/ledger.".length())));
            }
            byte[] bytes = JSON.writeValueAsBytes(reply);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        environment = Map.of(LedgerInstance.URL_ENV,
                "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + server.getAddress().getPort(),
                LedgerInstance.SECRET_ENV, "s3cret");
        values.put("status", List.of(Map.of("id", "task-1", "title", "Ship it", "createdAt", "2026-01-01T10:00",
                "holder", "you")));
        values.put("detail", Map.of("taskClass", "bug", "tags", "a,b", "deps", "", "status", "ready", "by", "you",
                "at", "2026-01-01T10:30"));
        values.put("handover", Map.of("text", TEXT, "by", "you", "at", "2026-01-01T12:00"));
        values.put("decisions", List.of(Map.of("id", "d1", "summary", "yes", "rationale", "", "by", "you",
                "at", "2026-01-01T11:00")));
        values.put("evidence", List.of(Map.of("id", "v1", "kind", "test", "ref", "log", "summary", TEXT,
                "by", "you", "at", "2026-01-01T11:00")));
        values.put("events", List.of(event("e1", "2026-01-01T10:00")));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static Map<String, String> event(String id, String at) {
        return Map.of("id", id, "kind", "note", "actor", "you", "detail", id, "at", at);
    }

    private Result export(Path root) throws Exception {
        return Fixtures.run(new CoordExportLedger(environment), root);
    }

    @Test
    void theExportReadsBackAsWhatTheInstanceHolds(@TempDir Path root) throws Exception {
        Result result = export(root);

        assertEquals(0, result.exit(), result.stderr());
        String file = Files.readString(root.resolve("kb/ledger/task-1.md"), StandardCharsets.UTF_8);
        List<Section> sections = LedgerMarkdown.parse(file);
        assertEquals(List.of("task", "detail", "handover", "decision", "evidence", "event"),
                sections.stream().map(Section::type).toList());
        assertEquals("Ship it", sections.get(0).fields().get("title"));
        assertEquals("2026-01-01T10:00", sections.get(0).fields().get("created"));
        assertEquals("bug", sections.get(1).fields().get("class"));
        assertEquals("ready", sections.get(1).fields().get("status"));
        assertEquals(TEXT, sections.get(2).fields().get("text"));
        assertEquals("", sections.get(3).fields().get("rationale"));
        assertEquals(TEXT, sections.get(4).fields().get("summary"));
        assertEquals(file, LedgerMarkdown.render(sections));
    }

    @Test
    void anEntryTheReplyNoLongerHoldsStays(@TempDir Path root) throws Exception {
        export(root);
        values.put("events", List.of(event("e2", "2026-01-02T10:00")));

        Result result = export(root);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(List.of("e1", "e2"), LedgerMarkdown
                .parse(Files.readString(root.resolve("kb/ledger/task-1.md"), StandardCharsets.UTF_8)).stream()
                .filter(section -> "event".equals(section.type())).map(Section::id).toList());
    }

    @Test
    void aHandEditedFileIsLeftAlone(@TempDir Path root) throws Exception {
        Path file = Fixtures.write(root.resolve("kb/ledger/task-1.md"), "my own notes\n");

        Result result = export(root);

        assertEquals(1, result.exit());
        assertEquals("my own notes\n", Files.readString(file, StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> LedgerMarkdown.parse("my own notes\n"));
    }

    @Test
    void aClaimSomeoneElseHoldsExitsOne(@TempDir Path root) throws Exception {
        values.put("claim", false);

        Result result = Fixtures.run(new CoordRecordLedger(environment), root, "claim", "task-1");

        assertEquals(1, result.exit(), result.stderr());
        assertTrue(requests.contains("/api/rpc/ledger.claim {\"taskId\":\"task-1\"}"), requests.toString());
    }

    @Test
    void evidenceIsSentByParameterName(@TempDir Path root) throws Exception {
        values.put("addEvidence", "v2");

        Result result = Fixtures.run(new CoordRecordLedger(environment), root, "evidence", "task-1",
                "--kind", "test", "--ref", "log");

        assertEquals(0, result.exit(), result.stderr());
        assertEquals("v2", result.stdout().strip());
        assertTrue(requests.contains("/api/rpc/ledger.addEvidence "
                + "{\"taskId\":\"task-1\",\"kind\":\"test\",\"ref\":\"log\",\"summary\":\"\"}"), requests.toString());
    }

    @Test
    void describeSendsAllFourAndClearsWhatIsNotGiven(@TempDir Path root) throws Exception {
        values.put("describe", true);

        Result result = Fixtures.run(new CoordRecordLedger(environment), root, "describe", "task-1",
                "--class", "bug", "--status", "done");

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(requests.contains("/api/rpc/ledger.describe {\"taskId\":\"task-1\",\"taskClass\":\"bug\","
                + "\"tags\":\"\",\"deps\":\"\",\"status\":\"done\"}"), requests.toString());
    }

    @Test
    void noSecretGoesToAPlainHttpAddress(@TempDir Path root) throws Exception {
        environment = Map.of(LedgerInstance.URL_ENV, "http://example.invalid", LedgerInstance.SECRET_ENV, "s3cret");

        Result result = export(root);

        assertEquals(2, result.exit());
        assertFalse(result.stderr().contains("s3cret"), result.stderr());
    }

    @Test
    void aBadHeaderLineStopsBeforeAnythingIsSent(@TempDir Path root) throws Exception {
        Map<String, String> bad = new LinkedHashMap<>(environment);
        bad.put(LedgerInstance.HEADERS_ENV, "X-Token: ok\nhunter2");
        environment = bad;

        Result result = export(root);

        assertEquals(2, result.exit());
        assertFalse(result.stderr().contains("hunter2"), result.stderr());
        assertTrue(requests.isEmpty());
    }

    @Test
    void theAccessServiceTokenGoesWithSignInAndCalls(@TempDir Path root) throws Exception {
        Map<String, String> withToken = new LinkedHashMap<>(environment);
        withToken.put(LedgerInstance.ACCESS_ID_ENV, "access-id");
        withToken.put(LedgerInstance.ACCESS_SECRET_ENV, "access-secret\n");
        environment = withToken;

        Result result = export(root);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(accessTokens.size() > 1, accessTokens.toString());
        assertTrue(accessTokens.stream().allMatch("access-id access-secret"::equals), accessTokens.toString());
    }

    @Test
    void halfAnAccessServiceTokenIsNotSent(@TempDir Path root) throws Exception {
        Map<String, String> half = new LinkedHashMap<>(environment);
        half.put(LedgerInstance.ACCESS_SECRET_ENV, "access-secret");
        environment = half;

        Result result = export(root);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(accessTokens.stream().allMatch("null null"::equals), accessTokens.toString());
    }

    @Test
    void anUnsendableAccessTokenStopsBeforeAnythingIsSent(@TempDir Path root) throws Exception {
        Map<String, String> bad = new LinkedHashMap<>(environment);
        bad.put(LedgerInstance.ACCESS_ID_ENV, "access-id");
        bad.put(LedgerInstance.ACCESS_SECRET_ENV, "hunter2\nmore");
        environment = bad;

        Result result = export(root);

        assertEquals(2, result.exit());
        assertFalse(result.stderr().contains("hunter2"), result.stderr());
        assertTrue(requests.isEmpty());
    }

    @Test
    void findPrintsOneLinePerMatchAndExitsOneForNone(@TempDir Path root) throws Exception {
        values.put("find", List.of(Map.of("id", "task-1", "title", "T-A: fix\nit", "createdAt", "2026-01-01T10:00")));

        Result found = Fixtures.run(new CoordFindLedger(environment), root, "T-A");

        assertEquals(0, found.exit(), found.stderr());
        assertEquals("task-1\tT-A: fix it\t\tbug\ta,b\t\tready", found.stdout().stripTrailing());
        assertTrue(requests.contains("/api/rpc/ledger.find {\"row\":\"T-A\"}"), requests.toString());

        values.put("find", List.of());
        assertEquals(1, Fixtures.run(new CoordFindLedger(environment), root, "T-B").exit());
    }

    @Test
    void findPrintsEachMatchsClassTagsDepsAndStatus(@TempDir Path root) throws Exception {
        values.put("find", List.of(Map.of("id", "task-1", "title", "T-A", "holder", "you")));
        values.put("detail", Map.of("taskClass", "bug", "tags", "a,b", "deps", "T-B\nT-C", "status", "ready"));

        Result found = Fixtures.run(new CoordFindLedger(environment), root, "T-A");

        assertEquals(0, found.exit(), found.stderr());
        assertEquals("task-1\tT-A\tyou\tbug\ta,b\tT-B T-C\tready", found.stdout().stripTrailing());
        assertTrue(requests.contains("/api/rpc/ledger.detail {\"taskId\":\"task-1\"}"), requests.toString());
    }

    @Test
    void thereIsNoDefaultAddress(@TempDir Path root) throws Exception {
        environment = Map.of(LedgerInstance.SECRET_ENV, "s3cret");

        Result result = Fixtures.run(new CoordRecordLedger(environment), root, "create", "--text", "x");

        assertEquals(2, result.exit());
        assertTrue(result.stderr().contains(LedgerInstance.URL_ENV), result.stderr());
        assertTrue(requests.isEmpty());
    }
}
