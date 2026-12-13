package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * When a tree was last worked in. Work is the newest of: the tree's HEAD reflog ({@code logs/HEAD} in its git dir,
 * written by every commit, checkout and rebase), the files {@code git status} reports changed (edits land there before
 * any commit), and its agent's transcript ({@code <transcripts>/<project>/<session>/subagents/agent-<id>.jsonl},
 * appended on every tool call; specific to Claude Code). The git index is not a signal: {@code git status} elsewhere
 * refreshes it. A live Claude Code session with its working directory in the tree makes it in use regardless.
 */
public final class WorktreeActivity {

    private WorktreeActivity() {
    }

    /** What idleness is decided from. */
    public record Activity(boolean inUse, Instant work, Instant created) {

        /** The newest sign of life, counting the tree's creation. */
        public Instant last() {
            return work.isAfter(created) ? work : created;
        }
    }

    /** The activity of {@code tree} in {@code sandbox}, whose {@code git status --porcelain} lines are {@code changes}. */
    public static Activity of(Path sandbox, Path tree, List<String> changes, Map<String, Instant> transcripts) {
        return of(sandbox, tree, changes, transcripts, List.of());
    }

    /** As {@link #of(Path, Path, List, Map)}, counting the HEAD reflogs of the library checkouts beside the tree too. */
    static Activity of(Path sandbox, Path tree, List<String> changes, Map<String, Instant> transcripts, List<Path> libraries) {
        Instant work = transcripts.getOrDefault(String.valueOf(sandbox.getFileName()), Instant.EPOCH);
        work = newer(work, headMoved(tree));
        for (Path library : libraries) {
            work = newer(work, headMoved(library));
        }
        for (String line : changes) {
            work = newer(work, modified(tree.resolve(changedPath(line))));
        }
        return new Activity(Worktrees.hasOpenSession(libraries.isEmpty() ? tree : sandbox), work, created(sandbox));
    }

    private static Instant headMoved(Path checkout) {
        String gitDir = Cmd.of("git", "-C", checkout.toString(), "rev-parse", "--absolute-git-dir").discardErr().capture().stdout().strip();
        return gitDir.isEmpty() ? Instant.EPOCH : modified(Path.of(gitDir, "logs", "HEAD"));
    }

    /** The {@code .syn-session} creation time, else the sandbox directory's mtime. */
    public static Instant created(Path sandbox) {
        Instant fromSession = WorktreeRegistry.instant(Worktrees.sessionValue(sandbox, "created").map(WorktreeActivity::isoInstant).orElse(""));
        return Instant.EPOCH.equals(fromSession) ? modified(sandbox) : fromSession;
    }

    /** Agent transcript mtimes by {@code agent-<id>} (the tree name the Agent tool gives), from {@code projects}. */
    public static Map<String, Instant> transcripts(Path projects) {
        Map<String, Instant> found = new HashMap<>();
        if (!Files.isDirectory(projects)) {
            return found;
        }
        try (Stream<Path> files = Files.find(projects, 4, (file, attributes) -> isTranscript(file) && attributes.isRegularFile())) {
            files.forEach(file -> found.merge(stem(file), modified(file), WorktreeActivity::newer));
        } catch (IOException | UncheckedIOException e) {
            return found;
        }
        return found;
    }

    private static boolean isTranscript(Path file) {
        String name = String.valueOf(file.getFileName());
        Path parent = file.getParent();
        return name.startsWith("agent-") && name.endsWith(".jsonl") && parent != null && "subagents".equals(String.valueOf(parent.getFileName()));
    }

    private static String stem(Path file) {
        String name = String.valueOf(file.getFileName());
        return name.substring(0, name.length() - ".jsonl".length());
    }

    /** The path a porcelain status line names (the destination of a rename), unquoted. */
    static String changedPath(String line) {
        String path = line.length() > 3 ? line.substring(3) : "";
        int arrow = path.indexOf(" -> ");
        path = arrow >= 0 ? path.substring(arrow + 4) : path;
        return path.length() > 1 && path.startsWith("\"") && path.endsWith("\"") ? path.substring(1, path.length() - 1) : path;
    }

    private static Instant modified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toInstant();
        } catch (IOException e) {
            return Instant.EPOCH;
        }
    }

    private static Instant newer(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    /** The {@code created=} value (a {@code ZonedDateTime} string) as an ISO instant string. */
    private static String isoInstant(String zoned) {
        try {
            return ZonedDateTime.parse(zoned).toInstant().toString();
        } catch (DateTimeException e) {
            return "";
        }
    }
}
