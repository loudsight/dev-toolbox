package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;

/**
 * What the landed ledger says about the rolling window ending {@code today} ({@code windowDays} days, or the whole
 * ledger when unset): the landed entries (last line not reopened), how many serve a stated outcome objective
 * ({@link ObjectiveRegistry#isOutcome}: kind revenue, audience, career or product), a count per served id, and how
 * many serve none, owner-utility or infra only. Pure.
 */
public record ServesMeasure(LocalDate today, OptionalInt windowDays, int total, int outcome,
        List<ObjectiveCount> objectives) {

    /** One served objective id and the landed entries in the window that name it. */
    public record ObjectiveCount(String id, int count) {
    }

    public ServesMeasure {
        objectives = List.copyOf(objectives);
    }

    @Override
    public List<ObjectiveCount> objectives() {
        return List.copyOf(objectives);
    }

    /** Measures {@code ledger} over the window ending {@code today}. */
    public static ServesMeasure of(LandedLedger ledger, ObjectiveRegistry registry, LocalDate today,
            OptionalInt windowDays) {
        List<LandedLedger.Line> inWindow = inWindow(ledger, today, windowDays);
        int outcome = (int) inWindow.stream()
                .filter(line -> line.servesIds().stream().anyMatch(registry::isOutcome))
                .count();
        return new ServesMeasure(today, windowDays, inWindow.size(), outcome, counts(inWindow));
    }

    private static List<LandedLedger.Line> inWindow(LandedLedger ledger, LocalDate today, OptionalInt windowDays) {
        return ledger.landed().stream()
                .filter(line -> !line.date().isAfter(today))
                .filter(line -> windowDays.isEmpty() || line.date().isAfter(today.minusDays(windowDays.getAsInt())))
                .toList();
    }

    /**
     * The landed entries in the window closed with {@code --serves none --reason}: counted apart from the untagged
     * ones (old lines with {@code -}), both of which are in {@link #nonOutcome()}.
     */
    public static List<LandedLedger.Line> excused(LandedLedger ledger, LocalDate today, OptionalInt windowDays) {
        return inWindow(ledger, today, windowDays).stream().filter(LandedLedger.Line::excused).toList();
    }

    private static List<ObjectiveCount> counts(List<LandedLedger.Line> lines) {
        Map<String, Integer> counts = new HashMap<>();
        lines.forEach(line -> line.servesIds().forEach(id -> counts.merge(id, 1, Integer::sum)));
        return counts.entrySet().stream()
                .map(entry -> new ObjectiveCount(entry.getKey(), entry.getValue()))
                .sorted(Comparator.comparingInt(ObjectiveCount::count).reversed().thenComparing(ObjectiveCount::id))
                .toList();
    }

    /** The landed entries in the window serving no outcome objective (none, owner-utility or infra only). */
    public int nonOutcome() {
        return total - outcome;
    }

    /** The share serving an outcome objective, 0 to 100; 0 when nothing landed. */
    public double percent() {
        return total == 0 ? 0 : 100.0 * outcome / total;
    }

    /** {@code value} as a percentage without a trailing {@code .0}: 50, 33.3. */
    public static String percentText(double value) {
        long tenths = Math.round(value * 10);
        return tenths % 10 == 0 ? String.valueOf(tenths / 10)
                : String.format(Locale.ROOT, "%d.%d", tenths / 10, tenths % 10);
    }
}
