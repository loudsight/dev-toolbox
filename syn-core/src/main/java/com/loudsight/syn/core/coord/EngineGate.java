package com.loudsight.syn.core.coord;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Holds engine rows out of a dispatch order under {@link EngineLimit}. A held row is re-ranked as not ready, so the
 * slot, lane cap or module it would have taken goes to the next row; it is then listed under waiting with its cause.
 * Every class is held alike. Pure.
 */
public final class EngineGate {

    /** Not a status of the plan: written only into the copy that is re-ranked. */
    private static final String HELD = "held";

    private final EngineLimit limit;
    private final Optional<EngineLimit.Share> share;
    private final ObjectiveRegistry registry;

    public EngineGate(EngineLimit limit, Optional<EngineLimit.Share> share, ObjectiveRegistry registry) {
        this.limit = limit;
        this.share = share;
        this.registry = registry;
    }

    /** {@code rank} applied to {@code plan}, with no engine row ranked that the limit does not allow. */
    public DispatchOrder.Result apply(CoordPlan plan, Function<CoordPlan, DispatchOrder.Result> rank) {
        List<String> inFlight = engineInFlight(plan);
        List<DispatchOrder.Note> held = new ArrayList<>();
        CoordPlan current = plan;
        DispatchOrder.Result result = rank.apply(current);
        Optional<DispatchOrder.Note> victim = firstDisallowed(result, inFlight);
        while (victim.isPresent()) {
            held.add(victim.get());
            current = hold(current, victim.get().id());
            result = rank.apply(current);
            victim = firstDisallowed(result, inFlight);
        }
        return withHeld(result, held);
    }

    private List<String> engineInFlight(CoordPlan plan) {
        return plan.table().map(table -> table.rows().stream()
                .map(row -> EntryRow.of(table, row))
                .filter(row -> RowStatus.inFlight(row.status())
                        && EngineLimit.isEngine(row.serves(), registry))
                .map(EntryRow::id)
                .toList()).orElse(List.of());
    }

    /** The first ranked engine row the limit refuses, with the cause. */
    private Optional<DispatchOrder.Note> firstDisallowed(DispatchOrder.Result result, List<String> inFlight) {
        List<String> taken = new ArrayList<>(inFlight);
        for (DispatchOrder.Ranked row : result.dispatch()) {
            if (EngineLimit.isEngine(row.serves(), registry)) {
                Optional<String> cause = capCause(taken).or(this::shareCause);
                if (cause.isPresent()) {
                    return Optional.of(new DispatchOrder.Note(row.id(), cause.get()));
                }
                taken.add(row.id());
            }
        }
        return Optional.empty();
    }

    private Optional<String> capCause(List<String> taken) {
        return limit.cap().isPresent() && taken.size() >= limit.cap().getAsInt()
                ? Optional.of("engine cap reached: " + String.join(", ", taken) + " in flight or ranked ("
                        + EngineLimit.CAP + "=" + limit.cap().getAsInt() + ")")
                : Optional.empty();
    }

    private Optional<String> shareCause() {
        if (limit.percent().isEmpty()) {
            return Optional.empty();
        }
        double percent = limit.percent().getAsDouble();
        return share.filter(measured -> measured.oneMoreExceeds(percent))
                .map(measured -> "engine share limit: " + measured.text() + ", one more would exceed "
                        + EngineLimit.PERCENT + "=" + percent);
    }

    /** {@code plan} with the row {@code id} marked {@code held}, a status the ranking ignores. */
    private static CoordPlan hold(CoordPlan plan, String id) {
        CoordPlan.Table table = plan.table().orElseThrow();
        List<String> lines = new ArrayList<>(plan.lines());
        for (CoordPlan.Row row : table.rows()) {
            if (id.equals(EntryRow.of(table, row).id())) {
                List<String> cells = new ArrayList<>(row.cells());
                cells.set(table.column("status"), HELD);
                lines.set(row.line() - 1, "| " + String.join(" | ", cells) + " |");
            }
        }
        return CoordPlan.parse(String.join("\n", lines));
    }

    private static DispatchOrder.Result withHeld(DispatchOrder.Result result, List<DispatchOrder.Note> held) {
        List<DispatchOrder.Note> waiting = new ArrayList<>(result.waiting());
        waiting.addAll(held);
        return new DispatchOrder.Result(result.today(), result.settings(), result.dispatch(), waiting, result.owner(),
                result.unranked(), result.missingKeys(), result.floor());
    }
}
