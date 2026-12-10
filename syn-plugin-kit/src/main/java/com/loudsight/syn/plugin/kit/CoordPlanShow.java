package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.EntryRow;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Prints the live state of the coordinator plan instead of the whole file: the unticked Open items and the table rows
 * whose status is live ({@link EntryRow#LIVE}), plus a count of the landed and dropped rows left out. Exits 2 when the
 * plan is missing or unreadable. {@code --json} is syn's global flag. Read-only.
 */
@Command(name = "coord-plan-show", mixinStandardHelpOptions = true,
        description = "print only the coordinator plan's live rows and open items — use when you need plan "
                + "state instead of reading the file")
public final class CoordPlanShow implements SynCommand {

    private static final String NAME = "coord-plan-show";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Option(names = "--plan", paramLabel = "FILE",
            description = "The plan (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    private @Nullable Path plan;

    @Override
    public Tier tier() {
        return Tier.READ_ONLY;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "plan", "live", "rows", "open", "items", "show", "state", "coordinate");
    }

    @Override
    public int run(Context context) {
        CoordSettings settings;
        try {
            settings = CoordSettings.of(SynConfig.load(context.repoRoot())::get);
        } catch (CoordSettings.Malformed e) {
            context.out().errorln(NAME + ": malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        }
        Path file = plan == null ? context.repoRoot().resolve(settings.plan()) : plan;
        if (!Files.isRegularFile(file)) {
            context.out().errorln(NAME + ": no plan file at " + file);
            return ExitCodes.USAGE;
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            context.out().errorln(NAME + ": cannot read " + file + ": " + e.getMessage());
            return ExitCodes.USAGE;
        }
        CoordPlan parsed = CoordPlan.parse(content);
        ObjectNode json = MAPPER.createObjectNode();
        json.put("plan", file.toString());
        List<String> text = new ArrayList<>();
        text.add("plan: " + file);
        ArrayNode items = json.putArray("openItems");
        for (CoordPlan.OpenItem item : parsed.openItems()) {
            if (!item.ticked()) {
                items.add(item.text());
            }
        }
        text.add("open items: " + items.size());
        items.forEach(item -> text.add("  " + item.asString()));
        ArrayNode rows = json.putArray("liveRows");
        int omitted = parsed.table().map(table -> addRows(table, rows, text)).orElse(0);
        json.put("omittedRows", omitted);
        text.add("live rows: " + rows.size() + "; landed or dropped rows omitted: " + omitted);
        context.out().emit(json, String.join("\n", text));
        return ExitCodes.OK;
    }

    /** Adds the live rows to {@code rows} and {@code text}; returns how many rows were left out. */
    private static int addRows(CoordPlan.Table table, ArrayNode rows, List<String> text) {
        text.add("| " + String.join(" | ", table.header()) + " |");
        int omitted = 0;
        for (CoordPlan.Row row : table.rows()) {
            String status = row.cell(table, "status").orElse("");
            int space = status.indexOf(' ');
            String word = space < 0 ? status : status.substring(0, space);
            if (EntryRow.LIVE.contains(word)) {
                String line = "| " + String.join(" | ", row.cells()) + " |";
                rows.add(line);
                text.add(line);
            } else {
                omitted++;
            }
        }
        return omitted;
    }
}
