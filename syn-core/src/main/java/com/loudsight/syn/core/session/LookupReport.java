package com.loudsight.syn.core.session;

import com.loudsight.syn.core.session.LookupTally.Category;
import com.loudsight.syn.core.session.LookupTally.Count;
import com.loudsight.syn.core.session.LookupTally.Shaped;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What {@code session-mine-workflows --searches} prints: the lookup totals of main sessions and workers, then the
 * recurring raw search and shell read shapes ranked by the text they put in context, each with the syn command that
 * should replace it. It holds names of shapes and numbers only, and at most {@value #MAX_ROWS} shapes.
 */
public record LookupReport(String since, int projectDirectories, int sessions, int mainTranscripts, int workerTranscripts, int duplicates,
        long mainRawSearches, long workerRawSearches, List<CategoryRow> categories, int mainLookupPercent, int workerLookupPercent,
        List<SynRow> synLookups, List<ShapeRow> shapes, int shapesLeftOut, long callsLeftOut, long kbLeftOut) {

    public LookupReport {
        categories = List.copyOf(categories);
        synLookups = List.copyOf(synLookups);
        shapes = List.copyOf(shapes);
    }

    static final int MAX_ROWS = 20;
    private static final int KB = 1024;
    private static final String NOTE = """
            A call with several shapes counts in each and its result is split between its commands. untried: calls with no
            earlier run of a syn lookup answering the shape in that transcript (codemap-find and codemap-show-module count
            for each other). Shapes come from paths and pattern form; no suggested command was replayed on the query.""";

    record CategoryRow(String category, long mainCalls, long workerCalls, long mainKb, long workerKb) {
    }

    record SynRow(String command, long mainCalls, long workerCalls) {
    }

    /**
     * One shape. {@code untried} counts its calls made with no earlier run, in the same transcript, of a syn lookup that
     * answers it; it is -1 when no command should replace the shape.
     */
    record ShapeRow(String shape, String use, long mainCalls, long workerCalls, int transcripts, int sessions, long kb, long untried) {
    }

    /**
     * The directories under {@code projects} whose name starts with {@code name}, as the real directories they point to,
     * each once: a checkout opened through a link has a project directory that is itself a link.
     */
    public static List<Path> projectDirectories(Path projects, String name) throws IOException {
        if (!Files.isDirectory(projects)) {
            return List.of();
        }
        Set<Path> found = new LinkedHashSet<>();
        try (Stream<Path> listed = Files.list(projects)) {
            for (Path directory : listed.filter(path -> String.valueOf(path.getFileName()).startsWith(name)).sorted().toList()) {
                if (Files.isDirectory(directory)) {
                    found.add(directory.toRealPath());
                }
            }
        }
        return List.copyOf(found);
    }

    /** The report of {@code tally}, listing the shapes seen in {@code minSessions} sessions or more. */
    public static LookupReport of(LookupTally tally, LocalDate since, int projectDirectories, int minSessions) {
        List<CategoryRow> categories = new ArrayList<>();
        for (Category category : Category.values()) {
            if (category != Category.OTHER) {
                categories.add(row(category.label(), tally.category(category)));
            }
        }
        Count all = sum(tally, Arrays.asList(Category.values()));
        categories.add(row("all tool calls", all));
        Count lookups = sum(tally, Arrays.stream(Category.values()).filter(Category::lookup).toList());
        Count raw = sum(tally, List.of(Category.GREP_TOOL, Category.SHELL));
        List<Map.Entry<SearchShape, Shaped>> ranked = tally.shapes.entrySet().stream()
                .sorted(Comparator.comparingDouble((Map.Entry<SearchShape, Shaped> entry) -> entry.getValue().count.allChars())
                        .thenComparingLong(entry -> entry.getValue().count.allCalls()).reversed()
                        .thenComparing(Map.Entry::getKey))
                .toList();
        List<ShapeRow> shapes = new ArrayList<>();
        int leftOut = 0;
        long callsLeftOut = 0;
        double charsLeftOut = 0;
        for (Map.Entry<SearchShape, Shaped> entry : ranked) {
            Shaped shaped = entry.getValue();
            if (shaped.sessions.size() >= minSessions && shapes.size() < MAX_ROWS) {
                shapes.add(row(entry.getKey(), shaped));
            } else {
                leftOut++;
                callsLeftOut += shaped.count.allCalls();
                charsLeftOut += shaped.count.allChars();
            }
        }
        List<SynRow> synLookups = tally.synLookups.entrySet().stream().map(entry -> new SynRow(entry.getKey(),
                entry.getValue().calls[LookupTally.MAIN], entry.getValue().calls[LookupTally.WORKER])).toList();
        return new LookupReport(since.toString(), projectDirectories, tally.sessions.size(), tally.transcripts[LookupTally.MAIN],
                tally.transcripts[LookupTally.WORKER], tally.duplicates, raw.calls[LookupTally.MAIN], raw.calls[LookupTally.WORKER],
                categories, percent(lookups, all, LookupTally.MAIN), percent(lookups, all, LookupTally.WORKER), synLookups, shapes,
                leftOut, callsLeftOut, kilobytes(charsLeftOut));
    }

    private static Count sum(LookupTally tally, List<Category> categories) {
        Count sum = new Count();
        for (Category category : categories) {
            Count count = tally.category(category);
            for (int role = 0; role < sum.calls.length; role++) {
                sum.calls[role] += count.calls[role];
                sum.chars[role] += count.chars[role];
            }
        }
        return sum;
    }

    private static CategoryRow row(String label, Count count) {
        return new CategoryRow(label, count.calls[LookupTally.MAIN], count.calls[LookupTally.WORKER],
                kilobytes(count.chars[LookupTally.MAIN]), kilobytes(count.chars[LookupTally.WORKER]));
    }

    private static ShapeRow row(SearchShape shape, Shaped shaped) {
        return new ShapeRow(shape.label(), shape.replacement(), shaped.count.calls[LookupTally.MAIN],
                shaped.count.calls[LookupTally.WORKER], shaped.transcripts.size(), shaped.sessions.size(),
                kilobytes(shaped.count.allChars()), shape.answeredBy().isEmpty() ? -1 : shaped.untried);
    }

    private static long kilobytes(double chars) {
        return Math.round(chars / KB);
    }

    private static int percent(Count part, Count whole, int role) {
        return whole.chars[role] == 0 ? 0 : (int) Math.round(100 * part.chars[role] / whole.chars[role]);
    }

    public String human(int minSessions) {
        StringBuilder text = new StringBuilder(String.format(Locale.ROOT,
                "Lookups since %s (UTC): %d sessions; transcripts: %d main, %d worker; %d project directories; "
                        + "%d repeated tool use ids skipped%nRaw searches (shell search + Grep/Glob tool): main %d, worker %d%n%n"
                        + "%-32s %7s %7s %9s %9s%n",
                since, sessions, mainTranscripts, workerTranscripts, projectDirectories, duplicates, mainRawSearches,
                workerRawSearches, "calls by kind", "main", "worker", "main KB", "worker KB"));
        for (CategoryRow row : categories) {
            text.append(String.format(Locale.ROOT, "%-32s %7d %7d %9d %9d%n", row.category(), row.mainCalls(), row.workerCalls(),
                    row.mainKb(), row.workerKb()));
        }
        text.append(String.format(Locale.ROOT, "lookups' share of result text: main %d%%, worker %d%%%nsyn lookups run (main/worker): %s%n",
                mainLookupPercent, workerLookupPercent,
                synLookups.isEmpty() ? "none" : synLookups.stream()
                        .map(row -> row.command() + " " + row.mainCalls() + "/" + row.workerCalls()).collect(Collectors.joining(", "))));
        text.append(String.format(Locale.ROOT, "%nRaw search and shell read shapes in %d+ sessions, by result KB:%n"
                + "%7s %7s %6s %5s %7s %7s  %s%n", minSessions, "main", "worker", "trans", "sess", "KB", "untried", "shape -> use"));
        for (ShapeRow row : shapes) {
            text.append(String.format(Locale.ROOT, "%7d %7d %6d %5d %7d %7s  %s -> %s%n", row.mainCalls(), row.workerCalls(),
                    row.transcripts(), row.sessions(), row.kb(), row.untried() < 0 ? "-" : String.valueOf(row.untried()), row.shape(),
                    row.use()));
        }
        if (shapesLeftOut > 0) {
            text.append(String.format(Locale.ROOT, "not listed: %d shapes, %d calls, %d KB%n", shapesLeftOut, callsLeftOut, kbLeftOut));
        }
        return text.append(NOTE).toString();
    }
}
