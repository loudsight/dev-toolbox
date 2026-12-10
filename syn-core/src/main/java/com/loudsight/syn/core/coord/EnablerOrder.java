package com.loudsight.syn.core.coord;

import com.loudsight.syn.core.coord.DispatchIntake.Candidate;
import java.util.Comparator;
import java.util.Optional;

/**
 * The order of enabler rows: first by the earliest roadmap step they serve (declaration order, i.e. its line in the
 * roadmap), rows serving no step after those that do; then by the earliest objective they serve (a step counts as
 * its parent), in declaration order in the objectives document; then by table order. Pure.
 */
final class EnablerOrder {

    private static final String STEP = "step-";

    private EnablerOrder() {
    }

    static Comparator<Candidate> comparator(ObjectiveRegistry registry) {
        return Comparator.comparingInt((Candidate row) -> stepLine(row, registry))
                .thenComparingInt(row -> objectiveLine(row, registry))
                .thenComparingInt(Candidate::order);
    }

    private static int stepLine(Candidate row, ObjectiveRegistry registry) {
        return row.serves().stream().filter(id -> id.startsWith(STEP))
                .map(registry::get).flatMap(Optional::stream)
                .mapToInt(ObjectiveRegistry.Objective::line).min().orElse(Integer.MAX_VALUE);
    }

    private static int objectiveLine(Candidate row, ObjectiveRegistry registry) {
        return row.serves().stream()
                .map(registry::get).flatMap(Optional::stream)
                .map(objective -> objectiveOf(objective, registry)).flatMap(Optional::stream)
                .mapToInt(ObjectiveRegistry.Objective::line).min().orElse(Integer.MAX_VALUE);
    }

    /** {@code objective} itself, or for a step its parent objective. */
    private static Optional<ObjectiveRegistry.Objective> objectiveOf(ObjectiveRegistry.Objective objective,
            ObjectiveRegistry registry) {
        if (!objective.id().startsWith(STEP)) {
            return Optional.of(objective);
        }
        String parent = objective.parent();
        return parent == null ? Optional.empty() : registry.get(parent);
    }
}
