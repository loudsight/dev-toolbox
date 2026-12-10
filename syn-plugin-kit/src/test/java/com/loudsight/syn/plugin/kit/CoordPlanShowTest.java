package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.plugin.kit.Fixtures.Result;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Synthetic plans only. */
class CoordPlanShowTest {

    private static final String PLAN = """
            # Coordinator task table

            ## Open items
            - [ ] open one
            - [x] ticked one

            | id | status | class | title |
            |---|---|---|---|
            | T-A | ready | tooling | live a |
            | T-B | landed 2026-12-03 | tooling | gone b |
            | T-C | blocked | tooling | live c |
            """;

    @Test
    void printsOnlyLiveRowsAndUntickedItems(@TempDir Path root) throws Exception {
        Path plan = Fixtures.write(root.resolve("plan.md"), PLAN);

        Result result = Fixtures.run(new CoordPlanShow(), root, "--plan", plan.toString());

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("T-A"), result.stdout());
        assertTrue(result.stdout().contains("T-C"), result.stdout());
        assertFalse(result.stdout().contains("T-B"), result.stdout());
        assertTrue(result.stdout().contains("open one"), result.stdout());
        assertFalse(result.stdout().contains("ticked one"), result.stdout());
        assertTrue(result.stdout().contains("live rows: 2; landed or dropped rows omitted: 1"), result.stdout());
    }

    @Test
    void aMissingPlanExitsTwo(@TempDir Path root) throws Exception {
        Result result = Fixtures.run(new CoordPlanShow(), root, "--plan", root.resolve("absent.md").toString());

        assertEquals(2, result.exit());
        assertTrue(result.stderr().contains("absent.md"), result.stderr());
    }

    @Test
    void thePlanSettingNamesTheDefaultPlan(@TempDir Path root) throws Exception {
        Fixtures.write(root.resolve("docs/work.md"), PLAN);
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.plan=docs/work.md\n");

        Result result = Fixtures.run(new CoordPlanShow(), root);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("live rows: 2"), result.stdout());
    }
}
