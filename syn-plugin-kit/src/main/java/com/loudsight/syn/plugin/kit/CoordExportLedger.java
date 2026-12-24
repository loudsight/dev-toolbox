package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.JsonNode;

/**
 * Writes the instance's work ledger as markdown, one {@code <task id>.md} per task the agent can read, so that git
 * keeps a copy. A file is only ever added to or updated: entries and tasks the instance no longer answers with stay.
 * A file that is a link, or holds a line the format does not have, is left alone and the command exits 1. Exits 2
 * when the environment does not name an instance. See {@link LedgerInstance} for the environment.
 */
@Command(name = "coord-export-ledger", mixinStandardHelpOptions = true,
        description = "export an instance's work ledger as markdown — use when git should keep a copy "
                + "of tasks, decisions and handovers")
public final class CoordExportLedger implements SynCommand {

    private static final String NAME = "coord-export-ledger";
    private static final String DIRECTORY_KEY = "coord.ledger.export";
    private static final String DIRECTORY = "kb/ledger";
    private static final Pattern TASK_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,99}");

    @Option(names = "--out", paramLabel = "DIR",
            description = "Where to write (default: coord.ledger.export, kb/ledger under the repo root)")
    private @Nullable Path out;

    private final Map<String, String> environment;

    public CoordExportLedger() {
        this(System.getenv());
    }

    CoordExportLedger(Map<String, String> environment) {
        this.environment = Map.copyOf(environment);
    }

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "ledger", "export", "markdown", "instance", "handover", "coordinate");
    }

    @Override
    public int run(Context context) {
        Path root = context.repoRoot();
        Path directory = out != null ? out
                : root.resolve(SynConfig.load(root).get(DIRECTORY_KEY).orElse(DIRECTORY));
        try {
            return export(context, LedgerInstance.from(environment, LedgerInstance.READ_SCOPE), directory);
        } catch (LedgerInstance.Failure e) {
            context.out().errorln(NAME + ": " + e.getMessage());
            return e.isConfiguration() ? ExitCodes.USAGE : ExitCodes.FAILURE;
        } catch (IOException e) {
            context.out().errorln(NAME + ": cannot write under " + directory + ": " + e.getMessage());
            return ExitCodes.FAILURE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            context.out().errorln(NAME + ": interrupted");
            return ExitCodes.FAILURE;
        }
    }

    private int export(Context context, LedgerInstance instance, Path directory)
            throws LedgerInstance.Failure, IOException, InterruptedException {
        JsonNode tasks = instance.call("status", Map.of());
        if (!Files.isDirectory(directory)) {
            Files.createDirectories(directory);
        }
        List<String> written = new ArrayList<>();
        int refused = 0;
        for (JsonNode task : tasks) {
            String id = task.path("id").asString("");
            if (!TASK_ID.matcher(id).matches()) {
                context.out().errorln(NAME + ": skipped a task whose id is not a file name");
                refused++;
                continue;
            }
            Path file = directory.resolve(id + ".md");
            if (Files.isSymbolicLink(file)) {
                context.out().errorln(NAME + ": left alone, it is a link: " + file);
                refused++;
                continue;
            }
            List<LedgerMarkdown.Section> kept;
            try {
                kept = Files.exists(file)
                        ? LedgerMarkdown.parse(Files.readString(file, StandardCharsets.UTF_8))
                        : List.of();
            } catch (IllegalArgumentException e) {
                context.out().errorln(NAME + ": left alone " + file + ": " + e.getMessage());
                refused++;
                continue;
            }
            write(directory, file, LedgerMarkdown.render(LedgerMarkdown.merge(kept, sections(instance, id, task))));
            written.add(id);
        }
        context.out().emit(Map.of("directory", directory.toString(), "tasks", written),
                "exported " + written.size() + " task(s) to " + directory);
        return refused == 0 ? ExitCodes.OK : ExitCodes.FAILURE;
    }

    private static List<LedgerMarkdown.Section> sections(LedgerInstance instance, String id, JsonNode task)
            throws LedgerInstance.Failure, InterruptedException {
        List<LedgerMarkdown.Section> sections = new ArrayList<>();
        sections.add(section("task", "-", task, "title", "createdAt", "holder"));
        Map<String, String> argument = Map.of("taskId", id);
        JsonNode detail = instance.call("detail", argument);
        if (!detail.isNull()) {
            sections.add(section("detail", "-", detail, "by", "at", "class", "tags", "deps", "status"));
        }
        JsonNode handover = instance.call("handover", argument);
        if (!handover.isNull()) {
            sections.add(section("handover", "-", handover, "by", "at", "text"));
        }
        for (JsonNode row : instance.call("decisions", argument)) {
            sections.add(section("decision", row, "at", "by", "summary", "rationale"));
        }
        for (JsonNode row : instance.call("evidence", argument)) {
            sections.add(section("evidence", row, "at", "by", "kind", "ref", "summary"));
        }
        for (JsonNode row : instance.call("events", argument)) {
            sections.add(section("event", row, "at", "actor", "kind", "detail"));
        }
        return sections;
    }

    private static LedgerMarkdown.Section section(String type, JsonNode row, String... names) {
        String id = row.path("id").asString("");
        return section(type, TASK_ID.matcher(id).matches() ? id : "-", row, names);
    }

    private static LedgerMarkdown.Section section(String type, String id, JsonNode row, String... names) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String name : names) {
            // The instance calls it taskClass, which the file's lower case field names do not allow.
            JsonNode value = row.path("class".equals(name) ? "taskClass" : name);
            if (value.isString()) {
                // A field name in the file is lower case letters only.
                fields.put("createdAt".equals(name) ? "created" : name, value.stringValue());
            }
        }
        return new LedgerMarkdown.Section(type, id, fields);
    }

    private static void write(Path directory, Path file, String content) throws IOException {
        Path temporary = Files.createTempFile(directory, ".ledger-", ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
