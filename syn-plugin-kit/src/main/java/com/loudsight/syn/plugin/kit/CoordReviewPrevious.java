package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.LedgerFile;
import com.loudsight.syn.core.session.DigestRecord;
import com.loudsight.syn.core.session.SessionDigest;
import com.loudsight.syn.core.session.ProjectFolders;
import com.loudsight.syn.core.session.SessionUsage;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.node.ObjectNode;

/**
 * The start-of-round review packet for {@code /coordinate}: everything the workers of every finished session since the
 * last review cost, as one code-built packet of at most {@value #MAX_LINES} lines, so the coordinator never reads a
 * transcript. A session is reviewable when it has a {@code subagents/} directory and nothing in it (or its own
 * transcript) changed within the quiet period; a session already in the ledger is skipped. The command is due when the
 * ledger's newest row is at least {@value #DUE_DAYS} days old or the ledger is empty, or when {@code --force} is
 * passed. Zero model tokens.
 *
 * <p>Ledger {@code .syn/review-ledger.tsv}: {@code reviewedAt, session, workers, weighted, raw}, one row per session
 * reviewed; a dry run writes nothing. By default only findings that qualify for the owner ({@link CoordReviewQualify})
 * are printed and left pending; otherwise the sessions are ledgered as {@code accepted} with an auto-accept decision row.
 */
@Command(name = "coord-review-previous", mixinStandardHelpOptions = true,
        description = "start-of-round packet: weighted tokens of every finished session since the last review — use when starting a /coordinate round",
        footer = {"Due every 7 days; --force reviews now (ad hoc). A session with activity inside --quiet-minutes is live and skipped.",
            "--session ID (or prefix) reviews exactly that session, ignoring due and the ledger. Appends to .syn/review-ledger.tsv.",
            "A reviewed session stays pending, and its packet is re-printed by every plain run, until --record-decision is recorded for it.",
            "A real run also persists the worker digests to kb/reports/worker-digest.jsonl (config digest.record-file).\n"
                    + "It then deletes the temp data of finished sessions (session-clean-scratch --apply).",
            "Example: syn coord-review-previous --force --dry-run"})
public final class CoordReviewPrevious implements SynCommand {

    static final String LEDGER = ".syn/review-ledger.tsv";
    static final int MAX_LINES = 30;
    static final int DUE_DAYS = 7;
    private static final int TOP_WORKERS = 5;
    private static final int MAX_SESSION_LINES = 6;
    private static final long NEAR_COMPACTION = 190_000;
    private static final String PENDING = "pending";
    private static final String ACCEPTED = "accepted";
    static final String AUTO_NOTE = "auto-accept: nothing qualified";
    private static final String HEADER = "# reviewedAt\tsession\tworkers\tweighted\traw\tstate\n";
    private static final String PREFIX = "coord-review-previous: ";

    @Option(names = "--transcripts", paramLabel = "DIR", description = "Transcript directory (default: every ~/.claude/projects folder of this repo's sessions)")
    private @Nullable Path transcripts;

    @Option(names = "--session", paramLabel = "ID", description = "Review only this session (id or prefix), ignoring due and the ledger")
    private @Nullable String session;

    @Option(names = "--plan", paramLabel = "FILE", description = "Coordinator plan read for landed rows (default: the coord.plan setting)")
    private @Nullable Path plan;

    @Option(names = "--force", description = "Ad hoc: review now even when not due")
    private boolean force;

    @Option(names = "--full", description = "Print the full diagnostic packet and leave every session pending for --record-decision (default: only qualifying items; the rest is auto-accepted)")
    private boolean full;

    @Option(names = "--record-decision", paramLabel = "accept|reject", description = "Record the owner's verdict on the ledgered session named by --session (and --note); reviews nothing")
    private @Nullable String decision;

    @Option(names = "--note", paramLabel = "TEXT", description = "Note stored with --record-decision")
    private @Nullable String note;

    @Option(names = "--quiet-minutes", paramLabel = "N", description = "Minutes without activity before a session counts as finished (default: 30)")
    int quietMinutes = 30;

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinate", "review", "previous", "session", "tokens", "weighted", "workers", "ledger", "packet", "cost");
    }

    /** Run after a real review or verdict, so finished sessions' temp data goes without anyone asking; replaced by tests. */
    Cleanup cleanup = CoordReviewPrevious::cleanScratch;

    /** What a real run does once the ledger is written. */
    @FunctionalInterface
    interface Cleanup {
        void run(Context context) throws IOException;
    }

    @Override
    public int run(Context context) {
        int exit = decision != null ? recordDecision(context, decision) : review(context);
        // --transcripts is an ad hoc look at some other directory: it changes nothing on this machine
        if (exit == ExitCodes.OK && !context.dryRun() && transcripts == null) {
            try {
                cleanup.run(context);
            } catch (IOException | UncheckedIOException e) {
                context.out().errorln(PREFIX + "temp cleanup failed: " + e.getMessage());
            }
        }
        return exit;
    }

    /** Only for a repository that has sessions on this machine; its output is one line, so the packet stays short. */
    private static void cleanScratch(Context context) throws IOException {
        if (ProjectFolders.of(context).isEmpty()) {
            return;
        }
        SessionCleanScratch clean = new SessionCleanScratch();
        clean.apply = true;
        clean.summary = true;
        clean.run(context);
    }

    /** Sessions the ledger holds as reviewed with no owner verdict outstanding. */
    static Set<String> settledIds(Path repoRoot) {
        Path ledger = repoRoot.resolve(LEDGER);
        Set<String> settled = reviewedIds(ledger);
        settled.removeAll(pending(ledger, readLedger(ledger)));
        return settled;
    }

    private int review(Context context) {
        List<Path> dirs = transcripts != null ? List.of(transcripts) : ProjectFolders.of(context);
        if (dirs.isEmpty() || !dirs.stream().allMatch(Files::isDirectory)) {
            context.out().errorln(PREFIX + "no transcript directory " + (transcripts != null ? transcripts : "for this repository"));
            return ExitCodes.FAILURE;
        }
        Path ledger = context.repoRoot().resolve(LEDGER);
        Instant now = ZonedDateTime.now(ZoneOffset.UTC).toInstant();
        List<String[]> rows = readLedger(ledger);
        Set<String> pending = pending(ledger, rows);
        if (!reviewNow(rows, pending, now)) {
            context.out().println(PREFIX + "skip, not due (last review " + lastReview(rows) + ", due every " + DUE_DAYS + " days; --force to review now)");
            return ExitCodes.OK;
        }
        List<Path> wanted = wanted(dirs, rows, pending);
        // 0 asks for no quiet period at all: a running session may have written after `now` was taken
        List<Path> candidates = wanted.stream()
                .filter(sessionDir -> quietMinutes <= 0
                        || Duration.between(lastActivity(sessionDir), now).compareTo(Duration.ofMinutes(quietMinutes)) >= 0)
                .toList();
        int live = wanted.size() - candidates.size();
        if (candidates.isEmpty()) {
            context.out().println(PREFIX + "skip, nothing new (" + live + " live session" + (live == 1 ? "" : "s") + " skipped)");
            return ExitCodes.OK;
        }
        List<ObjectNode> digests = digestAll(candidates);
        // A resumed worker's verify may be in an earlier, already reviewed session.
        SessionDigest.judgeResumed(digests, sessions(dirs));
        Set<String> ids = candidates.stream().map(s -> String.valueOf(s.getFileName())).collect(Collectors.toSet());
        List<String[]> prior = rows.stream().filter(row -> !ids.contains(row[1])).toList();
        if (!full) {
            return quiet(context, ledger, rows, candidates, digests, prior, now);
        }
        Path planPath = plan != null ? plan : context.repoRoot().resolve(CoordSettings.of(SynConfig.load(context.repoRoot())::get).plan());
        packet(candidates, digests, live, extras(context, candidates, digests, prior),
                CoordReviewLanded.read(context.repoRoot(), planPath)).forEach(line -> context.out().println(line));
        if (!context.dryRun()) {
            persist(context, ledger, rows, candidates, digests, now, PENDING);
        }
        return ExitCodes.OK;
    }

    /**
     * The default review: only what qualifies for the owner is printed (and left pending); otherwise every session is
     * ledgered as reviewed with an auto-accept decision, nothing is pending and no packet is raised. A dry run writes nothing.
     */
    private int quiet(Context context, Path ledger, List<String[]> rows, List<Path> candidates, List<ObjectNode> digests, List<String[]> prior, Instant now) {
        List<String> items = CoordReviewQualify.items(CoordReviewQualify.Settings.of(SynConfig.load(context.repoRoot())), digests, prior);
        long[] all = totals(digests);
        if (items.isEmpty()) {
            context.out().println(String.format(Locale.ROOT, PREFIX + "%s: nothing qualified (%d session%s, %d agents, weighted %s)",
                    context.dryRun() ? "would auto-accept" : "auto-accept", candidates.size(), candidates.size() == 1 ? "" : "s", digests.size(),
                    SessionUsage.tokens(all[0])));
            if (!context.dryRun()) {
                persist(context, ledger, rows, candidates, digests, now, ACCEPTED);
                candidates.forEach(c -> CoordReviewDecision.append(ledger, String.valueOf(c.getFileName()), "accept", AUTO_NOTE, now));
            }
            return ExitCodes.OK;
        }
        List<String> shown = items.stream().limit(CoordReviewQualify.MAX_LINES - 1).toList();
        context.out().println(String.format(Locale.ROOT, "owner review: %d item%s over %d session%s (weighted %s)", items.size(),
                items.size() == 1 ? "" : "s", candidates.size(), candidates.size() == 1 ? "" : "s", SessionUsage.tokens(all[0])));
        shown.forEach(line -> context.out().println(line));
        if (!context.dryRun()) {
            persist(context, ledger, rows, candidates, digests, now, PENDING);
        }
        return ExitCodes.OK;
    }

    /** Persists the digests and ledgers the sessions not yet in the ledger (a re-printed pending session is not ledgered twice). */
    private static void persist(Context context, Path ledger, List<String[]> rows, List<Path> candidates, List<ObjectNode> digests, Instant now,
            String state) {
        Path digestFile = context.repoRoot().resolve(SynConfig.load(context.repoRoot()).get(DigestRecord.FILE_KEY).orElse(DigestRecord.DEFAULT_FILE));
        DigestRecord.record(digestFile, digests);
        Set<String> ledgered = rows.stream().map(row -> row[1]).collect(Collectors.toSet());
        append(ledger, candidates.stream().filter(s -> !ledgered.contains(String.valueOf(s.getFileName()))).toList(), digests, now, state);
    }

    /** Ledgered sessions marked pending whose owner verdict ({@code --record-decision}) is not yet recorded: their packet is re-printed. */
    private static Set<String> pending(Path ledger, List<String[]> rows) {
        Set<String> decided = new HashSet<>();
        if (Files.isRegularFile(ledger)) {
            try (Stream<String> lines = Files.lines(ledger, StandardCharsets.UTF_8)) {
                lines.filter(line -> !line.startsWith("#")).map(line -> line.split("\t", -1)).filter(CoordReviewDecision::isDecision)
                        .forEach(row -> decided.add(row[1]));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return rows.stream().filter(row -> row.length >= 6 && PENDING.equals(row[5])).map(row -> row[1]).filter(id -> !decided.contains(id))
                .collect(Collectors.toSet());
    }

    private int recordDecision(Context context, String verdict) {
        Path ledger = context.repoRoot().resolve(LEDGER);
        String id = session == null ? null : CoordReviewDecision.resolve(readLedger(ledger), session);
        if (!CoordReviewDecision.validVerdict(verdict) || id == null) {
            context.out().errorln(PREFIX + "--record-decision needs accept|reject and --session naming exactly one ledgered session");
            return ExitCodes.FAILURE;
        }
        if (!context.dryRun()) {
            CoordReviewDecision.append(ledger, id, verdict, note == null ? "" : note, ZonedDateTime.now(ZoneOffset.UTC).toInstant());
        }
        context.out().println(PREFIX + "recorded " + verdict.toLowerCase(Locale.ROOT) + " for " + id);
        return ExitCodes.OK;
    }

    private List<String> extras(Context context, List<Path> sessions,List<ObjectNode> digests, List<String[]> prior) {
        SynConfig config = SynConfig.load(context.repoRoot());
        Path landedLedger = LedgerFile.path(context.repoRoot(), CoordSettings.of(config::get));
        String configured = config.get(CoordReviewExtras.THRESHOLD_KEY).orElse(null);
        List<Path> tops = sessions.stream().map(CoordReviewPrevious::transcript).toList();
        return CoordReviewExtras.lines(tops, digests, prior, landedLedger, CoordReviewExtras.threshold(configured));
    }

    private static List<ObjectNode> digestAll(List<Path> sessions) {
        List<ObjectNode> digests = new ArrayList<>();
        for (Path sessionDir : sessions) {
            for (Path file : workers(sessionDir)) {
                digests.add(SessionDigest.digest(String.valueOf(sessionDir.getFileName()), file));
            }
        }
        return digests;
    }

    /** The sessions to review: the one named by {@code --session}, else every session not yet in the ledger. */
    private List<Path> wanted(List<Path> dirs, List<String[]> rows, Set<String> pending) {
        Set<String> reviewed = rows.stream().map(row -> row[1]).collect(Collectors.toSet());
        return sessions(dirs).stream().filter(sessionDir -> {
            String id = String.valueOf(sessionDir.getFileName());
            return session != null ? id.startsWith(session.strip()) : !reviewed.contains(id) || pending.contains(id);
        }).toList();
    }

    /** Forced, one named session, a pending (undecided) session to re-print, or due. */
    private boolean reviewNow(List<String[]> rows, Set<String> pending, Instant now) {
        return force || session != null || !pending.isEmpty() || due(rows, now);
    }

    private static boolean due(List<String[]> rows, Instant now) {
        Instant last = newest(rows);
        return last == null || Duration.between(last, now).toDays() >= DUE_DAYS;
    }

    private static String lastReview(List<String[]> rows) {
        Instant last = newest(rows);
        return last == null ? "never" : last.toString();
    }

    private static @Nullable Instant newest(List<String[]> rows) {
        Instant newest = null;
        for (String[] row : rows) {
            try {
                Instant at = Instant.parse(row[0]);
                if (newest == null || at.isAfter(newest)) {
                    newest = at;
                }
            } catch (DateTimeParseException ignored) {
                // a hand-edited row without a date does not count as a review time
            }
        }
        return newest;
    }

    private static List<String[]> readLedger(Path ledger) {
        if (!Files.isRegularFile(ledger)) {
            return List.of();
        }
        try (Stream<String> lines = Files.lines(ledger, StandardCharsets.UTF_8)) {
            return lines.filter(line -> !line.isBlank() && !line.startsWith("#")).map(line -> line.split("\t", -1))
                    .filter(row -> row.length >= 2 && !CoordReviewDecision.isDecision(row)).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void append(Path ledger, List<Path> sessions, List<ObjectNode> digests, Instant now, String state) {
        StringBuilder text = new StringBuilder();
        if (!Files.isRegularFile(ledger)) {
            text.append(HEADER);
        }
        for (Path sessionDir : sessions) {
            String id = String.valueOf(sessionDir.getFileName());
            List<ObjectNode> own = digests.stream().filter(d -> id.equals(d.path("session").asString(""))).toList();
            long[] totals = totals(own);
            text.append(String.format(Locale.ROOT, "%s\t%s\t%d\t%d\t%d\t%s%n", now, id, own.size(), totals[0], totals[1], state));
        }
        try {
            Files.createDirectories(Objects.requireNonNull(ledger.getParent()));
            Files.writeString(ledger, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {weighted, raw} of {@code digests}. */
    private static long[] totals(List<ObjectNode> digests) {
        long[] sum = new long[2];
        for (long[] model : SessionDigest.modelTotals(digests).values()) {
            sum[0] += model[0];
            sum[1] += model[1];
        }
        return sum;
    }

    /** Sessions of {@code dirs} with a {@code subagents/} directory, oldest name first. */
    private static List<Path> sessions(List<Path> dirs) {
        return dirs.stream().flatMap(dir -> {
            try (Stream<Path> list = Files.list(dir)) {
                return list.filter(path -> Files.isDirectory(path.resolve("subagents"))).toList().stream();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }).sorted(Comparator.comparing((Path path) -> String.valueOf(path.getFileName())).thenComparing(Comparator.naturalOrder())).toList();
    }

    /** The session's own transcript, beside its session directory. */
    private static Path transcript(Path sessionDir) {
        return sessionDir.resolveSibling(sessionDir.getFileName() + ".jsonl");
    }

    private static List<Path> workers(Path sessionDir) {
        try (Stream<Path> list = Files.list(sessionDir.resolve("subagents"))) {
            return list.filter(path -> {
                String name = String.valueOf(path.getFileName());
                return name.startsWith("agent-") && name.endsWith(".jsonl");
            }).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The newest modification of the session transcript and of everything under its session directory. */
    private static Instant lastActivity(Path sessionDir) {
        List<Path> files = new ArrayList<>();
        files.add(transcript(sessionDir));
        try (Stream<Path> walk = Files.walk(sessionDir)) {
            walk.filter(Files::isRegularFile).forEach(files::add);
            Instant newest = Instant.EPOCH;
            for (Path file : files) {
                if (Files.isRegularFile(file)) {
                    Instant at = Files.getLastModifiedTime(file).toInstant();
                    newest = at.isAfter(newest) ? at : newest;
                }
            }
            return newest;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The packet: weighted tokens lead, raw beside them; never more than {@value #MAX_LINES} lines. */
    static List<String> packet(List<Path> sessions, List<ObjectNode> digests, int live, List<String> extras, CoordReviewLanded landed) {
        List<String> lines = new ArrayList<>();
        long[] all = totals(digests);
        lines.add(String.format(Locale.ROOT, "review packet: %d session%s, %d agents, weighted %s (raw %s)%s", sessions.size(),
                sessions.size() == 1 ? "" : "s", digests.size(), SessionUsage.tokens(all[0]), SessionUsage.tokens(all[1]),
                live == 0 ? "" : ", " + live + " live skipped"));
        Map<String, long[]> models = SessionDigest.modelTotals(digests);
        models.forEach((model, total) -> lines.add(String.format(Locale.ROOT, "model %s: weighted %s (raw %s), %s of weighted", model,
                SessionUsage.tokens(total[0]), SessionUsage.tokens(total[1]), share(total[0], all[0]))));
        for (Path sessionDir : sessions.stream().limit(MAX_SESSION_LINES).toList()) {
            String id = String.valueOf(sessionDir.getFileName());
            List<ObjectNode> own = digests.stream().filter(d -> id.equals(d.path("session").asString(""))).toList();
            long[] total = totals(own);
            lines.add(String.format(Locale.ROOT, "session %s: weighted %s (raw %s), %d agents", id.substring(0, Math.min(8, id.length())),
                    SessionUsage.tokens(total[0]), SessionUsage.tokens(total[1]), own.size()));
        }
        if (sessions.size() > MAX_SESSION_LINES) {
            lines.add("... " + (sessions.size() - MAX_SESSION_LINES) + " more sessions");
        }
        digests.stream().sorted(Comparator.comparingLong((ObjectNode d) -> d.path("weighted").asLong()).reversed()).limit(TOP_WORKERS)
                .forEach(d -> lines.add(worker(d, landed)));
        lines.addAll(extras);
        lines.add(flags(digests));
        return lines.size() <= MAX_LINES ? lines : lines.subList(0, MAX_LINES);
    }

    /** The top-session line: description | out/cacheRead/cacheCreate | calls before first edit | repeated reads | landed. */
    private static String worker(ObjectNode d, CoordReviewLanded landed) {
        String agent = d.path("agent").asString("");
        String description = d.path("description").asString("");
        long output = d.path("tokens").path("output").asLong();
        long cacheRead = d.path("tokens").path("cacheRead").asLong();
        long cacheCreate = d.path("tokens").path("cacheCreate").asLong();
        int beforeEdit = d.path("callsBeforeFirstEdit").asInt(-1);
        return String.format(Locale.ROOT, "top %-8s weighted %s (raw %s) %d turns  %s | %s/%s/%s | %s | %d | %s",
                agent.substring(0, Math.min(8, agent.length())),
                SessionUsage.tokens(d.path("weighted").asLong()), SessionUsage.tokens(d.path("tokens").path("total").asLong()),
                d.path("turns").asInt(), description.substring(0, Math.min(50, description.length())),
                SessionUsage.tokens(output), SessionUsage.tokens(cacheRead), SessionUsage.tokens(cacheCreate),
                beforeEdit < 0 ? "no edit" : String.valueOf(beforeEdit), d.path("repeatedReads").asInt(), landed.landed(d));
    }

    private static String flags(List<ObjectNode> digests) {
        long claims = digests.stream().filter(d -> d.path("claimWithoutVerify").asBoolean()).count();
        int denials = digests.stream().mapToInt(d -> d.path("denials").asInt()).sum();
        int hookBlocks = digests.stream().mapToInt(d -> d.path("hookBlocks").asInt()).sum();
        long nearPeak = digests.stream().filter(d -> d.path("peakContext").asLong() >= NEAR_COMPACTION).count();
        return String.format(Locale.ROOT, "flags: claim-no-verify %d, denials %d, hook blocks %d, peak context >= 190k %d",
                claims, denials, hookBlocks, nearPeak);
    }

    private static String share(long part, long whole) {
        return whole == 0 ? "0%" : String.format(Locale.ROOT, "%d%%", Math.round(100.0 * part / whole));
    }

    /** Distinct session ids of ledger rows, for tests. */
    static Set<String> reviewedIds(Path ledger) {
        return new HashSet<>(readLedger(ledger).stream().map(row -> row[1]).toList());
    }
}
