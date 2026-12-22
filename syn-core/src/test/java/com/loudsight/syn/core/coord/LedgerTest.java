package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The landed ledger: parsing, the on-disk compare-and-swap append, and the line a close adds. */
class LedgerTest {

    private static final String HEADER = "date\tentry\tsha\tserves\n";
    private static final LocalDate DAY = LocalDate.parse("2026-12-01");

    private static LandedLedger.Line line(LedgerClose.Change change) {
        return Objects.requireNonNull(change.line());
    }

    @Test
    void anEntryCountsAsLandedUnlessItsLastLineIsReopened() {
        LandedLedger ledger = LandedLedger.parse(HEADER
                + "2026-11-01\tT-A\tabc1234\tobj-x,obj-y\n"
                + "2026-11-02\tT-B\tbcd2345\t-\n"
                + "2026-11-03\tT-A\tabc1234\treopened\n");

        assertEquals(List.of("T-B"), ledger.landed().stream().map(LandedLedger.Line::entry).toList());
        assertEquals(List.of("obj-x", "obj-y"), ledger.lines().getFirst().servesIds());
        assertTrue(ledger.last("T-A").orElseThrow().reopened());
        assertTrue(ledger.last("T-A").orElseThrow().servesIds().isEmpty());
    }

    @Test
    void aMalformedLedgerNamesTheLine() {
        assertThrows(LandedLedger.Malformed.class, () -> LandedLedger.parse("date\tentry\n"));
        LandedLedger.Malformed bad = assertThrows(LandedLedger.Malformed.class,
                () -> LandedLedger.parse(HEADER + "not-a-date\tT-A\tabc\t-\n"));
        assertTrue(String.valueOf(bad.getMessage()).contains("line 2"), String.valueOf(bad.getMessage()));
        assertTrue(LandedLedger.parse("").lines().isEmpty());
    }

    @Test
    void appendCreatesTheFileWithItsHeaderAtTheSettingsPath(@TempDir Path root) throws IOException {
        CoordSettings settings = CoordSettings.of(key -> Optional.of("docs/ledger.tsv")
                .filter(ignored -> CoordSettings.LEDGER.equals(key)));
        Path file = LedgerFile.path(root, settings);
        assertEquals(root.resolve("docs/ledger.tsv").toAbsolutePath().normalize(), file);
        assertTrue(LedgerFile.landedIds(root, settings).isEmpty());

        LedgerFile missing = LedgerFile.read(file);
        assertFalse(missing.exists());
        missing.appendIfUnchanged(new LandedLedger.Line(DAY, "T-A", "abc1234", "obj-x"));

        assertEquals(HEADER + "2026-12-01\tT-A\tabc1234\tobj-x\n", Files.readString(file));
        assertEquals(Set.of("T-A"), LedgerFile.landedIds(root, settings));
    }

    @Test
    void appendRefusesWhenTheFileChangedSinceItWasRead(@TempDir Path root) throws IOException {
        Path file = root.resolve("ledger.tsv");
        Files.writeString(file, HEADER);
        LedgerFile read = LedgerFile.read(file);
        Files.writeString(file, HEADER + "2026-11-30\tT-Z\tfff0000\t-\n");

        CoordRowClose.Refusal refusal = assertThrows(CoordRowClose.Refusal.class,
                () -> read.appendIfUnchanged(new LandedLedger.Line(DAY, "T-A", "abc1234", "-")));
        assertTrue(String.valueOf(refusal.getMessage()).contains("changed since it was read"), String.valueOf(refusal.getMessage()));
        assertFalse(Files.readString(file).contains("T-A"));
    }

    @Test
    void closeAddsALandedLineOnceAndReopenKeepsTheLandedLine() {
        LandedLedger empty = LandedLedger.EMPTY;
        LedgerClose.Change first = LedgerClose.landed(empty, "T-A", "abc1234", "`obj-x, obj-y`", DAY);
        assertEquals("2026-12-01\tT-A\tabc1234\tobj-x,obj-y", line(first).render());

        LandedLedger ledger = LandedLedger.parse(HEADER + line(first).render() + "\n");
        LedgerClose.Change again = LedgerClose.landed(ledger, "T-A", "abc1234", "obj-x", DAY);
        assertNull(again.line());
        assertTrue(again.note().contains("no line added"), again.note());

        LedgerClose.Change reopened = LedgerClose.reopened(ledger, "T-A", DAY);
        assertEquals(LandedLedger.REOPENED, line(reopened).serves());
        assertEquals("abc1234", line(reopened).sha());
        assertNull(LedgerClose.reopened(empty, "T-A", DAY).line());
    }

    @Test
    void anUntaggedCloseIsRefusedUnlessExcusedWithAReason() {
        for (String cell : List.of(" - ", "", "none", "`none`")) {
            LedgerClose.ServesRequired refusal = assertThrows(LedgerClose.ServesRequired.class,
                    () -> LedgerClose.landed(LandedLedger.EMPTY, "T-B", "bcd2345", cell, DAY));
            assertTrue(String.valueOf(refusal.getMessage()).contains("--serves none --reason"), refusal.getMessage());
        }
        LandedLedger.Line excused = line(LedgerClose.landed(LandedLedger.EMPTY, "T-B", "bcd2345", "-", DAY,
                "owner\tutility,\n tooling"));
        assertEquals("2026-12-01\tT-B\tbcd2345\tnone: owner utility, tooling", excused.render());
        assertTrue(excused.excused());
        assertEquals("owner utility, tooling", excused.excuseReason());
        assertTrue(excused.servesIds().isEmpty());
        assertEquals(List.of("T-B"), LandedLedger.parse(HEADER + excused.render() + "\n").landed().stream()
                .map(LandedLedger.Line::entry).toList());
    }

    @Test
    void anExcuseOnATaggedEntryIsIgnoredAndOldUntaggedLinesStillRead() {
        LedgerClose.Change tagged = LedgerClose.landed(LandedLedger.EMPTY, "T-A", "abc1234", "obj-x", DAY, "why");
        assertEquals("obj-x", line(tagged).serves());
        LandedLedger old = LandedLedger.parse(HEADER + "2026-11-02\tT-B\tbcd2345\t-\n");
        assertEquals(1, old.landed().size());
        assertFalse(old.landed().getFirst().excused());
    }
}
