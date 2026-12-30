package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.plugin.kit.Fixtures.Result;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The engine limit in {@code coord-next}, over a synthetic plan, ledger and objectives. */
class CoordNextEngineTest {

    private static final String SETTINGS = """
            coord.dispatch.max=5
            coord.fixed-date.buffer-days=3
            coord.lane.tooling.cap=5
            coord.lane.owner-utility.cap=1
            coord.lane.ops.share=0.34
            coord.engine.percent=20
            coord.engine.window-days=14
            coord.engine.cap=1
            """;

    private static final String HEADER = """
            # Plan

            | id | status | class | serves | modules | blocked-by | sha | title | entry |
            |---|---|---|---|---|---|---|---|---|
            """;

    private static String row(String id, String status, String entryClass, String serves) {
        return "| " + id + " | " + status + " | " + entryClass + " | " + serves + " | mod-" + id + " | - | - | t | entries/" + id + ".md |\n";
    }

    private static String ledger(int engine, int other) {
        StringBuilder text = new StringBuilder("date\tentry\tsha\tserves\n");
        for (int i = 0; i < engine; i++) {
            text.append("2026-11-19\tE-").append(i).append("\taaaaaaaa\tobj-engine\n");
        }
        for (int i = 0; i < other; i++) {
            text.append("2026-11-19\tO-").append(i).append("\tbbbbbbbb\t-\n");
        }
        return text.toString();
    }

    private static void setUp(Path root, String plan, String ledger) throws IOException {
        String objectives;
        try (InputStream in = Objects.requireNonNull(
                CoordNextEngineTest.class.getResourceAsStream("/coord-check-plan/tags/next-objectives.md"),
                "objectives fixture")) {
            objectives = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Fixtures.write(root.resolve("kb/PROJECT_OBJECTIVES.md"),
                objectives + "\n### Engine\n\n<!-- objective: obj-engine kind=product status=active -->\n");
        Fixtures.write(root.resolve(".syn/config.properties"), SETTINGS);
        Fixtures.write(root.resolve("kb/plans/coordinator-plan.md"), HEADER + plan);
        Fixtures.write(root.resolve("kb/plans/landed-ledger.tsv"), ledger);
    }

    private static Result next(Path root) throws Exception {
        Result result = Fixtures.run(new CoordNext(), root, "--today", "2026-11-20");
        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        return result;
    }

    private static boolean ranked(Result result, String id) {
        return result.stdout().lines().anyMatch(line -> line.startsWith("rank ") && line.contains(" " + id + " "));
    }

    @Test
    void refusesEngineRowsWhenOneMoreWouldPassTheShareAndGivesTheSlotAway(@TempDir Path root) throws Exception {
        setUp(root, row("T-ENG", "ready", "expedite", "obj-engine") + row("T-OTHER", "ready", "tooling", "none"),
                ledger(2, 8));

        Result result = next(root);

        assertFalse(ranked(result, "T-ENG"), result.stdout());
        assertTrue(ranked(result, "T-OTHER"), result.stdout());
        assertTrue(result.stdout().contains("T-ENG: engine share limit: 2 of 10 landed in 14 days (20%)"),
                result.stdout());
        assertTrue(result.stdout().contains("engine (obj-engine): 2 of 10 landed in 14 days (20%), limit 20%: within"),
                result.stdout());
    }

    @Test
    void ranksOnlyOneEngineRowUnderTheShare(@TempDir Path root) throws Exception {
        setUp(root, row("T-ENG", "ready", "tooling", "obj-engine") + row("T-ENG2", "ready", "enabler", "obj-engine"),
                ledger(0, 10));

        Result result = next(root);

        assertTrue(ranked(result, "T-ENG2"), result.stdout());
        assertFalse(ranked(result, "T-ENG"), result.stdout());
        assertTrue(result.stdout().contains("T-ENG: engine cap reached: T-ENG2"), result.stdout());
    }

    @Test
    void anEngineRowInFlightHoldsTheOthersWhateverTheirClass(@TempDir Path root) throws Exception {
        setUp(root, row("T-RUN", "done-unlanded", "tooling", "obj-engine")
                + row("T-ENG", "ready", "expedite", "obj-engine"), ledger(0, 10));

        Result result = next(root);

        assertFalse(ranked(result, "T-ENG"), result.stdout());
        assertTrue(result.stdout().contains("T-ENG: engine cap reached: T-RUN"), result.stdout());
    }

    @Test
    void aMalformedEngineSettingExitsTwo(@TempDir Path root) throws Exception {
        setUp(root, "", ledger(0, 1));
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.engine.percent=many\n");

        Result result = Fixtures.run(new CoordNext(), root, "--today", "2026-11-20");

        assertEquals(2, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("coord.engine.percent='many'"), result.stderr());
    }
}
