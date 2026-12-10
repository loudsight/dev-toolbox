package com.loudsight.syn.core.worktree;

import static com.loudsight.syn.core.worktree.WorktreeFixture.git;
import static com.loudsight.syn.core.worktree.WorktreeFixture.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.core.worktree.WorktreeFixture.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The exports of a tree, for a repo named {@code widget} on branch {@code main}. */
class TreeEnvironmentTest {

    @TempDir
    Path temp;

    private WorktreeFixture fixture;
    private Path main;

    @BeforeEach
    void mainTree() throws IOException {
        fixture = new WorktreeFixture(temp);
        main = fixture.repository("widget");
    }

    @Test
    void printsTheSandboxAndSessionExportsFromAnyPathInTheTree() throws IOException {
        Path tree = fixture.newTree(main, "env");

        Result result = run(main, context -> TreeEnvironment.print(context, tree.resolve(".mvn")));

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("export SYN_WORKTREE_ROOT='" + fixture.root.resolve("env") + "'"), result.stdout());
        assertTrue(result.stdout().contains("SYN_PORT_OFFSET='100'") && result.stdout().contains("COMPOSE_PROJECT_NAME='syn-widget-env'"),
                result.stdout());
        assertFalse(result.stdout().contains("MYENV"), result.stdout());
    }

    @Test
    void theConfiguredVariableGetsTheSandboxToo() throws IOException {
        Files.writeString(main.resolve(".syn/config.properties"), Files.readString(main.resolve(".syn/config.properties"))
                + "worktree.env.root-variable=WIDGET_ROOT\n");
        git(main, "commit", "-q", "-am", "env variable");
        Path tree = fixture.newTree(main, "named");

        Result result = run(main, context -> TreeEnvironment.print(context, tree));

        assertTrue(result.stdout().contains("export WIDGET_ROOT='" + fixture.root.resolve("named") + "'"), result.stdout());
        assertTrue(result.stdout().contains("export SYN_WORKTREE_ROOT='" + fixture.root.resolve("named") + "'"), result.stdout());
    }

    @Test
    void refusesAPathThatIsNoTreeAndAnotherRepositorysTree() throws IOException {
        Path other = fixture.repository("gadget");
        Path foreign = fixture.newTree(other, "theirs");

        Result outside = run(main, context -> TreeEnvironment.print(context, main));
        Result theirs = run(main, context -> TreeEnvironment.print(context, foreign));

        assertEquals(1, outside.exit());
        assertTrue(outside.stderr().contains("is not a tree made by worktree-create"), outside.stderr());
        assertEquals(1, theirs.exit(), theirs.stdout());
        assertTrue(theirs.stderr().contains("another repository"), theirs.stderr());
        assertEquals("", theirs.stdout());
    }
}
