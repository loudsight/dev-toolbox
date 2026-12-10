package com.loudsight.syn.plugin.kit;

import java.time.LocalDate;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Option;

/** The prioritisation-tag options of {@code coord-add-entry}, mixed into the command. */
final class EntryTagOptions {

    @Option(names = "--class", paramLabel = "CLASS",
            description = "enabler, expedite, fixed-date, owner-utility, ops or tooling; without it the entry is parked")
    @Nullable String entryClass;

    @Option(names = "--due", paramLabel = "YYYY-MM-DD", description = "Due date, with --class fixed-date")
    @Nullable LocalDate due;

    @Option(names = "--estimate", paramLabel = "Nd", description = "Estimate in days, with --class fixed-date")
    @Nullable String estimate;

    @Option(names = "--serves", paramLabel = "ids|none",
            description = "Objective ids it serves, or none; without it the entry is parked")
    @Nullable String serves;

    @Option(names = "--why", paramLabel = "TEXT", description = "Checkable reason; required for enabler and expedite")
    @Nullable String why;

    @Option(names = "--blocked-by", paramLabel = "TEXT", description = "Entry ids; owner: <action>; until: <trigger>")
    @Nullable String blockedBy;
}
