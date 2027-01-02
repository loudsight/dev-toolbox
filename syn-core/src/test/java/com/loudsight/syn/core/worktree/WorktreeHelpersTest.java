package com.loudsight.syn.core.worktree;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The worktree helpers over a temp repo named {@code widget} on branch {@code main}, with one submodule. */
class WorktreeHelpersTest {

    @TempDir
    Path temp;

    private Path main;
    private Path root;
    private Path archive;
    private WorktreeSettings settings;

    private static String git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=t", "-c", "user.email=t@t",
                "-c", "protocol.file.allow=always"));
        command.addAll(List.of(args));
        return Cmd.of(command).capture().orThrow();
    }

    @BeforeEach
    void mainTree() throws IOException {
        temp = temp.toRealPath();
        Path library = Files.createDirectories(temp.resolve("library"));
        Files.writeString(library.resolve("lib.txt"), "lib");
        git(library, "init", "-q", "-b", "main");
        git(library, "add", "lib.txt");
        git(library, "commit", "-q", "-m", "lib");

        main = temp.resolve("code/widget");
        root = temp.resolve("code/wt");
        archive = temp.resolve("archive");
        Files.createDirectories(main.resolve(".syn"));
        Files.writeString(main.resolve(".syn/config.properties"), "worktree.branch=main\nworktree.archive=" + archive
                + "\nworktree.sweep.transcripts=" + temp.resolve("projects") + "\nworktree.sweep.idle-hours=1\n");
        git(main, "init", "-q", "-b", "main");
        // The code under test runs git without the -c options above, and the machine may have no identity of its own.
        git(main, "config", "user.name", "t");
        git(main, "config", "user.email", "t@t");
        git(main, "submodule", "add", "-q", library.toString(), "lib");
        git(main, "add", ".");
        git(main, "commit", "-q", "-m", "main");
        settings = WorktreeSettings.load(main);
    }

    private Path newTree(String name) throws IOException {
        Path sandbox = Files.createDirectories(root.resolve(name));
        Path tree = sandbox.resolve("widget");
        git(main, "worktree", "add", "-q", "--detach", tree.toString(), "main");
        git(tree, "submodule", "update", "-q", "--init");
        Files.writeString(sandbox.resolve(Worktrees.SESSION_FILE), Worktrees.sessionText(name, sandbox, main));
        return tree;
    }

    /** A sandbox another repository made under the same root: its own checkout name, two days old. */
    private Path foreignSandbox(String name, String repoLine) throws IOException {
        Path sandbox = root.resolve(name);
        Files.writeString(Files.createDirectories(sandbox.resolve("gadget")).resolve("unsaved.txt"), "work");
        Files.writeString(sandbox.resolve(Worktrees.SESSION_FILE),
                repoLine + "created=" + ZonedDateTime.now(ZoneOffset.UTC).minusHours(48) + "\n");
        return sandbox;
    }

    private List<Path> sandboxes() {
        return Worktrees.sandboxes(root, main, settings.treeName());
    }

    private static Instant later(int hours) {
        return ZonedDateTime.now(ZoneOffset.UTC).plusHours(hours).toInstant();
    }

    private WorktreeLifecycle.Verdict classify(Path sandbox, Instant now) {
        return WorktreeLifecycle.classify(main, sandbox, null, Map.of(), settings, now);
    }

    private static void commitFile(Path repo, String file, String content) throws IOException {
        Files.writeString(repo.resolve(file), content);
        git(repo, "add", file);
        git(repo, "commit", "-q", "-m", "add " + file);
    }

    @Test
    void sweepListingLeavesAnotherRepositorysSandboxAlone() throws IOException {
        newTree("ours");
        foreignSandbox("recorded", "repo=" + temp.resolve("code/gadget") + "\n");
        foreignSandbox("unrecorded", "");

        assertEquals(List.of(root.resolve("ours")), sandboxes());
    }

    @Test
    void aRecordedOwnerDecidesEvenWhenTheCheckoutNameMatches() throws IOException {
        Path sandbox = root.resolve("namesake");
        Files.createDirectories(sandbox.resolve("widget"));
        Files.writeString(sandbox.resolve(Worktrees.SESSION_FILE), "repo=" + temp.resolve("elsewhere/widget") + "\n");

        assertEquals(List.of(), sandboxes());
    }

    @Test
    void aSessionWithoutAnOwnerIsOursOnlyWhileItHoldsOurCheckout() throws IOException {
        newTree("old");
        Path old = root.resolve("old");
        Files.writeString(old.resolve(Worktrees.SESSION_FILE), "name=old\n");
        Path plain = root.resolve("plain");
        Files.createDirectories(plain.resolve("widget"));
        Files.writeString(plain.resolve(Worktrees.SESSION_FILE), "name=plain\n");

        assertEquals(List.of(old), sandboxes());
    }

    @Test
    void ourOwnSandboxWithoutACheckoutIsListedAndRemovedWhenIdle() throws IOException {
        Path sandbox = Files.createDirectories(root.resolve("orphan"));
        Files.writeString(sandbox.resolve(Worktrees.SESSION_FILE), Worktrees.sessionText("orphan", sandbox, main));

        assertEquals(List.of(sandbox), sandboxes());
        assertEquals(WorktreeLifecycle.Action.KEEP, classify(sandbox, later(0)).action());
        assertEquals(WorktreeLifecycle.Action.REMOVE, classify(sandbox, later(2)).action());
    }

    @Test
    void theSessionNamesTheRepositoryInItsOwnerAndComposeProject() throws IOException {
        newTree("First");
        newTree("second");

        Path first = root.resolve("First");
        assertEquals(main.toString(), Worktrees.sessionValue(first, "repo").orElseThrow());
        assertEquals("syn-widget-first", Worktrees.sessionValue(first, "compose-project").orElseThrow());
        assertEquals("100", Worktrees.sessionValue(first, "port-offset").orElseThrow());
        assertEquals("200", Worktrees.sessionValue(root.resolve("second"), "port-offset").orElseThrow());
    }

    @Test
    void settingsDefaultAndOverride() throws IOException {
        assertEquals("main", settings.branch());
        assertEquals("widget", settings.treeName());
        assertEquals(List.of("kb"), settings.links());
        assertEquals(Map.of(), settings.sandboxLinks());
        assertEquals(Duration.ofHours(1), settings.idle());
        assertEquals(temp.resolve("code/wt"), Worktrees.root(main));

        Files.writeString(main.resolve(".syn/config.properties"), "worktree.link=docs,notes\nworktree.sandbox-link.tools=../tools\n");
        WorktreeSettings changed = WorktreeSettings.load(main);

        assertEquals("master", changed.branch());
        assertEquals(List.of("docs", "notes"), changed.links());
        assertEquals(Map.of("tools", "../tools"), changed.sandboxLinks());
        assertEquals(Duration.ofHours(6), changed.idle());
    }

    @Test
    void landedIsJudgedAgainstTheConfiguredBranch() throws IOException {
        Path tree = newTree("done");

        WorktreeLifecycle.Verdict landed = classify(root.resolve("done"), later(2));
        assertTrue(landed.landed());
        assertEquals(WorktreeLifecycle.Action.REMOVE, landed.action());

        commitFile(tree, "wip.txt", "w");
        WorktreeLifecycle.Verdict unlanded = classify(root.resolve("done"), later(2));
        assertFalse(unlanded.landed());
        assertEquals(WorktreeLifecycle.Action.ARCHIVE_AND_REMOVE, unlanded.action());
        assertEquals(WorktreeLifecycle.Action.KEEP, classify(root.resolve("done"), later(0)).action());
    }

    @Test
    void archiveKeepsCommitsUncommittedWorkAndSubmoduleCommits() throws IOException {
        Path tree = newTree("wip");
        commitFile(tree.resolve("lib"), "sub.txt", "s");
        commitFile(tree, "wip.txt", "w");
        Files.writeString(tree.resolve("scratch.txt"), "x");

        Path dir = WorktreeArchive.archive(main, root.resolve("wip"),
                new WorktreeArchive.Subject("wip", "-", "running", git(tree, "rev-parse", "HEAD"), 1), settings);

        git(main, "fetch", "-q", "--no-recurse-submodules", dir.resolve("tree.bundle").toString(), WorktreeArchive.HEAD_REF + ":refs/recovered/head",
                WorktreeArchive.SNAPSHOT_REF + ":refs/recovered/snapshot");
        assertEquals("w", git(main, "show", "refs/recovered/head:wip.txt"));
        assertEquals("x", git(main, "show", "refs/recovered/snapshot:scratch.txt"));
        git(main.resolve("lib"), "fetch", "-q", dir.resolve("lib.bundle").toString(), WorktreeArchive.HEAD_REF + ":refs/recovered/sub");
        assertEquals("s", git(main.resolve("lib"), "show", "refs/recovered/sub:sub.txt"));
        assertTrue(Files.readString(archive.resolve(WorktreeArchive.INDEX)).contains("\twip\t"));
    }

    @Test
    void anAgentTranscriptOrARecentEditCountsAsActivity() throws IOException {
        Path transcript = temp.resolve("projects/p/s/subagents/agent-t1.jsonl");
        Files.createDirectories(Worktrees.parent(transcript));
        Files.writeString(transcript, "{}");
        Instant stamp = later(5);
        Files.setLastModifiedTime(transcript, FileTime.from(stamp));
        Path tree = newTree("agent-t1");

        Map<String, Instant> found = WorktreeActivity.transcripts(settings.transcripts());
        WorktreeActivity.Activity activity = WorktreeActivity.of(root.resolve("agent-t1"), tree, List.of(), found);

        assertEquals(stamp.getEpochSecond(), activity.last().getEpochSecond());
        assertNotNull(WorktreeLifecycle.activeReason(null, activity, settings.idle(), later(5)));
        assertNull(WorktreeLifecycle.activeReason(null, activity, settings.idle(), later(7)));
        assertEquals("b.txt", WorktreeActivity.changedPath("R  a.txt -> b.txt"));
    }

    @Test
    void theRegistryReportsOnlyRowsWhoseSandboxIsGone() throws IOException {
        Path tree = newTree("agent-abc");
        foreignSandbox("theirs", "");
        WorktreeRegistry.put(root, WorktreeRegistry.Entry.fresh("agent-abc", tree, "base"));
        WorktreeRegistry.put(root, WorktreeRegistry.Entry.fresh("theirs", root.resolve("theirs/gadget"), "base"));
        WorktreeRegistry.put(root, WorktreeRegistry.Entry.fresh("vanished", root.resolve("vanished/widget"), "base"));
        WorktreeRegistry.record(root, root.resolve("agent-abc"), settings.treeName(), "landed", "tip", 0);

        WorktreeRegistry.Entry entry = WorktreeRegistry.load(root).get("agent-abc");
        assertNotNull(entry);
        assertEquals("abc", entry.agent());
        assertEquals("landed", entry.state());
        assertEquals("tip", entry.lastCommit());
        assertEquals(List.of("vanished"), WorktreeRegistry.gone(root));
        WorktreeRegistry.drop(root, "vanished");
        assertEquals(List.of(), WorktreeRegistry.gone(root));
    }

    @Test
    void hookFieldsAndSandboxPathsResolve() throws IOException {
        Path tree = newTree("here");

        assertEquals("x", Worktrees.hookField(new java.io.ByteArrayInputStream("{\"name\":\"x\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)), "name"));
        assertEquals(root.resolve("here"), Worktrees.sandboxOf(tree.resolve("lib"), root));
        assertNull(Worktrees.sandboxOf(main, root));
        assertEquals(List.of("lib"), Worktrees.submodulePaths(tree));
    }

    @Test
    void aFailedGitCommandSaysWhichAndWhatItPrinted() {
        RuntimeException failed = assertThrows(RuntimeException.class, () -> Worktrees.git(main, "commit", "-m", "nothing"));

        String message = String.valueOf(failed.getMessage());
        assertTrue(message.contains("commit -m nothing") && message.contains("nothing to commit"), message);
    }
}
