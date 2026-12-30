package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/**
 * Picks up a row somebody named from a running instance's work ledger ({@code ledger.find}): the task with that id or
 * title, or whose title starts with the name and a colon. Prints one
 * {@code id<TAB>title<TAB>holder<TAB>class<TAB>tags<TAB>deps<TAB>status} line per match the caller can read, newest
 * first (the last four from {@code ledger.detail}); more than one means the name is ambiguous. Exit 1 when nothing
 * matches. The instance and its secret are named as for {@code coord-record-ledger}.
 */
@Command(name = "coord-find-ledger", mixinStandardHelpOptions = true,
        description = "find a task by row name in a running instance's work ledger — use when picking up a row "
                + "somebody named",
        footer = "Example: syn coord-find-ledger T-FOO")
public final class CoordFindLedger implements SynCommand {

    private static final String NAME = "coord-find-ledger";

    private String row = "";

    private final Map<String, String> environment;

    public CoordFindLedger() {
        this(System.getenv());
    }

    CoordFindLedger(Map<String, String> environment) {
        this.environment = Map.copyOf(environment);
    }

    @Parameters(index = "0", paramLabel = "ROW", description = "A task id, a title, or a title's prefix before a colon")
    void setRow(String value) {
        row = value;
    }

    @Override
    public Tier tier() {
        return Tier.READ_ONLY;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "ledger", "task", "find", "pick up", "row", "instance", "coordinate");
    }

    /** One match; the last four are blank when the task has not been described. */
    record Match(String id, String title, String holder, String taskClass, String tags, String deps, String status) {
    }

    @Override
    public int run(Context context) {
        String name = row;
        if (name.isBlank()) {
            context.out().errorln(NAME + ": no row name");
            return ExitCodes.USAGE;
        }
        try {
            LedgerInstance instance = LedgerInstance.from(environment, LedgerInstance.READ_SCOPE);
            List<Match> matches = new ArrayList<>();
            for (JsonNode task : instance.call("find", Map.of("row", name))) {
                JsonNode detail = instance.call("detail", Map.of("taskId", task.path("id").asString("")));
                matches.add(new Match(line(task, "id"), line(task, "title"), line(task, "holder"),
                        line(detail, "taskClass"), line(detail, "tags"), line(detail, "deps"),
                        line(detail, "status")));
            }
            if (matches.isEmpty()) {
                context.out().errorln(NAME + ": no task you can read is named " + name);
                return ExitCodes.FAILURE;
            }
            context.out().emit(matches, String.join(System.lineSeparator(),
                    matches.stream().map(match -> String.join("\t", match.id(), match.title(), match.holder(),
                            match.taskClass(), match.tags(), match.deps(), match.status())).toList()));
            return ExitCodes.OK;
        } catch (LedgerInstance.Failure e) {
            context.out().errorln(NAME + ": " + e.getMessage());
            return e.isConfiguration() ? ExitCodes.USAGE : ExitCodes.FAILURE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            context.out().errorln(NAME + ": interrupted");
            return ExitCodes.FAILURE;
        }
    }

    /** A field as one line: what other people wrote cannot add rows or columns to the output. */
    private static String line(JsonNode task, String field) {
        return task.path(field).asString("").replaceAll("\\p{Cntrl}+", " ");
    }
}
