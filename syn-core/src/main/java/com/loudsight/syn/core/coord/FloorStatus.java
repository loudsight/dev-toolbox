package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The progress floor: at least {@code coord.floor.percent} of the entries landed within the rolling
 * {@code coord.floor.window-days} (per the landed ledger, {@link LedgerFile}) serve a stated outcome objective.
 * Below it, {@code coord-next} ranks outcome-serving entries ahead of owner-utility and tooling rows that serve none
 * ({@link DispatchOrder}). Not measured, naming the cause, when a setting is unset, the ledger is missing or
 * unreadable, or nothing landed in the window; then no ordering changes.
 */
public sealed interface FloorStatus {

    /** A stable word for {@code --json}: {@code at-or-above}, {@code below} or {@code not-measured}. */
    String status();

    /** The one line {@code coord-next} prints last. */
    String text();

    /** Whether the floor was measured and missed. */
    default boolean below() {
        return "below".equals(status());
    }

    /** The floor was not measured, for {@code cause}. */
    record NotMeasured(String cause) implements FloorStatus {

        @Override
        public String status() {
            return "not-measured";
        }

        @Override
        public String text() {
            return "floor: not measured (" + cause + ")";
        }
    }

    /** The floor was measured: {@code measure} against {@code floorPercent}. */
    record Measured(ServesMeasure measure, double floorPercent) implements FloorStatus {

        @Override
        public String status() {
            return measure.percent() < floorPercent ? "below" : "at-or-above";
        }

        @Override
        public String text() {
            return "floor: " + ServesMeasure.percentText(measure.percent()) + "% of " + measure.total() + " landed in "
                    + measure.windowDays().orElse(0) + " days serve outcome objectives (floor "
                    + ServesMeasure.percentText(floorPercent) + "%): " + status();
        }
    }

    /** The floor for {@code coord-next}: the settings' window and percent over {@code ledger} as of {@code today}. */
    static FloorStatus of(CoordSettings settings, LedgerFile ledger, ObjectiveRegistry registry, LocalDate today) {
        Optional<String> unset = unsetCause(settings, settings.floorWindowDays());
        if (unset.isPresent()) {
            return new NotMeasured(unset.get());
        }
        if (!ledger.exists()) {
            return new NotMeasured("no ledger at " + ledger.path());
        }
        ServesMeasure measure = ServesMeasure.of(ledger.ledger(), registry, today, settings.floorWindowDays());
        return judge(measure, settings.floorPercent().orElseThrow());
    }

    /** {@code measure} against {@code floorPercent}; not measured when nothing landed in the window. */
    static FloorStatus judge(ServesMeasure measure, double floorPercent) {
        if (measure.total() == 0) {
            return new NotMeasured("no entries landed in the last " + measure.windowDays().orElse(0) + " days");
        }
        return new Measured(measure, floorPercent);
    }

    /** The unset floor keys ({@code window} is the window in force), as {@code KEY and KEY unset}; empty when set. */
    static Optional<String> unsetCause(CoordSettings settings, OptionalInt window) {
        List<String> keys = new ArrayList<>();
        if (settings.floorPercent().isEmpty()) {
            keys.add(CoordSettings.FLOOR_PERCENT);
        }
        if (window.isEmpty()) {
            keys.add(CoordSettings.FLOOR_WINDOW_DAYS);
        }
        return keys.isEmpty() ? Optional.empty() : Optional.of(String.join(" and ", keys) + " unset");
    }
}
