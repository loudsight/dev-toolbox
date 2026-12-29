package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Against a stand-in instance on the loopback address that keeps what it is told. */
class CoordImportLedgerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final List<Map<String, String>> tasks = new ArrayList<>();
    private final Map<String, Map<String, String>> details = new LinkedHashMap<>();
    private final Map<String, List<Map<String, String>>> evidence = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> handovers = new LinkedHashMap<>();
    private final Map<String, List<Map<String, String>>> decisions = new LinkedHashMap<>();
    private final List<String> writes = new ArrayList<>();
    private int signIns;
    private int refusals;
    private HttpServer server;
    private Map<String, String> environment;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> reply = new LinkedHashMap<>();
            int status = 200;
            if ("/oauth2/token".equals(path)) {
                signIns++;
                reply.put("access_token", "t0ken");
            } else if (refusals > 0) {
                refusals--;
                status = 401;
            } else {
                reply.put("value", answer(path.substring("/api/rpc/ledger.".length()), JSON.readTree(body)));
            }
            byte[] bytes = JSON.writeValueAsBytes(reply);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        environment = Map.of(LedgerInstance.URL_ENV,
                "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + server.getAddress().getPort(),
                LedgerInstance.SECRET_ENV, "s3cret");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private @Nullable Object answer(String operation, JsonNode arguments) {
        String task = arguments.path("taskId").asString("");
        Map<String, String> given = new LinkedHashMap<>();
        arguments.propertyNames().forEach(name -> given.put(name, arguments.path(name).asString("")));
        given.remove("taskId");
        return switch (operation) {
            case "status" -> tasks;
            case "detail" -> details.get(task);
            case "evidence" -> evidence.getOrDefault(task, List.of());
            case "handover" -> handovers.get(task);
            case "decisions" -> decisions.getOrDefault(task, List.of());
            default -> {
                writes.add(operation);
                yield write(operation, task, given);
            }
        };
    }

    private Object write(String operation, String task, Map<String, String> given) {
        if ("create".equals(operation)) {
            String id = "task-" + (tasks.size() + 1);
            tasks.add(Map.of("id", id, "title", given.get("title")));
            return id;
        }
        if ("describe".equals(operation)) {
            details.put(task, given);
        } else if ("addEvidence".equals(operation)) {
            evidence.computeIfAbsent(task, ignoredId -> new ArrayList<>()).add(given);
        } else if ("addDecision".equals(operation)) {
            decisions.computeIfAbsent(task, ignoredId -> new ArrayList<>()).add(given);
        } else {
            handovers.put(task, given);
        }
        return true;
    }

    private static void files(Path root, String status, String title) throws IOException {
        Path plans = root.resolve("kb/plans");
        String header = """
                | id | status | class | serves | modules | blocked-by | sha | title | entry |
                | --- | --- | --- | --- | --- | --- | --- | --- | --- |
                """;
        Fixtures.write(plans.resolve("coordinator-plan.md"), "# Plan\n\n## Open items\n\n- [ ] one\n\n" + header
                + "| T-ONE | " + status + " | enabler | obj-a | kb | - | `abc1234` | " + title
                + " | entries/T-ONE.md |\n");
        Fixtures.write(plans.resolve("coordinator-backlog.md"), "# Backlog\n\n## Entries\n\n" + header
                + "| T-TWO | ready | tooling | none | - | T-ONE | - | Second | - |\n");
        Fixtures.write(plans.resolve("entries/T-ONE.md"), "# T-ONE\n\nDo it.\n");
        Fixtures.write(plans.resolve("entries/T-GONE.md"), "# T-GONE\n");
        Fixtures.write(plans.resolve("landed-ledger.tsv"),
                "date\tentry\tsha\tserves\n2026-01-02\tT-OLD\tdeadbee\tobj-a\n");
        Fixtures.write(plans.resolve("coordinator-handover.md"), "Carry on.\n");
    }

    private Result run(Path root, String... args) throws Exception {
        return Fixtures.run(new CoordImportLedger(environment), root, args);
    }

    private String idOf(String title) {
        return Objects.requireNonNull(tasks.stream().filter(task -> title.equals(task.get("title"))).findFirst()
                .orElseThrow().get("id"));
    }

    private static LedgerMarkdown.Section section(String type, String id, String... pairs) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            fields.put(pairs[i], pairs[i + 1]);
        }
        return new LedgerMarkdown.Section(type, id, fields);
    }

    @Test
    void anExportIsImportedOnceHoweverOftenItRuns(@TempDir Path root) throws Exception {
        Path export = root.resolve("export");
        Fixtures.write(export.resolve("old-2.md"), LedgerMarkdown.render(List.of(
                section("task", "-", "title", "T-TWO: Second", "created", "2026-01-02T00:00:00Z", "holder", "someone"))));
        Fixtures.write(export.resolve("old-1.md"), LedgerMarkdown.render(List.of(
                section("task", "-", "title", "T-ONE: First", "created", "2026-01-01T00:00:00Z"),
                section("detail", "-", "class", "enabler", "tags", "serves=obj-a", "deps", "", "status", "ready"),
                section("handover", "-", "text", "Carry on.\nCarefully."),
                section("decision", "d1", "summary", "Keep it", "rationale", "it works"),
                section("evidence", "e1", "kind", "commit", "ref", "abc1234", "summary", ""),
                section("event", "v1", "kind", "created", "detail", ""))));

        Result first = run(root, "--from-export", export.toString());
        int written = writes.size();
        Result second = run(root, "--from-export", export.toString());

        assertEquals(0, first.exit(), first.stderr());
        assertEquals(List.of("T-ONE: First", "T-TWO: Second"), tasks.stream().map(task -> task.get("title")).toList());
        String one = idOf("T-ONE: First");
        assertEquals(Map.of("taskClass", "enabler", "tags", "serves=obj-a", "deps", "", "status", "ready"),
                details.get(one));
        assertEquals("Carry on.\nCarefully.", Objects.requireNonNull(handovers.get(one)).get("text"));
        assertEquals(List.of(Map.of("summary", "Keep it", "rationale", "it works")), decisions.get(one));
        assertEquals(List.of(Map.of("kind", "commit", "ref", "abc1234", "summary", "")), evidence.get(one));
        assertEquals(0, second.exit(), second.stderr());
        assertEquals(written, writes.size(), "nothing is written twice");
    }

    @Test
    void whatCannotBeTakenFromAnExportIsReported(@TempDir Path root) throws Exception {
        Path export = root.resolve("export");
        Fixtures.write(export.resolve("a.md"), "edited by hand\n");
        Fixtures.write(export.resolve("b.md"), LedgerMarkdown.render(List.of(section("task", "-", "title", "Same"))));
        Fixtures.write(export.resolve("c.md"), LedgerMarkdown.render(List.of(section("task", "-", "title", "Same"))));

        Result result = run(root, "--from-export", export.toString());

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("a.md: line 1"), result.stderr());
        assertTrue(result.stderr().contains("Same: more than one exported task"), result.stderr());
        assertEquals(1, tasks.size());
        assertEquals(2, run(root, "--from-export", export.toString(), "--plan", "p.md").exit());
    }

    @Test
    void theFilesBecomeTasksOnceHoweverOftenItRuns(@TempDir Path root) throws Exception {
        files(root, "running", "First");

        Result first = run(root);

        assertEquals(0, first.exit(), first.stderr());
        assertEquals(List.of("LEDGER-2026-01.1: landed ledger", "HANDOVER: coordinator handover", "T-ONE: First",
                "T-TWO: Second"), tasks.stream().map(task -> task.get("title")).toList());
        String one = idOf("T-ONE: First");
        assertEquals(Map.of("taskClass", "enabler", "tags", "serves=obj-a; modules=kb", "deps", "",
                "status", "running"), details.get(one));
        assertEquals(List.of("commit", "entry"), Objects.requireNonNull(evidence.get(one)).stream().map(row -> row.get("kind")).toList());
        assertEquals("T-ONE", Objects.requireNonNull(details.get(idOf("T-TWO: Second"))).get("deps"));
        assertEquals("2026-01-02 T-OLD obj-a",
                Objects.requireNonNull(evidence.get(idOf("LEDGER-2026-01.1: landed ledger"))).get(0).get("summary"));
        assertEquals("Carry on.\n", Objects.requireNonNull(handovers.get(idOf("HANDOVER: coordinator handover"))).get("text"));
        assertTrue(first.stdout().contains("1 entry file(s) have no row"), first.stdout());
        writes.clear();

        Result second = run(root);

        assertEquals(0, second.exit(), second.stderr());
        assertEquals(List.of(), writes);
    }

    @Test
    void aRenamedRowKeepsItsTaskAndOnlyUpdateReplacesItsStatus(@TempDir Path root) throws Exception {
        files(root, "running", "First");
        run(root);
        files(root, "done-unlanded", "Renamed");
        writes.clear();

        run(root);

        assertEquals(List.of(), writes);

        run(root, "--update");

        assertEquals(List.of("describe"), writes);
        assertEquals("done-unlanded", Objects.requireNonNull(details.get(idOf("T-ONE: First"))).get("status"));
        assertEquals(4, tasks.size());
    }

    @Test
    void aDryRunWritesNothing(@TempDir Path root) throws Exception {
        files(root, "running", "First");

        Result result = Fixtures.run(new CoordImportLedger(environment), root, List.of(), true);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("would write 4 task(s), 2 detail(s), 3 evidence, 1 handover(s)"),
                result.stdout());
        assertEquals(List.of(), writes);
    }

    @Test
    void anIdTwoTasksCarryIsLeftAlone(@TempDir Path root) throws Exception {
        files(root, "running", "First");
        tasks.add(Map.of("id", "a", "title", "T-ONE: First"));
        tasks.add(Map.of("id", "b", "title", "T-ONE"));

        Result result = run(root);

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("T-ONE: 2 tasks"), result.stderr());
        assertTrue(!details.containsKey("a") && !details.containsKey("b"), details.toString());
    }

    @Test
    void anExpiredSignInIsRenewed(@TempDir Path root) throws Exception {
        files(root, "running", "First");
        refusals = 1;

        Result result = run(root);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(2, signIns);
    }
}
