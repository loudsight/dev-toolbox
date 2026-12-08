package com.loudsight.syn.core.worktree;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The registry of parallel-work trees, {@code <worktree.root>/.registry.tsv}: one row per tree (name, path, plan row,
 * agent id, base SHA, state, last commit, dirty count, created, updated). Creating a tree writes a {@code running} row,
 * registering names the plan row (or records {@code done-unlanded}/{@code abandoned}), landing records {@code landed},
 * and removing the tree drops its row. Callers hold {@link Worktrees#locked}.
 */
public final class WorktreeRegistry {

    public static final String FILE = ".registry.tsv";
    public static final String RUNNING = "running";
    public static final List<String> STATES = List.of(RUNNING, "done-unlanded", "landed", "abandoned");
    private static final String HEADER = "# name\tpath\trow\tagent\tbase\tstate\tlast-commit\tdirty\tcreated\tupdated";
    private static final int COLUMNS = 10;

    private WorktreeRegistry() {
    }

    /** One tree's row. A state other than {@code running} is a claim that the tree's agent has finished. */
    public record Entry(String name, String path, String row, String agent, String base, String state, String lastCommit, int dirty,
            String created, String updated) {

        /** A row for a tree whose work starts now at {@code base}. */
        public static Entry fresh(String name, Path tree, String base) {
            String now = now();
            return new Entry(name, tree.toString(), "-", agentOf(name), base, RUNNING, base, 0, now, now);
        }

        public Entry withState(String newState, String commit, int dirtyCount) {
            return new Entry(name, path, row, agent, base, newState, commit, dirtyCount, created, now());
        }

        public Entry withRow(String newRow, String newAgent) {
            return new Entry(name, path, newRow, newAgent, base, state, lastCommit, dirty, created, updated);
        }

        public boolean finished() {
            return !RUNNING.equals(state);
        }

        public Instant updatedAt() {
            return instant(updated);
        }

        private String line() {
            return String.join("\t", name, path, row, agent, base, state, lastCommit, Integer.toString(dirty), created, updated);
        }

        private static Entry parse(String line) {
            String[] cells = line.split("\t", -1);
            if (cells.length < COLUMNS) {
                throw new IllegalArgumentException("registry row has " + cells.length + " columns: " + line);
            }
            return new Entry(cells[0], cells[1], cells[2], cells[3], cells[4], cells[5], cells[6], Integer.parseInt(cells[7]), cells[8], cells[9]);
        }

        private static String now() {
            return ZonedDateTime.now(ZoneOffset.UTC).toInstant().toString();
        }
    }

    /** {@code agent-<id>} trees (Claude Code's Agent tool) carry their agent id in the name. */
    public static String agentOf(String name) {
        return name.startsWith("agent-") ? name.substring("agent-".length()) : "-";
    }

    /** An ISO instant, or the epoch when it does not parse (an unknown time never counts as recent). */
    public static Instant instant(String text) {
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            return Instant.EPOCH;
        }
    }

    /** Every row by tree name; empty when there is no registry yet. */
    public static Map<String, Entry> load(Path root) {
        Map<String, Entry> entries = new TreeMap<>();
        Path file = root.resolve(FILE);
        if (!Files.isRegularFile(file)) {
            return entries;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    Entry entry = Entry.parse(line);
                    entries.put(entry.name(), entry);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return entries;
    }

    /**
     * Names of rows whose sandbox directory no longer exists. A row whose sandbox exists is never reported, since under a
     * shared root it may be another repository's.
     */
    public static List<String> gone(Path root) {
        return load(root).keySet().stream().filter(name -> !Files.exists(root.resolve(name))).toList();
    }

    /** Adds or replaces {@code entry}'s row. */
    public static void put(Path root, Entry entry) throws IOException {
        Map<String, Entry> entries = load(root);
        entries.put(entry.name(), entry);
        write(root, entries);
    }

    /** Drops the row of tree {@code name}, if any. */
    public static void drop(Path root, String name) throws IOException {
        Map<String, Entry> entries = load(root);
        if (entries.remove(name) != null) {
            write(root, entries);
        }
    }

    /** Records {@code state} for the tree {@code treeName} in {@code sandbox}, adding a row when it has none. */
    public static void record(Path root, Path sandbox, String treeName, String state, String commit, int dirty) throws IOException {
        String name = String.valueOf(sandbox.getFileName());
        Entry entry = load(root).getOrDefault(name, Entry.fresh(name, sandbox.resolve(treeName), "-"));
        put(root, entry.withState(state, commit, dirty));
    }

    private static void write(Path root, Map<String, Entry> entries) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add(HEADER);
        entries.values().forEach(entry -> lines.add(entry.line()));
        Files.createDirectories(root);
        Path temp = root.resolve(FILE + ".tmp");
        Files.write(temp, lines, StandardCharsets.UTF_8);
        Files.move(temp, root.resolve(FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
