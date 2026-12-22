package com.loudsight.syn.core.coord;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The ledger line {@code coord-close-row} adds for one close: a landed line (date, entry, landed sha, the row's serves
 * ids or {@code -}) unless the entry's last line already records that sha landed, or with {@code --reopen} a
 * {@code reopened} marker for the entry's last landed line, which stays. Pure.
 */
public final class LedgerClose {

    /** The line to append (none when there is nothing to add) and a note saying why or what. */
    public record Change(LandedLedger.@Nullable Line line, String note) {
    }

    /** A landed close whose entry names no objective and gives no {@code --serves none --reason}: exit 4. */
    public static final class ServesRequired extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public ServesRequired(String message) {
            super(message);
        }
    }

    private LedgerClose() {
    }

    /** The landed line for {@code entry} at {@code sha}; nothing when its last line already says so. */
    public static Change landed(LandedLedger ledger, String entry, String sha, String servesCell, LocalDate day) {
        return landed(ledger, entry, sha, servesCell, day, null);
    }

    /**
     * As above; the entry must name an objective in its serves cell, or the close gives {@code noneReason} (from
     * {@code --serves none --reason}), recorded as {@code none: <reason>}. Otherwise {@link ServesRequired}.
     */
    public static Change landed(LandedLedger ledger, String entry, String sha, String servesCell, LocalDate day,
            @Nullable String noneReason) {
        Optional<LandedLedger.Line> last = ledger.last(entry);
        if (last.isPresent() && !last.get().reopened() && sameCommit(last.get().sha(), sha)) {
            return new Change(null, "already has " + entry + " " + sha + "; no line added");
        }
        String ids = serves(servesCell);
        if (!"-".equals(ids)) {
            String note = noneReason == null ? "" : "serves " + ids + "; --serves none --reason ignored";
            return new Change(new LandedLedger.Line(day, entry, sha, ids), note);
        }
        if (noneReason == null) {
            throw new ServesRequired(entry + " names no objective in its serves cell. Tag it (coord-add-entry --serves "
                    + "obj-…/step-…, or edit the cell), or close it with --serves none --reason \"<text>\"");
        }
        String cell = LandedLedger.EXCUSED_PREFIX + noneReason.replaceAll("\\s+", " ").strip();
        return new Change(new LandedLedger.Line(day, entry, sha, cell), "");
    }

    /** A reopened marker for {@code entry}'s last landed line; nothing when it has none or is already reopened. */
    public static Change reopened(LandedLedger ledger, String entry, LocalDate day) {
        Optional<LandedLedger.Line> last = ledger.last(entry);
        if (last.isEmpty()) {
            return new Change(null, "nothing to reopen: no ledger line for " + entry);
        }
        if (last.get().reopened()) {
            return new Change(null, entry + " " + last.get().sha() + " is already reopened; no line added");
        }
        return new Change(new LandedLedger.Line(day, entry, last.get().sha(), LandedLedger.REOPENED),
                "the landed line stays");
    }

    /** Whether two short shas name the same commit (byte comparison, which SpotBugs accepts for hashes). */
    private static boolean sameCommit(String left, String right) {
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    /** Whether {@code cell} names at least one objective id (not empty, {@code -} or {@code none}). */
    public static boolean tagged(String cell) {
        return !"-".equals(serves(cell));
    }

    /** The serves cell as comma-joined ids, or {@code -} when it names none. */
    static String serves(String cell) {
        List<String> ids = DispatchTags.ids(cell).stream()
                .map(id -> id.replaceAll("\\s+", ""))
                .filter(id -> !id.isEmpty() && !"-".equals(id) && !"none".equals(id))
                .toList();
        return ids.isEmpty() ? "-" : String.join(",", ids);
    }
}
