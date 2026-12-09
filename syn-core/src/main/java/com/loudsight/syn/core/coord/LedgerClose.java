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

    private LedgerClose() {
    }

    /** The landed line for {@code entry} at {@code sha}; nothing when its last line already says so. */
    public static Change landed(LandedLedger ledger, String entry, String sha, String servesCell, LocalDate day) {
        Optional<LandedLedger.Line> last = ledger.last(entry);
        if (last.isPresent() && !last.get().reopened() && sameCommit(last.get().sha(), sha)) {
            return new Change(null, "already has " + entry + " " + sha + "; no line added");
        }
        return new Change(new LandedLedger.Line(day, entry, sha, serves(servesCell)), "");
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

    /** The serves cell as comma-joined ids, or {@code -} when it names none. */
    static String serves(String cell) {
        List<String> ids = DispatchTags.ids(cell).stream()
                .map(id -> id.replaceAll("\\s+", ""))
                .filter(id -> !id.isEmpty() && !"-".equals(id))
                .toList();
        return ids.isEmpty() ? "-" : String.join(",", ids);
    }
}
