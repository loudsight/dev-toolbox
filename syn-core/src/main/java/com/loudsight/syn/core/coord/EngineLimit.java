package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Function;

/**
 * The limit on engine work: at most {@code coord.engine.percent} of the
 * entries landed over {@code coord.engine.window-days} serve {@value #OBJECTIVE}, and at most
 * {@code coord.engine.cap} engine entries are in flight, whatever their class. An unset number limits nothing. Pure.
 */
public record EngineLimit(OptionalDouble percent, OptionalInt windowDays, OptionalInt cap) {

    public static final String OBJECTIVE = "obj-engine";
    public static final String PERCENT = "coord.engine.percent";
    public static final String WINDOW_DAYS = "coord.engine.window-days";
    public static final String CAP = "coord.engine.cap";

    private static final double MAX_PERCENT = 100.0;

    /** A {@code coord.engine.*} value that does not parse; the command exits 2 with this message. */
    public static final class Malformed extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        Malformed(String message) {
            super(message);
        }
    }

    /** The landed entries in the window, and how many of them are engine work. */
    public record Share(int engine, int total, OptionalInt windowDays) {

        /** The engine share, 0 to 100; 0 when nothing landed. */
        public double percent() {
            return total == 0 ? 0 : MAX_PERCENT * engine / total;
        }

        /** Whether landing one more engine entry would put the share above {@code limit}; never with nothing landed. */
        public boolean oneMoreExceeds(double limit) {
            return total > 0 && MAX_PERCENT * (engine + 1) / (total + 1) > limit;
        }

        /** {@code N of M landed in D days (X%)}. */
        public String text() {
            String window = windowDays.isPresent() ? " in " + windowDays.getAsInt() + " days" : "";
            return engine + " of " + total + " landed" + window + " (" + ServesMeasure.percentText(percent()) + "%)";
        }
    }

    /** Reads the settings through {@code lookup} (blank counts as absent). */
    public static EngineLimit of(Function<String, Optional<String>> lookup) {
        Function<String, Optional<String>> set = key -> lookup.apply(key).map(String::strip).filter(v -> !v.isEmpty());
        EngineLimit limit = new EngineLimit(percentValue(set), count(set, WINDOW_DAYS), count(set, CAP));
        if (limit.percent().isPresent() && limit.windowDays().orElse(0) < 1) {
            throw new Malformed(PERCENT + " needs " + WINDOW_DAYS + " of 1 or more");
        }
        return limit;
    }

    private static OptionalDouble percentValue(Function<String, Optional<String>> set) {
        Optional<String> value = set.apply(PERCENT);
        if (value.isEmpty()) {
            return OptionalDouble.empty();
        }
        String text = value.get();
        if (!text.matches("\\d{1,3}(\\.\\d{1,6})?") || Double.parseDouble(text) > MAX_PERCENT) {
            throw new Malformed(PERCENT + "='" + text + "' is not a percentage from 0 to 100");
        }
        return OptionalDouble.of(Double.parseDouble(text));
    }

    private static OptionalInt count(Function<String, Optional<String>> set, String key) {
        Optional<String> value = set.apply(key);
        if (value.isEmpty()) {
            return OptionalInt.empty();
        }
        String text = value.get();
        if (!text.matches("\\d{1,6}")) {
            throw new Malformed(key + "='" + text + "' is not a whole number of 0 or more");
        }
        return OptionalInt.of(Integer.parseInt(text));
    }

    /** Whether one of the ids is {@value #OBJECTIVE} or a roadmap step under it. */
    public static boolean isEngine(Iterable<String> serves, ObjectiveRegistry registry) {
        for (String id : serves) {
            boolean engine = OBJECTIVE.equals(id)
                    || registry.get(id).map(objective -> OBJECTIVE.equals(objective.parent())).orElse(false);
            if (engine) {
                return true;
            }
        }
        return false;
    }

    /** Whether a plan table's comma-separated {@code serves} cell is engine work. */
    public static boolean isEngine(String servesCell, ObjectiveRegistry registry) {
        return isEngine(Arrays.stream(servesCell.split(",", -1)).map(String::strip).toList(), registry);
    }

    /** The engine share of {@code ledger} over the {@code window} days ending {@code today} (whole ledger if unset). */
    public static Share share(LandedLedger ledger, ObjectiveRegistry registry, LocalDate today, OptionalInt window) {
        int total = ServesMeasure.of(ledger, registry, today, window).total();
        int engine = (int) ledger.landed().stream()
                .filter(line -> !line.date().isAfter(today))
                .filter(line -> window.isEmpty() || line.date().isAfter(today.minusDays(window.getAsInt())))
                .filter(line -> isEngine(line.servesIds(), registry))
                .count();
        return new Share(engine, total, window);
    }

    /** {@code within}, {@code over} or {@code no-limit}. */
    public String status(Share share) {
        if (percent.isEmpty()) {
            return "no-limit";
        }
        return share.percent() > percent.getAsDouble() ? "over" : "within";
    }

    /** The one line both {@code coord-next} and {@code coord-report-serves} print. */
    public String line(Share share) {
        String limit = percent.isEmpty() ? PERCENT + " unset"
                : String.format(Locale.ROOT, "limit %s%%: %s", ServesMeasure.percentText(percent.getAsDouble()),
                        status(share));
        return "engine (" + OBJECTIVE + "): " + share.text() + ", " + limit;
    }
}
