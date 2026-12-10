package com.loudsight.syn.core.coord;

import com.loudsight.syn.core.coord.DispatchOrder.Note;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Step one of {@link DispatchOrder}: sorts the task table into ready rows that can be ranked, rows in flight (the
 * context for caps and module conflicts), and ready rows that cannot be ranked: blocked on the owner, tags that do
 * not resolve ({@link DispatchTags}), or a dependency not landed. Pure.
 */
final class DispatchIntake {

    private static final Set<String> IN_FLIGHT = Set.of("running", "done-unlanded", "broken");
    private static final String READY = "ready";
    private static final String LANDED = "landed";

    /** A ready row whose tags all resolve; {@code order} is its 0-based position in the table. */
    record Candidate(String id, int order, EntryClass entryClass, List<String> serves, List<String> modules) {

        Candidate {
            serves = List.copyOf(serves);
            modules = List.copyOf(modules);
        }

        @Override
        public List<String> serves() {
            return List.copyOf(serves);
        }

        @Override
        public List<String> modules() {
            return List.copyOf(modules);
        }

        EntryClass.Kind kind() {
            return entryClass.kind();
        }
    }

    /** A row in flight (running, done-unlanded or broken); {@code kind} is null when its class does not parse. */
    record InFlight(String id, String status, EntryClass.@Nullable Kind kind, List<String> modules) {

        InFlight {
            modules = List.copyOf(modules);
        }

        @Override
        public List<String> modules() {
            return List.copyOf(modules);
        }

        boolean running() {
            return "running".equals(status);
        }
    }

    private final List<Candidate> ready = new ArrayList<>();
    private final List<InFlight> inFlight = new ArrayList<>();
    private final List<Note> waiting = new ArrayList<>();
    private final List<Note> owner = new ArrayList<>();
    private final List<Note> unranked = new ArrayList<>();

    private DispatchIntake() {
    }

    /** Reads every row of the plan's task table, if it has one. */
    static DispatchIntake read(CoordPlan plan, ObjectiveRegistry registry, Set<String> ledgerLanded) {
        DispatchIntake intake = new DispatchIntake();
        plan.table().ifPresent(table -> intake.readRows(table, registry, ledgerLanded));
        return intake;
    }

    private void readRows(CoordPlan.Table table, ObjectiveRegistry registry, Set<String> ledgerLanded) {
        List<CoordPlan.Row> rows = table.rows();
        for (int i = 0; i < rows.size(); i++) {
            add(table, EntryRow.of(table, rows.get(i)), i, registry, ledgerLanded);
        }
    }

    private void add(CoordPlan.Table table, EntryRow row, int order, ObjectiveRegistry registry,
            Set<String> ledgerLanded) {
        if (IN_FLIGHT.contains(row.status())) {
            EntryClass.Kind kind = EntryClass.parse(row.entryClass()).map(EntryClass::kind).orElse(null);
            inFlight.add(new InFlight(row.id(), row.status(), kind, ModuleConflicts.parse(row.modules())));
            return;
        }
        EntryView.BlockedBy blockedBy = EntryView.blockedBy(row.blockedBy(), table, ledgerLanded);
        String action = blockedBy.owner();
        if (action != null && (READY.equals(row.status()) || "blocked".equals(row.status()))) {
            owner.add(new Note(row.id(), action));
        } else if (READY.equals(row.status())) {
            classify(row, order, blockedBy, registry);
        }
    }

    private void classify(EntryRow row, int order, EntryView.BlockedBy blockedBy, ObjectiveRegistry registry) {
        Optional<String> problem = DispatchTags.problem(row, registry);
        if (problem.isPresent()) {
            unranked.add(new Note(row.id(), problem.get()));
            return;
        }
        Optional<String> dependency = dependency(blockedBy);
        if (dependency.isPresent()) {
            waiting.add(new Note(row.id(), dependency.get()));
            return;
        }
        ready.add(new Candidate(row.id(), order, EntryClass.parse(row.entryClass()).orElseThrow(),
                DispatchTags.ids(row.serves()), ModuleConflicts.parse(row.modules())));
    }

    /** Blocking rows whose status is not landed (unknown ids included), then an {@code until:} trigger. */
    private static Optional<String> dependency(EntryView.BlockedBy blockedBy) {
        List<String> open = blockedBy.rows().stream()
                .filter(dependency -> !LANDED.equals(dependency.status()))
                .map(dependency -> dependency.id() + " (" + (dependency.known() ? dependency.status() : "unknown row id") + ")")
                .toList();
        if (!open.isEmpty()) {
            return Optional.of("dependency not landed: " + String.join(", ", open));
        }
        String until = blockedBy.until();
        return until == null ? Optional.empty() : Optional.of("until: " + until);
    }

    List<Candidate> ready() {
        return List.copyOf(ready);
    }

    List<InFlight> inFlight() {
        return List.copyOf(inFlight);
    }

    List<Note> waiting() {
        return List.copyOf(waiting);
    }

    List<Note> owner() {
        return List.copyOf(owner);
    }

    List<Note> unranked() {
        return List.copyOf(unranked);
    }
}
