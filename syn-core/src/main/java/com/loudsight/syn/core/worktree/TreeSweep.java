package com.loudsight.syn.core.worktree;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Tracks and cleans the parallel-work trees under {@code worktree.root}. {@link #sweep} lists each tree with its idle
 * time, registry state ({@link WorktreeRegistry}), landed/dirty status and the action the rule
 * ({@link WorktreeLifecycle}) gives it, and can carry the actions out: an active tree is never touched, an idle landed
 * clean tree is removed, and any other idle tree is archived ({@link WorktreeArchive}) before it is removed, staying put
 * when the archive fails. A sandbox not proven to be this repository's ({@link Worktrees#notOwnedReason}) is reported and
 * left alone. {@link #register} records a tree in the registry without sweeping.
 */
public final class TreeSweep {

    public static final String MIN_AGE_KEY = "worktree.sweep.min-age-hours";
    public static final long DEFAULT_MIN_AGE_HOURS = 24;

    private TreeSweep() {
    }

    /** Lists the trees and, when {@code apply} (and not a dry run), carries out each one's action. */
    public static int sweep(Context context, boolean apply) {
        Path main = Worktrees.mainTree(context);
        Path root = Worktrees.root(main);
        if (!Files.isDirectory(root)) {
            context.out().println("no trees (" + root + " does not exist)");
            return ExitCodes.OK;
        }
        WorktreeSettings settings = WorktreeSettings.load(main);
        Map<String, WorktreeRegistry.Entry> registry = WorktreeRegistry.load(root);
        Map<String, Instant> transcripts = WorktreeActivity.transcripts(settings.transcripts());
        Instant now = ZonedDateTime.now(ZoneOffset.UTC).toInstant();
        boolean act = apply && !context.dryRun();
        List<Path> sandboxes = Worktrees.candidates(root, settings.treeName());
        for (Path sandbox : sandboxes) {
            String notOwned = Worktrees.notOwnedReason(main, sandbox, settings.treeName());
            if (notOwned != null) {
                context.out().println(sandbox.getFileName() + "  left alone: " + notOwned);
                continue;
            }
            WorktreeLifecycle.Verdict verdict = WorktreeLifecycle.classify(main, sandbox, registry.remove(String.valueOf(sandbox.getFileName())),
                    transcripts, settings, now);
            context.out().println(verdict.describe(now) + (act ? carryOut(context, main, verdict, settings) : ""));
        }
        reportGone(context, root, registry, act);
        if (sandboxes.isEmpty()) {
            context.out().println("no trees under " + root);
        }
        return ExitCodes.OK;
    }

    /** Carries out the verdict; returns what happened, for the tree's line. */
    private static String carryOut(Context context, Path main, WorktreeLifecycle.Verdict verdict, WorktreeSettings settings) {
        if (verdict.action() == WorktreeLifecycle.Action.KEEP) {
            return "";
        }
        String archived = "";
        if (verdict.action() == WorktreeLifecycle.Action.ARCHIVE_AND_REMOVE) {
            try {
                WorktreeArchive.Subject subject = new WorktreeArchive.Subject(verdict.name(), rowOf(verdict), verdict.state(), verdict.head(), verdict.dirty());
                archived = " archived to " + WorktreeArchive.archive(main, verdict.sandbox(), subject, settings) + ";";
            } catch (IOException | RuntimeException e) {
                return " => KEPT, archive failed: " + e.getMessage();
            }
        }
        try {
            TreeRemoval.removeTree(context, main, verdict.sandbox(), settings.treeName());
        } catch (RuntimeException e) {
            return " =>" + archived + " remove FAILED: " + e.getMessage();
        }
        return " =>" + archived + " removed";
    }

    private static String rowOf(WorktreeLifecycle.Verdict verdict) {
        Path root = Worktrees.parent(verdict.sandbox());
        WorktreeRegistry.Entry entry = WorktreeRegistry.load(root).get(verdict.name());
        return entry == null ? "-" : entry.row();
    }

    /** Registry rows whose sandbox is gone; dropped when {@code drop}. */
    private static void reportGone(Context context, Path root, Map<String, WorktreeRegistry.Entry> left, boolean drop) {
        for (String name : left.keySet()) {
            if (Worktrees.exists(root.resolve(name))) {
                continue;
            }
            if (drop) {
                locked(root, () -> WorktreeRegistry.drop(root, name));
            }
            context.out().println(name + "  gone (registry row only)" + (drop ? " => row dropped" : ""));
        }
    }

    /**
     * Records the tree {@code given} (a name under the root, or a path) in the registry with {@code state}; a null
     * {@code row} or {@code agent} keeps what the registry already has.
     */
    public static int register(Context context, String given, @Nullable String row, @Nullable String agent, String state) {
        if (!WorktreeRegistry.STATES.contains(state)) {
            context.out().errorln("worktree-sweep: --state must be one of " + WorktreeRegistry.STATES);
            return ExitCodes.FAILURE;
        }
        Path main = Worktrees.mainTree(context);
        Path root = Worktrees.root(main);
        String treeName = WorktreeSettings.load(main).treeName();
        Path sandbox = given.contains("/") ? Worktrees.sandboxOf(Path.of(given), root) : root.resolve(given);
        if (sandbox == null || !Files.isDirectory(sandbox.resolve(treeName))) {
            context.out().errorln("worktree-sweep: " + given + " is not a tree under " + root);
            return ExitCodes.FAILURE;
        }
        String notOwned = Worktrees.notOwnedReason(main, sandbox, treeName);
        if (notOwned != null) {
            context.out().errorln("worktree-sweep: REFUSED, " + sandbox + " left alone: " + notOwned);
            return ExitCodes.FAILURE;
        }
        String name = String.valueOf(sandbox.getFileName());
        Path tree = sandbox.resolve(treeName);
        String head = Worktrees.git(tree, "rev-parse", "HEAD");
        int dirty = WorktreeArchive.status(tree).size()
                + LibraryTree.in(main, sandbox, treeName).stream().mapToInt(library -> library.changes().size()).sum();
        if (context.dryRun()) {
            context.out().println("would register " + name + " state=" + state);
            return ExitCodes.OK;
        }
        locked(root, () -> {
            WorktreeRegistry.Entry entry = WorktreeRegistry.load(root).getOrDefault(name, WorktreeRegistry.Entry.fresh(name, tree, head));
            WorktreeRegistry.Entry named = entry.withRow(row == null ? entry.row() : row, agent == null ? entry.agent() : agent);
            WorktreeRegistry.put(root, named.withState(state, head, dirty));
        });
        context.out().println("registered " + name + " row=" + (row == null ? "-" : row) + " state=" + state);
        return ExitCodes.OK;
    }

    private static void locked(Path root, Worktrees.Locked action) {
        try {
            Worktrees.locked(root, action);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@value #MIN_AGE_KEY} of {@code .syn/config.properties}, default {@value #DEFAULT_MIN_AGE_HOURS} hours. */
    public static Duration minAge(Path main) {
        return Duration.ofHours(SynConfig.load(main).get(MIN_AGE_KEY).map(Long::parseLong).orElse(DEFAULT_MIN_AGE_HOURS));
    }

    /**
     * Whether the tree is younger than {@code minAge}, or of unknown age: a caller's protection for a tree whose
     * background agent has no registered session.
     */
    public static boolean isYoung(Path sandbox, Duration minAge) {
        String created = Worktrees.sessionValue(sandbox, "created").orElse("");
        try {
            return created.isEmpty() || Duration.between(ZonedDateTime.parse(created), ZonedDateTime.now(ZoneOffset.UTC)).compareTo(minAge) < 0;
        } catch (DateTimeParseException e) {
            return true;
        }
    }
}
