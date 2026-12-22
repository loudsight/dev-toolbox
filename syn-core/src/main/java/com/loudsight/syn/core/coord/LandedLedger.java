package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The landed ledger ({@code coord.ledger}, default {@code kb/plans/landed-ledger.tsv}): a private kb file, header
 * {@code date<TAB>entry<TAB>sha<TAB>serves}, one line per landed entry appended by {@code coord-close-row}. A
 * {@code reopened} serves cell marks a landed entry later dropped or reverted; earlier lines are never removed. An
 * entry counts as landed when its last line is not a {@code reopened} marker. Pure.
 */
public final class LandedLedger {

    public static final String HEADER = "date\tentry\tsha\tserves";
    public static final String REOPENED = "reopened";
    /** Prefix of a serves cell written for an entry the owner excused from naming an objective: {@code none: <reason>}. */
    public static final String EXCUSED_PREFIX = "none: ";
    private static final int FIELDS = 4;

    /** A ledger that does not parse; the reading command exits 2 or refuses with this message. */
    public static final class Malformed extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        Malformed(String message) {
            super(message);
        }

        Malformed(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** One ledger line; {@code serves} is the comma-joined ids, {@code -}, or {@code reopened}. */
    public record Line(LocalDate date, String entry, String sha, String serves) {

        public boolean reopened() {
            return REOPENED.equals(serves);
        }

        /** Whether the line was closed with {@code --serves none --reason}: counted apart from untagged lines. */
        public boolean excused() {
            return serves.startsWith(EXCUSED_PREFIX);
        }

        /** The reason given for an excused line, else empty. */
        public String excuseReason() {
            return excused() ? serves.substring(EXCUSED_PREFIX.length()) : "";
        }

        /** The served objective ids; empty for {@code -}, an excused line and a reopened marker. */
        public List<String> servesIds() {
            if (reopened() || excused() || "-".equals(serves)) {
                return List.of();
            }
            return Arrays.stream(serves.split(",", -1)).map(String::strip).filter(id -> !id.isEmpty()).toList();
        }

        public String render() {
            return date + "\t" + entry + "\t" + sha + "\t" + serves;
        }
    }

    public static final LandedLedger EMPTY = new LandedLedger(List.of());

    private final List<Line> lines;

    private LandedLedger(List<Line> lines) {
        this.lines = List.copyOf(lines);
    }

    /** Parses {@code text}: blank text is an empty ledger; otherwise the header, then 4-field lines. */
    public static LandedLedger parse(String text) {
        List<String> raw = text.lines().toList();
        if (raw.isEmpty()) {
            return EMPTY;
        }
        if (!HEADER.equals(raw.getFirst())) {
            throw new Malformed("line 1 is not the header '" + HEADER.replace("\t", "<TAB>") + "'");
        }
        List<Line> lines = new ArrayList<>();
        for (int i = 1; i < raw.size(); i++) {
            if (!raw.get(i).isBlank()) {
                lines.add(line(raw.get(i), i + 1));
            }
        }
        return new LandedLedger(lines);
    }

    private static Line line(String text, int number) {
        String[] fields = text.split("\t", -1);
        if (fields.length != FIELDS || Arrays.stream(fields).anyMatch(String::isBlank)) {
            throw new Malformed("line " + number + " has not 4 non-empty tab-separated fields: " + text);
        }
        try {
            return new Line(LocalDate.parse(fields[0]), fields[1], fields[2], fields[3]);
        } catch (DateTimeParseException e) {
            throw new Malformed("line " + number + " has no YYYY-MM-DD date: " + fields[0], e);
        }
    }

    public List<Line> lines() {
        return List.copyOf(lines);
    }

    /** The last line naming {@code entry}, if any. */
    public Optional<Line> last(String entry) {
        return lines.reversed().stream().filter(line -> line.entry().equals(entry)).findFirst();
    }

    /** One line per entry whose last line is a landed line (not reopened): that last line, in ledger order. */
    public List<Line> landed() {
        Map<String, Line> last = new LinkedHashMap<>();
        lines.forEach(line -> last.put(line.entry(), line));
        return last.values().stream().filter(line -> !line.reopened()).toList();
    }
}
