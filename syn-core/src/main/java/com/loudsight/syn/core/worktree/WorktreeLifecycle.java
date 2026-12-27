package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The sweep rule. A tree is ACTIVE, and never touched, while a live session has its working directory in it, while its
 * registry row says {@code running} (or it has none) and it shows activity ({@link WorktreeActivity}) within
 * {@link WorktreeSettings#idle()}, or while its row records a finished state ({@code done-unlanded}, {@code landed},
 * {@code abandoned}) and work happened after that was recorded. An unlanded tree recorded {@code done-unlanded} is
 * still waiting to be landed, so it also stays active within the idle time. An idle tree that is landed and clean is removed; any
 * other idle tree (unlanded commits or uncommitted changes) is archived first ({@link WorktreeArchive}) and removed only
 * once the archive is written and verified. A sandbox whose checkout is gone holds no git work and is removed when idle.
 * Only this repository's own sandboxes ({@link Worktrees#notOwnedReason}) are to be classified.
 */
public final class WorktreeLifecycle {

    private WorktreeLifecycle() {
    }

    /** What the sweep does with a tree. */
    public enum Action {
        KEEP("keep"), REMOVE("remove"), ARCHIVE_AND_REMOVE("archive+remove");

        private final String label;

        Action(String label) {
            this.label = label;
        }
    }

    /** One tree's classification and what the sweep does with it. */
    public record Verdict(String name, Path sandbox, String state, boolean registered, boolean landed, int dirty, String head, Instant last,
            Action action, String reason) {

        public String describe(Instant now) {
            String git = head.isEmpty() ? "no-checkout" : (landed ? "landed" : "UNLANDED") + " " + (dirty == 0 ? "clean" : "DIRTY(" + dirty + ")");
            return name + "  idle " + ago(last, now) + "  " + state + (registered ? "" : "(unregistered)") + "  " + git + "  -> " + action.label
                    + (reason.isEmpty() ? "" : " (" + reason + ")");
        }
    }

    /** Classifies the tree in {@code sandbox}. */
    public static Verdict classify(Path main, Path sandbox, WorktreeRegistry.@Nullable Entry entry, Map<String, Instant> transcripts,
            WorktreeSettings settings, Instant now) {
        String name = String.valueOf(sandbox.getFileName());
        Path tree = sandbox.resolve(settings.treeName());
        List<LibraryTree> libraries = LibraryTree.in(main, sandbox, settings.treeName());
        Map<String, String> pins = libraries.isEmpty() ? Map.of() : RepoManifest.at(main, settings.branch(), settings.manifest());
        boolean librariesLanded = libraries.stream().allMatch(library -> library.landed(settings.branch(), pins));
        List<String> libraryChanges = libraries.stream().flatMap(library -> library.changes().stream()).toList();
        if (!Files.isDirectory(tree)) {
            return orphan(name, sandbox, entry, settings, now, librariesLanded && libraryChanges.isEmpty());
        }
        String head = Cmd.of("git", "-C", tree.toString(), "rev-parse", "HEAD").discardErr().capture().stdout().strip();
        boolean landed = librariesLanded && !head.isEmpty()
                && Cmd.of("git", "-C", main.toString(), "merge-base", "--is-ancestor", head, settings.branch()).discardErr().capture().ok();
        List<String> changes = new ArrayList<>(WorktreeArchive.status(tree));
        changes.addAll(libraryChanges);
        WorktreeActivity.Activity activity = WorktreeActivity.of(sandbox, tree, changes, transcripts, libraries.stream().map(LibraryTree::tree).toList());
        String active = activeReason(entry, activity, settings.idle(), now);
        if (active == null && !landed && entry != null && "done-unlanded".equals(entry.state())) {
            // Finished, but its work waits to be landed: only the idle rule may archive and remove it.
            active = activeReason(null, activity, settings.idle(), now);
        }
        Action action = action(active, landed, changes.isEmpty());
        return new Verdict(name, sandbox, state(entry, active, landed), entry != null, landed, changes.size(), head, activity.last(), action,
                active == null ? "" : "active: " + active);
    }

    /** Why the tree counts as active, or null when it is idle. */
    public static @Nullable String activeReason(WorktreeRegistry.@Nullable Entry entry, WorktreeActivity.Activity activity, Duration idle,
            Instant now) {
        if (activity.inUse()) {
            return "open session";
        }
        if (entry != null && entry.finished()) {
            return activity.work().isAfter(entry.updatedAt()) ? "work after it was recorded " + entry.state() : null;
        }
        return Duration.between(activity.last(), now).compareTo(idle) < 0 ? "activity " + ago(activity.last(), now) + " ago" : null;
    }

    /** The action for a tree that is {@code active} (null when idle), landed or not, and clean or not. */
    public static Action action(@Nullable String active, boolean landed, boolean clean) {
        if (active != null) {
            return Action.KEEP;
        }
        return landed && clean ? Action.REMOVE : Action.ARCHIVE_AND_REMOVE;
    }

    /** The registry's finished state when recorded, else running while active, else what git shows. */
    private static String state(WorktreeRegistry.@Nullable Entry entry, @Nullable String active, boolean landed) {
        if (entry != null && entry.finished()) {
            return entry.state();
        }
        if (active != null) {
            return WorktreeRegistry.RUNNING;
        }
        return landed ? "landed" : "done-unlanded";
    }

    private static Verdict orphan(String name, Path sandbox, WorktreeRegistry.@Nullable Entry entry, WorktreeSettings settings, Instant now,
            boolean nothingToLose) {
        Instant created = WorktreeActivity.created(sandbox);
        boolean idle = Duration.between(created, now).compareTo(settings.idle()) >= 0;
        String reason = idle ? "no checkout, no git work" : "active: created " + ago(created, now) + " ago";
        if (!nothingToLose) {
            reason = "no application checkout, but its library checkouts hold work";
        }
        return new Verdict(name, sandbox, "orphan", entry != null, nothingToLose, 0, "", created,
                idle && nothingToLose ? Action.REMOVE : Action.KEEP, reason);
    }

    /** How long before {@code now} {@code then} was, as days, hours or minutes; {@code ?} for the epoch. */
    public static String ago(Instant then, Instant now) {
        if (Instant.EPOCH.equals(then)) {
            return "?";
        }
        Duration gap = Duration.between(then, now);
        return gap.toHours() >= 48 ? gap.toDays() + "d" : gap.toHours() >= 1 ? gap.toHours() + "h" : gap.toMinutes() + "m";
    }
}
