package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.Backlog;
import com.loudsight.syn.core.coord.BacklogDue;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.DispatchOrder;
import com.loudsight.syn.core.coord.DispatchOrderFormat;
import com.loudsight.syn.core.coord.FloorStatus;
import com.loudsight.syn.core.coord.LandedLedger;
import com.loudsight.syn.core.coord.LedgerFile;
import com.loudsight.syn.core.coord.ObjectiveRegistry;
import com.loudsight.syn.core.coord.TagEnvironment;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.node.ObjectNode;

/**
 * The dispatch order for this coordinator round ({@link DispatchOrder}): ranked ready rows with a one-line reason
 * each, then the rows that wait (and why), the rows blocked on the owner, the rows that cannot be ranked, and the
 * progress floor measured from the landed ledger ({@link FloorStatus}; below it, outcome-serving entries go first).
 * When a {@link Backlog} lies beside the plan, its due lines ({@link BacklogDue}) and its size follow.
 * Recommends only: never dispatches, never writes.
 * Exits 4 when a setting a ready row's lane or the width needs is unset (naming the keys), 2 when the plan is
 * missing or a {@code coord.*} setting is malformed. {@code --json} is syn's global flag.
 */
@Command(name = "coord-next", mixinStandardHelpOptions = true,
        description = "rank ready coordinator-plan rows into a dispatch order and list due backlog items — use "
                + "when choosing what to dispatch next")
public final class CoordNext implements SynCommand {

    private static final String NAME = "coord-next";

    @Option(names = "--plan", paramLabel = "FILE",
            description = "The plan (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    private @Nullable Path plan;

    @Option(names = "--today", paramLabel = "YYYY-MM-DD",
            description = "The day fixed-date starts are judged on (default: today, UTC)")
    private @Nullable LocalDate today;

    @Override
    public Tier tier() {
        return Tier.READ_ONLY;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "plan", "dispatch", "next", "rank", "priority", "lane", "cap", "backlog",
                "due", "coordinate");
    }

    @Override
    public int run(Context context) {
        Path root = context.repoRoot();
        Path file = plan != null ? plan : root.resolve(CoordSettings.defaults().plan());
        try {
            CoordSettings settings = CoordSettings.of(SynConfig.load(root)::get);
            file = plan != null ? plan : root.resolve(settings.plan());
            String text = Files.readString(file, StandardCharsets.UTF_8);
            return recommend(context, file, CoordPlan.parse(text), settings);
        } catch (CoordSettings.Malformed e) {
            context.out().errorln(NAME + ": malformed setting in .syn/config.properties: " + e.getMessage());
        } catch (IOException e) {
            context.out().errorln(NAME + ": no readable plan at " + file + " (" + e.getMessage() + ")");
        }
        return ExitCodes.USAGE;
    }

    private int recommend(Context context, Path file, CoordPlan parsed, CoordSettings settings) {
        LocalDate day = today != null ? today : LocalDate.now(Clock.systemUTC());
        ObjectiveRegistry registry = TagEnvironment.readRegistry(context.repoRoot(), settings);
        Set<String> landed = LedgerFile.landedIds(context.repoRoot(), settings);
        DispatchOrder.Result result = DispatchOrder.of(parsed, day, registry, settings,
                floor(context.repoRoot(), settings, registry, day), landed);
        ObjectNode json = DispatchOrderFormat.json(result);
        List<String> text = new ArrayList<>(List.of(DispatchOrderFormat.text(result)));
        Path backlog = Backlog.beside(file);
        if (Files.exists(backlog)) {
            try {
                BacklogDue.Report due = BacklogDue.of(
                        CoordPlan.parse(Files.readString(backlog, StandardCharsets.UTF_8)), parsed, landed, day,
                        settings.fixedDateBufferDays());
                json.set("backlog", DispatchOrderFormat.backlogJson(due, backlog));
                text.add(DispatchOrderFormat.backlogText(due, backlog));
            } catch (IOException e) {
                String unreadable = "backlog: unreadable " + backlog + " (" + e.getMessage() + "); due items unknown";
                json.putObject("backlog").put("file", backlog.toString()).put("unreadable", unreadable);
                text.add(unreadable);
            }
        }
        context.out().emit(json, String.join("\n", text));
        if (!result.refused()) {
            return ExitCodes.OK;
        }
        context.out().errorln(NAME + ": refused: set " + String.join(", ", result.missingKeys())
                + " in .syn/config.properties (no defaults for policy numbers)");
        return ExitCodes.REFUSED;
    }

    /** The progress floor from the landed ledger; an unreadable ledger is reported, never fatal (recommends only). */
    private static FloorStatus floor(Path root, CoordSettings settings, ObjectiveRegistry registry, LocalDate day) {
        Path ledger = LedgerFile.path(root, settings);
        try {
            return FloorStatus.of(settings, LedgerFile.read(ledger), registry, day);
        } catch (LandedLedger.Malformed e) {
            return new FloorStatus.NotMeasured("ledger " + ledger + " unreadable: " + e.getMessage());
        }
    }
}
