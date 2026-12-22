package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.coord.LandedLedger;
import com.loudsight.syn.core.session.SessionLedger;
import com.loudsight.syn.core.session.SessionUsage;
import com.loudsight.syn.core.coord.LedgerFile;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The packet lines of {@code coord-review-previous} that go beyond the worker totals: weighted tokens per landed
 * row, comparison with the last three reviews, the coordinator's own transcript metrics and the cost-threshold stop
 * rule. Every method is pure over its inputs (files and ledger rows), so each line is testable alone.
 */
final class CoordReviewExtras {

    /** The {@code .syn/config.properties} key: weighted tokens per session above which the packet flags the session. */
    static final String THRESHOLD_KEY = "review.cost-threshold";
    static final int PRIOR_REVIEWS = 3;
    static final Duration IDLE_GAP = Duration.ofHours(1);
    private static final int MAX_OVER_IDS = 5;
    private static final Pattern BOOKKEEPING_BASH = Pattern.compile(
            "worktree-land|worktree-sweep|\\bcoord-[a-z-]+|\\bkb\\b.*\\bcommit\\b|\\bcommit\\b.*\\bkb\\b");
    private static final Pattern PLAN_FILE = Pattern.compile("coordinator-plan");
    /** Agent dispatch is real coordinator work (the delegation itself), so it is not in this list; the old split had it. */
    private static final List<String> AGENT_CONTROL = List.of("SendMessage", "TaskStop", "TaskOutput");
    private static final String DISPATCH = "Agent";
    private static final List<String> FILE_TOOLS = List.of("Read", "Edit", "Write");

    private CoordReviewExtras() {
    }

    /** The coordinator transcript(s) of the reviewed sessions: period, tool calls and idle gaps. */
    record Coordinator(@Nullable Instant first, @Nullable Instant last, int calls, int nonBookkeeping, int oldNonBookkeeping,
            int idleGaps, Duration idle) {

        static final Coordinator NONE = new Coordinator(null, null, 0, 0, 0, 0, Duration.ZERO);

        Coordinator plus(Coordinator other) {
            Instant from = first == null || (other.first != null && other.first.isBefore(first)) ? other.first : first;
            Instant to = last == null || (other.last != null && other.last.isAfter(last)) ? other.last : last;
            return new Coordinator(from, to, calls + other.calls, nonBookkeeping + other.nonBookkeeping,
                    oldNonBookkeeping + other.oldNonBookkeeping, idleGaps + other.idleGaps,
                    idle.plus(other.idle));
        }
    }

    /** The extra packet lines, in print order. */
    static List<String> lines(List<Path> transcripts, List<ObjectNode> digests, List<String[]> priorRows, Path landedLedger,
            @Nullable Long threshold) {
        Coordinator coordinator = coordinator(transcripts);
        Map<String, Long> perSession = weightedBySession(digests);
        long weighted = perSession.values().stream().mapToLong(Long::longValue).sum();
        List<String> lines = new ArrayList<>();
        lines.add(rates(landedLedger, coordinator, weighted));
        lines.add(comparison(priorRows, weighted, perSession.size()));
        lines.add(coordinatorLine(coordinator));
        lines.add(stopRule(threshold, perSession));
        return lines;
    }

    static Map<String, Long> weightedBySession(List<ObjectNode> digests) {
        Map<String, Long> sums = new TreeMap<>();
        for (ObjectNode d : digests) {
            sums.merge(d.path("session").asString(""), d.path("weighted").asLong(), Long::sum);
        }
        return sums;
    }

    static Coordinator coordinator(List<Path> transcripts) {
        Coordinator sum = Coordinator.NONE;
        for (Path file : transcripts) {
            if (Files.isRegularFile(file)) {
                sum = sum.plus(scan(file));
            }
        }
        return sum;
    }

    static Coordinator scan(Path file) {
        Coordinator sum = Coordinator.NONE;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                JsonNode node = line.isBlank() ? null : SessionLedger.parse(line);
                if (node != null) {
                    sum = sum.plus(record(node, sum.last()));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return sum;
    }

    /** One record as a Coordinator: its timestamp, its calls, and the idle gap since {@code previous}. */
    private static Coordinator record(JsonNode node, @Nullable Instant previous) {
        Instant at = SessionLedger.timestamp(node);
        int[] counted = countCalls(node);
        Duration gap = at == null || previous == null ? Duration.ZERO : Duration.between(previous, at);
        boolean idle = gap.compareTo(IDLE_GAP) > 0;
        return new Coordinator(at, at, counted[0], counted[1], counted[2], idle ? 1 : 0, idle ? gap : Duration.ZERO);
    }

    /** {tool calls, non-bookkeeping tool calls, non-bookkeeping under the old split (Agent as bookkeeping)} of one record. */
    private static int[] countCalls(JsonNode node) {
        int[] counts = new int[3];
        JsonNode content = node.path("message").path("content");
        if (!"assistant".equals(node.path("type").asString("")) || !content.isArray()) {
            return counts;
        }
        for (JsonNode block : content) {
            if ("tool_use".equals(block.path("type").asString(""))) {
                counts[0]++;
                String name = block.path("name").asString("");
                boolean bookkeeping = bookkeeping(name, block.path("input"));
                counts[1] += bookkeeping ? 0 : 1;
                counts[2] += bookkeeping || DISPATCH.equals(name) ? 0 : 1;
            }
        }
        return counts;
    }

    /** Plan read/edit, worktree land/sweep, agent control and a kb commit are the coordinator's own bookkeeping. */
    static boolean bookkeeping(String tool, JsonNode input) {
        if (AGENT_CONTROL.contains(tool)) {
            return true;
        }
        if (FILE_TOOLS.contains(tool)) {
            return PLAN_FILE.matcher(input.path("file_path").asString("")).find();
        }
        return "Bash".equals(tool) && BOOKKEEPING_BASH.matcher(input.path("command").asString("")).find();
    }

    static String coordinatorLine(Coordinator c) {
        if (c.first() == null) {
            return "coordinator: no transcript found";
        }
        return String.format(Locale.ROOT,
                "coordinator: %d tool calls, %d non-bookkeeping (%d%% bookkeeping; old split counting Agent dispatch as"
                        + " bookkeeping: %d non-bookkeeping, %d%% bookkeeping), %d idle gaps over 1h (%.1f h idle)",
                c.calls(), c.nonBookkeeping(), percentBookkeeping(c.calls(), c.nonBookkeeping()), c.oldNonBookkeeping(),
                percentBookkeeping(c.calls(), c.oldNonBookkeeping()), c.idleGaps(), c.idle().toMinutes() / 60.0);
    }

    private static long percentBookkeeping(int calls, int nonBookkeeping) {
        return calls == 0 ? 0 : Math.round(100.0 * (calls - nonBookkeeping) / calls);
    }

    /**
     * Weighted tokens per row that landed inside the coordinator's transcript period, dated by the landed ledger:
     * {@code coord-close-row} deletes a closed row from the plan, so the plan cannot be counted.
     */
    static String rates(Path ledger, Coordinator period, long weighted) {
        if (!Files.isRegularFile(ledger)) {
            return "rates: landed ledger not found (" + ledger + ")";
        }
        Instant start = period.first();
        Instant end = period.last();
        if (start == null || end == null) {
            return "rates: no coordinator transcript, period unknown";
        }
        LocalDate from = start.atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate to = end.atZone(ZoneOffset.UTC).toLocalDate();
        long landed;
        try {
            landed = landedRows(ledger, from, to);
        } catch (LandedLedger.Malformed e) {
            return "rates: landed ledger does not parse: " + e.getMessage();
        }
        if (landed == 0) {
            return "rates: no dated landed rows in " + from + ".." + to + " (weighted " + SessionUsage.tokens(weighted) + ")";
        }
        return String.format(Locale.ROOT, "rates: %d landed rows in %s..%s, %s per landed row (weighted %s)", landed, from, to,
                SessionUsage.tokens(weighted / landed), SessionUsage.tokens(weighted));
    }

    /** Entries the landed ledger counts as landed (not reopened) on a day in {@code from..to}. */
    private static long landedRows(Path ledger, LocalDate from, LocalDate to) {
        return LedgerFile.read(ledger).ledger().landed().stream()
                .filter(line -> !line.date().isBefore(from) && !line.date().isAfter(to))
                .count();
    }

    /** Weighted tokens per session of each of the last {@code count} reviews in {@code priorRows}, oldest first. */
    static List<Long> recentPerSession(List<String[]> priorRows, int count) {
        Map<String, long[]> byReview = new TreeMap<>();
        for (String[] row : priorRows) {
            addReviewRow(byReview, List.of(row));
        }
        return byReview.values().stream().skip(Math.max(0, byReview.size() - count)).map(sum -> sum[0] / Math.max(1, sum[1])).toList();
    }

    /** This review's weighted tokens per session against the mean of the last three reviews in the ledger. */
    static String comparison(List<String[]> priorRows, long weighted, int sessions) {
        List<Long> perSession = recentPerSession(priorRows, PRIOR_REVIEWS);
        if (perSession.isEmpty() || sessions == 0) {
            return "vs prior reviews: none in the ledger";
        }
        long now = weighted / sessions;
        long mean = perSession.stream().mapToLong(Long::longValue).sum() / perSession.size();
        String shown = perSession.stream().map(SessionUsage::tokens).collect(Collectors.joining(", "));
        String delta = mean == 0 ? "n/a" : String.format(Locale.ROOT, "%+d%%", Math.round(100.0 * (now - mean) / mean));
        return String.format(Locale.ROOT, "vs last %d reviews (weighted/session, oldest first): %s; this %s (%s vs mean)", perSession.size(), shown,
                SessionUsage.tokens(now), delta);
    }

    /** Accumulates {weighted, sessions} per review time; a row with a bad number is not a review. */
    private static void addReviewRow(Map<String, long[]> byReview, List<String> row) {
        if (row.size() < 5) {
            return;
        }
        try {
            long weighted = Long.parseLong(row.get(3).strip());
            long[] sum = byReview.computeIfAbsent(row.get(0), key -> new long[2]);
            sum[0] += weighted;
            sum[1]++;
        } catch (NumberFormatException ignored) {
            // a hand-edited row without a weighted figure is left out of the comparison
        }
    }

    /** The cost-threshold stop rule: a session over {@code threshold} weighted tokens is flagged; unset means no flag. */
    static String stopRule(@Nullable Long threshold, Map<String, Long> perSession) {
        if (threshold == null) {
            return "stop rule: " + THRESHOLD_KEY + " unset, no session is flagged";
        }
        List<String> over = perSession.entrySet().stream().filter(e -> e.getValue() > threshold).limit(MAX_OVER_IDS)
                .map(e -> e.getKey().substring(0, Math.min(8, e.getKey().length())) + " " + SessionUsage.tokens(e.getValue())).toList();
        String limit = "stop rule: " + SessionUsage.tokens(threshold) + " weighted/session";
        return over.isEmpty() ? limit + ", none over" : limit + ", OVER THRESHOLD: " + String.join(", ", over);
    }

    /** The configured threshold, or null when the key is unset or not a number. */
    static @Nullable Long threshold(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.strip().replace("_", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
