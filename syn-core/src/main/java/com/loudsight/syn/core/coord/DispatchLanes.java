package com.loudsight.syn.core.coord;

import com.loudsight.syn.core.coord.DispatchIntake.Candidate;
import com.loudsight.syn.core.coord.DispatchIntake.InFlight;
import com.loudsight.syn.core.coord.DispatchOrder.Note;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Step two of {@link DispatchOrder}: the rankable rows are offered lane by lane, in rank order, to one slate. A row
 * takes the next rank unless it shares a module with a running row or a row already placed, its lane's cap or share
 * is reached, or the slate holds {@code coord.dispatch.max} rows; then it waits with that cause. Pure.
 */
final class DispatchLanes {

    /** A row given a rank, with the one-line reason it was. */
    record Placed(Candidate candidate, String reason) {
    }

    private final LocalDate today;
    private final int width;
    private final List<InFlight> inFlight;
    private final List<Placed> placed = new ArrayList<>();
    private final List<Note> waiting = new ArrayList<>();

    DispatchLanes(LocalDate today, int width, List<InFlight> inFlight) {
        this.today = today;
        this.width = width;
        this.inFlight = List.copyOf(inFlight);
    }

    List<Placed> placed() {
        return List.copyOf(placed);
    }

    List<Note> waiting() {
        return List.copyOf(waiting);
    }

    /** A row whose lane needs a setting that is unset: never ranked. */
    void refuse(Candidate row, String key) {
        waiting.add(new Note(row.id(), "refused: " + key + " not set"));
    }

    /** Expedite rows, at most {@code cap} in flight (running, done-unlanded and broken count). */
    void expedite(List<Candidate> rows, int cap) {
        String key = CoordSettings.EXPEDITE_CAP + "=" + cap;
        rows.forEach(row -> offer(row,
                () -> capReached(EntryClass.Kind.EXPEDITE, inFlightCount(EntryClass.Kind.EXPEDITE), cap, key),
                "expedite (" + key + ")"));
    }

    /** Fixed-date rows at or past their latest start, earliest start first; the rest wait for their start. */
    void fixedDate(List<Candidate> rows, int bufferDays) {
        rows.stream()
                .sorted(Comparator.comparing((Candidate row) -> start(row, bufferDays)).thenComparingInt(Candidate::order))
                .forEach(row -> fixedDate(row, start(row, bufferDays)));
    }

    private void fixedDate(Candidate row, LocalDate start) {
        if (today.isBefore(start)) {
            waiting.add(new Note(row.id(), "fixed-date not started (start " + start + ")"));
        } else {
            offer(row, Optional::empty, fixedDateReason(row.entryClass(), start));
        }
    }

    private static LocalDate start(Candidate row, int bufferDays) {
        return row.entryClass().latestStart(bufferDays).orElseThrow();
    }

    private String fixedDateReason(EntryClass entryClass, LocalDate start) {
        LocalDate due = Objects.requireNonNull(entryClass.due());
        String reason = "fixed-date due " + due + " est " + entryClass.estimateDays() + "d, start by " + start;
        return today.isAfter(due.minusDays(entryClass.estimateDays())) ? "LATE: " + reason + ", past due less estimate"
                : reason;
    }

    /** Enabler rows in {@code order} (roadmap step, then objective, then table order). */
    void enabler(List<Candidate> rows, Comparator<Candidate> order) {
        rows.stream().sorted(order)
                .forEach(row -> offer(row, Optional::empty, "enabler, serves " + String.join(", ", row.serves())));
    }

    /** Ops rows within {@code share} of the width: floor(share x width) slots, at least 1 when share is above 0. */
    void ops(List<Candidate> rows, double share) {
        int slots = share > 0 ? Math.max(1, (int) Math.floor(share * width)) : 0;
        String limit = "share reached: " + slots + " ops slot(s) of " + width + " (" + CoordSettings.OPS_SHARE + "="
                + share + ")";
        rows.forEach(row -> offer(row,
                () -> placedCount(EntryClass.Kind.OPS) >= slots ? Optional.of(limit) : Optional.empty(),
                "ops lane, " + slots + " slot(s) of " + width));
    }

    /** An owner-utility or tooling row, within its lane's {@code cap} (running rows of the lane count). */
    void capped(Candidate row, int cap, String key) {
        String setting = key + "=" + cap;
        offer(row, () -> capReached(row.kind(), runningCount(row.kind()), cap, setting),
                row.kind().token() + " lane (" + setting + ")");
    }

    private void offer(Candidate row, Supplier<Optional<String>> limit, String reason) {
        Optional<String> held = conflict(row).or(limit).or(this::widthReached);
        if (held.isPresent()) {
            waiting.add(new Note(row.id(), held.get()));
        } else {
            placed.add(new Placed(row, reason));
        }
    }

    private Optional<String> conflict(Candidate row) {
        return inFlight.stream().filter(InFlight::running)
                .flatMap(other -> ModuleConflicts.shared(row.modules(), other.modules())
                        .map(module -> "shares module " + module + " with running " + other.id()).stream())
                .findFirst()
                .or(() -> conflictWithPlaced(row));
    }

    private Optional<String> conflictWithPlaced(Candidate row) {
        for (int i = 0; i < placed.size(); i++) {
            Candidate other = placed.get(i).candidate();
            Optional<String> module = ModuleConflicts.shared(row.modules(), other.modules());
            if (module.isPresent()) {
                return Optional.of("shares module " + module.get() + " with " + other.id() + " (rank " + (i + 1) + ")");
            }
        }
        return Optional.empty();
    }

    private Optional<String> widthReached() {
        return placed.size() >= width
                ? Optional.of("dispatch width reached (" + CoordSettings.DISPATCH_MAX + "=" + width + ")")
                : Optional.empty();
    }

    private Optional<String> capReached(EntryClass.Kind kind, int already, int cap, String setting) {
        int count = already + placedCount(kind);
        return count >= cap
                ? Optional.of("cap reached: " + count + " " + kind.token() + " in flight (" + setting + ")")
                : Optional.empty();
    }

    private int placedCount(EntryClass.Kind kind) {
        return (int) placed.stream().filter(p -> p.candidate().kind() == kind).count();
    }

    private int inFlightCount(EntryClass.Kind kind) {
        return (int) inFlight.stream().filter(row -> row.kind() == kind).count();
    }

    private int runningCount(EntryClass.Kind kind) {
        return (int) inFlight.stream().filter(InFlight::running).filter(row -> row.kind() == kind).count();
    }
}
