package com.loudsight.syn.core.worktree;

import static com.loudsight.syn.core.worktree.WorktreeFixture.commitFile;
import static com.loudsight.syn.core.worktree.WorktreeFixture.git;
import static com.loudsight.syn.core.worktree.WorktreeFixture.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.core.worktree.WorktreeFixture.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Two repositories sharing one worktree root: neither may touch the other's sandboxes. */
class TreeOwnershipTest {

    @TempDir
    Path temp;

    private WorktreeFixture fixture;
    private Path main;
    private Path other;
    private Path root;

    @BeforeEach
    void twoRepositories() throws IOException {
        fixture = new WorktreeFixture(temp);
        root = fixture.root;
        main = fixture.repository("widget");
        other = fixture.repository("gadget");
    }

    private static String twoDaysAgo() {
        return ZonedDateTime.now(ZoneOffset.UTC).minusHours(48).toString();
    }

    private static void backdate(Path file) throws IOException {
        Files.setLastModifiedTime(file, FileTime.from(ZonedDateTime.now(ZoneOffset.UTC).minusHours(48).toInstant()));
    }

    /** Another repository's sandbox, checkout {@code <name>/<checkout>}, idle, with an unsaved file; {@code session} adds lines. */
    private Path foreignSandbox(String name, String checkout, String session) throws IOException {
        Path sandbox = Files.createDirectories(root.resolve(name));
        Path tree = sandbox.resolve(checkout);
        git(other, "worktree", "add", "-q", "--detach", tree.toString(), "main");
        backdate(Files.writeString(tree.resolve("unsaved.txt"), "unsaved"));
        backdate(Path.of(git(tree, "rev-parse", "--absolute-git-dir"), "logs", "HEAD"));
        Files.writeString(sandbox.resolve(Worktrees.SESSION_FILE), "name=" + name + "\ncreated=" + twoDaysAgo() + "\n" + session);
        return tree;
    }

    /** Makes the tree two days idle and, when {@code legacy}, drops the owner line as sessions made before it was recorded. */
    private void age(String name, boolean legacy) throws IOException {
        Path session = root.resolve(name).resolve(Worktrees.SESSION_FILE);
        String text = Files.readString(session).replaceAll("(?m)^created=.*$", "created=" + twoDaysAgo());
        Files.writeString(session, legacy ? text.replaceAll("(?m)^repo=.*\\n", "") : text);
        Path tree = root.resolve(name + "/widget");
        if (Files.isDirectory(tree)) {
            backdate(Path.of(git(tree, "rev-parse", "--absolute-git-dir"), "logs", "HEAD"));
        }
    }

    private static void deleteRecursively(Path dir) {
        Cmd.of("rm", "-rf", dir.toString()).capture().orThrow();
    }

    private Result sweepApply() {
        Result result = run(main, context -> TreeSweep.sweep(context, true));
        assertEquals(0, result.exit(), result.stderr());
        return result;
    }

    private Result remove(Path path, boolean force) {
        return run(main, context -> TreeRemoval.remove(context, path, force));
    }

    private Result create(String name) {
        return run(main, context -> TreeCreation.create(context, name, null));
    }

    private static String line(Result result, String name) {
        return result.stdout().lines().filter(text -> text.startsWith(name + " ")).findFirst().orElse("(no line for " + name + ")\n" + result.stdout());
    }

    @Test
    void sweepLeavesAnotherRepositorysSandboxesAndTheirUnsavedFiles() throws IOException {
        Path recorded = foreignSandbox("recorded", "gadget", "repo=" + other + "\n");
        Path unrecorded = foreignSandbox("unrecorded", "gadget", "");
        Path sameName = foreignSandbox("samename", "widget", "");

        Result applied = sweepApply();

        for (Path tree : List.of(recorded, unrecorded, sameName)) {
            assertTrue(Files.exists(tree.resolve("unsaved.txt")), tree + "\n" + applied.stdout());
        }
        for (String name : List.of("recorded", "unrecorded", "samename")) {
            assertTrue(line(applied, name).contains("left alone: belongs to another repository"), applied.stdout());
        }
        assertFalse(Files.exists(fixture.temp.resolve("archive")), "nothing of another repository is archived");
        assertEquals(List.of(), Worktrees.sandboxes(root, main, "widget"));
    }

    @Test
    void sweepKeepsTheRegistryRowOfAnotherRepositorysTree() {
        fixture.newTree(other, "theirs");

        Result applied = sweepApply();

        assertNotNull(WorktreeRegistry.load(root).get("theirs"), applied.stdout());
        assertTrue(Files.exists(root.resolve("theirs/gadget")), applied.stdout());
    }

    @Test
    void removeRefusesAnotherRepositorysSandboxEvenWhenForced() throws IOException {
        for (Path tree : List.of(foreignSandbox("theirs", "gadget", "repo=" + other + "\n"), foreignSandbox("samename", "widget", ""))) {
            Path sandbox = Worktrees.parent(tree);
            for (boolean force : new boolean[] {false, true}) {
                Result result = remove(sandbox, force);

                assertTrue(Files.exists(tree.resolve("unsaved.txt")), result.stdout());
                assertEquals(1, result.exit(), result.stdout());
                assertTrue(result.stderr().contains("REFUSED"), result.stderr());
            }
        }
    }

    @Test
    void createDoesNotWriteIntoAnotherRepositorysSandbox() throws IOException {
        Path tree = foreignSandbox("shared", "gadget", "repo=" + other + "\n");
        String session = Files.readString(root.resolve("shared/.syn-session"));

        Result result = create("shared");

        assertEquals(session, Files.readString(root.resolve("shared/.syn-session")), result.stdout());
        assertFalse(Files.exists(root.resolve("shared/widget")));
        assertEquals(1, result.exit(), result.stdout());
        assertEquals("", result.stdout());
        assertTrue(Files.exists(tree.resolve("unsaved.txt")));
    }

    @Test
    void createDoesNotReuseAnotherRepositorysTree() throws IOException {
        foreignSandbox("shared", "widget", "");

        Result result = create("shared");

        assertEquals(1, result.exit(), result.stdout());
        assertEquals("", result.stdout(), "a hook must not be handed another repository's tree");
    }

    @Test
    void landRefusesAnotherRepositorysTreeAndLeavesItAsItWas() throws IOException {
        Path tree = foreignSandbox("theirs", "widget", "");
        Files.delete(tree.resolve("unsaved.txt"));
        commitFile(tree, "feature.txt", "f");
        commitFile(other, "moved.txt", "m"); // a rebase in their tree would now rewrite its HEAD
        String head = git(tree, "rev-parse", "HEAD");

        Result result = run(main, context -> TreeLanding.land(context, tree, new TreeLanding.Claim(null, "docs")));

        assertEquals(head, git(tree, "rev-parse", "HEAD"), result.stdout() + result.stderr());
        assertEquals(1, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("belongs to another repository"), result.stderr());
        assertFalse(Files.exists(root.resolve(TreeLanding.CLAIMS_FILE)));
    }

    @Test
    void registerRefusesAnotherRepositorysTree() throws IOException {
        foreignSandbox("theirs", "widget", "");

        Result result = run(main, context -> TreeSweep.register(context, "theirs", "ROW-1", null, "abandoned"));

        assertNull(WorktreeRegistry.load(root).get("theirs"), result.stdout());
        assertEquals(1, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("belongs to another repository"), result.stderr());
    }

    @Test
    void aDirectoryThatIsNoSandboxIsNeverTouched() throws IOException {
        Path log = Files.createDirectories(root.resolve("logs/run")).resolve("out.log");
        Files.writeString(log, "log");

        Result swept = sweepApply();
        Result removed = remove(root.resolve("logs"), false);
        Result forced = remove(root.resolve("logs"), true);
        Result created = create("logs");

        assertTrue(Files.exists(log), swept.stdout() + removed.stdout() + forced.stdout());
        assertEquals(1, removed.exit(), removed.stdout());
        assertEquals(1, forced.exit(), forced.stdout());
        assertEquals(1, created.exit(), created.stdout());
        assertFalse(Files.exists(root.resolve("logs/.syn-session")));
    }

    @Test
    void ownTreesWithoutARecordedOwnerAreStillReusedSweptAndRemoved() throws IOException {
        fixture.newTree(main, "swept");
        age("swept", true);
        Path removed = fixture.newTree(main, "removed");
        age("removed", true);
        assertEquals(0, create("removed").exit(), "an own tree is reused");

        Result byHand = remove(removed, false);
        Result applied = sweepApply();

        assertEquals(0, byHand.exit(), byHand.stderr());
        assertFalse(Files.exists(root.resolve("removed")));
        assertFalse(Files.exists(root.resolve("swept")), applied.stdout());
    }

    @Test
    void anOrphanIsRemovedOnlyWhenItsOwnerCanBeProven() throws IOException {
        deleteRecursively(fixture.newTree(main, "recorded"));
        age("recorded", false);
        deleteRecursively(fixture.newTree(main, "registered"));
        age("registered", true);
        Path unknown = Files.createDirectories(root.resolve("unknown"));
        Files.writeString(unknown.resolve(".syn-session"), "created=" + twoDaysAgo() + "\n");
        Files.writeString(unknown.resolve("notes.txt"), "n");

        Result applied = sweepApply();

        assertFalse(Files.exists(root.resolve("recorded")), applied.stdout());
        assertFalse(Files.exists(root.resolve("registered")), applied.stdout());
        assertTrue(Files.exists(unknown.resolve("notes.txt")), applied.stdout());
        assertTrue(line(applied, "unknown").contains("left alone: ownership cannot be proven"), applied.stdout());
        assertEquals(1, remove(unknown, false).exit());
        assertTrue(Files.exists(unknown.resolve("notes.txt")));
    }

    @Test
    void aStaleGitRecordDoesNotClaimASandboxHoldingAnotherRepositorysCheckout() throws IOException {
        deleteRecursively(fixture.newTree(main, "reused"));
        deleteRecursively(root.resolve("reused"));
        Path theirs = foreignSandbox("reused", "gadget", "");

        Result applied = sweepApply();

        assertTrue(Files.exists(theirs.resolve("unsaved.txt")), applied.stdout());
        assertTrue(line(applied, "reused").contains("left alone"), applied.stdout());
    }
}
