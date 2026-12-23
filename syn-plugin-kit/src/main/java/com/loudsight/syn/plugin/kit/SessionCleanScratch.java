package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.worktree.Worktrees;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.Output;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deletes the temp folders of sessions that are over: every owner is closed ({@code Closes-session:}), reviewed
 * ({@code coord-review-previous}'s ledger, no verdict pending) or has no transcript any more, and none is running.
 * Anything it cannot establish keeps the folder; if it cannot tell what is running or what exists at all, it
 * deletes nothing.
 */
@Command(name = "session-clean-scratch", mixinStandardHelpOptions = true,
        description = "delete temp data of closed, reviewed or deleted Claude sessions; dry run unless --apply — use when temp fills the disk",
        footer = "Example: syn session-clean-scratch   (then --apply)")
public final class SessionCleanScratch implements SynCommand {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final int SHORT_ID = 8;
    private static final String UNKNOWN_OWNER = "owner unknown";
    private static final String RUNNING = "running";
    private static final String RECENT = "written in the last 30 minutes";
    private static final String NOT_OVER = "not reviewed or closed";

    @Option(names = "--apply", description = "Delete (default: only report what would be deleted)")
    boolean apply;

    @Option(names = "--summary", description = "Print the totals only")
    boolean summary;

    @Option(names = "--temp-dir", paramLabel = "DIR", description = "Claude Code temp root (default: CLAUDE_CODE_TMPDIR or /private/tmp, then claude-<uid>)")
    @Nullable Path tempDir;

    @Option(names = "--claude-dir", paramLabel = "DIR", description = "Claude Code home holding projects/ and sessions/ (default: ~/.claude)")
    @Nullable Path claudeDir;

    /** Replaced by tests, as is {@link #currentSession}. */
    Supplier<Instant> clock = SessionStore::utcNow;
    Supplier<@Nullable String> currentSession = () -> System.getenv("CLAUDE_CODE_SESSION_ID");

    /** The running sessions and the directories their processes were started in. */
    private record Running(Set<String> ids, List<Path> directories) {
    }

    /** One folder and the decision on it. */
    record Row(String folder, String owners, long bytes, boolean delete, String reason) {
    }

    /** What {@code --json} prints. */
    record Report(boolean applied, long deleteBytes, long keptBytes, List<Row> folders) {
    }

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("disk space", "tmp", "scratchpad", "scratch", "tasks", "cleanup", "claude-501", "session data", "prune");
    }

    @Override
    public int run(Context context) throws IOException {
        Output out = context.out();
        Path home = claudeDir != null ? claudeDir : Path.of(System.getProperty("user.home"), ".claude");
        Path root = tempDir != null ? tempDir : defaultTempDir();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            out.println("session-clean-scratch: no temp directory " + root);
            return ExitCodes.OK;
        }
        Running running = running(home.resolve("sessions"));
        SessionScratch.Transcripts transcripts = SessionScratch.transcripts(List.of(home.resolve("projects")));
        if (running == null || transcripts.written().isEmpty()) {
            out.errorln("session-clean-scratch: nothing deleted: cannot tell " + (running == null ? "which sessions are running" : "which sessions exist")
                    + " from " + home);
            return ExitCodes.FAILURE;
        }
        Set<String> closed = SessionStore.closedIds(context.repoRoot(), SynConfig.load(context.repoRoot()).list("sessions.closed-in"));
        Set<String> reviewed = CoordReviewPrevious.settledIds(context.repoRoot());
        if (Files.exists(context.repoRoot().resolve(".git"))) {
            // the review ledger is local state of the main checkout; a parallel-work tree has none
            reviewed.addAll(CoordReviewPrevious.settledIds(Worktrees.mainTree(context)));
        }
        boolean deleting = apply && !context.dryRun();
        Instant recent = clock.get().minus(SessionStore.RECENT);

        List<Row> rows = new ArrayList<>();
        int failed = 0;
        for (SessionScratch.Folder folder : SessionScratch.folders(root, transcripts)) {
            SessionScratch.Weight weight;
            try {
                weight = SessionScratch.weigh(folder.dir());
            } catch (IOException e) {
                out.errorln("session-clean-scratch: kept, unreadable: " + e.getMessage());
                continue;
            }
            String kept = whyKept(folder, weight, transcripts, running, closed, reviewed, recent);
            boolean gone = folder.owners().stream().noneMatch(transcripts.written()::containsKey);
            String reason = kept != null ? kept : gone ? "transcript deleted" : "closed or reviewed";
            rows.add(new Row(root.relativize(folder.dir()).toString(), shortIds(folder.owners()), weight.bytes(), kept == null, reason));
            if (deleting) {
                try {
                    if (kept == null) {
                        SessionScratch.delete(folder.dir());
                    } else {
                        SessionScratch.recordOwners(folder);
                    }
                } catch (IOException e) {
                    failed++;
                    out.errorln("session-clean-scratch: failed on " + folder.dir() + ": " + e.getMessage());
                }
            }
        }
        rows.sort(Comparator.comparingLong(Row::bytes).reversed());
        Report report = new Report(deleting, total(rows, true), total(rows, false), rows);
        out.emit(report, human(report));
        return failed == 0 ? ExitCodes.OK : ExitCodes.FAILURE;
    }

    private @Nullable String whyKept(SessionScratch.Folder folder, SessionScratch.Weight weight, SessionScratch.Transcripts transcripts,
            Running running, Set<String> closed, Set<String> reviewed, Instant recent) throws IOException {
        Set<String> owners = folder.owners();
        if (owners.isEmpty()) {
            return UNKNOWN_OWNER;
        }
        String current = currentSession.get();
        Path real = folder.dir().toRealPath();
        if (owners.stream().anyMatch(id -> running.ids().contains(id) || id.equals(current))
                || running.directories().stream().anyMatch(dir -> dir.startsWith(real))) {
            return RUNNING;
        }
        if (weight.newest().isAfter(recent) || owners.stream().anyMatch(id -> transcripts.written().getOrDefault(id, Instant.EPOCH).isAfter(recent))) {
            return RECENT;
        }
        boolean over = owners.stream().allMatch(id -> !transcripts.written().containsKey(id) || SessionStore.isClosed(id, closed) || reviewed.contains(id));
        return over ? null : NOT_OVER;
    }

    /** Null when the registry is missing or any entry cannot be read: then no session is provably stopped. */
    private static @Nullable Running running(Path registry) throws IOException {
        if (!Files.isDirectory(registry)) {
            return null;
        }
        Set<String> ids = SessionStore.liveIds(registry);
        List<Path> directories = new ArrayList<>();
        try (Stream<Path> files = Files.list(registry)) {
            for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".json"))::iterator) {
                try {
                    JsonNode node = MAPPER.readTree(Files.readString(file));
                    Path cwd = Path.of(node.path("cwd").asString(""));
                    if (ids.contains(node.path("sessionId").asString("")) && Files.isDirectory(cwd)) {
                        directories.add(cwd.toRealPath());
                    }
                } catch (JacksonException e) {
                    return null;
                }
            }
        }
        return new Running(ids, directories);
    }

    private static Path defaultTempDir() throws IOException {
        String configured = System.getenv("CLAUDE_CODE_TMPDIR");
        // Claude Code uses /tmp, which is a link on macOS: the real directory is what the transcripts name
        Path base = configured != null ? Path.of(configured) : Objects.requireNonNull(Path.of("").toAbsolutePath().getRoot()).resolve("tmp").toRealPath();
        return base.resolve("claude-" + Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid"));
    }

    private static String shortIds(Set<String> owners) {
        return String.join(",", owners.stream().sorted().map(id -> id.substring(0, Math.min(SHORT_ID, id.length()))).toList());
    }

    private static long total(List<Row> rows, boolean delete) {
        return rows.stream().filter(row -> row.delete() == delete).mapToLong(Row::bytes).sum();
    }

    private String human(Report report) {
        StringBuilder text = new StringBuilder();
        Map<String, List<Row>> byReason = new TreeMap<>();
        report.folders().forEach(row -> byReason.computeIfAbsent(row.reason(), ignored -> new ArrayList<>()).add(row));
        long deletions = report.folders().stream().filter(Row::delete).count();
        text.append(String.format(Locale.ROOT, "session-clean-scratch: %s %d folders (%s); kept %d (%s)", report.applied() ? "deleted" : "would delete",
                deletions, size(report.deleteBytes()), report.folders().size() - deletions, size(report.keptBytes())));
        if (summary) {
            return text.toString();
        }
        byReason.forEach((reason, rows) -> text.append(String.format(Locale.ROOT, "%n  %s %s: %d folders, %s", rows.get(0).delete() ? "delete" : "keep",
                reason, rows.size(), size(rows.stream().mapToLong(Row::bytes).sum()))));
        for (Row row : report.folders()) {
            text.append(String.format(Locale.ROOT, "%n%9s  %-6s %s [%s] %s", size(row.bytes()), row.delete() ? "delete" : "keep", row.folder(),
                    row.owners(), row.reason()));
        }
        if (!report.applied() && deletions > 0) {
            text.append(System.lineSeparator()).append("Dry run: add --apply to delete.");
        }
        return text.toString();
    }

    private static String size(long bytes) {
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return bytes < 1024L * 1024 * 1024 ? String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
                : String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
