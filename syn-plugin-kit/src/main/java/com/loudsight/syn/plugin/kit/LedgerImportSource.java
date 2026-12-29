package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.coord.Backlog;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.EntryRow;
import com.loudsight.syn.core.coord.LandedLedger;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What {@code coord-import-ledger} writes, read from the coordinator's files. Each item is one task. Its title is
 * {@code <row id>: <title>}; the row id, the text before the first {@code ": "}, is what names it on the instance, so
 * a title may change without the task being made twice.
 */
final class LedgerImportSource {

    /** A task's class, tags, dependencies and status. */
    record Detail(String taskClass, String tags, String deps, String status) {
    }

    /** One piece of evidence. */
    record Proof(String kind, String ref, String summary) {
    }

    /** One recorded decision. */
    record Decision(String summary, String rationale) {
    }

    /** One task to be; {@code detail} and {@code handover} are null when the files have none. */
    record Item(String id, String title, @Nullable Detail detail, List<Proof> evidence, List<Decision> decisions,
            @Nullable String handover) {
        Item {
            evidence = List.copyOf(evidence);
            decisions = List.copyOf(decisions);
        }
    }

    /** The items, oldest kind first, and what in the files was not taken. */
    record Sources(List<Item> items, List<String> problems, int entriesWithoutRow) {
        Sources {
            items = List.copyOf(items);
            problems = List.copyOf(problems);
        }
    }

    // What the instance takes, in characters.
    private static final int KIND = 64;
    private static final int TITLE = 500;
    private static final int TEXT = 4000;
    private static final int HANDOVER = 30_000;
    /** Ledger lines a task holds, so that the instance can still answer with all of its evidence. */
    private static final int LEDGER_LINES = 300;
    private static final String CUT = "\n[cut: the whole text is in git]";
    private static final Pattern ROW_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

    private LedgerImportSource() {
    }

    /**
     * Reads the plan, the backlog beside it, the entry files their rows name, the landed ledger and the handover. Only
     * the plan has to be there.
     *
     * @throws IOException if the plan is missing or a file cannot be read
     * @throws IllegalArgumentException if the landed ledger is malformed
     */
    static Sources read(Path plan, Path ledger, Path handover) throws IOException {
        List<String> problems = new ArrayList<>();
        Map<String, Item> rows = new LinkedHashMap<>();
        Path plans = plan.toAbsolutePath().normalize().getParent();
        if (plans == null) {
            throw new IOException("the plan has no directory: " + plan);
        }
        List<String> named = new ArrayList<>();
        rows(Files.readString(plan, StandardCharsets.UTF_8), plans, rows, named, problems);
        rows(Backlog.textBeside(plan), plans, rows, named, problems);

        // Oldest kind first: the instance lists newest first, so the rows end up on top.
        List<Item> items = new ArrayList<>(ledger(ledger));
        if (Files.isRegularFile(handover)) {
            String text = Files.readString(handover, StandardCharsets.UTF_8);
            if (!text.isBlank()) {
                items.add(new Item("HANDOVER", "HANDOVER: coordinator handover", null, List.of(), List.of(),
                        bounded(text, HANDOVER)));
            }
        }
        items.addAll(rows.values());
        return new Sources(items, problems, entriesWithoutRow(plans, named));
    }

    /**
     * Reads what {@code coord-export-ledger} wrote, one task a file, oldest task first. Who did something and when,
     * the holder and the events are the instance's own record and are not taken. A task is named as
     * {@link LedgerImportSource} says, so two exported tasks with one name are reported and only the older is taken.
     *
     * @throws IOException if the directory or a file cannot be read
     */
    static Sources readExport(Path directory) throws IOException {
        List<Path> files;
        try (var listed = Files.list(directory)) {
            files = listed.filter(file -> file.toString().endsWith(".md") && Files.isRegularFile(file)).sorted().toList();
        }
        List<String> problems = new ArrayList<>();
        List<Exported> tasks = new ArrayList<>();
        for (Path file : files) {
            try {
                Exported task = exported(LedgerMarkdown.parse(Files.readString(file, StandardCharsets.UTF_8)));
                if (task == null) {
                    problems.add(file.getFileName() + ": no task with a title, skipped");
                } else {
                    tasks.add(task);
                }
            } catch (IllegalArgumentException e) {
                problems.add(file.getFileName() + ": " + e.getMessage());
            }
        }
        tasks.sort(Comparator.comparing(Exported::created));
        Map<String, Item> items = new LinkedHashMap<>();
        for (Exported task : tasks) {
            if (items.putIfAbsent(task.item().id(), task.item()) != null) {
                problems.add(task.item().id() + ": more than one exported task carries this name, the newer is left out");
            }
        }
        return new Sources(List.copyOf(items.values()), problems, 0);
    }

    /** The name of the task titled {@code title}: what is before its first {@code ": "}, else all of it. */
    static String rowId(String title) {
        int end = title.indexOf(": ");
        return end < 0 ? title : title.substring(0, end);
    }

    /** One exported task and when it was made. */
    private record Exported(String created, Item item) {
    }

    private static @Nullable Exported exported(List<LedgerMarkdown.Section> sections) {
        String title = "";
        String created = "";
        Detail detail = null;
        String handover = null;
        List<Proof> evidence = new ArrayList<>();
        List<Decision> decisions = new ArrayList<>();
        for (LedgerMarkdown.Section section : sections) {
            Map<String, String> fields = section.fields();
            switch (section.type()) {
                case "task" -> {
                    title = fields.getOrDefault("title", "");
                    created = fields.getOrDefault("created", "");
                }
                case "detail" -> {
                    detail = new Detail(fields.getOrDefault("class", ""), fields.getOrDefault("tags", ""),
                            fields.getOrDefault("deps", ""), fields.getOrDefault("status", ""));
                }
                case "handover" -> {
                    handover = fields.get("text");
                }
                case "evidence" -> evidence.add(new Proof(fields.getOrDefault("kind", ""),
                        fields.getOrDefault("ref", ""), fields.getOrDefault("summary", "")));
                case "decision" -> decisions.add(new Decision(fields.getOrDefault("summary", ""),
                        fields.getOrDefault("rationale", "")));
                default -> {
                    // events are what the instance saw happen
                }
            }
        }
        return title.isBlank() ? null
                : new Exported(created, new Item(rowId(title), title, detail, evidence, decisions, handover));
    }

    private static void rows(String content, Path plans, Map<String, Item> rows, List<String> named,
            List<String> problems) throws IOException {
        CoordPlan parsed = CoordPlan.parse(content);
        if (parsed.table().isEmpty()) {
            return;
        }
        CoordPlan.Table table = parsed.table().get();
        for (CoordPlan.Row row : table.rows()) {
            EntryRow entry = EntryRow.of(table, row);
            String id = entry.id();
            if (!ROW_ID.matcher(id).matches() || rows.containsKey(id)) {
                problems.add("row at line " + row.line() + " skipped: its id is unusable or repeated");
                continue;
            }
            List<Proof> evidence = new ArrayList<>();
            String sha = cell(table, row, "sha").replace("`", "");
            if (!sha.isEmpty()) {
                evidence.add(new Proof("commit", bounded(sha, TEXT), ""));
            }
            String file = cell(table, row, "entry");
            if (!file.isEmpty()) {
                named.add(file);
                Path path = plans.resolve(file).normalize();
                if (path.startsWith(plans) && Files.isRegularFile(path)) {
                    evidence.add(new Proof("entry", bounded(file, TEXT),
                            bounded(Files.readString(path, StandardCharsets.UTF_8), TEXT)));
                } else {
                    problems.add(id + ": no entry file " + file);
                }
            }
            String title = cell(table, row, "title");
            rows.put(id, new Item(id, bounded(title.isEmpty() ? id : id + ": " + title, TITLE),
                    detail(table, row, entry), evidence, List.of(), null));
        }
    }

    private static Detail detail(CoordPlan.Table table, CoordPlan.Row row, EntryRow entry) {
        List<String> tags = new ArrayList<>();
        if (!entry.serves().isEmpty()) {
            tags.add("serves=" + entry.serves());
        }
        if (!entry.modules().isEmpty()) {
            tags.add("modules=" + entry.modules());
        }
        return new Detail(bounded(cell(table, row, "class"), KIND), bounded(String.join("; ", tags), TITLE),
                bounded(entry.blockedBy(), TEXT), bounded(entry.status(), KIND));
    }

    private static String cell(CoordPlan.Table table, CoordPlan.Row row, String name) {
        String text = row.cell(table, name).orElse("").strip();
        return "-".equals(text) ? "" : text;
    }

    /** The landed ledger, one task a month and a further one for every {@value #LEDGER_LINES} lines of it. */
    private static List<Item> ledger(Path ledger) throws IOException {
        if (!Files.isRegularFile(ledger)) {
            return List.of();
        }
        Map<String, List<Proof>> months = new LinkedHashMap<>();
        for (LandedLedger.Line line : LandedLedger.parse(Files.readString(ledger, StandardCharsets.UTF_8)).lines()) {
            months.computeIfAbsent(line.date().toString().substring(0, 7), ignoredMonth -> new ArrayList<>())
                    .add(new Proof("landed", line.sha(),
                            bounded(line.date() + " " + line.entry() + " " + line.serves(), TEXT)));
        }
        List<Item> items = new ArrayList<>();
        months.forEach((month, lines) -> {
            for (int from = 0; from < lines.size(); from += LEDGER_LINES) {
                String id = "LEDGER-" + month + "." + (from / LEDGER_LINES + 1);
                items.add(new Item(id, id + ": landed ledger", null,
                        lines.subList(from, Math.min(from + LEDGER_LINES, lines.size())), List.of(), null));
            }
        });
        return List.copyOf(items);
    }

    private static int entriesWithoutRow(Path plans, List<String> named) throws IOException {
        Path entries = plans.resolve("entries");
        if (!Files.isDirectory(entries)) {
            return 0;
        }
        try (var files = Files.list(entries)) {
            return (int) files.map(file -> "entries/" + file.getFileName())
                    .filter(name -> name.endsWith(".md") && !named.contains(name))
                    .count();
        }
    }

    /** {@code text}, or as much of it as the instance takes, saying that it was cut. */
    private static String bounded(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = max - CUT.length();
        return text.substring(0, Character.isHighSurrogate(text.charAt(end - 1)) ? end - 1 : end) + CUT;
    }
}
