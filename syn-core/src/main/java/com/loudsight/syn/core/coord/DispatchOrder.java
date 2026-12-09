package com.loudsight.syn.core.coord;

import com.loudsight.syn.core.coord.DispatchIntake.Candidate;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The dispatch order for one coordinator round ({@code coord-next}): the ready rows ranked by lane, in this order:
 * expedite (within {@code coord.expedite.cap} in flight); fixed-date rows at or past their latest start, earliest
 * first; enabler rows ({@link EnablerOrder}); ops rows within {@code coord.lane.ops.share} of the width; then
 * owner-utility and tooling rows within their caps, never ahead of a ready enabler row; cut at
 * {@code coord.dispatch.max}. Every other ready row is listed with its cause: waiting, blocked on the owner, or
 * unranked. When a setting a ready row's lane (or the width) needs is unset, those lanes are refused: nothing from
 * them is ranked and {@link Result#missingKeys()} names the keys. Below the progress floor ({@link FloorStatus}),
 * owner-utility and tooling rows serving an outcome objective are offered before those serving none, and every
 * ranked reason says how the floor placed it. Recommends only. Pure.
 */
public final class DispatchOrder {

    private static final String FLOOR_BELOW = "; floor below: ";

    /** A row and why it is listed: the cause it waits, the owner's action, or why it cannot be ranked. */
    public record Note(String id, String text) {
    }

    /** One ranked row; {@code entryClass} is its class token. */
    public record Ranked(int rank, String id, String entryClass, List<String> serves, List<String> modules,
            String reason) {

        public Ranked {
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
    }

    /** The whole recommendation; {@code missingKeys} is empty unless lanes were refused. */
    public record Result(LocalDate today, CoordSettings settings, List<Ranked> dispatch, List<Note> waiting,
            List<Note> owner, List<Note> unranked, List<String> missingKeys, FloorStatus floor) {

        public Result {
            dispatch = List.copyOf(dispatch);
            waiting = List.copyOf(waiting);
            owner = List.copyOf(owner);
            unranked = List.copyOf(unranked);
            missingKeys = List.copyOf(missingKeys);
        }

        @Override
        public List<Ranked> dispatch() {
            return List.copyOf(dispatch);
        }

        @Override
        public List<Note> waiting() {
            return List.copyOf(waiting);
        }

        @Override
        public List<Note> owner() {
            return List.copyOf(owner);
        }

        @Override
        public List<Note> unranked() {
            return List.copyOf(unranked);
        }

        @Override
        public List<String> missingKeys() {
            return List.copyOf(missingKeys);
        }

        public boolean refused() {
            return !missingKeys.isEmpty();
        }
    }

    private DispatchOrder() {
    }

    /** Ranks the ready rows of {@code plan} as of {@code today}. */
    public static Result of(CoordPlan plan, LocalDate today, ObjectiveRegistry registry, CoordSettings settings,
            FloorStatus floor) {
        return of(plan, today, registry, settings, floor, Set.of());
    }

    /** As above; a dependency absent from the plan but in {@code ledgerLanded} counts as landed. */
    public static Result of(CoordPlan plan, LocalDate today, ObjectiveRegistry registry, CoordSettings settings,
            FloorStatus floor, Set<String> ledgerLanded) {
        DispatchIntake intake = DispatchIntake.read(plan, registry, ledgerLanded);
        Set<String> missing = new TreeSet<>();
        DispatchLanes lanes = new DispatchLanes(today, settings.dispatchMax().orElse(0), intake.inFlight());
        List<Candidate> rankable = new ArrayList<>();
        for (Candidate row : intake.ready()) {
            Optional<String> key = missingKey(row.kind(), settings);
            key.ifPresent(missing::add);
            key.ifPresentOrElse(k -> lanes.refuse(row, k), () -> rankable.add(row));
        }
        rank(lanes, rankable, registry, settings, floor.below());
        List<Note> waiting = new ArrayList<>(intake.waiting());
        waiting.addAll(lanes.waiting());
        return new Result(today, settings, ranked(lanes.placed(), registry, floor.below()), waiting, intake.owner(),
                intake.unranked(), List.copyOf(missing), floor);
    }

    /** The unset setting that stops a ready row of {@code kind} being ranked: the width first, then its lane's. */
    private static Optional<String> missingKey(EntryClass.Kind kind, CoordSettings settings) {
        if (settings.dispatchMax().isEmpty()) {
            return Optional.of(CoordSettings.DISPATCH_MAX);
        }
        return switch (kind) {
            case FIXED_DATE -> unset(settings.fixedDateBufferDays().isEmpty(), CoordSettings.FIXED_DATE_BUFFER_DAYS);
            case OPS -> unset(settings.opsShare().isEmpty(), CoordSettings.OPS_SHARE);
            case OWNER_UTILITY -> unset(settings.ownerUtilityCap().isEmpty(), CoordSettings.OWNER_UTILITY_CAP);
            case TOOLING -> unset(settings.toolingCap().isEmpty(), CoordSettings.TOOLING_CAP);
            case ENABLER, EXPEDITE -> Optional.empty();
        };
    }

    private static Optional<String> unset(boolean missing, String key) {
        return missing ? Optional.of(key) : Optional.empty();
    }

    /** Offers the rankable rows lane by lane; every lane's settings are set (see {@link #missingKey}). */
    private static void rank(DispatchLanes lanes, List<Candidate> rows, ObjectiveRegistry registry,
            CoordSettings settings, boolean belowFloor) {
        lanes.expedite(ofKind(rows, EntryClass.Kind.EXPEDITE), settings.expediteCap());
        settings.fixedDateBufferDays().ifPresent(buffer -> lanes.fixedDate(ofKind(rows, EntryClass.Kind.FIXED_DATE), buffer));
        lanes.enabler(ofKind(rows, EntryClass.Kind.ENABLER), EnablerOrder.comparator(registry));
        settings.opsShare().ifPresent(share -> lanes.ops(ofKind(rows, EntryClass.Kind.OPS), share));
        Comparator<Candidate> order = Comparator.comparing((Candidate row) -> belowFloor && !servesOutcome(row, registry));
        rows.stream().filter(row -> isCapped(row.kind())).sorted(order).forEach(row -> capped(lanes, row, settings));
    }

    private static boolean servesOutcome(Candidate row, ObjectiveRegistry registry) {
        return row.serves().stream().anyMatch(registry::isOutcome);
    }

    /** Below the floor: how the floor placed {@code row}. */
    private static String floorNote(Candidate row, ObjectiveRegistry registry) {
        if (servesOutcome(row, registry)) {
            return FLOOR_BELOW + "outcome entries first";
        }
        return isCapped(row.kind()) ? FLOOR_BELOW + "after outcome entries"
                : FLOOR_BELOW + row.kind().token() + " keeps its lane";
    }

    private static boolean isCapped(EntryClass.Kind kind) {
        return kind == EntryClass.Kind.OWNER_UTILITY || kind == EntryClass.Kind.TOOLING;
    }

    private static void capped(DispatchLanes lanes, Candidate row, CoordSettings settings) {
        if (row.kind() == EntryClass.Kind.OWNER_UTILITY) {
            lanes.capped(row, settings.ownerUtilityCap().orElseThrow(), CoordSettings.OWNER_UTILITY_CAP);
        } else {
            lanes.capped(row, settings.toolingCap().orElseThrow(), CoordSettings.TOOLING_CAP);
        }
    }

    private static List<Candidate> ofKind(List<Candidate> rows, EntryClass.Kind kind) {
        return rows.stream().filter(row -> row.kind() == kind).toList();
    }

    private static List<Ranked> ranked(List<DispatchLanes.Placed> placed, ObjectiveRegistry registry,
            boolean belowFloor) {
        List<Ranked> ranked = new ArrayList<>();
        for (DispatchLanes.Placed slot : placed) {
            Candidate row = slot.candidate();
            String reason = belowFloor ? slot.reason() + floorNote(row, registry) : slot.reason();
            ranked.add(new Ranked(ranked.size() + 1, row.id(), row.kind().token(), row.serves(), row.modules(),
                    reason));
        }
        return ranked;
    }
}
